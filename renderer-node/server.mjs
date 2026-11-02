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
import { join } from "node:path";
import { extractJson, scan, validJob } from "./lib.mjs";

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
    return JSON.parse(readFileSync(new URL("./package.json", import.meta.url), "utf8")).version || "0";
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
 * 布局检查。报告缺失、解析失败、超时、进程异常都判失败。
 * 之前「解析不出来就放行」等于把检查门关掉了：出错时正是最该拦住的时候。
 */
async function inspect(cwd, signal) {
  const started = Date.now();
  const result = await run("node", [BIN, "check", "--json", "--samples", "8"], cwd,
    { timeout: CHECK_TIMEOUT_MS, signal });
  const elapsedMs = Date.now() - started;
  if (result.aborted) return { ok: false, code: "CANCELLED", findings: ["检查被取消"], elapsedMs };
  if (result.timedOut) return { ok: false, code: "CHECK_TIMEOUT", findings: ["布局检查超时"], elapsedMs };
  const report = extractJson(result.out);
  if (!report) {
    return { ok: false, code: "CHECK_UNREADABLE",
      findings: [`布局检查没有输出可解析的报告（退出码 ${result.code}）`], elapsedMs };
  }
  const findings = [];
  for (const [section, value] of Object.entries(report)) {
    if (!value || typeof value !== "object" || !Array.isArray(value.findings)) continue;
    for (const finding of value.findings) {
      if (finding.severity !== "error") continue;
      const where = finding.selector ? ` @ ${finding.selector}` : "";
      findings.push(`[${section}/${finding.code}]${where} ${finding.message}`.slice(0, 400));
    }
  }
  if (findings.length === 0 && result.code !== 0) findings.push(`布局检查退出码 ${result.code}，报告为空`);
  return { ok: findings.length === 0, code: findings.length === 0 ? "OK" : "CHECK_FAILED", findings, elapsedMs };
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
    const metaPath = join(cwd, "meta.json");
    if (!existsSync(join(cwd, "index.html")) || !existsSync(metaPath)) {
      resolve({ ok: false, code: "JOB_INCOMPLETE", message: "缺少 index.html 或 meta.json" });
      return;
    }
    let meta;
    try {
      meta = JSON.parse(readFileSync(metaPath, "utf8"));
    } catch {
      resolve({ ok: false, code: "JOB_INCOMPLETE", message: "meta.json 不是合法 JSON" });
      return;
    }
    // 先放好本地依赖：检查阶段也要加载样式与脚本，否则会误报 404。
    try {
      const gsap = join(cwd, "vendor", "gsap.min.js");
      if (!existsSync(gsap)) copyFileSync("/opt/vendor/gsap.min.js", gsap);
      const kit = join(cwd, "vendor", "kit.css");
      if (!existsSync(kit)) copyFileSync("/opt/vendor/kit.css", kit);
    } catch (error) {
      resolve({ ok: false, code: "JOB_INCOMPLETE", message: `本地依赖准备失败：${error.code || "未知"}` });
      return;
    }
    const html = readFileSync(join(cwd, "index.html"), "utf8");
    const statics = scan(html);
    if (statics.length > 0) {
      resolve({ ok: false, code: "CHECK_FAILED", message: statics.slice(0, 6).join("\n"),
        check: { ok: false, findings: statics, elapsedMs: 0 } });
      return;
    }
    const gate = meta.check === false
      ? Promise.resolve({ ok: true, findings: [], elapsedMs: 0 })
      : inspect(cwd, signal);
    gate.then((report) => {
      if (!report.ok) {
        resolve({ ok: false, code: report.code || "CHECK_FAILED",
          message: report.findings.slice(0, 6).join("\n"),
          check: { ok: false, findings: report.findings, elapsedMs: report.elapsedMs } });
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

function pump() {
  if (running >= MAX_JOBS || queue.length === 0) return;
  const item = queue.shift();
  if (item.controller.signal.aborted) {
    // 调用方已经走了：不占并发名额，直接看下一个。
    setImmediate(pump);
    return;
  }
  running += 1;
  log("render start", item.job);
  render(item.job, item.controller.signal)
    .then((result) => {
      log("render done", item.job, result.ok ? `${result.elapsedMs}ms ${result.bytes}B` : result.code);
      if (!item.controller.signal.aborted) item.reply(result);
    })
    .catch((error) => {
      if (!item.controller.signal.aborted) item.reply({ ok: false, code: "RENDER_FAILED", message: String(error) });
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

  if (request.method !== "POST" || request.url !== "/render") {
    send(404, { ok: false, code: "NOT_FOUND" });
    return;
  }

  let body = "";
  request.on("data", (chunk) => {
    body += chunk;
    if (body.length > 4096) request.destroy();
  });
  request.on("end", () => {
    let job;
    try {
      job = JSON.parse(body).job;
    } catch {
      send(400, { ok: false, code: "BAD_REQUEST", message: "请求体不是合法 JSON" });
      return;
    }
    // 只接受工作目录内的单层名字，避免路径穿越写到容器任意位置。
    if (!validJob(job)) {
      send(400, { ok: false, code: "BAD_JOB", message: "任务名不合法" });
      return;
    }
    if (running >= MAX_JOBS && queue.length >= MAX_QUEUE) {
      send(503, { ok: false, code: "QUEUE_FULL", message: "渲染队列已满，请稍后重试" });
      return;
    }
    // 调用方超时断开时把整组子进程一起收掉，别让它继续占 CPU。
    const controller = new AbortController();
    response.on("close", () => {
      if (!response.writableEnded) controller.abort();
    });
    queue.push({ job, controller, reply: (result) => send(result.ok ? 200 : 500, result) });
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
