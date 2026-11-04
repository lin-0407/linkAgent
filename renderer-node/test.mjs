/**
 * 侧车纯函数测试：node --test test.mjs
 *
 * 只覆盖不需要 Chrome 的判断。这些判断正好是最容易静默出错的：
 * 检查报告解析不出却当成功、模板该拦的没拦、任务名可穿越目录。
 */

import test from "node:test";
import assert from "node:assert/strict";
import { extractJson, reportFindings, scan, validJob } from "./lib.mjs";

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
