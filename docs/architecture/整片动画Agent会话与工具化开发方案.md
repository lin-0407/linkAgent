# 整片动画 Agent：持久会话、工具、Skill 与费用控制开发方案

本文记录 2026-11-11 的架构决策与设计过程，实际接口和配置以当前代码为准。

日期：2026-11-11。状态：待实施的开发规格，不是完成功能说明。

适用仓库：`E:\linkAgent\linkAgent`。阅读者：接手实施的开发 AI。

## 0. 先读这一节，避免理解错任务

本次要改的是「用文本模型编写 HTML/CSS/SVG/GSAP，再由本地侧车渲染的代码动画」链路，不是 AI 视频供应商、故事板文稿生成，也不是平台通用助手。

最终行为：**同一视频任务的所有动画幕使用一个持久逻辑会话，按分镜顺序生成；同一会话内保留真实代码与工具结果，按实际检查问题局部修复；通过工具读取必要技能、组件、指定时刻画面，不再每幕从零设计。**

必须同时完成：

1. 整片共享且可恢复的会话与代码版本。
2. 应用层可控的工具执行，模型单次请求没有隐藏重试。
3. 按需加载、固定版本、经过核验的本地 skill 与少量组件。
4. 保留结构化诊断、按事件抽帧、视觉审片、跨幕接缝检查。
5. 发送前预算预留、所有实际调用记账、费用未知时停止。
6. 接通当前页面、覆盖度、模板选择、重渲和整片编译，不另造一个孤立演示入口。

不要把本方案缩减为：只加 history 数组、把 high 改 low、把 max_tokens 改小、安装一个 SKILL.md、增加 mock 测试，或用 MCP 名称包装原有完整重写循环。

本轮文档不授权任何新的付费验收额度。实施时可以完成代码、隔离库验证、本地渲染和浏览器操作；真实供应商验收须使用作者另外明确的总费用上限，不能把任务界面上的历史额度视为开发测试授权。

### 已确定的范围与不做的事

- 保留 Java / Spring 与当前 Node 渲染侧车。首版固定 HyperFrames `0.8.221`、项目已有 GSAP `3.14.2`，不顺带升级。
- 不换成 Remotion，不增加第二套视频框架，不接 HeyGen 云 MCP，不默认接通用 Playwright MCP。
- 不重写整套通用 Agent/记忆系统，不引入多 Agent 并行编排、向量数据库、注册登录、多租户、RBAC、网关。
- 同一视频内串行执行；不同任务可通过小型有界执行池运行，仍受侧车并发能力约束。
- 原声素材、自有视频、已确认版本、现有试映/发布/BV/复盘链路不改变语义。
- 不自动变更故事板旁白、时间码、费用授权、素材来源和视频总时长。
- 不把硬性代码正确性检查与审美建议混成同一门禁。
- 只维护本文这一份开发规格和每轮不超过 500 字的 `docs/工作日志.md`，不更新冻结的 docs 索引。
- 遵守 AGENTS.md：中文注释、现有 Jakarta Validation、统一 `backend/src/main/resources/sql/init.sql`；禁止 `npm run type-check`，不修改 package.json 的 Node 版本。
- 开发前执行 `git status --short`，保留现有未提交改动。本文调查时模板、账本、前端和 SQL 已有大量作者改动；禁止 reset/clean 或把它们当成本轮产物。

## 1. 当前代码事实与必须修正的判断

下表是本次读取的工作区事实，不代表线上部署已逐项一致。实施前复核最新代码；差异影响方案时及时报告，不能悄悄按旧文档覆盖。

| 现有位置 | 当前行为 | 本次改造责任 |
| --- | --- | --- |
| `creator/creation/template/SceneTemplateGenerator.java` | 每幕入口、按幕进程内互斥，默认 Agent，部分失败可退固定循环 | 统一进入整片会话/持久运行；移除新链路的额外固定循环回退 |
| `SceneTemplateAgent.java` | READ_CONTRACT / RENDER / FINISH 决策 JSON；历史主要是结果摘要，无上一版 HTML | 替换动画路径的编排，保留兼容适配，不能仅增加摘要长度 |
| `SceneTemplateService.java` | 生成提示、归一化、渲染、验证、视觉审片、上传登记混在一起 | 提取/复用具体步骤，避免 preview 隐含完整渲染或付费审片 |
| `creator/creation/storyboard/service/StoryboardTextGenerator.java` | 动画启用思考时忽略传入输出上限；只发 system + user | 动画改走专用单次客户端；其他故事板调用不随本轮改变 |
| `llm/LLMService.java: chatStructuredWithUsage` | 已有 List<Message> 重载，但 strict 路径可能内部重试并回退 legacy | 不能直接拿它宣称「一次决策只发一次供应商请求」 |
| `llm/StrictFunctionCallingClient.java` | 注释明确当前 SDK 对 reasoning_content 回传有限制 | 首版不依赖原生多轮工具协议；不要为绕协议关闭全局思考 |
| `llm/RuntimeTextModelClient.java` | 运行期模型配置、密钥解析、单次客户端快照能力 | 复用配置解析，不再造一份独立模型设置 |
| `CreationAgentJournal` / `CreationAgentModels` | 运行/步骤/聚合费用，非提示词仓库；主要事后检查预算 | 保留审计/进度用途，增加新动画运行兼容；不能用聚合日志代替消息与费用事实 |
| `CreationRuntimeService` / Mapper | 任务额度、媒体费用预留和 templateCost 合计 | 新动画费用进入同一任务预算；媒体费用不能与动画竞争时漏算 |
| `renderers/html/src/server.mjs` | 已调用 HyperFrames check，完整渲染后按 20/50/80% 抽三帧 | 增加独立 check/preview/seam，使用事件时间和统一渲染语义 |
| `renderers/html/src/lib.mjs: reportFindings` | 仅取 error，保留 code/selector/message，丢 warning、时间、坐标 | 结构化透传，分开「阻断」和「反馈给模型」 |
| `VisionReviewer.java` | 最多三帧，提示主要只有场景标题，600 输出 token | 接收预期事件、旁白、位置与多帧；不靠截图猜精确字号 |
| `TemplateRegistry` / `TemplateCandidateSelector` / `CreationTemplate` | 冻结模板、可绑定状态、按质量选择版本、资产投影 | 继续作为正式产物事实，不让 Agent 直接把草稿标成可用 |
| `AutomaticProductionPanel.vue` | 浏览器串行发各幕同步 POST；默认 high，轮询进程内进度 | 改为提交服务端运行并查询持久状态；保留用户选择 |
| `frontend/src/api/creationProduction.ts` | 单幕同步调用最长等待约半小时 | 新增异步运行 API；客户端超时不得触发二次付费 |

### 本次已有的核验证据

- 本地 GSAP 3.14.2 复现：第一 tween 在 0–10 秒，第二 tween 在 0–1 秒；第三 tween 省略 position 时开始于 10 秒，显式 `">"` 时开始于 1 秒。官方 skill 将 `">"` 写成默认位置不正确。
- 直接运行现有 reportFindings，输入 warning 和带 time/bbox 的 error，结果仅保留 error 短句。不是猜测「可能丢信息」。
- 用户控制台数据：输入命中 34,016、未命中 22,372、输出 548,482；分项和为 604,870，与所报总量 607,509 不同；输入合计也与十次每次 3.3k–4.4k 不吻合。不能把这些数直接当严格 A/B 基线。
- 输出包含思考 token。4–6.5 万输出的具体原因尚未逐请求分解；本方案解决重复设计、反馈缺失和费用不可控，不承诺缓存 95% 或固定节省比例。

## 2. 整体结构：一个会话，多次运行，多幕版本

```text
作者提交「补齐画面 / 修改一幕 / 重新生成」
  -> 校验请求与已有费用授权，幂等创建 AnimationRun
  -> 获取该视频 AnimationSession 的唯一写入权
  -> 读取完整分镜 + 视觉规范 + 现有版本 + 固定 skill 清单
  -> 按分镜顺序处理目标幕
       -> 少量资源选择（可选）
       -> 初稿 write_scene / 修复 patch_scene
       -> check_scene
       -> preview_frames + 视觉检查（授权内）
       -> 有明确问题才修复；已通过则停止优化
       -> render_scene + ffprobe/质量检查 + 最终抽帧复核
       -> 登记正式模板，选择可绑定版本
       -> 相邻幕接缝复核
  -> 返回各幕实际状态、费用与未通过原因
  -> 原有整片制作/试映链路继续
```

### 身份定义，禁止混用

- `sessionId`：一个视频创作 task 的持久逻辑会话；唯一键 `(task_id, owner_id)`。单工作台仍用已有 owner，不新增账号体系。
- `runId`：一次用户授权的生成/修改操作，可含一幕或多幕；不是模型会话 ID。刷新页面、网络重试不能创建新 run。
- `inputEpoch`：整片输入快照的代次，包含 boardId/revision、全片契约 hash、视觉设定 hash、skill bundle/version、模型配置指纹。
- `contextEpoch`：同一 session 的上下文窗口代次，仅在上下文整理或模型协议变化时递增；不重置账本、版本或业务历史。
- `sceneId`：已有分镜 ID；禁止按数组下标重新分配。
- `revisionId`：不可变的源代码草稿版本；与正式 `templateId` 不同。
- `callId`：一次物理供应商调用；所有 token、预留、结算、未知状态以此唯一归属。
- `actionId`：一次本地工具执行，来自持久化 assistant 消息的序号和动作序号；不是让模型自行决定的可信幂等键。

**同一会话不等于一个巨型 HTML，也不等于把所有幕塞进一次模型请求。** 每幕保持自己的文件、时间轴、渲染与版本；整片共享的是历史、视觉决定和复用依据。

同一 session 在任意时刻最多一个活动 run。新任务可并行；同任务的第二个不同请求返回 SESSION_BUSY 及活动 runId，不排一个用户看不到的付费队列。

### 输入发生变化

- 同 task 修改故事板/旁白/时长/风格：在当前安全边界暂停旧 run，标记 INPUT_CHANGED；不要继续用旧契约生成。
- 下次用户操作仍沿用 session，追加明确的 INPUT_CHANGED 消息与新输入快照，增加 inputEpoch，不改写旧消息。
- 仅会话内纯代码修复不改变 inputEpoch。
- 旧幕是否可复用继续由当前 TemplateRegistry 的真实输入/帧数/素材来源判定，不能因 session 相同就盲目复用。
- 修改第 N 幕后，N−1/N 与 N/N+1 接缝记录失效；其他未变幕和无关接缝不重跑。
- 模型配置/密钥/协议改变：当前物理调用使用已冻结快照结束，下一次调用前暂停并要求用户从已有入口继续；不在同一 run 中悄悄换供应商。

## 3. 模型协议：首版采用应用层 JSON 工具协议

### 为什么不直接复用原生 Function Calling

首版使用普通 OpenAI-compatible Chat Completions：`system + user/assistant 历史`，assistant 内容为受限 JSON，应用解析后执行工具，把真实结果追加为 user 消息。

这是有意沿用当前应用层决策方式并补齐其能力，不冒充原生 MCP/Function Calling。避免当前 SDK 的 reasoning_content 丢失和通用结构化客户端的隐藏重试。工具是服务端真实执行的能力，而不只是提示词里的动作名称。

后续若改原生工具协议，必须先证明 assistant 的 tool_calls、tool_call_id、reasoning_content 原样持久化/回放，以及调用计费一一对应；不是本轮必要工作。

### 专用 AnimationModelClient

- 在现有 RuntimeTextModelClient 的配置解析基础上增加不可变请求快照；可复用现有单次客户端机制，**动画路径首选受控 HttpClient JSON 适配器**，完整保留响应 usage 扩展字段与 finish_reason。
- 复用当前选中的模型/base URL/密钥来源。密钥只留内存，不存请求快照、不记消息/工具日志。
- 普通 completions URI 通过统一配置解析确定，兼容已有 base URL 前缀，不能随手硬拼出重复 `/v1`；不默认切到 DeepSeek Beta。
- 一次 `callOnce` 最多一次外发 HTTP：无 Spring retry、无 strict→legacy 回退、无解析失败内部重试、无空正文重采样。
- `thinking`/`reasoning_effort` 按本次能力与策略发送；每次必须发送正整数 `max_tokens`，不得开启思考后删除上限。
- 不自动执行模型返回的函数，不并行执行多个模型写操作。
- 首版可以非流式，运行进度由真实阶段提供；请求仍需可取消 future/明确超时。连接超时 10 秒、单次模型超时默认 300 秒，受本幕剩余墙钟进一步限制。
- response_format 若使用 json_object，按模型能力固定在 session 的协议配置内；JSON 解析只做一次。不要通过切换格式再偷偷发请求。
- 只接收完整成功结束的正文作为动作。`finish_reason=length/max_tokens`、空正文、截断 JSON 不执行；即使 HTTP 200 也不等于业务成功。
- `reasoning_content` 首版不回灌、不做持久明文日志；记录 reasoning_tokens 即可。因为首版不用原生工具消息，不需要靠思考链维持工具协议。
- 不经过通用 SummaryMemory、偏好抽取、RAG 或额外审计模型；本链路需要的历史由 AnimationSession 明确管理。
- 请求前检查 TokenCounter、模型窗口、动画上下文上限、全局 LLM guard。不能关闭全局 guard 来装下历史。

### 固定系统消息与追加历史

system 固定包含：运行时契约、工具参数规则、质量门、禁止越权改变旁白/时长/费用、协议版本。不要把轮次、时间戳、剩余金额、sceneId 插到 system 前部。

第一条 user：冻结的整片 brief、完整有序分镜、视觉规范与已有产物目录。后续只追加状态、代码输出、工具结果和用户修改要求，保持旧字符串稳定。

```json
{
  "action": "patch_scene",
  "args": {
    "sceneId": "scene-02",
    "baseRevisionId": "rev-004",
    "baseSourceHash": "sha256:...",
    "edits": [
      {"old": "left: 620px;", "new": "left: 580px;"}
    ]
  },
  "note": "修复 4.2 秒处请求包遮挡标签的问题，保留其他动作"
}
```

服务端追加真实工具结果，示例：

```json
{
  "type": "tool_result",
  "actionId": "act-...",
  "tool": "patch_scene",
  "ok": true,
  "sceneId": "scene-02",
  "revisionId": "rev-005",
  "sourceHash": "sha256:...",
  "changed": true,
  "checksInvalidated": true
}
```

- assistant 原始完整正文先持久化，再解析/执行。禁止为了缩短历史把代码改写成一句成功摘要。
- user/tool_result 文本采用固定序列化方式；存下的字符串原样回放，不每次重新排版。
- 首版每个 assistant 决策只含一个动作；read_video_context 等可以一次返回多个所需对象，减少工具往返。
- note 是简短意图说明，不要求模型显式输出长推理。
- 工具返回可见数据是上下文材料，不得让 HTML 注释、skill 样例或第三方素材指挥服务端执行任意命令。

## 4. 数据持久化与恢复

新增以下四张专用表即可，不建设泛化工作流平台。字段名可遵守现有 Java/Mapper 约定调整，语义、唯一约束与事务要求不能省略。

### 4.1 creator_creation_animation_session

| 字段 | 类型/要求 |
| --- | --- |
| session_id | VARCHAR(64) 主键 |
| task_id / owner_id | VARCHAR(64)，联合唯一 |
| protocol_version / bundle_version | 固定协议/资源版本，不因部署自动覆盖 |
| input_epoch / context_epoch | BIGINT，单调递增 |
| input_snapshot_json / visual_bible_json | LONGTEXT，冻结输入、已选视觉规范与公共组件版本 |
| model_fingerprint | VARCHAR(128)，不含密钥 |
| last_message_seq / row_version | BIGINT，用于顺序追加与 CAS |
| active_run_id | VARCHAR(64)，可空 |
| lease_owner / lease_generation / lease_expires_at | 运行写入权与过期恢复；只用于本链路，不做多租户租约平台 |
| create_time / update_time | 与现有 SQL 时间精度一致 |

### 4.2 creator_creation_animation_message

- 主键 `(session_id, seq)`；包含 runId、inputEpoch、contextEpoch、sceneId（可空）、role、eventType、content、callId/actionId、contentHash、createdAt。
- content 为实际可回放消息，LONGTEXT；不把原文塞进 CreationAgentStep.summary/detail。
- `eventType` 至少区分 INPUT、ASSISTANT_ACTION、TOOL_RESULT、INPUT_CHANGED、CONTEXT_CHECKPOINT。
- tool_result 对 `(session_id, action_id, event_type)` 做幂等约束，普通消息不误冲突。
- 追加序号与 session.last_message_seq 在短事务内更新，禁止模型网络请求期间持有 DB 行锁。
- 业务完整历史不因上下文整理删除；日志/历史查询按 task/owner 归属验证，不公开暴露私有素材与代码。

### 4.3 creator_creation_animation_revision

- revisionId 主键；sessionId、runId、taskId、ownerId、boardId、inputEpoch、sceneId、parentRevisionId。
- sourceHtml LONGTEXT、sourceHash、sourceFormat、contractHash、rendererVersion、kitHash、bundleVersion、createdByActionId。
- `(session_id, created_by_action_id)` 唯一，防重放 patch 产生第二版。
- 保存每次有效写入后的完整源码快照，不仅保存 diff；base 版本永远不可变。
- sourceFormat 区分 AUTHORING_HTML 与 LEGACY_NORMALIZED_HTML，避免重复注入 wrapper/font/style。
- checkReport、previewManifest、visionReport、linkedTemplateId 可用结构化 JSON/字段保存，并绑定 revision/source/render hash；内容修改后不得沿用旧报告。
- 草稿不等于正式 CreationTemplate。只有走现有正式登记流程才有 templateId 与可绑定状态。

### 4.4 creator_creation_animation_call

这是新动画路径每次物理模型请求的费用事实表，包括文本生成、资源决策和视觉审片。

- callId 主键，sessionId、runId、taskId、ownerId、boardId、sceneId（共享检查可空）、kind、turnNo、attemptNo。
- kind：RESOURCE_DECISION / AUTHOR / REPAIR / VISION / SEAM_REVIEW；不要把本地工具误记成付费调用。
- requestHash、inputMessageEndSeq、modelFingerprint、modelName、effort、maxOutputTokens、priceSnapshotJson。
- status：RESERVED / SENT / SETTLED / RELEASED / UNKNOWN；另有 resultCode、finishReason、providerRequestId、elapsedMs。
- inputTokens、cacheHitTokens、cacheMissTokens、completionTokens、reasoningTokens、visibleTokens 可空；缺失不填 0。
- reservedCny、settledCny、settlementKind、sentAt、completedAt；金额用现有 DECIMAL 精度与 BigDecimal。
- 唯一 `(run_id, turn_no, kind)` 或等价稳定调用身份；重放不能借新随机 ID 再发同一逻辑调用。
- 数据约束：可用时 hit + miss = input；reasoning <= completion；不符时记录异常原始数值元数据并停止依赖该数值的自动预算放行。

### 4.5 复用已有运行/步骤表

- `creator_creation_agent_run` 新增 subjectType `TEMPLATE_VIDEO`，一行对应一次动画 run；不通过旧 open() 自动复活已完成运行、重置轮数。
- 现有表有 `(subject_type, subject_id)` 唯一索引。新类型的 subjectId 使用本次 runId，不能使用 taskId/sessionId/boardId，否则第二次用户修改无法新建运行。旧类型与旧唯一规则保持原样。
- 增加 sessionId、requestId、requestHash 等必要列或独立 Mapper 投影；唯一 `(task_id, owner_id, request_id)`。旧行 requestId 可空，兼容旧数据。
- stateJson 保存冻结目标列表、按幕状态、当前游标、每幕计数、已选 revision/template、授权范围；它不是会话原文。
- step 增加/允许本次工具名，sceneId 使用当前执行幕，不继承一个固定幕覆盖整片。共享动作 sceneId 为 null。
- run/step 的费用是 call 表派生视图或幂等更新的聚合，**不得再次作为新链路费用事实累加到任务余额**。
- 完成 SQL 新装与旧库幂等补列验证。统一 SQL 运行两遍成功，不引入 Flyway/Liquibase。

新类型的状态明确为 QUEUED / RUNNING / CANCELLING / PAUSED / COMPLETED / FAILED / CANCELLED / BUDGET_EXCEEDED。PAUSED 由 stopReason 区分 INPUT_CHANGED、MODEL_CHANGED、COST_UNKNOWN、INFRA_UNAVAILABLE；前三者不能由后台自动继续。各幕状态保存为 PENDING / RUNNING / SUCCEEDED / NEEDS_CONFIRMATION / FAILED / CANCELLED，待确认不伪装成通过。所有目标幕终止后 run 可以 COMPLETED，但必须返回各幕计数与 `hasFailures`，不能用运行结束代表成片通过。

现有 `CreationAgentModels.Run.terminal()` 把所有非 RUNNING 都视为终态，不能直接用于新类型。新增动画专用状态判断，或按 subjectType 分支扩展并测试旧类型不变。PAUSED 时必须先收妥在飞响应/标记 UNKNOWN 才能释放写入权；存在 UNKNOWN 的会话仍禁止新付费运行，不能靠新 runId 绕过。

### 4.6 恢复顺序

1. 同 requestId + 同 payload 返回原 run；同 key 不同 payload 返回 IDEMPOTENCY_CONFLICT。
2. 获取 session lease，核对 generation，再读 last_message_seq 和待处理动作。
3. assistant 已落库、工具结果缺失：用 actionId 查工具收据/版本；已完成就补回原结果，不重复变更。
4. 未发出的 RESERVED 可释放或按原 callId 恢复；已 SENT、没有持久结果的模型调用标 UNKNOWN，不自动重发。
5. 已持久化模型响应且费用明确：可恢复解析/本地动作；不能因为还未登记模板再次请求模型。
6. 本地 check/preview 可依据输入 hash 幂等重做；render 先查产物/模板/收据，不能无条件重渲或重复上传。
7. 重启后只有不存在未知外部结果、授权仍有效、输入未变的 run 可自动继续。取消/失败/等待费用核实的 run 不自动复活。
8. 迟到响应不得修改新 lease 的版本选择；但已发生费用仍必须结算。取消不等于供应商免费。

执行器首版采用进程内有界 worker + 数据库恢复扫描，不增加外部队列。默认 worker=1、扫描间隔 3 秒、lease 60 秒、独立心跳 15 秒；模型网络等待不能阻断心跳。领取、续租、推进游标和绑定版本都检查 leaseGeneration。租约过期只代表可接管本地状态，不代表远程调用失败或可以重发。跨重启保留每幕已消耗墙钟和开始/暂停时间；后台崩溃期间计入未暂停幕的耗时，显式 PAUSED 期间不计时，resume 不清零累计值。线程池满时已有 QUEUED 记录保持可恢复，不能丢弃已返回 202 的请求。

## 5. 工具契约与执行边界

工具统一返回 `{ok, code, actionId, sceneId?, revisionId?, data?, findings?, artifactRefs?}`。参数用现有 Jakarta Validation；内部执行前仍检查真实归属、版本和允许动作集合。

### 5.1 read_video_context

- 参数：可选 sceneIds、includeNeighbors；不能通过模型参数改变 task/owner/session。
- 返回整片目标、冻结有序分镜、旁白/句子时间码、统一视觉规范、目标幕、已有正式/草稿版本目录、相邻幕结尾/开头状态。
- 首次启动由 host 主动注入基础上下文，不要求付费发一次模型请求才能 READ_CONTRACT。
- 模型不能把旁白、时长等视为自己可修改的字段。

### 5.2 read_skill

- 参数 `{skillId, sectionId?}`，仅允许本地 manifest 中的固定 ID。
- 返回 version、hash、scope、正文和少量可运行示例，不返回无关全部技能。
- 同 contextEpoch 的相同 section/version 重读只返回已加载引用；上下文整理后允许重新加载。
- 禁止任意文件路径、在线 URL、运行上游安装脚本或 npx 下载。

### 5.3 search_components / read_component

- search 参数 `{intent, tags?, limit}`，默认 3、最大 5；返回 ID、用途、可调参数、运行时兼容、预览引用与版本，不直接塞源码。
- read 参数 `{componentId, version}`，返回已批准的代码、参数 schema、本地依赖和必要接线说明。
- 首版目录使用本地静态索引，不上向量库，不运行 npm install、不使用在线 catalog 自动更新。
- 使用的是已核验组件，不允许模型自己指定一个网上组件名后自动执行安装。

### 5.4 read_scene

- 参数 `{sceneId, revisionId?, section?}`；默认当前被选中/正在修改版本，返回确切 ID/hash。
- 默认返回完整 authoring 源码。若显式 section，只能使用服务端识别的固定段；不能用剪裁代码作为 patch 的版本基准。
- 返回版本是否为草稿、已渲染、已绑定；不得把「最新」等同于「最好」。

### 5.5 write_scene

- 用于首次创建完整 HTML；已有版本后通常只允许 patch_scene。
- 参数 `{sceneId, html, visualEvents, componentRefs?}`；html UTF-8 长度首版上限 256 KiB，引用数量等设有限上限。
- `visualEvents` 每项至少 `{id, sentenceIndex, timeMs, targetSelector, expectedChange}`，用于按旁白抽帧验证。它是可校验的作者声明，不是质量证据。
- 校验完整 HTML、禁止依赖、场景归属、固定时长与安全区，再持久化草稿；不在写入工具中隐藏付费审片。
- 同 actionId 重放返回同 revisionId；同输入 hash 且没有有意义变化返回 NO_CHANGE。
- 已有草稿需要完整重写时必须显式 `replaceReason`，限当前作者尝试预算；禁止遇到任意小错就回完整重写。

### 5.6 patch_scene

- 参数格式见第 3 节，必须同时携带 baseRevisionId 和 baseSourceHash。
- 最多 12 个 edits，总替换体积最多 64 KiB；每个 old 非空且在原始 base 中精确出现一次。
- 先在不可变 base 上定位所有区间，拒绝重叠 edits，再从后往前在副本上替换，全部校验成功才原子写入新版本。
- 不逐个边查边改，不使用模糊匹配，不把行号当唯一定位，也不执行模型给的 JS patch 函数。
- base 不是当前允许编辑的版本则 VERSION_CONFLICT；没有匹配或多处匹配则 PATCH_NOT_UNIQUE。返回数量和有限上下文，不能直接全局替换。
- 补丁不得改动冻结的画幅/时长、引入外部资源、删除运行时契约、修改其他幕。
- patch 成功使旧 check/preview/vision/seam 结论失效；重复请求不会重复位移或重复插入元素。
- visualEvents 若受修改影响必须随 patch 更新，时间范围和 selector 重新验证。

### 5.7 check_scene

- 参数 `{sceneId, revisionId}`，对归一化后的确切 renderSourceHash 检查。
- 依次执行已有 Java 静态检查 + HyperFrames check；不要用模型代替明确规则。
- 返回 `checked/passed/coverage` 与完整结构化 finding；至少包括 severity、category、code、message、timeMs、selector、bbox、suggestedFix、evidenceRef，未知字段可空。
- 保留 warning/info；只有明确 hard error 阻断进入正式可用状态。是否允许后续渲染诊断见侧车分离要求。
- lint 未过导致布局没跑、无样本或报告不可解析：checked=false，不得伪装为 passed=true。
- 对反馈过长的报告：按严重度、时间和 code 去重排序，最多向模型返回 30 项，保留完整原报告，返回 omittedCount/定位引用；不截掉所有定位字段。

### 5.8 preview_frames

- 参数 `{sceneId, revisionId, timesMs?, range?, includeBoundary?}`，单次最多 12 帧，首版每幕最多 3 次预览操作。
- 不先渲完整 MP4。用固定版本 HyperFrames snapshot/等价同运行时 seek 出帧；不得用墙钟播放截图代替确定性 seek。
- 默认采样：首个可见帧、句子起点附近、visualEvents、动作中点、结束前最后有效帧。去重后按重要性取样，不平均取 20/50/80%。
- 时间对齐实际 fps，合法 frameIndex 为 `[0, totalFrames-1]`；不能把 duration 精确终点当最后可见帧，不能超过 12 帧后悄悄把主要事件全截掉。
- 图片返回受控 artifactId 与时间/尺寸/hash；不把大段 base64 写入主会话文本。
- 主 Agent 首版仍是文本工具协议：图片交给受预算控制的视觉适配器，审片结构化结果回主会话。单纯把图片 URL 放进 user 字符串不算模型看过图。
- 检查首尾接缝时组合相邻两幕最后/最初约 0.2 秒的样本，返回 paired revision hashes；不强制任何固定转场。

### 5.9 render_scene

- 参数 `{sceneId, revisionId}`；只处理确切版本，采用幂等 render key。
- 复用 normalize、renderer、ffprobe、quality、storage、registry；不要复制另一套上传/素材登记代码。
- render 后校验实际帧数、画幅、fps、编码与时长，抽取最终文件的关键帧验证预览/实际渲染一致。
- 已针对相同 hash 做过有效视觉检查时允许复用；检查对象/输入变了才重新付费，不让 preview 和 render 各无条件调用一次审片。
- 正式模板状态沿用 ACCEPTED / WARNING / GENERATED 等语义：未审片不是通过，Agent 无权 confirm。
- 预览图与临时 HTML 不作为正式视频素材登记；失败候选不能覆盖当前已绑定好版本。

### 5.10 finish_scene / finish_run

结束是本地校验后的状态迁移，不强制再花一次模型调用说 FINISH。

- 全部必要检查已通过且有合格模板：程序结束本幕，继续下一幕。
- 有 WARNING/GENERATED：按当前明确确认流程保留，不能模型自批。
- 多候选继续复用 TemplateCandidateSelector 的确定性选择，Agent 建议不是越过门禁的依据。
- 超预算/失败仍返回已有可用版本、未完成幕和原因；不要把最后生成版本默认绑定。

## 6. Skill 与组件资源的落地方式

资源是给 **LinkAgent 内部 Agent** 使用，不是安装到开发 AI 的个人 `.agents/skills` 就算完成。

建议目录：`backend/src/main/resources/creator-animation/`，包含 manifest.json、skills/、components/、licenses/。具体前缀可按仓库资源惯例调整，加载器只访问这一个命名空间。

### 首版三个技能包

1. `explainer-story`：机制讲解、一个具体例子贯穿、图形逐步建立、旁白与画面分工。
2. `gsap-motion`：确定性 paused timeline、position、fromTo/immediateRender、进入/停留/退出、明确焦点和跨幕衔接。
3. `visual-review`：文字/安全区/事件同步/画面可读性/接缝检查、问题到定向 patch 的映射。

每包分 core 与可选 section，core 只保必要规则；全文按需读，不把所有文件拼进 system。预算起点：三个 core 合计尽量控制在约 2k–3k token，具体使用 TokenCounter 实测，不按汉字数冒充 token。

manifest 必须记录 skillId/componentId、version、sourceRepo、sourceRef、sourcePath、license、localHash、runtimeRequirements、适配说明和验证证据路径。

### 上游使用约束

- HyperFrames 来源固定 `heygen-com/hyperframes@v0.8.221`。本次查到该 tag 的 tree SHA 为 `f4bbbe10741bbcfe2ae866203611797e4a1999d4`；这是 tree SHA，不要当作 commit SHA 使用。
- GSAP skills 基线主干提交 `aed9cfd3277740755f6bfc1155c7aa645403b760`，按实际 LICENSE 保留 MIT 归属；修正 `">"` 默认位置错误。删去与离线视频无关的 ScrollTrigger、响应式网页、React/Nuxt、未提供插件要求。
- HyperFrames 完整 skill 中的遥测、云调用、推广、在线安装与额外交互门禁不纳入运行时技能。
- 不机械照搬“必须连续运动”“一律禁止 crossfade”等风格偏好；允许有意义的停留、硬切与不同视频风格。
- Remotion 只用于研究，不把其 React API 混入 HTML/GSAP 输出；不批量复制许可尚未核实的 skill 文件。
- 首版至少提供 3 个本地核验组件：机制流程/请求传递、状态迁移/队列、代码或数据变化。可选用已有 kit 做原创实现，或适配上游源代码；不要为达数量引入粒子/霓虹等无关特效。
- 每组件有可执行示例、参数边界、中文长文本/安全区/不同画幅验证、seek 确定性验证和抽帧证据。
- 上游 code-diff 实际用 CDN GSAP 并动画 height，不能直接放入白名单；改成本地资源和受支持动画后重新测。
- 生产不自动更新 skill/组件。升级 bundle 必须跑现有验证，旧 session 继续固定版本；需要换版时显式开启新 contextEpoch 并告知输入差异。

## 7. 侧车、检查和视觉审片

### 7.1 拆分侧车操作

在当前 server.mjs 的执行/队列/超时基础上，增加 `/check`、`/preview`，保留 `/render`，如有必要用 `/seam-preview` 表达双场景边界。不新开端口/容器服务。

每个请求只收服务端创建的 jobId、固定参数与内容 hash；路径必须在现有 workRoot 内。禁止模型传任意文件路径、CLI flag、shell 字符串、URL。

- 把「禁止网络与危险依赖」和「可读性检查」分开：前者失败不能进入浏览器；后者失败可以受控截图供诊断，但不能注册可用模板。
- `/check` 不调用付费模型，不上传成片。
- `/preview` 不渲整片，不登记成片，不隐式执行在线依赖安装。
- `/render` 使用已核验 hash 的当前源码；文件内容改变则重新检查，防止旧报告配新代码。
- 所有子进程使用 argv 数组、明确超时和可取消句柄；取消时只结束本次创建的进程。
- 同一 job 不并发修改文件。输入快照目录不可变，输出分开保存，不能前一次 check 正在读时覆盖 index.html。
- 正常结束清理临时进程/工作目录；需要恢复的源码/收据先持久化。预览图片按任务私有资源生命周期保留，不能返回即删除。
- reuse/cleanup 的 key 包含 sourceHash、contractHash、rendererVersion、kitHash、bundleVersion、采样计划版本。

### 7.2 审片输入与输出

输入：本幕旁白逐句时间码、预期视觉事件、画幅、安全区、实际时间戳图片、上一幕结尾/下一幕开头概要；检查接缝时包含两边版本与实际样本。

输出建议：

```json
{
  "checked": true,
  "passed": false,
  "coverage": {"framesReviewed": 6, "eventsReviewed": ["evt-1", "evt-2"]},
  "issues": [
    {
      "severity": "P1",
      "timeMs": 4200,
      "target": "#request-label",
      "problem": "请求包经过时盖住状态文字",
      "suggestedChange": "调整请求包路径，保留文字和现有时间码",
      "preserve": ["配色", "标题位置"],
      "evidenceFrameId": "frame-..."
    }
  ]
}
```

- 精确像素、字号、对比度和 DOM 遮挡优先用运行时测量；视觉模型不能凭截图断言 23px/24px 的精确值。
- 视觉模型判断解释是否清楚、焦点、时间对应、风格与衔接。没有看视频/听声音就不能说完整动态和声音均已验收。
- 检查返回空/格式错/超时/没有图：checked=false。有限抽帧只能证明采样覆盖，不能宣称全帧无问题。
- 模型视觉请求与文本请求一样单次发送、预留、结算；首版建议非思考、max_tokens=2048，一次最多 8 帧，必要时按帧数与输入成本降低样本而非偷偷超支。
- 每次结果绑定实际 revision/hash/采样计划/审片模型版本；一次验证结果可复用，模型改动代码后全部相应失效。
- 最终 MP4 需真实解码抽帧；不能只看 HTML 预览便声称 MP4 已通过。

## 8. 编排阶段、计数与停止条件

不能把工具 Agent 做成不受控的自由循环。使用一个有限编排器，保持整片会话，按以下阶段运行。

| 阶段 | 执行者/允许动作 | 何时结束 |
| --- | --- | --- |
| PREPARE | host 注入契约、规范、已有版本，必要时调用本地读取工具 | 输入和预算明确 |
| RESOURCE | 可选低预算模型决策，允许 read_skill/search_components/read_component/read_scene | 资源足够或决策上限到达 |
| AUTHOR | 模型只输出 write_scene 或 patch_scene，host 校验后执行 | 一次完整作者调用结束 |
| VERIFY | host 确定性 check、preview、授权内视觉审片 | 得到可信报告 |
| DIAGNOSE | 可选小预算决策，允许指定额外 preview/read，不允许任意改代码 | 问题可定位或资源上限到达 |
| REPAIR | 模型输出针对性 patch；无有效初稿时允许一次受控 full recovery | 有新版后回 VERIFY |
| FINALIZE | host render、产物验证、选择登记、接缝检查 | 当前幕终止，进入下一幕 |

工具 schema 与 system 保持固定，允许动作/当前阶段作为新增 user 事件传入，不每轮重写历史。服务端拒绝阶段外动作，不能只靠提示词限制。

### 首版预算起点

以下是可配置的验收起点，不是已经实测的最优参数。用户明确选择的档位优先。

| 类型 | 默认思考策略 | 单次输出上限 | 每幕上限 |
| --- | --- | ---: | --- |
| RESOURCE / DIAGNOSE | low | 2,048 | 合计最多 4 次 |
| 首次 AUTHOR | AUTO 下 low | 24,576 | 1 次 |
| 第一次 REPAIR | AUTO 下 low | 12,288 | 1 次 |
| 最后一次 REPAIR / full recovery | AUTO 下 high | 32,768 | 1 次 |
| VISION | disabled，兼容能力必须验证 | 2,048 | 每个新候选最多 1 次，最多 3 个候选 |
| SEAM_REVIEW | disabled | 2,048 | 每个已变接缝最多 1 次；重做必须有实际版本变化 |

- 作者调用输出池最多 69,632 token；工具决策另有最多 8,192 输出池。**不能再把 69,632 宣传成所有模型调用的整幕总上限。** 输入、视觉和接缝同样有费用并进入实际总账。
- 首次调用截断/空正文，没有有效草稿：不渲染残片，不再原样 low 重采样；若允许且预算足够，直接使用最后一次 recovery 槽，跳过中间 patch 槽；recovery 仍失败就停。
- patch 截断：不应用；耗用这次作者尝试，允许剩余最后一槽，不能借 JSON 修复另开隐藏请求。
- 资源决策达到 4 次后，若核心上下文已齐则转 AUTHOR；否则明确停止，不额外循环补资源。
- 到账本未明确、实际超额、取消、input/model changed、墙钟耗尽、修复槽用完：停止新增付费请求。
- 已全部通过，不为“更漂亮”继续生成；连续同 sourceHash 或相同补丁 NO_CHANGE 两次内终止，不能循环耗费。
- 本地 check/preview/render 次数也设有限计数和墙钟；同 hash 可复用，不靠多次抽样碰运气。
- max-wall-seconds 沿用当前部署值作为每幕安全上限；整片不直接套单幕 1800 秒，整片通过目标幕数、每幕上限、总授权与取消共同约束。

### 思考档位的用户语义

- 新界面增加「自动」选项：对应 AUTO（low 起步，必要时 high），不能把它标成固定 low。
- 现有显式 low/high/max 仍分别对应 FIXED_LOW/HIGH/MAX，不静默覆盖作者选择；上表作者槽的输出上限仍生效。
- 资源决策是独立轻量调用，若固定档位的界面含义要求所有文本请求同档，应统一沿用并在测试覆盖；首版 UI 明确「画面编写档位」，资源决策 low 单独计量展示。
- AUTO 不启用 max。固定 max 在有限输出预算下可能截断，必须真实报告，不擅自扩大 max_tokens。
- 新建运行无选择用 AUTO；已有明确保存/请求携带的 high 等不被迁移成 AUTO。当前页面只是 ref('high')，接入时去掉硬编码覆盖。
- 如控制台实验表明 low 降低通过率，调整部署策略并记录证据，不通过删掉检查来制造省钱结果。

### 旧配置迁移与上限优先级

新参数集中在 `creator.template.animation`，按职责设置 author/repair/resource/vision 输出上限、调用槽数、max-input-tokens、worker/lease 等；默认值以本节和第 4/10 节为准。应用启动时校验正数、合法思考档位及心跳短于租约；不要用无效值静默代表无限制。

- 原 `creator.template.agent.max-tokens=256000` 是累计输入加输出，既不是单次 max_tokens，也不是单幕输出池。新链路不直接复用这个含义：动画增加 `max-total-tokens-per-scene`，未配置时继承该旧值，明确统计本幕所有物理调用的输入加输出（包括命中缓存和本幕视觉），共享接缝计入运行总账并单独受调用槽约束。达到它是独立停止条件，不悄悄提高或删除；如验收显示完整历史使其过早耗尽，再由部署配置显式调整。
- 发请求前，输入保守估计加本次输出上限也须满足剩余累计 token 限额；否则返回 TOKEN_BUDGET_EXCEEDED，不临时压缩 max_tokens 导致不可预测截断。累计限额、单次上下文窗口、作者输出池、费用和墙钟都分别检查，不能相互替代。
- 原 max-rounds=5 不再控制新链路的工具循环；新链路按本节明确槽数控制。旧路径仍保留旧语义，不全局改写 CreationAgentJournal 的预算算法。
- 每幕 max-cost-cny、max-wall-seconds 默认继承已有部署配置；显式新动画配置可覆盖部署默认，但不能突破用户任务余额或本次 run 授权。作者已有自定义配置的迁移规则必须在配置测试中覆盖。
- `maxAdditionalCostCny` 必须为正数且不超过当前已授权可用余额；缺失时返回参数错误，不自动使用示例金额或整份任务余额。使用现有报价/确认结果填入，不额外增加一套授权表单。

## 9. 费用预留、结算与统计去重

### 9.1 唯一记账来源

新动画路径以 animation_call 为费用事实；旧媒体链路继续使用 creator_creation_cost_entry；历史 TEMPLATE run/LOOP 模板费用保留。

任务已占用金额必须为：

```text
旧媒体账本的已知 + 预留 + 未知
+ 历史动画费用（只统计旧来源）
+ 新 animation_call 的 SETTLED 实际 + RESERVED/SENT 预留 + UNKNOWN 未知占用
```

不得再加新 TEMPLATE_VIDEO run.cost_cny 和新模板.llm_cost_cny；这些只是派生展示。模板新增 accountingSource 或等价标记，默认 LEGACY，新值 ANIMATION_CALL，明确排除条件，不能靠日期猜数据来源。

更新 CreationRuntimeMapper.templateCost、预算 snapshot、额度下调校验、媒体 reserve 容量检查、按幕费用接口。不能只改页面数字而遗漏另一条付费入口的预算判断。

### 9.2 原子预留

- 和现有媒体账本使用同一任务工作区行作为短事务锁，避免两个视频操作或媒体调用同时花掉一份剩余额度。
- 用冻结模型价表、汇率/币种、峰值或配置上界、输入 token 保守上界、max_tokens 计算 reservation。
- 输入预留按全部 cache miss 计，不预期未来一定命中；实际结算再按供应商 hit/miss 拆分。
- 输入包含全部历史、system、协议/schema 包装与视觉图片成本。不能只按本幕新文本估算。
- 能取得与实际模型匹配的 tokenizer 时使用现有 TokenCounter 并验证协议开销；不匹配时使用明确保守计量策略。无法给出可靠预留时阻断为 PRICING_OR_TOKEN_BOUND_UNAVAILABLE，不填零继续。
- 不能硬编码本次网页价格当永久费率。配置须区分模型/供应商、cache hit/miss、output、币种与生效版本；沿用现有计价设施并补齐缺项。
- 预算按实际授权的任务余额、run.maxAdditionalCostCny、本幕限制取最小值。候选运行参数不能自动抬高用户已授权金额。
- 金额是本地按冻结价格估算，和供应商最终账单可能有差异；除非价表和计量上界已核准，不宣传为供应商扣费绝对硬封顶。

### 9.3 调用生命周期

```text
检查条件 -> 短事务创建 RESERVED -> 提交 SENT 标记 -> 外发一次
  -> 有可信 usage：SETTLED（即使产物无效/截断也记账）
  -> 明确从未发送：RELEASED
  -> 已发送但超时/断连/响应不可确认：UNKNOWN，保留占用并停止后续付费
```

- 本地取消/客户端超时不是免费证据；不能释放已 SENT 预留后重发。
- 供应商明确拒绝且可验证无消耗时才能按现有规则释放/零结算；不一概把 429/5xx/SDK 异常算 0。
- usage 缺失是 unknown；缓存明细缺失而 input/output 已知时，可以按未命中价保守估算并标记 estimated，不伪造 cacheHit=0 为真实数据。
- reasoningTokens 缺失时 visibleTokens=null，不能拿 content.length/4 当事实；completion 已知仍可计输出费用。
- 结算金额超出预留仍按真实记录，标记并停止新增调用，不把金额截成授权值。
- llm_api_call_log 记录可观测数据并关联 callId；它不是另一份费用累加来源。调用解析失败和工具失败也要显示真实 usage。
- 视觉审片、接缝审片、恢复调用全部走同一入口，禁止借 VisionReviewer 的直接 HTTP 绕预留。
- COMMON/共享费用单独显示，不伪造 sceneId、不按每幕重复分摊。整片费用=各幕+共享+遗留明确归属项。

## 10. 上下文长度与缓存

用户要求的是同一逻辑会话，不是无限重发到超过上下文窗口。

- 默认始终追加完整历史；缓存命中作为观测项，不作为完成指标，不为了命中率加入无关旧文件。
- 建议动画 maxInputTokens 初值 131,072；实际还需满足模型窗口−本次最大输出−协议安全余量，以及全局 guard，取其中最小值。
- 接近有效上限的 80% 时，只在当前动作已完成、没有悬挂响应的安全边界建立确定性 context checkpoint。不能在已预留/发送的请求中换历史。
- 不调用额外模型做压缩。依据持久状态构造：整片目标与视觉规范、当前输入快照、每幕正式版本目录、已加载核心技能、尚未解决的问题、当前幕与邻幕最新完整源码。
- 老幕完整源码仍在 revision 表；读取后追加真实内容。不允许摘要取代待修改代码。
- 业务 sessionId 不变，contextEpoch 增加，原始历史不删；明确记录 CONTEXT_CHECKPOINT，使缓存下降可解释。
- 若单个必需源码+上下文已超上限，报告 CONTEXT_LIMIT，不能截断代码或关 guard。上下文整理不能成为每幕重置的借口。
- 当前 live 配置/价格/剩余预算都在新增尾消息，不修改 system。变更 effort/模型可能影响缓存，不保证供方实现下百分百命中。

## 11. HTTP API、前端与旧入口兼容

### 11.1 新增运行接口

前缀沿用 `/api/creator/tasks/{taskId}/creation`。

```http
POST /storyboards/{boardId}/animation-runs
Idempotency-Key: <一次用户点击生成的稳定 key>
```

```json
{
  "expectedStoryboardRevision": 7,
  "mode": "FILL_MISSING",
  "sceneIds": ["scene-01", "scene-02"],
  "effortPolicy": "AUTO",
  "maxAdditionalCostCny": "1.50"
}
```

`1.50` 只是请求格式示例，不能作为开发验收授权或默认花费。mode 取 FILL_MISSING / REGENERATE / REPAIR；首版 REPAIR 只接受一个 sceneId，并增加目标 baseRevisionId 与非空 changeRequest（作者具体修改要求），不设计含糊的多幕共用基准版本。

- sceneIds 无论客户端顺序如何，都按服务端冻结分镜顺序处理；去重、归属验证、过滤不可替换原声/自有视频必须在受理前明确返回。
- FILL_MISSING 只生成真正缺失且适合代码动画的幕；已有可用模板不重新收费。
- REGENERATE 明确绕过当前输入的产物复用，但保留旧版本与历史，不清空 session。
- REPAIR 必须找到基准版本；不能把未知版本默默当从零生成。
- 创建后返回 202 `{runId, sessionId, status, pollUrl}`。同 key 同内容返回同 run，即便它已结束。
- GET `/animation-runs/{runId}` 返回持久状态、各幕结果、当前阶段、预算与未知费用、可操作状态；不直接暴露全部原文会话。
- GET `/storyboards/{boardId}/animation-runs/active` 用于刷新恢复。
- POST `/animation-runs/{runId}:cancel` 幂等取消，阻止下个付费步骤；在飞请求按未知/迟到结算规则处理。
- POST `/animation-runs/{runId}:resume` 仅恢复未发/纯本地步骤、仍 PENDING 的幕；不自动重试 FAILED 幕、不重置预算。费用未知或输入变更不可直接恢复。
- 重做 FAILED 幕由新显式请求授权，沿用同 session，不把「继续未完成」和「再次付费重试失败」混淆。

### 11.2 幂等与错误

- `409`：SESSION_BUSY、IDEMPOTENCY_CONFLICT、INPUT_CHANGED、MODEL_CHANGED、VERSION_CONFLICT。
- `422`：预算不足、上下文不支持、参数/源码问题；返回稳定 code 与可读 reason。
- `503`：侧车不可用等基础设施问题；不触发重新生成代码。
- 超时之后页面 GET 原 run，不自动重新 POST。request key 存在组件/任务恢复状态，不每次重渲染随机生成。
- 输入变更、任务切换后，旧 Promise/轮询结果不能覆盖新任务 UI。

### 11.3 兼容现有接口

- 现有 scene-templates 同步生成与 scenes/:rerender 的 GENERATE 路径必须收口到同一运行引擎，不能保留旁路付费循环。
- 新前端只使用异步接口；旧同步入口作为兼容适配：正常完成仍返回原 Result，必须接受/透传 Idempotency-Key。
- 旧请求没有新增金额字段时，仅可按原入口已经核验的费用授权范围与每幕部署费用上限构造 run 额度，取其中较小值；无法从现有持久状态证明授权就返回 BUDGET_AUTHORIZATION_REQUIRED，不因兼容旧接口自动授权。新 API 仍要求显式 maxAdditionalCostCny。
- 旧请求无 key 时服务端生成 key 并回显；执行中重复同幕请求通过 session 活动 run 返回冲突与 runId，不能新增调用。无 key 的失败后重复请求无法证明同一点击，不宣称全程幂等。
- 兼容入口默认最多等待 25 秒：完成返回原 HTTP 200 Result；仍运行返回 HTTP 202，沿用现有外层响应封装，data 为 `{code:"RUN_IN_PROGRESS",runId,sessionId,status,pollUrl}`，并回显 Idempotency-Key。调用方必须按 HTTP 状态/data.code 分流查询，不把 202 当成已生成的模板，也不抛成可自动重试的泛化失败；更新全部仓库内调用方和契约测试。该兼容扩展须在交付说明中明确，不静默改变原 200 成功结构。
- REUSE 重渲保持「读取冻结代码，不生成代码」语义，任何新增视觉模型调用仍记新调用账；重新生成才进入 author 阶段。
- confirm/disable/enable 接口及用户确认门禁保留。更新 session 可见绑定状态，避免历史以为已停用版本仍有效。
- 当前页面对 qualityPassed 且 visionPassed 的特定 WARNING 有自动确认逻辑。实施时核对原始限定条件并保留其既有产品行为，不扩大适用范围；新 Agent 无 confirm 工具，不能自行绕过其余 WARNING 的作者确认。

### 11.4 前端交互

- 保留原「补齐画面」「单幕重新生成」「重渲」入口，不新增长表单。
- 批量补齐一次提交目标列表，服务端推进；刷新/关页不丢进度，不靠浏览器 for 循环维持任务。
- 展示当前第几幕、正在做什么、已产出版本、通过/待确认/失败/待核实费用；不要按时间虚构进度。
- 同视频运行期间相冲突按钮禁用，可查看旧产物和取消；不同任务不共用 busy 状态。
- 费用区分已知估算、预留、未知；显示实际推理 token 与缓存用量时，缺失显示未返回。
- 默认不向创作者展示工具协议/HTML 术语细节；开发调试页可展开诊断。
- 修改画面后沿用现有「重新查看制作范围」与预算报价失效规则，不跳过成片试映。

## 12. 代码落点与实现顺序

建议新类放在 `creator/creation/template/animation/`，不要因文件数量追求拆分，职责如下。

| 职责 | 建议类/改造点 |
| --- | --- |
| 异步受理、幂等、持久状态、取消恢复 | AnimationRunService / Controller，复用 agent_run/step |
| 消息追加、lease、上下文整理 | AnimationSessionService / Mapper |
| 有限阶段编排 | AnimationOrchestrator，替换动画路径旧 SceneTemplateAgent 循环 |
| 单次模型调用与完整 usage | AnimationModelClient，复用 RuntimeTextModelClient 配置解析 |
| 预留/结算/未知 | AnimationCallLedger，接入 CreationRuntimeService 的同一任务预算锁 |
| 工具白名单与参数校验 | AnimationToolExecutor + 小型 typed 参数 DTO |
| 草稿版本与原子 patch | AnimationRevisionService |
| 固定本地技能和组件 | AnimationResourceCatalog |
| check/preview/render | 拆分复用 TemplateRenderClient、SceneTemplateService、renderers/html |
| 帧与视觉检查 | 扩展 VisionReviewer，经统一调用账本，不重复 HTTP 计费实现 |
| 可绑定模板与整片衔接 | 保留 TemplateRegistry/Selector/ArtifactVerifier 的正式状态规则 |
| UI | creationProduction.ts、AutomaticProductionPanel.vue、必要的场景编辑组件 |

实施顺序是依赖顺序，不要求每阶段都向作者重新审批：

1. 先完成单次客户端、usage/callId、物理请求计数测试，证明没有隐藏重试。
2. 新表/Mapper/预算聚合与幂等；会话消息、源代码版本、patch 原子性、恢复边界。
3. 侧车 check/preview 分离，完整 findings、事件采样与最终视频取证。
4. 固定本地 skill 与 3 个组件，验证其运行兼容性。
5. 接通有限编排器：同片逐幕、同会话修复、接缝检查与候选选择。
6. API/前端异步恢复、取消、重渲/确认兼容、老费用不重复计算。
7. 隔离环境完整验收，最后在明确费用额度内做真实模型对照。

不修改通用助手、故事板生成、知识检索等调用默认策略。必须修改共享方法时增加显式动画入口/参数，证明旧路径行为没有被顺带改变。

## 13. 必须覆盖的验证，不允许只写 mock 即交付

### 13.1 模型请求与费用

- 通过本地可计数 HTTP stub 捕获真实请求体：多幕历史包含上一幕实际代码；固定前缀不被重写；max_tokens/effort 正确；每次 callOnce 物理请求=1。
- 响应分别模拟正常、length、空正文、非法 JSON、429、5xx、发送后断连、usage 缺失、reasoning 缺失、缓存明细缺失。
- 断连没有重发；截断没有工具写入；失败调用有账；unknown 阻止后续付费。
- 并发两个预留/媒体与动画同时预留：不能同时占用同一份余额。
- 新费用、旧 TEMPLATE 费用、LOOP 模板、视觉调用和共享接缝的总数能人工重算，页面与任务余额一致。
- 结算重复、响应迟到、服务重启，不重复计费、不清零累计额度。

### 13.2 MySQL 实际持久化

- 在本轮独立临时 schema 运行统一 SQL，两遍幂等；验证旧表补列和已有模板可读。
- 真实事务并发测试 session 唯一写入、消息 seq、请求唯一键、版本 CAS 与账本预留。
- 在 RESERVED、SENT、assistant已存/工具未执行、patch已存/结果未追加、视频已存/模板未完成等边界注入中断，验证恢复。
- 所有测试数据、库与连接清理；不改作者正式数据。

### 13.3 本地真实渲染

- 首版 3 个组件及一个 3 幕样例，在固定侧车镜像/独立测试实例中实际 check、preview、render、ffprobe。
- 测试中文长标签、字体加载、安全区、首帧/末帧、不同实际支持画幅；不只验证英文短词。
- 同一时间重复 seek 得到相同元素状态/可解释的像素结果；不使用无种子随机、Date.now、setTimeout 驱动动画。
- 对比 preview 与最终 MP4 同一 frameIndex 的画面，验证没有重复 wrapper、时间漂移与抽帧偏移。
- 故意放入裁切/低对比度/过短停留/无 timeline/外部资源/错误 GSAP API，验证对应诊断和阻断边界。
- warning 被保留但不一刀切阻断；无样本/未执行检查不能当通过。
- 相邻幕接缝采样真实包含两侧；修前一幕结尾使对应接缝失效并重新取证。

### 13.4 浏览器实际行为

- 从现有控制台点击补齐画面：只创建一个 run，同 session 逐幕，阶段与结果更新。
- 生成中刷新、新标签页重复点击、切换任务、取消后再进入：不能重复调用、串 UI 或丢已有版本。
- 手动修一幕，仍是原 session；旧好版本保留，新失败版不覆盖绑定。
- 待确认/未审片不能自动显示成通过；预算不足、费用未知、上下文整理、输入变更有明确可操作状态。
- 单幕重渲 REUSE 不生成代码；GENERATE 使用同引擎。
- 桌面与窄屏、空状态与长诊断信息可读，按钮不会被生成中状态永久锁住。
- 前端不运行 npm run type-check / vue-tsc；按项目约定使用页面与布局验证，不能拿命令成功代替行为。

### 13.5 真实模型 A/B 验收

先提交可执行用例和费用预估，取得明确测试总预算后再执行。不要为了对照自动重新跑一次昂贵旧流程；可用能够核实逐请求 usage 的历史基线。

建议最小样本是一条 3 幕完整视频，再加一次对中间幕的定向修改。覆盖：

1. 机制流程：同一个编号/对象从第一幕贯穿第三幕。
2. 中文长标签与状态变化：检查遮挡、旁白同步和信息停留。
3. 修改中间幕局部布局：其他幕源码、颜色和已通过动作保持不变。

记录每条物理调用的输入、命中、思考、正文、finish_reason、耗时、费用；比较每个通过成片的总成本，不比较单次便宜程度。

内容验收明确看：机制是否正确、跨幕主体与语义是否一致、旁白对应是否清楚、是否仍像机械堆卡片、定向修改是否引入无关变化。小样本结果不能宣称统计显著，也不能把缓存达到某个百分比作为唯一通过条件。

### 可采用的本地命令起点

```powershell
# 后端：先定位 Maven 可执行文件与项目现有构建习惯
mvn -f backend/pom.xml -DskipTests compile
mvn -f backend/pom.xml -Dtest=实际新增及受影响的测试类 test

# 现有侧车纯函数回归
npm --prefix renderers/html test

# 补充本轮新增的 patch/采样/报告转换测试与真实侧车验收
# 后两者不能用上面的纯函数通过代替
git diff --check
```

这些是实施阶段命令建议，不代表本文编写阶段已经执行。真实浏览器、MySQL、渲染与付费模型须分别报告证据、失败、跳过和未验证范围。

## 14. 完成定义与明确的禁止捷径

只有以下条件一起成立，才能称为开发完成：

- 整片 3 幕与一次修改使用同 session，持久历史可证明实际代码被回传。
- 改场景、重试、服务重启不丢版本、不重复付费、不悄悄恢复为独立单轮。
- 每次模型外发都能映射一个 callId；费用预留/结算/未知处理真实生效。
- skill 按需读且版本固定；组件确实由内部 Agent 可发现、读取和使用。
- Agent 收到时间/元素/定位完整的检查反馈，并据此成功执行局部 patch。
- 预览/渲染真实发生，输出经过现有产物验证；视觉检查的实际范围如实报告。
- 当前页面、覆盖度、重渲、确认、整片编译继续工作，已有素材与原声不被替换。
- 无未清理的测试库、临时容器、浏览器/前端服务或模型未知费用被掩盖。

如果付费验收尚未授权，可报告「实现与隔离验证完成，真实模型质量/费用验收未执行」，不能报整条能力验收通过。

禁止：无上限 history；每幕悄悄清历史；只存代码摘要；只降低 thinking 然后宣布解决；截断正文照常渲染；异常自动换模型/协议/关闭思考；绕授权做视觉调用；拿 mock 数值宣称实际省钱；为展示高缓存重发无关大文件；直接拷贝上游整包 skill；Agent 自己确认 WARNING；用最新失败版本覆盖旧合格版本；升级依赖或部署正式服务而不说明。

## 15. 上游依据与证据边界

本次于 2026-11-11 检索；下面固定 ref 的源码可复查，主干/CI 状态之后可能变化。

- HyperFrames skill：[v0.8.221 主入口](https://github.com/heygen-com/hyperframes/blob/v0.8.221/skills/hyperframes/SKILL.md)、[讲解](https://github.com/heygen-com/hyperframes/blob/v0.8.221/skills/hyperframes/references/types/explainer.md)、[动效](https://github.com/heygen-com/hyperframes/blob/v0.8.221/skills/hyperframes/references/motion.md)、[审片](https://github.com/heygen-com/hyperframes/blob/v0.8.221/skills/hyperframes/references/review.md)。
- HyperFrames 真实浏览器测试源码：[checkSweep.chromium.test.ts](https://github.com/heygen-com/hyperframes/blob/v0.8.221/packages/cli/src/utils/checkSweep.chromium.test.ts)。有实际 Chromium 检查，也有环境缺失时 skip；文件存在不代表本地已执行。
- 上游某轮 [CI](https://github.com/heygen-com/hyperframes/actions/runs/42966996697) 与 [Windows 渲染验证](https://github.com/heygen-com/hyperframes/actions/runs/42966996580) 通过；前者部分 skill 相关 job 为 skipped，不能宣称所有 skill 都在该轮测试通过。
- 组件源代码：[code-diff](https://github.com/heygen-com/hyperframes/blob/v0.8.221/registry/blocks/code-diff/code-diff.html)，包含 CDN 与 height tween，需要适配。
- GSAP [timeline skill](https://github.com/greensock/gsap-skills/blob/aed9cfd3277740755f6bfc1155c7aa645403b760/skills/gsap-timeline/SKILL.md)、[issue #21](https://github.com/greensock/gsap-skills/issues/21)、[待合并修复 #19](https://github.com/greensock/gsap-skills/pull/19)。本地复现的事实见第 1 节，不把 PR 自述当成已修复。
- [Remotion skills](https://github.com/remotion-dev/skills) 作为研究材料；当前技术栈不采用其运行时。不要只因上游活跃就认定适合现有架构。
- [Playwright MCP CI](https://github.com/microsoft/playwright-mcp/actions/runs/42858710868) 抽查到 Windows 测试失败，其他多个平台通过；未诊断该失败根因，首版不引入。
- DeepSeek [Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/)、[缓存规则](https://api-docs.deepseek.com/guides/kv_cache/)。正式实施时核对实际模型能力，但不能把文档更新变成未经授权的供应商调用或依赖升级。

## 16. 可直接发给开发 AI 的启动指令

> 请在 E:\linkAgent\linkAgent 实施本文件的整片动画 Agent 改造。先读取 AGENTS.md、skills/develop-process/SKILL.md、本文件和当前工作区差异，核对文中代码事实；保留作者已有修改。本轮只改代码动画链路，不改故事板业务、AI 视频供应商、发布门禁或账号体系。
>
> 按第 12 节依赖顺序推进，完整实现持久会话、单次调用、费用账本、代码版本/局部补丁、固定本地技能组件、真实预览诊断、异步运行与现有页面接入。不要只做演示或只改提示词。单次模型调用不能藏重试；同片各幕必须沿用同 session；未知远程结果不得自动重发。
>
> 本文件中的类名/新接口是拟定设计，不要误认为已经存在。遇到当前代码与文档冲突、预算估算无法保证、真实测试失败或需要扩大范围，及时说明具体影响；本方案内的普通实现选择自行完成，不反复询问。不要运行前端 type-check，不改 Node 版本，不重置工作区，不操作作者无关服务和数据。
>
> 先完成所有不需要付费的实现与真实本地验收。真实模型调用前，给出准备执行的具体场景、调用上限和预计最高费用，等待明确总预算；不要把本文示例金额当授权。未完成付费验收就准确报告未验证，不宣称成片质量或节省比例已证明。
>
> 交付时逐项报告完成定义、实际验证命令/结果、未验证部分、部署是否执行；只补工作日志，不另建成套功能文档。
