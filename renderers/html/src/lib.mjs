/**
 * 侧车的纯函数部分：静态扫描、报告解析、任务名校验。
 *
 * 单独拆出来是为了能被 node:test 直接覆盖——这些判断一旦写错，
 * 要么把没检查过的画面放进成片，要么把正常模板全判死，两种都是静默故障。
 */

/** 运行期禁止联网与本地文件访问：模板一旦能读外部资源，同一份代码就不再产出同样的像素。 */
export const FORBIDDEN = [
  /https?:\/\//i,
  /\bfetch\s*\(/i,
  /XMLHttpRequest/i,
  /<iframe/i,
  /<object/i,
  /<embed/i,
  /file:\/\//i,
  /@import/i,
  /\bimport\s*\(/i,
];

/** 只接受工作目录内的单层名字，避免路径穿越写到容器任意位置。 */
export function validJob(job) {
  return typeof job === "string" && /^[0-9a-zA-Z_-]{8,64}$/.test(job);
}

/**
 * 从混着日志的输出里找第一个能解析的 JSON 对象。
 *
 * 必须从左往右试：最外层对象的最后一个 `}` 同时也是最后一个内层对象的结尾，
 * 从后往前试会先命中内层对象（ffprobe 的 format 段就是这种情况），解析「成功」但内容不全。
 * 找不到就是没有报告，调用方必须判失败，不能默认放行。
 */
export function extractJson(text) {
  if (typeof text !== "string") return null;
  const end = text.lastIndexOf("}");
  if (end < 0) return null;
  for (let start = text.indexOf("{"); start >= 0 && start < end; start = text.indexOf("{", start + 1)) {
    try {
      return JSON.parse(text.slice(start, end + 1));
    } catch {
      // 这一段不是完整 JSON，继续往后找。
    }
  }
  return null;
}

/**
 * 把检查报告收敛成结构化 findings；返回 null 表示报告结构不可识别。
 *
 * 旧实现只保留 error 的短句，把 warning、时间戳、选择器、bbox 全部丢掉——
 * 模型拿到「有问题」却不知道「第几秒、哪个元素」，只能整篇重写，正是本链路要解决的问题。
 * 这里保留全部字段，阻断与反馈由调用方按 severity 分开判断。
 */
export function normalizeFindings(report) {
  if (!report || typeof report !== "object" || Array.isArray(report)) return null;
  let sections = 0;
  const findings = [];
  for (const [section, value] of Object.entries(report)) {
    if (!value || typeof value !== "object" || !Array.isArray(value.findings)) continue;
    sections += 1;
    for (const finding of value.findings) {
      if (!finding || typeof finding !== "object") continue;
      const time = Number.isFinite(finding.timeMs)
        ? finding.timeMs
        : Number.isFinite(finding.time)
          ? Math.round(finding.time * 1000)
          : null;
      findings.push({
        severity: String(finding.severity || "error").toLowerCase(),
        category: section,
        code: finding.code ? String(finding.code) : null,
        message: String(finding.message || "").slice(0, 400),
        timeMs: time,
        selector: finding.selector || null,
        bbox: finding.bbox && Number.isFinite(finding.bbox.width) ? finding.bbox : null,
        suggestedFix: finding.suggestedFix || finding.suggestion || null,
        evidenceRef: finding.evidenceRef || null,
      });
    }
  }
  return sections === 0 ? null : { sections, findings };
}

const SEVERITY_RANK = { error: 0, warning: 1, info: 2 };

/** 按严重度、时间、code 去重排序：同一位置的同一问题只留一条，避免刷屏挤掉真正要改的地方。 */
export function rankFindings(findings) {
  const seen = new Set();
  const result = [];
  for (const finding of findings || []) {
    const key = [finding.severity, finding.code, finding.selector, finding.timeMs].join("|");
    if (seen.has(key)) continue;
    seen.add(key);
    result.push(finding);
  }
  result.sort((left, right) => {
    const severity = (SEVERITY_RANK[left.severity] ?? 3) - (SEVERITY_RANK[right.severity] ?? 3);
    if (severity !== 0) return severity;
    const time = (left.timeMs ?? -1) - (right.timeMs ?? -1);
    if (time !== 0) return time;
    return String(left.code || "").localeCompare(String(right.code || ""));
  });
  return result;
}

/** 只有 hard error 阻断进入正式可用状态；warning 保留但不一刀切拦死。 */
export function blocking(findings) {
  return (findings || []).filter((finding) => finding.severity === "error");
}

/** 回灌给模型的最多 N 项；完整报告仍原样保留在磁盘，返回 omittedCount 让模型知道被省略了什么。 */
export function summarizeFindings(findings, limit = 30) {
  const ranked = rankFindings(findings);
  return { items: ranked.slice(0, Math.max(0, limit)), omittedCount: Math.max(0, ranked.length - limit) };
}

/** 兼容旧调用：错误优先的短句列表；不做结构化时也不能丢定位信息。 */
export function reportFindings(report) {
  const normalized = normalizeFindings(report);
  if (normalized === null) return null;
  return normalized.findings
    .filter((finding) => finding.severity === "error")
    .map((finding) => {
      const where = finding.selector ? ` @ ${finding.selector}` : "";
      const when = finding.timeMs === null ? "" : ` t=${finding.timeMs}ms`;
      return `[${finding.category}/${finding.code}]${where}${when} ${finding.message}`.slice(0, 400);
    });
}

/**
 * 抽帧时间对齐到真实帧号：最后一个合法帧是 totalFrames-1，
 * 把时长终点当最后一帧会取到不存在的画面，审片看到黑帧就会误判整幕失败。
 */
export function alignTimes(times, durationMs, fps, max = 12) {
  const total = Math.max(1, Math.round((Number(durationMs) || 0) * (Number(fps) || 30) / 1000));
  const seen = new Set();
  const result = [];
  for (const value of times || []) {
    const ms = Number(value);
    if (!Number.isFinite(ms) || ms < 0) continue;
    const index = Math.max(0, Math.min(total - 1, Math.round((ms * (Number(fps) || 30)) / 1000)));
    if (seen.has(index)) continue;
    seen.add(index);
    result.push(Math.round((index * 1000) / (Number(fps) || 30)));
    if (result.length >= max) break;
  }
  return result;
}


/** 静态检查的第二道门：上游已过滤一次，侧车再挡一次，避免上游规则被改松后直接进浏览器。 */
export function scan(html) {
  const cleaned = String(html || "")
    .replace("./vendor/gsap.min.js", "")
    .replace("http://www.w3.org/2000/svg", "")
    .replace("http://www.w3.org/1999/xlink", "")
    .replace("http://www.w3.org/1999/xhtml", "");
  const findings = [];
  for (const pattern of FORBIDDEN) {
    const hit = cleaned.match(pattern);
    if (hit) findings.push(`[static/forbidden] 包含被禁止的外部依赖或调用：${hit[0]}`);
  }
  if (!cleaned.includes("__timelines")) findings.push("[static/timeline] 缺少 window.__timelines 注册");
  return findings;
}
