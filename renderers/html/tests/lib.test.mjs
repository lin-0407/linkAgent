/**
 * 侧车纯函数测试：node --test tests/lib.test.mjs
 *
 * 只覆盖不需要 Chrome 的判断。这些判断正好是最容易静默出错的：
 * 检查报告解析不出却当成功、模板该拦的没拦、任务名可穿越目录。
 */

import test from "node:test";
import assert from "node:assert/strict";
import {
  alignTimes,
  blocking,
  extractJson,
  normalizeFindings,
  rankFindings,
  reportFindings,
  scan,
  summarizeFindings,
  validJob,
} from "../src/lib.mjs";

test("检查报告缺失时必须返回 null，而不是空报告", () => {
  assert.equal(extractJson(""), null);
  assert.equal(extractJson("no json here"), null);
  assert.equal(extractJson("{broken"), null);
  assert.equal(extractJson(undefined), null);
});

test("报告前面混着日志也能取到真正的 JSON", () => {
  const output = "checking...\n{\"lint\":{\"findings\":[]}}\n";
  assert.deepEqual(extractJson(output), { lint: { findings: [] } });
});

test("嵌套结束符不会截错对象", () => {
  const output = "warn {not json}\n{\"a\":{\"b\":[1,2]},\"ok\":true}";
  assert.deepEqual(extractJson(output), { a: { b: [1, 2] }, ok: true });
});

test("同级嵌套对象必须整体返回，不能只拿到最后一段", () => {
  // ffprobe 的输出就是这种形状：format 段在最后，从后往前找会先命中它。
  const output = "{\"streams\":[{\"codec_type\":\"video\"}],\"format\":{\"duration\":\"2.0\"}}";
  assert.deepEqual(extractJson(output), { streams: [{ codec_type: "video" }], format: { duration: "2.0" } });
  assert.equal(extractJson(output).streams.length, 1);
});

test("结构不可识别的检查报告必须判失败", () => {
  assert.equal(reportFindings({}), null);
  assert.equal(reportFindings({ ok: true }), null);
  assert.equal(reportFindings({ lint: { findings: [] } }).length, 0);
  assert.equal(reportFindings({ lint: { findings: [{ severity: "error", code: "E1", message: "遮挡" }] } }).length, 1);
});

test("外部依赖与联网调用一律拦下", () => {
  const cases = [
    '<img src="https://example.com/a.png">',
    "<script>fetch('/api')</script>",
    "<script>new XMLHttpRequest()</script>",
    "<iframe src=\"./x.html\"></iframe>",
    "<style>@import url(x.css);</style>",
    "<script>import('./x.js')</script>",
    '<a href="file:///etc/passwd">x</a>',
  ];
  for (const html of cases) {
    const findings = scan(`<html><body>${html}<script>window.__timelines={}</script></body></html>`);
    assert.ok(findings.some((item) => item.includes("static/forbidden")), `应拦下：${html}`);
  }
});

test("SVG 命名空间与本地依赖不算外链", () => {
  const html = `<html><head><script src="./vendor/gsap.min.js"></script></head>
    <body><svg xmlns="http://www.w3.org/2000/svg"><use xlink:href="http://www.w3.org/1999/xlink#a"/></svg>
    <script>window.__timelines={main:{}}</script></body></html>`;
  assert.deepEqual(scan(html), []);
});

test("缺少时间轴注册会被判错", () => {
  const findings = scan("<html><body>没有时间轴</body></html>");
  assert.ok(findings.some((item) => item.includes("static/timeline")));
});

test("任务名只接受单层安全字符", () => {
  assert.ok(validJob("tpl8f3a2b1c9d0e4f5a6b7"));
  assert.ok(validJob("probe001"));
  for (const bad of ["../etc", "a/b", "", "x", "名字", "a".repeat(65), null, 42]) {
    assert.ok(!validJob(bad), `应拒绝：${String(bad)}`);
  }
});

test("结构化 findings 保留 warning、时间、定位与坐标", () => {
  const report = {
    lint: { findings: [{ severity: "warning", code: "W1", message: "字号偏小", selector: "#sub" }] },
    layout: {
      findings: [
        { severity: "error", code: "E9", message: "文字被遮挡", selector: "#label", time: 4.2,
          bbox: { x: 10, y: 20, width: 30, height: 12 }, suggestedFix: "右移 20px" },
      ],
    },
  };
  const normalized = normalizeFindings(report);
  assert.equal(normalized.sections, 2);
  assert.equal(normalized.findings.length, 2);
  const error = normalized.findings.find((finding) => finding.severity === "error");
  assert.equal(error.timeMs, 4200);
  assert.equal(error.selector, "#label");
  assert.equal(error.bbox.width, 30);
  assert.equal(error.suggestedFix, "右移 20px");
  // 旧接口只保留 error 短句；warning 不再丢失，但也不会进阻断集合。
  assert.equal(reportFindings(report).length, 1);
  assert.equal(blocking(normalized.findings).length, 1);
});

test("反馈按严重度与时间排序、去重，并报告省略条数", () => {
  const findings = [
    { severity: "info", code: "I1", message: "无音轨", timeMs: null, selector: null },
    { severity: "error", code: "E2", message: "遮挡", timeMs: 5000, selector: "#a" },
    { severity: "error", code: "E1", message: "溢出", timeMs: 1200, selector: "#b" },
    { severity: "error", code: "E1", message: "溢出", timeMs: 1200, selector: "#b" },
  ];
  const ranked = rankFindings(findings);
  assert.deepEqual(ranked.map((finding) => finding.code), ["E1", "E2", "I1"]);
  const summary = summarizeFindings(findings, 2);
  assert.equal(summary.items.length, 2);
  assert.equal(summary.omittedCount, 1);
});

test("抽帧时间对齐到真实帧号，且不会取到不存在的最后一帧", () => {
  // 6 秒 30fps = 180 帧，合法帧号 0..179。
  assert.deepEqual(alignTimes([0, 6000, 1234], 6000, 30), [0, 5967, 1233]);
  assert.deepEqual(alignTimes([100, 100, 101], 6000, 30), [100]);
  // 13 个不同帧只保留 12 个：上限是硬约束，不能悄悄多送一帧。
  assert.equal(alignTimes([0, 500, 1000, 1500, 2000, 2500, 3000, 3500, 4000, 4500, 5000, 5500, 5900], 6000, 30, 12).length, 12);
});

test("检查报告里缺少 findings 段时 still 判为不可识别", () => {
  assert.equal(normalizeFindings({ ok: true }), null);
  assert.equal(normalizeFindings({ lint: { findings: [] } }).sections, 1);
});
