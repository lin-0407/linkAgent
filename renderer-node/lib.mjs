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
 * 把检查报告收敛成 findings；返回 null 表示报告结构不可识别，必须按失败处理。
 * 只看「能不能 JSON.parse」不够：`{}` 或任意对象都能解析，却没有任何检查结论。
 */
export function reportFindings(report) {
  if (!report || typeof report !== "object" || Array.isArray(report)) return null;
  let sections = 0;
  const findings = [];
  for (const [section, value] of Object.entries(report)) {
    if (!value || typeof value !== "object" || !Array.isArray(value.findings)) continue;
    sections += 1;
    for (const finding of value.findings) {
      if (finding?.severity !== "error") continue;
      const where = finding.selector ? ` @ ${finding.selector}` : "";
      findings.push(`[${section}/${finding.code}]${where} ${finding.message}`.slice(0, 400));
    }
  }
  return sections === 0 ? null : findings;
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
