/**
 * 模板渲染侧车：只回答一个问题——这段 HTML 在一个给定时长里长什么样。
 *
 * 刻意保持极小的接口：调用方把 index.html 与 meta.json 放进工作目录，这里只负责
 * 用无头 Chrome 逐帧渲染并编码成无声 MP4。字幕、配音、拼接仍由既有渲染器负责，
 * 这样模板可以单独替换，而不会牵动时间轴与音轨。
 *
 * 失败策略：一律 fail-closed。检查报告缺失、解析失败、进程超时、客户端断开，
 * 都算这次渲染没成功——宁可让上游重写模板，也不要把没检查过的画面接进整片。
 */

import { createServer } from "node:http";
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync } from "node:fs";
import { spawn } from "node:child_process";
import { join, basename } from "node:path";
import { alignTimes, blocking, extractJson, normalizeFindings, rankFindings, scan, validJob } from "./lib.mjs";

const WORK = process.env.RENDER_WORK || "/work";
// 绝对路径：子进程的 cwd 是任务目录，相对路径会去任务目录里找模块。
const BIN = process.env.HYPERFRAMES_BIN || "/app/node_modules/hyperframes/bin/hyperframes.mjs";
const PORT = Number(process.env.PORT || 8099);
const MAX_JOBS = Number(process.env.MAX_CONCURRENCY || 1);
// 队列满时直接拒绝：无限排队只会把内存和用户等待一起耗尽。
const MAX_QUEUE = Number(process.env.MAX_QUEUE || 8);
const CHECK_TIMEOUT_MS = Number(process.env.CHECK_TIMEOUT_MS || 180000);
const RENDER_TIMEOUT_MS = Number(process.env.RENDER_TIMEOUT_MS || 300000);
const FRAMES_TIMEOUT_MS = Number(process.env.FRAMES_TIMEOUT_MS || 60000);
const MAX_OUTPUT = 64 * 1024;
const JOB_TTL_MS = 24 * 3600 * 1000;

let running = 0;
const queue = [];
const live = new Set();

function log(...args) {
  console.log(new Date().toISOString(), ...args);
}

function digest(...parts) {
  const hash = createHash("sha256");
  for (const part of parts) hash.update(part);
  return hash.digest("hex");
}

function packageVersion() {
  try {
    return JSON.parse(readFileSync(new URL("../package.json", import.meta.url), "utf8")).version || "0";
  } catch {
    return "0";
  }
}

/** 依赖与自身代码一起哈希：换任何一个都会改变像素，必须改变渲染规格。 */
function kitHash() {
  try {
    const read = (path) => (existsSync(path) ? readFileSync(path) : Buffer.alloc(0));
    return digest(readFileSync(new URL(import.meta.url)), read("/opt/vendor/kit.css"),
      read("/opt/vendor/gsap.min.js"));
  } catch {
    return "unknown";
  }
}

const VERSION = process.env.RENDERER_VERSION || `node-render@${packageVersion()}`;
const KIT_HASH = kitHash();

/**
 * 有界子进程：超时、取消、输出上限三件事一起管。
 * 不这么写的话，一个死循环模板会让 Chrome 一直跑下去，Java 那边超时断开也没人收尸。
 */
function run(command, args, cwd, options = {}) {
  const timeout = options.timeout || 120000;
  const signal = options.signal;
  return new Promise((resolve) => {
    if (signal?.aborted) {
      resolve({ code: -1, out: "", aborted: true });
      return;
    }
    // detached：让子进程自成进程组，超时时能连同 Chrome / FFmpeg 一起收掉。
    const child = spawn(command, args, { cwd, env: process.env, stdio: ["ignore", "pipe", "pipe"],
      detached: process.platform !== "win32" });
    live.add(child);
    let out = "";
    const append = (chunk) => {
      out = (out + chunk.toString()).slice(-MAX_OUTPUT);
    };
    child.stdout.on("data", append);
    child.stderr.on("data", append);

    let settled = false;
    const finish = (result) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      signal?.removeEventListener("abort", onAbort);
      if (!result.aborted && !result.timedOut) live.delete(child);
      resolve(result);
    };
    const stop = (reason) => {
      // 杀掉整组：Chrome / FFmpeg 是子进程的子进程，只杀父进程会留下孤儿。
      killTree(child);
      finish({ code: -1, out, timedOut: reason === "timeout", aborted: reason === "abort" });
    };
    const onAbort = () => stop("abort");
    const timer = setTimeout(() => stop("timeout"), timeout);
    signal?.addEventListener("abort", onAbort, { once: true });

    child.on("close", (code) => finish({ code, out }));
    child.on("error", () => finish({ code: -1, out: out || String(command) }));
  });
}

function killTree(child) {
  try {
    // 负数 pid = 整个进程组；只杀父进程会留下还在跑的 Chrome。
    process.kill(-child.pid, "SIGKILL");
  } catch {
    try {
      child.kill("SIGKILL");
    } catch {
      // 已经退出
    }
  }
  live.delete(child);
}

/**
 * 布局检查。报告缺失、解析失败、超时、进程异常都判「未检查」。
 * 之前「解析不出来就放行」等于把检查门关掉了：出错时正是最该拦住的时候。
 *
 * 返回结构化结论：checked 表示这次真的拿到了报告，passed 表示没有 hard error。
 * warning 保留但不阻断——一刀切拦死会让正常模板永远过不了，模型也会被无意义的重写拖垮。
 */
async function inspect(cwd, signal, options = {}) {
  const started = Date.now();
  const samples = String(options.samples || 8);
  const args = [BIN, "check", "--json", "--samples", samples];
  const at = Array.isArray(options.at) && options.at.length ? options.at.join(",") : null;
  if (at) args.push("--at", at);
  const result = await run("node", args, cwd, { timeout: CHECK_TIMEOUT_MS, signal });
  const elapsedMs = Date.now() - started;
  if (result.aborted) return { checked: false, passed: false, code: "CANCELLED", findings: [], elapsedMs };
  if (result.timedOut) return { checked: false, passed: false, code: "CHECK_TIMEOUT", findings: [], elapsedMs };
  const report = extractJson(result.out);
  if (!report) {
    return { checked: false, passed: false, code: "CHECK_UNREADABLE",
      findings: [{ severity: "error", category: "check", code: "CHECK_UNREADABLE", message: `布局检查没有输出可解析的报告（退出码 ${result.code}）`, timeMs: null, selector: null, bbox: null }],
      elapsedMs };
  }
  const normalized = normalizeFindings(report);
  if (normalized === null) {
    return { checked: false, passed: false, code: "CHECK_UNREADABLE",
      findings: [{ severity: "error", category: "check", code: "CHECK_UNREADABLE", message: `布局检查报告没有可识别的 findings 段（退出码 ${result.code}）`, timeMs: null, selector: null, bbox: null }],
      elapsedMs };
  }
  const findings = rankFindings(normalized.findings);
  if (findings.length === 0 && result.code !== 0) {
    findings.push({ severity: "error", category: "check", code: "CHECK_EXIT", message: `布局检查退出码 ${result.code}，报告为空`, timeMs: null, selector: null, bbox: null });
  }
  // 报告可解析就算「检查过」；是否有 hard error 单独判断，别把 warning 说成没检查。
  return { checked: true, passed: blocking(findings).length === 0, code: "OK", findings, elapsedMs };
}

/** 静态扫描 + 本地依赖准备；返回 null 表示可以继续，否则返回失败响应体。 */
function prepareJob(cwd) {
  if (!existsSync(join(cwd, "index.html")) || !existsSync(join(cwd, "meta.json"))) {
    return { ok: false, code: "JOB_INCOMPLETE", message: "缺少 index.html 或 meta.json" };
  }
  try {
    const gsap = join(cwd, "vendor", "gsap.min.js");
    if (!existsSync(gsap)) copyFileSync("/opt/vendor/gsap.min.js", gsap);
    const kit = join(cwd, "vendor", "kit.css");
    if (!existsSync(kit)) copyFileSync("/opt/vendor/kit.css", kit);
  } catch (error) {
    return { ok: false, code: "JOB_INCOMPLETE", message: `本地依赖准备失败：${error.code || "未知"}` };
  }
  const html = readFileSync(join(cwd, "index.html"), "utf8");
  const statics = scan(html);
  if (statics.length > 0) {
    // 联网与危险依赖属于硬失败：这份代码根本不该进浏览器。
    return {
      ok: false, code: "CHECK_FAILED", message: statics.slice(0, 6).join("\n"),
      findings: statics.map((message) => ({
        severity: "error", category: "static", code: "STATIC_FORBIDDEN", message, timeMs: null, selector: null, bbox: null,
      })),
    };
  }
  return null;
}

function metaOf(cwd) {
  try {
    return JSON.parse(readFileSync(join(cwd, "meta.json"), "utf8"));
  } catch {
    return null;
  }
}

/** PNG 头里读宽高：返回受控尺寸给上游，省得 Java 再解析一遍图片。 */
function pngSize(bytes) {
  if (!bytes || bytes.length < 24) return { width: 0, height: 0 };
  if (bytes.readUInt32BE(0) !== 0x89504e47) return { width: 0, height: 0 };
  return { width: bytes.readUInt32BE(16), height: bytes.readUInt32BE(20) };
}


/** 按 20% / 50% / 80% 抽三帧；时间点都落在动画中段，避免抓到纯黑首帧。 */
async function captureFrames(cwd, video, durationMs, signal) {
  const dir = join(cwd, "frames");
  try {
    if (!existsSync(dir)) mkdirSync(dir);
  } catch {
    return [];
  }
  const total = durationMs > 0 ? durationMs : 8000;
  const ratios = [0.2, 0.5, 0.8];
  const files = [];
  for (let i = 0; i < ratios.length; i += 1) {
    if (signal.aborted) break;
    const at = Math.max(0.5, (total * ratios[i]) / 1000).toFixed(2);
    const target = join(dir, `f${i + 1}.png`);
    const result = await run("ffmpeg", ["-v", "error", "-ss", at, "-i", video, "-frames:v", "1", "-y", target],
      cwd, { timeout: FRAMES_TIMEOUT_MS, signal });
    if (result.code === 0 && existsSync(target)) files.push(`frames/f${i + 1}.png`);
  }
  return files;
}

function render(job, signal) {
  return new Promise((resolve) => {
    const cwd = join(WORK, job);
    const meta = metaOf(cwd);
    if (meta === null) {
      resolve({ ok: false, code: "JOB_INCOMPLETE", message: "缺少 index.html 或 meta.json，或 meta.json 不是合法 JSON" });
      return;
    }
    const invalid = prepareJob(cwd);
    if (invalid) {
      resolve({ ok: false, code: invalid.code, message: invalid.message,
        check: { ok: false, checked: false, passed: false, findings: invalid.findings || [], elapsedMs: 0 } });
      return;
    }
    // 检查没有调用方可关闭的开关：即使 meta.json 被改写，也必须先过布局检查。
    const gate = inspect(cwd, signal, { samples: 8 });
    gate.then((report) => {
      if (!report.checked || !report.passed) {
        resolve({ ok: false, code: report.checked ? "CHECK_FAILED" : (report.code || "CHECK_FAILED"),
          message: blocking(report.findings).slice(0, 6).map((finding) => finding.message).join("\n"),
          check: { ok: false, checked: report.checked, passed: report.passed, findings: report.findings,
            elapsedMs: report.elapsedMs } });
        return;
      }
      encode(cwd, meta, job, signal, report, resolve);
    });
  });
}


function encode(cwd, meta, job, signal, report, resolve) {
  const fps = Number(meta.fps || 30);
  const workers = Number(meta.workers || 2);
  const out = join(cwd, "out.mp4");
  // --strict：渲染期 lint 错误直接失败，不靠「检查抽了 8 帧没抽到」来赌。
  const args = [BIN, "render", "-o", out, "-f", String(fps), "-q", "looks", "-w", String(workers), "--strict"];
  const started = Date.now();
  run("node", args, cwd, { timeout: RENDER_TIMEOUT_MS, signal }).then((result) => {
    if (result.aborted) {
      resolve({ ok: false, code: "CANCELLED", message: "渲染已取消" });
      return;
    }
    if (result.timedOut) {
      resolve({ ok: false, code: "RENDER_TIMEOUT", message: "渲染超时，已终止渲染进程" });
      return;
    }
    if (result.code !== 0 || !existsSync(out)) {
      resolve({ ok: false, code: "RENDER_FAILED", message: result.out.slice(-1200) || `exit ${result.code}` });
      return;
    }
    // 抽帧失败不影响成片，但审片会缺输入，上游据此显示「未检查」。
    captureFrames(cwd, out, Number(meta.durationMs || 0), signal).then((frames) => {
      resolve({ ok: true, bytes: statSync(out).size, elapsedMs: Date.now() - started,
        out: `${job}/out.mp4`, frames,
        check: { ok: true, findings: report.findings || [], elapsedMs: report.elapsedMs || 0 } });
    });
  });
}

/**
 * 只检查、不出片：跑静态扫描 + hyperframes check，返回结构化 findings。
 * 不调用付费模型，不写 out.mp4，也不登记任何成片。
 */
async function checkJob(item) {
  const cwd = join(WORK, item.job);
  const started = Date.now();
  const meta = metaOf(cwd);
  if (meta === null) return { ok: false, code: "JOB_INCOMPLETE", checked: false, passed: false,
    message: "缺少 index.html 或 meta.json，或 meta.json 不是合法 JSON", findings: [] };
  const invalid = prepareJob(cwd);
  if (invalid) {
    return { ok: false, code: invalid.code, checked: false, passed: false, message: invalid.message,
      findings: invalid.findings || [], elapsedMs: Date.now() - started };
  }
  const at = alignTimes(item.times || [], meta.durationMs, meta.fps, 8).map((ms) => +(ms / 1000).toFixed(3));
  const report = await inspect(cwd, item.signal, { samples: 6, at });
  return {
    ok: report.checked, code: report.checked ? "OK" : report.code, checked: report.checked,
    passed: report.passed, findings: report.findings, elapsedMs: Date.now() - started,
    warnings: report.findings.filter((finding) => finding.severity === "warning").length,
    sourceHash: item.sourceHash || null,
  };
}

/**
 * 只出指定时刻的静帧：确定性 seek，不先渲整片，也不产出 MP4。
 * 帧号由上游按 fps 对齐后传入；这里只负责按时间截图并回传尺寸与摘要。
 */
async function previewJob(item) {
  const cwd = join(WORK, item.job);
  const started = Date.now();
  const meta = metaOf(cwd);
  if (meta === null) return { ok: false, code: "JOB_INCOMPLETE", message: "缺少 index.html 或 meta.json" };
  const invalid = prepareJob(cwd);
  if (invalid) return invalid;
  const times = alignTimes(item.times || [], meta.durationMs, meta.fps, 12);
  if (times.length === 0) return { ok: false, code: "NO_TIMES", message: "没有合法的抽帧时间" };
  const out = join(cwd, "frames");
  try {
    rmSync(out, { recursive: true, force: true });
    mkdirSync(out);
  } catch (error) {
    return { ok: false, code: "JOB_INCOMPLETE", message: `抽帧目录准备失败：${error.code || "未知"}` };
  }
  const at = times.map((ms) => +(ms / 1000).toFixed(3)).join(",");
  const result = await run("node", [BIN, "snapshot", "--at", at, "--no-end", "--json", "-o", out], cwd,
    { timeout: FRAMES_TIMEOUT_MS * 4, signal: item.signal });
  if (result.aborted) return { ok: false, code: "CANCELLED", message: "抽帧被取消" };
  if (result.timedOut) return { ok: false, code: "PREVIEW_TIMEOUT", message: "抽帧超时，已终止进程" };
  const report = extractJson(result.out);
  if (!report || !Array.isArray(report.frames) || report.frames.length === 0) {
    return { ok: false, code: "PREVIEW_UNREADABLE", message: "抽帧没有输出可解析的帧清单" };
  }
  const frames = [];
  for (const frame of report.frames) {
    const file = join(out, basename(String(frame.path || "")));
    if (!existsSync(file)) continue;
    const bytes = readFileSync(file);
    const size = pngSize(bytes);
    frames.push({
      file: `frames/${basename(file)}`,
      timeMs: Math.round(Number(frame.time || 0) * 1000),
      width: size.width, height: size.height, bytes: bytes.length,
      sha256: digest(bytes),
    });
  }
  if (frames.length === 0) return { ok: false, code: "PREVIEW_EMPTY", message: "抽帧目录里没有可用图片" };
  return { ok: true, frames, elapsedMs: Date.now() - started };
}

/** 同一份有界队列同时服务 check / preview / render：三者都会拉起浏览器，不能各开一套并发。 */
function pump() {
  if (running >= MAX_JOBS || queue.length === 0) return;
  const item = queue.shift();
  if (item.controller.signal.aborted) {
    // 调用方已经走了：不占并发名额，直接看下一个。
    setImmediate(pump);
    return;
  }
  running += 1;
  log(item.kind, "start", item.job);
  const work = item.kind === "check"
    ? checkJob(item)
    : item.kind === "preview"
      ? previewJob(item)
      : render(item.job, item.controller.signal);
  Promise.resolve(work)
    .then((result) => {
      log(item.kind, "done", item.job, result.ok ? `${result.elapsedMs || 0}ms` : result.code);
      if (!item.controller.signal.aborted) item.reply(result);
    })
    .catch((error) => {
      if (!item.controller.signal.aborted) item.reply({ ok: false, code: "JOB_FAILED", message: String(error) });
    })
    .finally(() => {
      running -= 1;
      pump();
    });
}


/** 只清理明显过期的任务目录：正在跑的目录 mtime 一直很新，不会被误删。 */
function cleanupStale() {
  try {
    const now = Date.now();
    for (const name of readdirSync(WORK)) {
      if (!/^[0-9a-zA-Z_-]{8,64}$/.test(name)) continue;
      const path = join(WORK, name);
      try {
        if (now - statSync(path).mtimeMs > JOB_TTL_MS) rmSync(path, { recursive: true, force: true });
      } catch {
        // 单个目录失败不影响启动。
      }
    }
  } catch {
    // 工作卷还没挂上时跳过。
  }
}

cleanupStale();

const server = createServer((request, response) => {
  const send = (status, body) => {
    const payload = JSON.stringify(body);
    response.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
    response.end(payload);
  };

  if (request.method === "GET" && request.url === "/health") {
    // 版本与依赖哈希一起返回：上游要拿它算渲染规格摘要，不能靠猜。
    send(200, { ok: true, running, queued: queue.length, version: VERSION, kitHash: KIT_HASH });
    return;
  }

  if (request.method !== "POST" || !["/render", "/check", "/preview"].includes(request.url)) {
    send(404, { ok: false, code: "NOT_FOUND" });
    return;
  }

  let body = "";
  request.on("data", (chunk) => {
    body += chunk;
    if (body.length > 8192) request.destroy();
  });
  request.on("end", () => {
    let payload;
    try {
      payload = JSON.parse(body);
    } catch {
      send(400, { ok: false, code: "BAD_REQUEST", message: "请求体不是合法 JSON" });
      return;
    }
    const job = payload.job;
    // 只接受工作目录内的单层名字，避免路径穿越写到容器任意位置。
    if (!validJob(job)) {
      send(400, { ok: false, code: "BAD_JOB", message: "任务名不合法" });
      return;
    }
    // 抽帧时间由服务端算好再传：这里只做数量与类型校验，不接受任意字符串。
    const times = Array.isArray(payload.timesMs)
      ? payload.timesMs.filter((value) => Number.isFinite(Number(value))).slice(0, 12).map(Number)
      : [];
    if (running >= MAX_JOBS && queue.length >= MAX_QUEUE) {
      send(503, { ok: false, code: "QUEUE_FULL", message: "渲染队列已满，请稍后重试" });
      return;
    }
    // 调用方超时断开时把整组子进程一起收掉，别让它继续占 CPU。
    const controller = new AbortController();
    response.on("close", () => {
      if (!response.writableEnded) controller.abort();
    });
    // /check 与 /preview 的「检查过但没通过」是业务结论，不是 HTTP 失败：
    // 用 200 + checked/passed 返回，调用方才能把 findings 回灌给模型而不是当基础设施故障重试。
    const kind = request.url.slice(1);
    queue.push({
      kind, job, times, sourceHash: typeof payload.sourceHash === "string" ? payload.sourceHash : null,
      controller,
      reply: (result) => {
        if (kind === "render" || result.ok) {
          send(kind === "render" && !result.ok ? 500 : 200, result);
          return;
        }
        const status = result.code === "JOB_INCOMPLETE" || result.code === "BAD_REQUEST" ? 400 : 200;
        send(status, result);
      },
    });
    pump();
  });
});

function shutdown() {
  log("shutting down");
  for (const child of live) killTree(child);
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 3000).unref();
}

process.on("SIGTERM", shutdown);
process.on("SIGINT", shutdown);

server.listen(PORT, "0.0.0.0", () => log(`template renderer listening on ${PORT}, work=${WORK}, version=${VERSION}`));
