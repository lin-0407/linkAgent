/**
 * 模板渲染侧车：只回答一个问题——这段 HTML 在一个给定时长里长什么样。
 *
 * 刻意保持极小的接口：调用方把 index.html 与 meta.json 放进工作目录，这里只负责
 * 用无头 Chrome 逐帧渲染并编码成无声 MP4。字幕、配音、拼接仍由既有渲染器负责，
 * 这样模板可以单独替换，而不会牵动时间轴与音轨。
 */

import { createServer } from "node:http";
import { copyFileSync, existsSync, mkdirSync, readFileSync, statSync } from "node:fs";
import { spawn } from "node:child_process";
import { join } from "node:path";

const WORK = process.env.RENDER_WORK || "/work";
// 绝对路径：子进程的 cwd 是任务目录，相对路径会去任务目录里找模块。
const BIN = process.env.HYPERFRAMES_BIN || "/app/node_modules/hyperframes/bin/hyperframes.mjs";
const PORT = Number(process.env.PORT || 8099);
const MAX_JOBS = Number(process.env.MAX_CONCURRENCY || 1);

let running = 0;
const queue = [];

function log(...args) {
  console.log(new Date().toISOString(), ...args);
}

function run(command, args, cwd) {
  return new Promise((resolve) => {
    const child = spawn(command, args, { cwd, env: process.env, stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    child.stdout.on("data", (chunk) => (out += chunk));
    child.stderr.on("data", (chunk) => (out += chunk));
    child.on("close", (code) => resolve({ code, out }));
  });
}

/** 先做静态与布局检查：文字溢出、元素重叠、对比度不足都在编码之前拦下来。 */
async function inspect(cwd) {
  // 采样点取多一点：一闪而过的遮挡/重叠如果只抽 5 帧很容易漏掉。
  const result = await run("node", [BIN, "check", "--json", "--samples", "8"], cwd);
  const start = result.out.indexOf("{");
  if (start < 0) return { ok: true, findings: [] };
  let report;
  try {
    report = JSON.parse(result.out.slice(start));
  } catch {
    return { ok: true, findings: [] };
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
  return { ok: findings.length === 0, findings };
}

function render(job) {
  return new Promise((resolve) => {
    const cwd = join(WORK, job);
    const metaPath = join(cwd, "meta.json");
    if (!existsSync(join(cwd, "index.html")) || !existsSync(metaPath)) {
      resolve({ ok: false, code: "JOB_INCOMPLETE", message: "缺少 index.html 或 meta.json" });
      return;
    }
    const meta = JSON.parse(readFileSync(metaPath, "utf8"));
    // 先放好本地依赖：检查阶段也要加载样式与脚本，否则会误报 404。
    const gsap = join(cwd, "vendor", "gsap.min.js");
    if (!existsSync(gsap)) copyFileSync("/opt/vendor/gsap.min.js", gsap);
    const kit = join(cwd, "vendor", "kit.css");
    if (!existsSync(kit)) copyFileSync("/opt/vendor/kit.css", kit);
    if (meta.check !== false) {
      inspect(cwd).then((gate) => {
        if (!gate.ok) {
          resolve({ ok: false, code: "CHECK_FAILED", message: gate.findings.slice(0, 6).join("\n") });
          return;
        }
        encode(cwd, meta, job, resolve);
      });
      return;
    }
    encode(cwd, meta, job, resolve);
  });
}

/** 按 20% / 50% / 80% 抽三帧；时间点都落在动画中段，避免抓到纯黑首帧。 */
async function captureFrames(cwd, video, durationMs) {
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
    const at = Math.max(0.5, (total * ratios[i]) / 1000).toFixed(2);
    const target = join(dir, `f${i + 1}.png`);
    const result = await run("ffmpeg", ["-v", "error", "-ss", at, "-i", video, "-frames:v", "1", "-y", target], cwd);
    if (result.code === 0 && existsSync(target)) files.push(`frames/f${i + 1}.png`);
  }
  return files;
}

function encode(cwd, meta, job, resolve) {
    const fps = Number(meta.fps || 30);
    const workers = Number(meta.workers || 2);
    const out = join(cwd, "out.mp4");
    const args = [BIN, "render", "-o", out, "-f", String(fps), "-q", "looks", "-w", String(workers)];
    const started = Date.now();
    const child = spawn("node", args, { cwd, env: process.env, stdio: ["ignore", "pipe", "pipe"] });
    let tail = "";
    const collect = (chunk) => {
      tail = (tail + chunk.toString()).slice(-4000);
    };
    child.stdout.on("data", collect);
    child.stderr.on("data", collect);
    child.on("close", (code) => {
      if (code !== 0 || !existsSync(out)) {
        resolve({ ok: false, code: "RENDER_FAILED", message: tail.slice(-1200) || `exit ${code}` });
        return;
      }
      // 顺手抽几帧，给审片模型看；抽帧失败不影响成片。
      captureFrames(cwd, out, Number(meta.durationMs || 0)).then((frames) => {
        resolve({ ok: true, bytes: statSync(out).size, elapsedMs: Date.now() - started,
          out: `${job}/out.mp4`, frames });
      });
    });
}

function pump() {
  if (running >= MAX_JOBS || queue.length === 0) return;
  const { job, reply } = queue.shift();
  running += 1;
  log("render start", job);
  render(job)
    .then((result) => {
      log("render done", job, result.ok ? `${result.elapsedMs}ms ${result.bytes}B` : result.code);
      reply(result);
    })
    .catch((error) => reply({ ok: false, code: "RENDER_FAILED", message: String(error) }))
    .finally(() => {
      running -= 1;
      pump();
    });
}

const server = createServer((request, response) => {
  const send = (status, body) => {
    const payload = JSON.stringify(body);
    response.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
    response.end(payload);
  };

  if (request.method === "GET" && request.url === "/health") {
    send(200, { ok: true, running, queued: queue.length });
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
    if (typeof job !== "string" || !/^[0-9a-zA-Z_-]{8,64}$/.test(job)) {
      send(400, { ok: false, code: "BAD_JOB", message: "任务名不合法" });
      return;
    }
    queue.push({ job, reply: (result) => send(result.ok ? 200 : 500, result) });
    pump();
  });
});

server.listen(PORT, "0.0.0.0", () => log(`template renderer listening on ${PORT}, work=${WORK}`));
