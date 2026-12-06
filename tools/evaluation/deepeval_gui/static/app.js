"use strict";

const $ = (id) => document.getElementById(id);
const state = {datasets: [], runs: [], dataset: null, run: null, polling: false, benchmark: null, benchmarkUnavailable: false, benchmarkReadyId: null, previewData: null, previewPage: 0, adapter: null, targetCheck: null, submitting: false};
const previewPageSize = 10;
const statusNames = {draft: "草案", approved: "已审阅", queued: "等待开始", running: "运行中", completed: "已完成", passed: "通过", failed: "未通过", error: "执行错误", cancelled: "已取消", interrupted: "已中断"};
const escapeHtml = (value) => String(value ?? "").replace(/[&<>"']/g, (c) => ({"&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"}[c]));
const pretty = (value) => typeof value === "string" ? value : JSON.stringify(value, null, 2);
const tag = (value) => `<span class="tag ${escapeHtml(value)}">${escapeHtml(statusNames[value] || value)}</span>`;
const datasetState = (item) => item.benchmark?.verified_dataset_hash === item.hash ? "已核验" : statusNames[item.status];
const dateText = (value) => value ? new Date(value).toLocaleString("zh-CN", {month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit"}) : "";
const metricName = {longmemeval: "题型评分", fact: "精确核对", correctness: "通用评分", retention: "信息保留"};
const metricIds = ["longmemeval", "fact", "correctness", "retention"];

function toast(message, error = false) {
  $("toast").textContent = message;
  $("toast").className = `toast${error ? " error" : ""}`;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => $("toast").classList.add("hidden"), error ? 9000 : 4200);
}

async function api(path, body) {
  const response = await fetch(path, body === undefined ? {} : {method: "POST", headers: {"Content-Type": "application/json"}, body: JSON.stringify(body)});
  let data;
  try {data = await response.json();}
  catch {data = {error: `请求失败：${response.status}`};}
  if (!response.ok) {
    const error = new Error(data.error || `请求失败：${response.status}`);
    error.status = response.status;
    throw error;
  }
  return data;
}

function showPage(name) {
  document.querySelectorAll(".page").forEach((element) => element.classList.toggle("hidden", element.id !== `page-${name}`));
  document.querySelectorAll(".nav-item").forEach((button) => button.classList.toggle("active", button.dataset.page === name));
  window.scrollTo(0, 0);
  $("breadcrumb").textContent = {datasets: "1 选择数据", run: "2 连接与配置", results: "3 运行进度", compare: "4 报告与回归"}[name];
  if (name === "compare") renderReportOverview();
  if (name === "results" || name === "compare") refreshRuns().catch((error) => toast(error.message, true));
}

function download(name, value) {
  const url = URL.createObjectURL(new Blob([JSON.stringify(value, null, 2)], {type: "application/json;charset=utf-8"}));
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = name;
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function refreshDatasets() {
  state.datasets = await api("/api/datasets");
  $("dataset-count").textContent = state.datasets.length;
  $("dataset-list-hint").textContent = `${state.datasets.length} 份快照`;
  $("dataset-list").innerHTML = state.datasets.length ? state.datasets.map((item) => `<button class="dataset-item ${item.id === state.dataset?.id ? "selected" : ""}" data-dataset="${escapeHtml(item.id)}"><span class="item-title">${escapeHtml(item.name)}</span><span class="item-meta"><span class="tag ${item.benchmark?.verified_dataset_hash === item.hash ? "green" : "neutral"}">${escapeHtml(datasetState(item))}</span><span>${item.count} 条题目${item.benchmark ? " · 官方基准" : ""}</span></span><span class="item-meta">${Number.isInteger(item.actual_count) ? `${item.actual_count} / ${item.count} 条被测回答 · ` : ""}${dateText(item.created_at)}</span></button>`).join("") : '<div class="empty"><p>正在准备官方 LongMemEval。<br>载入进度和重试入口见上方卡片。</p></div>';
  const selected = $("run-dataset").value;
  $("run-dataset").innerHTML = '<option value="">请选择数据集快照</option>' + state.datasets.map((item) => `<option value="${escapeHtml(item.id)}">${escapeHtml(item.name)} · ${item.count} 条 · ${escapeHtml(datasetState(item))}</option>`).join("");
  $("run-dataset").value = state.dataset?.id || selected;
  refreshDatasetRunNote();
}

function refreshDatasetRunNote() {
  const dataset = state.datasets.find((item) => item.id === $("run-dataset").value);
  const note = $("run-dataset-note");
  note.classList.toggle("hidden", !dataset?.benchmark);
  if (dataset?.benchmark) note.textContent = dataset.count <= 10 ? `本次固定 ${dataset.count} 题，仅检查数据导入、真实回答与评分是否连通。不能作为官方全量成绩。` : `本次 ${dataset.count} 题。系统会保留原始历史并自动生成被测回答，运行会产生实际模型用量。`;
  $("run-dataset-version").textContent = dataset ? `数据版本 ${String(dataset.hash || "未提供").slice(0, 16)} · ${dataset.count} 题 · ${dataset.benchmark?.variant || "自建数据"}` : "先回第 1 步选择数据。";
  refreshReadiness();
}

function refreshSelection() {
  const record = state.dataset;
  $("selected-dataset-name").textContent = record ? `${record.dataset.name} · ${record.dataset.cases.length} 题` : "尚未选择数据";
  $("selected-dataset-version").textContent = record ? `固定版本 ${record.hash.slice(0, 16)}${record.dataset.cases.length <= 10 && record.dataset.benchmark ? " · 小批次连通验证" : ""}` : "选择后会显示固定的数据版本";
  $("use-selected").disabled = !record;
}

function needsJudge() {return ["longmemeval", "correctness", "retention"].some((metric) => $(`metric-${metric}`).checked);}

function needsTarget() {return $("run-mode").value !== "recorded" || (needsJudge() && $("judge-kind").value === "linkagent");}

function refreshReadiness() {
  const mode = $("run-mode").value;
  const dataset = state.datasets.find((item) => item.id === $("run-dataset").value);
  const checked = state.targetCheck?.url === $("target-url").value.trim() && state.targetCheck.available;
  const adapterReady = state.adapter?.available === true;
  const targetReady = checked && (mode !== "memory_adapter" || state.targetCheck?.capabilities?.memory_adapter === true);
  const strategyNames = {long_term: "长期记忆", summary: "摘要压缩", summary_original: "摘要原文对照", full_history: "完整历史对照"};
  const method = mode === "memory_adapter" ? (strategyNames[$("memory-strategy").value] || "长期记忆") : mode === "recorded" ? "导入回答评分" : "旧接口逐轮回放";
  $("run-ready-summary").textContent = dataset ? `${dataset.count} 题 · ${method}${dataset.count <= 10 && dataset.benchmark ? " · 连通验证" : ""}` : "先回第 1 步选择数据。";
  $("adapter-status").textContent = mode === "memory_adapter" ? !adapterReady ? "原始历史适配尚未就绪，请重启更新后的评测工具。" : !targetReady ? "下一步：检查 LinkAgent 连接。" : "连接已确认。勾选允许模型调用后即可开始。" : needsTarget() && !targetReady ? "下一步：检查 LinkAgent 连接。" : "配置完成后可开始，运行结果在第 3 步查看。";
  $("start-run").disabled = state.submitting || !dataset || (mode === "memory_adapter" && !adapterReady) || (needsTarget() && !targetReady);
}

async function checkTarget() {
  const url = $("target-url").value.trim();
  if (!url) throw new Error("请先填写 LinkAgent 测试接口地址");
  $("check-target").disabled = true;
  $("target-status").textContent = "正在检查目标是否支持评测，不调用模型…";
  try {
    const result = await api("/api/targets/check", {target_url: url});
    state.targetCheck = {...result, url};
    const supported = result.available && result.capabilities?.memory_adapter;
    $("target-status").textContent = result.message || (supported ? "连接成功，目标支持原始历史记忆评测。" : "目标尚未启用记忆评测接口。");
    $("target-status").className = `connection-status ${supported ? "connected" : "error-text"}`;
  } catch (error) {
    state.targetCheck = null;
    $("target-status").textContent = error.status === 404 ? "当前工具尚未提供连接检查，请关闭原工具后重新启动。" : `连接检查失败：${error.message}`;
    $("target-status").className = "connection-status error-text";
  } finally {$("check-target").disabled = false; refreshReadiness();}
}

async function useDataset(identifier) {
  await selectDataset(identifier);
  $("run-dataset").value = identifier;
  $("run-label").value = state.dataset.dataset.benchmark && state.dataset.dataset.cases.length <= 10 ? `记忆连通验证 · ${state.dataset.dataset.cases.length} 题` : `记忆评测 · ${state.dataset.dataset.cases.length} 题`;
  $("run-mode").value = "memory_adapter";
  for (const metric of metricIds) $(`metric-${metric}`).checked = metric === (state.dataset.dataset.benchmark ? "longmemeval" : "correctness");
  refreshDatasetRunNote();
  refreshFields();
  showPage("run");
}

function renderBenchmark() {
  const benchmark = state.benchmark;
  const button = $("load-benchmark");
  const badge = $("benchmark-status");
  if (state.benchmarkUnavailable) {
    badge.textContent = "请打开新版入口";
    badge.className = "tag amber";
    $("benchmark-message").textContent = "当前界面后端是旧版。双击“启动评测环境.cmd”打开新版；启动器会保留旧进程并另选端口。现成题目已保存，不需要重新添加。";
    button.disabled = false;
    button.textContent = "重新检查";
    $("use-quickstart").disabled = true;
    return;
  }
  const status = benchmark?.status || "loading";
  badge.textContent = {loading: "自动载入中", ready: "官方数据已就绪", error: "载入失败", idle: "等待载入"}[status] || status;
  badge.className = `tag ${status === "ready" ? "green" : status === "error" ? "error" : "neutral"}`;
  $("benchmark-message").textContent = status === "ready" ? `${benchmark.case_count} 条题目、原始历史和标准答案已载入。被测回答为 0 条时，表示尚未运行待测系统，不是空数据集。` : (benchmark?.message || "启动时自动载入官方数据，无需手动编题或下载文件。");
  if (benchmark?.variant_note) $("benchmark-variant-note").textContent = benchmark.variant_note;
  button.disabled = status === "loading";
  $("use-quickstart").disabled = status !== "ready";
  button.textContent = status === "ready" ? `查看 ${benchmark.case_count} 题` : status === "loading" ? "正在载入…" : status === "error" ? "重试载入" : "载入官方数据";
}

async function refreshBenchmark() {
  try {
    state.benchmark = await api("/api/benchmarks/longmemeval");
    state.benchmarkUnavailable = false;
    renderBenchmark();
    const benchmark = state.benchmark;
    if (benchmark.status === "ready" && benchmark.dataset_id && state.benchmarkReadyId !== benchmark.dataset_id) {
      state.benchmarkReadyId = benchmark.dataset_id;
      await refreshDatasets();
      // 自动载入不能覆盖用户正在编辑的草案，也不能反复抢回已选择的数据集。
      if (!state.dataset && !$("dataset-source").value.trim()) await selectDataset(benchmark.dataset_id);
    }
  } catch (error) {
    if (error.status === 404) {
      state.benchmarkUnavailable = true;
      renderBenchmark();
      return;
    }
    state.benchmark = {status: "error", message: `无法检查官方数据：${error.message}`};
    renderBenchmark();
  }
}

async function selectDataset(identifier) {
  state.dataset = await api(`/api/datasets/${identifier}`);
  $("dataset-source").value = JSON.stringify(state.dataset.dataset, null, 2);
  $("editor-title").textContent = state.dataset.dataset.name;
  $("editor-hash").textContent = `题目与答案指纹 ${state.dataset.hash.slice(0, 16)}`;
  $("editor-status").textContent = state.dataset.dataset.benchmark ? "官方题目与标准答案已经内置，选好数据后直接继续。" : `${statusNames[state.dataset.dataset.status]} · 修改后保存新快照，不覆盖历史运行`;
  $("dataset-edit-controls").classList.toggle("hidden", Boolean(state.dataset.dataset.benchmark));
  $("dataset-review").value = state.dataset.dataset.status;
  state.previewPage = 0;
  previewDataset();
  await refreshDatasets();
  refreshSelection();
}

function sessionHtml(sessions) {
  // 工具步骤是成对的两条原生消息：assistant 工具调用（content 可为空）+ tool 结果，按 tool_call_id 分开标。
  const turnHtml = (turn) => {
    if (turn.role === "tool") return `<div class="turn"><strong>工具结果</strong>${escapeHtml(turn.content)}</div>`;
    if (turn.tool_call_id) {
      return `<div class="turn"><strong>工具调用</strong>${escapeHtml(turn.tool_name || "")}(${escapeHtml(turn.tool_arguments || "")})</div>`;
    }
    return `<div class="turn"><strong>${turn.role === "user" ? "用户" : "助手"}</strong>${escapeHtml(turn.content)}</div>`;
  };
  return (sessions || []).map((session, index) => `<div class="session-label">会话 ${index + 1}${session.date ? ` · ${escapeHtml(session.date)}` : ""}</div>${session.turns.map(turnHtml).join("")}`).join("");
}

function previewDataset() {
  let dataset;
  try { dataset = JSON.parse($("dataset-source").value); }
  catch { $("case-preview").innerHTML = '<p class="error-text">当前正文尚未解析。JSONL 可直接保存，由后端校验并转换。</p>'; return; }
  if (Array.isArray(dataset)) {
    $("case-preview").innerHTML = '<p class="muted">已载入列表格式。保存新快照后，查看标准化的逐条预览。</p>';
    return;
  }
  $("case-preview").classList.remove("empty");
  $("dataset-review").value = dataset.status || "draft";
  const cases = dataset.cases || [];
  state.previewData = dataset;
  state.previewPage = Math.min(state.previewPage, Math.max(0, Math.ceil(cases.length / previewPageSize) - 1));
  renderCasePreview();
}

function renderCasePreview() {
  const dataset = state.previewData;
  if (!dataset) return;
  const cases = dataset.cases || [];
  const start = state.previewPage * previewPageSize;
  const pages = Math.max(1, Math.ceil(cases.length / previewPageSize));
  const actualCount = cases.filter((item) => item.actual_output != null && String(item.actual_output).trim()).length;
  $("case-preview").innerHTML = `<p class="muted dataset-preview-summary">${escapeHtml(dataset.description || "")}<br>来源：${escapeHtml(dataset.source || "custom")} · ${cases.length} 条题目 · ${escapeHtml(dataset.benchmark ? "已载入" : statusNames[dataset.status] || "草案")}<br>被测回答 ${actualCount} / ${cases.length} 条；标准答案与历史已包含在题目中。</p><div class="preview-pagination"><span>第 ${state.previewPage + 1} / ${pages} 页 · 每页 ${previewPageSize} 题</span><div class="button-row"><button class="button small" data-preview-page="${state.previewPage - 1}" ${state.previewPage === 0 ? "disabled" : ""}>上一页</button><button class="button small" data-preview-page="${state.previewPage + 1}" ${state.previewPage + 1 >= pages ? "disabled" : ""}>下一页</button></div></div>` + cases.slice(start, start + previewPageSize).map((item, offset) => {
    const index = start + offset;
    return `<details class="preview-case" ${offset === 0 ? "open" : ""}><summary><span class="case-number">${String(index + 1).padStart(2, "0")}</span><strong>${escapeHtml(item.name)}</strong><span class="tag neutral">${escapeHtml(item.category || "未分类")}</span></summary><p class="case-id">${escapeHtml(item.id)}</p><div class="case-content"><div class="field-name">探测问题 · ${item.probe_session === "last" ? "接续最后一个会话" : "新会话"}</div><div class="field-box">${escapeHtml(item.query)}</div><div class="field-name">标准答案 · 仅用于评分，不进入被测记忆与回答</div><div class="field-box expected">${escapeHtml(pretty(item.expected_output))}</div><details class="history-preview" data-session-index="${index}"><summary>展开原始历史 · ${(item.sessions || []).length} 个会话</summary><div class="history-preview-content"></div></details>${item.notes ? `<div class="field-name">标注说明</div><div class="field-box">${escapeHtml(item.notes)}</div>` : ""}<div class="field-name">已录制被测回答</div><div class="field-box">${escapeHtml(item.actual_output ?? "尚未运行待测系统，题目与标准答案已就绪")}</div><button type="button" class="text-button edit-case" data-case-index="${index}">编辑问题、答案与录制响应 →</button></div></details>`;
  }).join("") + '<p class="muted">分页仅影响预览。JSON、导出和运行保留全部题目；历史对话在展开时加载。</p>';
}

function toggleEditor(mode) {
  document.querySelectorAll("[data-editor]").forEach((button) => button.classList.toggle("selected", button.dataset.editor === mode));
  $("case-preview").classList.toggle("hidden", mode !== "preview");
  $("dataset-source").classList.toggle("hidden", mode !== "source");
  if (mode === "preview") previewDataset();
}

async function saveDataset() {
  const record = await api("/api/datasets", {text: $("dataset-source").value});
  await selectDataset(record.id);
  toast("已保存新快照。后续运行会绑定这份数据与标准答案。");
}

function refreshFields() {
  const judge = needsJudge();
  $("target-fields").classList.toggle("hidden", !needsTarget());
  $("judge-fields").classList.toggle("hidden", !judge || $("judge-kind").value !== "external");
  $("allow-calls-wrap").classList.toggle("hidden", $("run-mode").value === "recorded" && !judge);
  $("rule-judge-note").classList.toggle("hidden", judge);
  $("scoring-summary-text").textContent = judge ? `${$("metric-longmemeval").checked ? "按 LongMemEval 题型核对答案" : "按所选指标核对回答"}。${$("judge-kind").value === "linkagent" ? "使用 LinkAgent 已配置的模型评分，无需再填 Key。" : "使用高级设置中填写的外部模型评分。"}` : "仅使用精确规则核对回答，无需评分模型。";
  refreshReadiness();
}

async function startRun(event) {
  event.preventDefault();
  const datasetId = $("run-dataset").value;
  if (!datasetId) throw new Error("请先选择并保存数据集快照");
  if (needsTarget() && !(state.targetCheck?.url === $("target-url").value.trim() && state.targetCheck.available)) throw new Error("请先检查 LinkAgent 连接");
  state.submitting = true;
  refreshReadiness();
  // 请求开始后清除旧终态，轮询和页面读取都不能再误读上一轮的完成状态。
  $("run-status").textContent = "等待开始";
  try {
    const run = await api("/api/runs", {dataset_id: datasetId, config: {
      label: $("run-label").value, mode: $("run-mode").value,
      metrics: metricIds.filter((metric) => $(`metric-${metric}`).checked),
      memory_strategy: $("memory-strategy").value,
      repeat: Number($("run-repeat").value), threshold: Number($("run-threshold").value),
      timeout_seconds: Number($("run-timeout").value), settle_seconds: Number($("run-settle").value),
      target_url: $("target-url").value, execution_mode: $("execution-mode").value,
      isolated_target: $("isolated-target").checked, collect_usage: $("collect-usage").checked,
      allow_model_calls: $("allow-calls").checked,
      judge: $("judge-kind").value === "linkagent" ? {kind: "linkagent"} : {kind: "external", model: $("judge-model").value, base_url: $("judge-url").value, api_key: $("judge-key").value}
    }});
    $("judge-key").value = "";
    await selectRun(run.id);
    // 先取得新运行，再切页面，避免把上一轮的完成状态误当成本轮结果。
    showPage("results");
    toast("评测已开始，结果逐条保存到本机。");
  } finally {state.submitting = false; refreshReadiness();}
}

async function refreshRuns() {
  state.runs = await api("/api/runs");
  $("run-count").textContent = state.runs.length;
  $("run-list").innerHTML = state.runs.length ? state.runs.map((run) => `<button class="history-item ${run.id === state.run?.id ? "selected" : ""}" data-run="${escapeHtml(run.id)}"><span class="item-title">${escapeHtml(run.label)}</span><span class="item-meta">${tag(run.status)}<span>${dateText(run.created_at)}</span></span><span class="item-meta">${run.summary ? `${run.summary.passed} / ${run.summary.total} 通过` : "等待结果"}</span></button>`).join("") : '<div class="empty"><p>运行后，结果会保存在这里。</p></div>';
  for (const id of ["baseline-run", "candidate-run"]) {
    const selected = $(id).value;
    $(id).innerHTML = '<option value="">选择已完成的运行</option>' + state.runs.filter((run) => run.status === "completed").map((run) => `<option value="${escapeHtml(run.id)}">${escapeHtml(run.label)} · ${dateText(run.created_at)}</option>`).join("");
    $(id).value = selected;
  }
}

async function selectRun(identifier) {
  state.run = await api(`/api/runs/${identifier}?view=progress`);
  renderRun();
  await refreshRuns();
}

function renderRun() {
  const run = state.run;
  if (!run) return;
  const summary = run.summary || {passed: 0, failed: 0, errors: 0, finished: 0};
  $("run-empty").classList.add("hidden");
  $("run-detail").classList.remove("hidden");
  $("run-title").textContent = run.label;
  $("run-status").textContent = statusNames[run.status];
  $("run-status").className = `tag ${run.status}`;
  $("run-progress").textContent = run.error || run.progress;
  $("run-framework").textContent = `DeepEval ${run.framework.version} · ${{recorded: "导入回答评分", memory_adapter: "原始历史记忆评测", live: "旧接口逐轮回放"}[run.config.mode] || run.config.mode}`;
  $("progress-bar").style.width = `${100 * summary.finished / run.total}%`;
  $("stat-passed").textContent = `${summary.passed} / ${run.total}`;
  $("stat-failed").textContent = `${summary.failed} / ${summary.errors}`;
  $("stat-seconds").textContent = `${run.seconds ?? Math.max(0, (Date.now() - new Date(run.created_at)) / 1000).toFixed(1)} s`;
  const usage = run.system_usage;
  const knownTokens = usage && Number.isFinite(usage.prompt_tokens) && Number.isFinite(usage.completion_tokens);
  $("stat-tokens").previousElementSibling.textContent = usage?.scope === "case_pipeline" ? "系统 Token · 逐题回传" : "系统 Token · 窗口采样";
  $("stat-tokens").textContent = knownTokens ? (usage.prompt_tokens + usage.completion_tokens).toLocaleString() : "未提供";
  $("stat-judge").textContent = `评分 ${Number(summary.judge_tokens || 0).toLocaleString()} token${summary.judge_missing_usage_calls ? "（用量未完整提供）" : ""} · 单列`;
  $("usage-note").textContent = (run.usage_note || "") + (usage?.scope === "case_pipeline" && !usage.complete ? "\n系统用量不完整，不能据此判断 token 节省。" : "") + (usage?.missing_usage_calls ? `\n其中 ${usage.missing_usage_calls} 次调用缺少完整用量。` : "");
  $("result-count").textContent = `${summary.finished} / ${run.total} 已结束`;
  $("cancel-run").classList.toggle("hidden", !["queued", "running"].includes(run.status));
  $("go-report").classList.toggle("hidden", ["queued", "running"].includes(run.status));
  $("result-rows").innerHTML = run.results.length ? run.results.map((row, index) => `<tr><td>${escapeHtml(row.name)}<small>${escapeHtml(row.case_id)} · 第 ${row.repetition} 轮</small></td><td>${tag(row.status)}</td><td>${row.metrics.map((metric) => `<span class="score-chip">${metricName[metric.id]} ${metric.score == null ? "执行错误" : Number(metric.score).toFixed(2)}</span>`).join("") || "—"}</td><td>${row.seconds}s</td><td><button class="text-button" data-result="${index}">查看原文 →</button></td></tr>`).join("") : '<tr><td colspan="5" class="muted">等待第一条结果…</td></tr>';
  if ($("run-snapshot-panel").open) renderRunSnapshot();
  renderReportOverview();
}

function renderRunSnapshot() {
  const run = state.run;
  if (run) $("run-snapshot").textContent = JSON.stringify({run_id: run.id, dataset_hash: run.dataset_hash, framework: run.framework, config: run.config, dataset: run.dataset}, null, 2);
}

function renderReportOverview() {
  const run = state.run;
  if (!run) return;
  const summary = run.summary || {passed: 0, failed: 0, errors: 0, finished: 0};
  const count = run.dataset?.case_count || run.dataset?.cases?.length || run.total / run.config.repeat;
  const scope = run.config.target_info?.fixture_mode ? "本地协议替身验证，分数只验证平台流程，不代表 LinkAgent 的真实效果。" : run.dataset?.benchmark ? count <= 10 ? "小批次连通验证，不代表官方全量成绩。" : `${count} 题 Oracle 评测，不等同论文环境的成绩复现。` : "自建数据评测。";
  $("report-overview").classList.remove("empty");
  $("report-overview").innerHTML = `<div class="report-heading"><div><h2>${escapeHtml(run.label)}</h2><p>${tag(run.status)} <span class="muted">${escapeHtml(dateText(run.created_at))} · 数据版本 ${escapeHtml(String(run.dataset_hash || "").slice(0, 16))}</span></p></div><button class="button" id="view-report-detail">查看逐题回答 →</button></div><div class="report-stats"><div><strong>${summary.passed} / ${run.total}</strong><span>通过 / 总数</span></div><div><strong>${summary.failed}</strong><span>未通过</span></div><div><strong>${summary.errors}</strong><span>执行错误</span></div><div><strong>${summary.finished} / ${run.total}</strong><span>已结束</span></div></div><p class="field-hint report-scope">${scope}分母包含执行错误与未完成题目。完整记录可在第 3 步导出。</p>`;
  $("view-report-detail").addEventListener("click", () => showPage("results"));
}

async function showResult(index) {
  const row = await api(`/api/runs/${state.run.id}/results/${index}`);
  $("case-detail-title").textContent = row.name;
  $("case-detail-body").innerHTML = `${tag(row.status)}<div class="field-name">探测问题</div><div class="field-box">${escapeHtml(row.query)}</div><div class="form-grid"><div><div class="field-name">标准答案</div><div class="field-box expected">${escapeHtml(row.expected_output)}</div></div><div><div class="field-name">实际回答</div><div class="field-box">${escapeHtml(row.actual_output ?? "未取得完整回答")}</div></div></div>${row.error ? `<p class="error-text">${escapeHtml(row.error)}</p>` : ""}${row.metrics.map((metric) => `<div class="metric-result"><strong>${escapeHtml(metric.name)} · ${metric.score == null ? "执行错误" : Number(metric.score).toFixed(3)}${metric.threshold != null ? ` / 阈值 ${metric.threshold}` : ""}</strong><p>${escapeHtml(metric.reason)}</p></div>`).join("")}<details class="snapshot"><summary>完整回放对话</summary>${sessionHtml([{turns: row.turns || []}])}</details><details class="snapshot"><summary>记忆快照与压缩事件</summary><pre>${escapeHtml(JSON.stringify({user_id: row.user_id, session_ids: row.session_ids, memories: row.memories, memory_error: row.memory_error, compressions: row.compressions}, null, 2))}</pre></details>`;
  $("case-dialog").showModal();
  const diagnostic = document.createElement("details");
  diagnostic.className = "snapshot";
  diagnostic.innerHTML = `<summary>系统用量、记忆状态与清理</summary><pre>${escapeHtml(JSON.stringify({system_usage: row.system_usage, judge_usage: row.judge_usage, memory_diagnostics: row.memory_diagnostics, actual_model: row.actual_model, cleanup: row.cleanup, target_profile: row.target_profile}, null, 2))}</pre>`;
  $("case-detail-body").append(diagnostic);
}

async function compare() {
  const baseline = $("baseline-run").value, candidate = $("candidate-run").value;
  if (!baseline || !candidate) throw new Error("请选择两次已完成的运行");
  if (baseline === candidate) throw new Error("请选择两次不同的运行");
  const result = await api(`/api/compare?baseline=${encodeURIComponent(baseline)}&candidate=${encodeURIComponent(candidate)}`);
  $("comparison").classList.remove("empty");
  $("comparison").innerHTML = `<div class="comparison-summary"><div><strong>${result.improvements}</strong>条结果改善</div><div><strong class="negative">${result.regressions}</strong>条结果退步</div><div><strong>${result.pass_rate_delta >= 0 ? "+" : ""}${(result.pass_rate_delta * 100).toFixed(1)} pp</strong>通过率变化 · 百分点</div></div><div class="table-scroll"><table><thead><tr><th>用例</th><th>基准</th><th>候选</th><th>分数变化</th><th>结论</th></tr></thead><tbody>${result.changes.map((row) => `<tr><td>${escapeHtml(row.name)}<small>第 ${row.repetition} 轮</small></td><td>${tag(row.before)}</td><td>${tag(row.after)}</td><td>${Object.entries(row.deltas).map(([key, value]) => `<span class="score-chip">${metricName[key]} ${value >= 0 ? "+" : ""}${value.toFixed(2)}</span>`).join("") || "—"}</td><td>${row.regressed ? '<span class="tag failed">退步</span>' : row.improved ? '<span class="tag green">改善</span>' : '<span class="muted">状态未变</span>'}</td></tr>`).join("")}</tbody></table></div>`;
  const tokens = document.createElement("p");
  tokens.className = "usage-note form-panel";
  tokens.textContent = Number.isFinite(result.system_tokens_delta) && result.baseline_usage_complete && result.candidate_usage_complete ? `系统 Token 变化（候选 − 基准）：${result.system_tokens_delta >= 0 ? "+" : ""}${result.system_tokens_delta.toLocaleString()}。两次用量均完整；评分开销单列。` : "系统 Token：未提供完整可比用量，不判断是否节省。";
  $("comparison").append(tokens);
}

function bindClick(id, callback) {
  $(id).addEventListener("click", async (event) => {try {await callback(event);} catch(error) {toast(error.message, true);}});
}

document.querySelectorAll("[data-page]").forEach((button) => button.addEventListener("click", () => showPage(button.dataset.page)));
document.querySelectorAll("[data-editor]").forEach((button) => button.addEventListener("click", () => toggleEditor(button.dataset.editor)));
$("dataset-list").addEventListener("click", (event) => {const target = event.target.closest("[data-dataset]"); if (target) selectDataset(target.dataset.dataset).catch((error) => toast(error.message, true));});
$("run-list").addEventListener("click", (event) => {const target = event.target.closest("[data-run]"); if (target) selectRun(target.dataset.run).catch((error) => toast(error.message, true));});
$("result-rows").addEventListener("click", (event) => {const target = event.target.closest("[data-result]"); if (target) showResult(Number(target.dataset.result)).catch((error) => toast(error.message, true));});
$("run-form").addEventListener("submit", (event) => startRun(event).catch((error) => toast(error.message, true)));
for (const id of ["run-mode", "judge-kind", "memory-strategy", ...metricIds.map((metric) => `metric-${metric}`)]) $(id).addEventListener("change", refreshFields);
$("run-dataset").addEventListener("change", refreshDatasetRunNote);
$("target-url").addEventListener("input", () => {state.targetCheck = null; $("target-status").textContent = "地址已修改，请重新检查连接。"; $("target-status").className = "connection-status"; refreshReadiness();});
$("run-snapshot-panel").addEventListener("toggle", () => {if ($("run-snapshot-panel").open) renderRunSnapshot();});
bindClick("check-target", checkTarget);
bindClick("use-selected", () => {if (!state.dataset) throw new Error("请先选择数据集"); return useDataset(state.dataset.id);});
bindClick("use-quickstart", async () => {
  const parentId = state.benchmark?.dataset_id;
  if (!parentId) throw new Error("请等待官方数据载入完成");
  $("use-quickstart").disabled = true;
  try {
    const record = await api(`/api/datasets/${parentId}/subset`, {limit: 10});
    await useDataset(record.id);
  } finally {$("use-quickstart").disabled = state.benchmark?.status !== "ready";}
});
bindClick("save-dataset", saveDataset);
$("dataset-review").addEventListener("change", () => {
  try {
    const dataset = JSON.parse($("dataset-source").value);
    if (Array.isArray(dataset)) throw new Error("先保存列表格式，再审阅标准化数据");
    dataset.status = $("dataset-review").value;
    $("dataset-source").value = JSON.stringify(dataset, null, 2);
    previewDataset();
  } catch (error) {$("dataset-review").value = "draft"; toast(error.message, true);}
});
$("dataset-source").addEventListener("input", () => {$("dataset-edit-controls").classList.remove("hidden"); $("editor-status").textContent = "当前为修改稿，保存新快照后运行才会使用这些修改。";});
bindClick("load-benchmark", async () => {
  if (state.benchmarkUnavailable) {await refreshBenchmark(); return;}
  if (state.benchmark?.status === "ready" && state.benchmark.dataset_id) {
    await selectDataset(state.benchmark.dataset_id);
    toggleEditor("preview");
    showPage("datasets");
    return;
  }
  state.benchmark = await api("/api/benchmarks/longmemeval", {});
  renderBenchmark();
  await refreshBenchmark();
});
bindClick("load-example", async () => {state.dataset = null; state.previewPage = 0; $("dataset-source").value = JSON.stringify(await api("/api/example"), null, 2); $("editor-title").textContent = "构造样例 · 待保存"; $("editor-hash").textContent = "这份草案用于验证工具，不代表项目效果"; $("editor-status").textContent = "草案 · 请先审阅，再保存快照"; $("dataset-edit-controls").classList.remove("hidden"); refreshSelection(); toggleEditor("preview"); toast("已载入构造草案，尚未保存或调用模型。");});
bindClick("new-dataset", () => {state.dataset = null; state.previewPage = 0; $("dataset-source").value = JSON.stringify({name: "新的记忆评测数据", source: "custom", status: "draft", description: "填写数据来源和评测范围", cases: [{id: "case-001", name: "填写场景名称", category: "偏好记忆", sessions: [], query: "填写探测问题", expected_output: "填写标准答案", actual_output: "填写已有响应，或使用真实接口回放", assertion: "exact", probe_session: "new", notes: "写明证据与不应记住的信息"}]}, null, 2); $("editor-title").textContent = "新建数据集"; $("editor-hash").textContent = "填写后保存新快照"; $("dataset-review").value = "draft"; $("dataset-edit-controls").classList.remove("hidden"); refreshSelection(); toggleEditor("source");});
bindClick("export-dataset", () => download("memory-dataset.json", JSON.parse($("dataset-source").value)));
bindClick("export-run", async () => {if (!state.run) throw new Error("请先选择一次运行"); download(`deepeval-${state.run.id}.json`, await api(`/api/runs/${state.run.id}`));});
bindClick("refresh-runs", refreshRuns);
bindClick("go-run", () => showPage("run"));
bindClick("go-report", () => showPage("compare"));
bindClick("cancel-run", async () => {await api(`/api/runs/${state.run.id}/cancel`, {}); toast("已请求停止；当前网络调用可能需要等到返回或超时。");});
bindClick("compare-button", compare);
bindClick("close-dialog", () => $("case-dialog").close());
$("import-file").addEventListener("change", async (event) => {const file = event.target.files[0]; if (!file) return; if (file.size > 64 * 1024 * 1024) return toast("文件超过64MB，请先按固定题号选取子集。", true); state.dataset = null; state.previewPage = 0; $("dataset-source").value = await file.text(); $("editor-title").textContent = file.name; $("editor-status").textContent = "导入后请保存快照，由后端校验数据"; $("dataset-edit-controls").classList.remove("hidden"); refreshSelection(); toggleEditor("source"); event.target.value = "";});
$("case-preview").addEventListener("click", (event) => {
  const pageButton = event.target.closest("[data-preview-page]");
  if (pageButton) {
    state.previewPage = Number(pageButton.dataset.previewPage);
    renderCasePreview();
    $("case-preview").scrollTop = 0;
    return;
  }
  const button = event.target.closest("[data-case-index]");
  if (!button) return;
  const dataset = JSON.parse($("dataset-source").value), index = Number(button.dataset.caseIndex), item = dataset.cases[index];
  $("case-detail-title").textContent = `编辑 · ${item.name}`;
  $("case-detail-body").innerHTML = `<form id="case-edit-form"><label>探测问题<textarea class="field-box" id="edit-query" rows="3" required></textarea></label><label>标准答案<textarea class="field-box" id="edit-expected" rows="4" required></textarea></label><label>录制响应<textarea class="field-box" id="edit-actual" rows="4"></textarea></label><label>标注说明<textarea class="field-box" id="edit-notes" rows="3"></textarea></label><p class="field-hint">此处先更新编辑稿。关闭后点击“保存新快照”，运行才会使用新的数据。</p><button class="button primary" type="submit">更新编辑稿</button></form>`;
  $("edit-query").value = item.query; $("edit-expected").value = pretty(item.expected_output); $("edit-actual").value = item.actual_output || ""; $("edit-notes").value = item.notes || "";
  $("case-edit-form").addEventListener("submit", (event) => {event.preventDefault(); Object.assign(item, {query: $("edit-query").value, expected_output: $("edit-expected").value, actual_output: $("edit-actual").value, notes: $("edit-notes").value}); $("dataset-source").value = JSON.stringify(dataset, null, 2); $("dataset-edit-controls").classList.remove("hidden"); $("editor-status").textContent = "当前为修改稿，请保存新快照后再运行。"; previewDataset(); $("case-dialog").close(); toast("编辑稿已更新，请保存新快照。");});
  $("case-dialog").showModal();
});
$("case-preview").addEventListener("toggle", (event) => {
  const history = event.target;
  if (!history.matches("details[data-session-index]") || !history.open || history.dataset.loaded) return;
  const item = state.previewData?.cases[Number(history.dataset.sessionIndex)];
  if (!item) return;
  // 官方长历史只在用户展开时生成节点，避免 500 题的对话一次撑满页面。
  history.querySelector(".history-preview-content").innerHTML = sessionHtml(item.sessions);
  history.dataset.loaded = "true";
}, true);

async function poll() {
  if (state.polling) return;
  state.polling = true;
  try {
    if (state.benchmark?.status === "loading") await refreshBenchmark();
    if (state.run && ["queued", "running"].includes(state.run.status)) {
      state.run = await api(`/api/runs/${state.run.id}?view=progress`);
      renderRun();
      if (!["queued", "running"].includes(state.run.status)) await refreshRuns();
    }
  } catch (error) {toast(error.message, true);} finally {state.polling = false;}
}

async function boot() {
  const status = await api("/api/status");
  state.adapter = status.adapters?.memory_adapter || null;
  $("framework-version").textContent = status.version ? `DeepEval ${status.version} · 独立工具` : "DeepEval 未安装，请使用启动脚本";
  await refreshDatasets();
  await refreshRuns();
  await refreshBenchmark();
  if (state.datasets.length && !state.dataset) await selectDataset((state.datasets.find((item) => item.id === state.benchmark?.dataset_id) || state.datasets[0]).id);
  if (state.runs.length) {state.run = await api(`/api/runs/${state.runs[0].id}?view=progress`); renderRun();}
  refreshFields();
  setInterval(poll, 1200);
}
boot().catch((error) => toast(error.message, true));
