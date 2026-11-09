# 视频模板通道与 Agent 化 —— 待开发清单

> 状态：分支 `feature/production-system`，文档基线提交 `ef8fa56`。
> P0（模板接整片、侧车可靠性、质量门与入口）、P1（模板 Agent、故事板 Agent、修订校验、发布前自检）、
> P2（风格覆盖、场景级重渲与按幕费用）均已实现。Agent 默认开启，固定循环与一次性生成保留为部署开关。
> 本文档用于交接：已完成的部分有哪些、为什么这么做、每一步的验收标准与已知坑。
>
> 2026-11-04 审查修复：质量门/审片未执行或解析失败一律落「未检查」，不再当作通过；
> 单幕重渲只认当前故事板修订；崩溃留下的 `GENERATING` 超过 20 分钟自动恢复；
> 新增失败运行的原地续跑接口；故事板调用上限调到 50，覆盖 180 秒 + 每幕一次重写。

---

## 0. 一句话现状

整片制作链路（配音 → 故事板 → 渲染 → 质量门 → 发布包）已经能跑通；
**画面已能按幕从「PIL 文字卡」换成「模型写代码渲染」，并真正接进整片**：
模板先冻结成带状态的版本记录，再在编译期投影成 `VIDEO_CLIP` 场景，停用即恢复原场景。

生成环节已从「固定重写循环」升级为 **Agent**：
模板 Agent 自己决定读契约、渲染、结束，后端强制轮次/token/费用/墙钟上限，按规则选版本；
故事板 Agent 先出大纲、再逐幕写、最后整片检查，逐幕落库可续跑。
风格在「自由发挥 + 5 个预设 + 自定义补充」之外，新增强调色、圆角、网格强度三项可视化覆盖与实时预览。
「只重渲第 N 幕」支持复用、按冻结 HTML 重渲、重新生成三种模式，并按幕记账。

---

### 2026-11-05 修正：画面为什么没进成片

实测整片仍是文字卡。查库：当前故事板 `661ebe51`（rev 15）没有任何可用模板，
20 条模板全部挂在 rev 7/10/12 的旧故事板上。根因是绑定条件要求
`b.revision = t.storyboard_revision`，而每次保存/重生成都会产生新的 storyboard_id 与修订号，
「改一个字」就让整片动画作废。另外生成是逐幕手动的，没有任何「整片补齐」入口。

已改：
- **按内容绑定**：同一任务内取全部可接入模板，逐幕比对标题/正文/时长/逐句时间码；
  没改的幕继续用，改过的幕才回落。风格换过不接入（旧皮肤会误导）。
- **覆盖度接口** `GET /storyboards/{id}/scene-templates:coverage`；
  控制台「本片画面」显示 `x/y 幕使用 AI 动画`，一键补齐缺失幕（串行，自动确认已检查的警告版本）。
- **画面变化必须重新估算**：投影进入 renderContentHash，补齐后控制台自动重新取制作范围。
- 提示词限制 gsap 调用面（只允许 to/from/fromTo/set），实测 `tl.setText is not a function`
  会白跑三轮。

### 2026-11-05 增量渲染：改一幕不重编整片

- 渲染器逐幕编码 mp4 片段并按内容寻址缓存（渲染器版本 + 字体 + 画幅帧率 + 场景 JSON +
  字幕样式 + 上一幕的键），未变片段直接复用，最后 concat 后统一混音。
- 缓存目录 `--segment-cache`（默认 `/var/lib/linkagent-media-work/creation/_segments`），
  4GB 上限，从最旧淘汰。清单新增 `segments.total / segments.reused`。
- 失效规则：改一幕会连带下一幕（6 帧交叉淡化依赖上一幕最后一帧）；时间线变化会让后续片段失效
  （场景用绝对帧号渲染字幕）。这是正确性取舍。
- 单幕视频重渲仍走 `scenes/{id}:rerender`（REUSE/AUTO/REBUILD/REGENERATE）；配音接口本身支持
  `sceneIds` 子集，但没有单独的「重配这一幕」界面入口。

### 2026-11-09 思考下的结构化输出（提交 d8531c3）

DeepSeek 官方：思考模式下 `tool_choice` 只接受 `none` / `auto`，`required` 与指定函数返回 400。
原因是思考 + 工具是「一轮多步子请求」，最后一步必须能产出正文才收尾，强制函数会让这一轮无法结束。

质量优先的三层保证（全部在 `LLMService.chatStructuredStrictWithUsage`）：

1. **提示词硬约束**：思考时在 system 末尾追加「推理结束后必须调用 return_structured_result」，
   放在其它格式说明之后，优先级最高。
2. **纠错重试**：失败时把具体错误（没有函数调用 / 参数不符 schema）作为一条 user 消息追加，
   带着证据重试，而不是重发原提示。
3. **末轮降级**：第 3 次改为关思考 + 指定函数（此时服务端强约束可用）；再失败才回 json_object。

模板 Agent 默认开关已改回 `TEMPLATE_AGENT_ENABLED=true`。
实测 scene4_ack_loss：Agent 思考 1 轮完成（READ_CONTRACT→RENDER→FINISH，162 秒），
无任何「严格结构化失败」日志，质量门与审片双通过，模板 ACCEPTED 并绑定。
单次 RENDER 的 completion 达 2.6 万 token（含推理），说明思考模式下不能自设 max_tokens。

### 2026-11-09 单幕 token 预算开放到设置页（提交 d3f451b）

设置 → 运行期开关 → 数值：滑块 10k–1M、步长 10k、默认 256k。

- 键：`creator.template.agent.max-tokens`（RuntimeSettingKey 白名单，PUT /api/settings/values/{key}）
- 读取顺序：DB 覆盖值 → application.yml / 环境变量 → 内置默认 256000
- `SceneTemplateAgent` 每次生成读一次，改完立即生效，不用重启
- min/max/step/unit 由服务端下发（`dynamicNumbers`），前端不写死范围
- 越界或非整数返回 400
- 注意：这个 256k 与 `SUMMARY_MEMORY_TRIGGER_TOKEN_THRESHOLD`（上下文压缩阈值，同为 256k）
  是两个完全不同的预算，别混

实测：设为 300000 后生成一幕，`creator_creation_agent_run.budget_json` 记录 maxTokens=300000，
该次用满 5 轮 / 16.7 万 token（旧 6 万预算会在第 2 轮 BUDGET_EXCEEDED 退出）。

## 1. 架构总览

```
简报 + 素材
   │
   ├─ 故事板生成（StoryboardAgent：大纲 → 逐幕 → 整片检查）
   │      │  ├─ 大纲：幕数/顺序/时长/声音方案，时长由代码按帧对齐
   │      │  ├─ 逐幕：只写这一幕，草稿落库，进程中断可跳过已完成幕
   │      │  └─ 整片检查：阻塞问题定向修幕，语音/视频缺失记为「待准备」
   │
   ├─ 事实闸门 FactGuard（简报/素材里的数字与专名 → allowlist；模型写的旁白/标题/正文受检）
   │
   ├─ 时间码契约 TemplateContractService（逐句 startMs/endMs、tokens、安全区、风格）
   │
   ├─ 模板生成 SceneTemplateAgent（模型自主决定读契约 / 渲染 / 结束）
   │      │  ├─ 四维预算：轮次、token、费用、墙钟；超限带着已有合格版本退出
   │      │  ├─ 静态检查（禁外链/联网/iframe/@import）
   │      │  ├─ 侧车 node-render：hyperframes check（布局/对比度/动效）→ 渲染 → 抽 3 帧
   │      │  ├─ 单幕质量门（复用 quality.py：死镜头/解码/开场，跳过字幕规则）
   │      │  ├─ 视觉审片 VisionReviewer（看帧，判遮挡/字号/过空/看不懂）→ 结论回灌决策
   │      │  ├─ ffprobe 量编码/画幅/帧率/帧数 → 登记素材 + 模板版本（ACCEPTED/WARNING/未检查）
   │      │  └─ 版本选择：按「检查通过 > 问题少 > 更早」的规则，不听模型偏好
   │      └─ 投影：编译期把可接入的那一幕换成 VIDEO_CLIP，停用即恢复原场景
   │
   ├─ 主渲染器 renderer/（Python + PIL）：拼接、字幕、混音、整片编码
   │      └─ 质量门 quality.py → manifest.quality → run.quality_json → 执行视图
   │
   └─ 发布包 + 费用台账
```

**关键分工**：模板只负责「画面」，字幕与音轨永远由主渲染器负责。这是为了让模板可以替换而不牵动时间轴。

---

## 2. 已完成（按提交）

| 提交 | 内容 |
|---|---|
| `78a54ed` | 成片质量门 `quality.py`：字幕可读性、死镜头（网格峰值差异，不用全帧平均） |
| `c671967` / `c0d6f48` | 字幕字号从简报解耦到工作区（渲染设置），控制台右栏可改 |
| `9b8a993` / `76b1a7f` | OSS 代理自动探测 → 直连优先；端点默认切传输加速域名 |
| `c562b95` / `413e660` | 事实闸门：白名单只认简报+素材，旁白同样受检 |
| `42d9484` | 质量门接入流水线：渲染后判定、写入 `run.quality_json`、执行视图展示 |
| `9323919` | 模板渲染侧车（node-render）+ 单幕生成接口 |
| `d985c83` | 模板视觉升级：kit.css 设计系统 + 骨架 + 检查门 |
| `62f5a52` | 风格预设（5 套）+ 自定义补充，存工作区 |
| `18a551d` | 默认改为「自由发挥」，结构只保可读性底线 |
| `c0336d7` | 多模态审片：渲染后抽帧 → 模型看 → 意见回灌 |
| 本轮 | **模板版本落库**：`creator_creation_template`（7 种状态 + 确认位），一次生成一行，失败也留痕 |
| 本轮 | **产物先量后用**：ffprobe 校验编码/画幅/帧率/帧数/时长，再登记成 `VIDEO_CLIP` 素材（`generated.kind=SCENE_TEMPLATE`） |
| 本轮 | **编译期投影**：`TemplateProjector` 挂在 `StoryboardCompiler` 上，估算/授权/渲染读同一份投影结果 |
| 本轮 | **解绑即恢复**：停用只改状态，不写回故事板；实测解绑后工程摘要回到基线的同一个值 |
| 本轮 | **单幕质量门**：复用 `quality.py` 的死镜头/解码/开场规则（跳过字幕规则），与审片一起决定 ACCEPTED / WARNING / 未检查 |
| 本轮 | **侧车 fail-closed**：检查报告解析不出即失败、三段独立 deadline 并杀进程组、队列上限、静态二次扫描、`--strict` 渲染 |
| 本轮 | **运行时断网**：侧车只挂 `internal` 网络，实测容器内无默认路由、DNS 与 HTTP 全部失败 |
| 本轮 | **模板 Agent**：`read_contract / render_scene / finish` 三工具，四维预算，规则选版，固定循环兜底 |
| 本轮 | **Agent 账本**：`creator_creation_agent_run` + `creator_creation_agent_step`，逐步记录工具、用量、结论 |
| 本轮 | **故事板 Agent**：大纲 → 逐幕 → 整片检查；`creator_creation_storyboard_draft` 落库续跑；逐次计费 |
| 本轮 | **修订结构化校验**：固定写法优先，模型兜底，schema + 场景存在性 + 时长范围，失败最多重写两次 |
| 本轮 | **发布前自检**：必填字段、证据存在性、数字可追溯；不通过带错误重写，三次仍不过不保存 |
| 本轮 | **文稿草稿自检**：空稿/Markdown/占位符/AI 开场白拦截，重复句与结尾口吻提示 |
| 本轮 | **风格覆盖**：强调色/圆角/网格强度，实时预览，参与缓存键，改风格即让旧模板失效 |
| 本轮 | **场景级重渲**：REUSE / REBUILD（按冻结 HTML 重渲）/ REGENERATE，按幕汇总费用与版本数 |

---

## 3. 关键文件索引

| 文件 | 职责 |
|---|---|
| `backend/.../creation/template/SceneTemplateService.java` | 单幕模板生成主流程（提示词、循环、检查、审片、上传） |
| `backend/.../creation/template/VisualStyles.java` | 风格注册表（free + 5 预设：变量 + 风格指令） |
| `backend/.../creation/template/VisionReviewer.java` | 多模态审片客户端 |
| `backend/.../creation/template/TemplateRenderClient.java` | 侧车客户端（写任务目录、调用 /render、取帧、清理） |
| `backend/.../creation/template/TemplateContractService.java` | 时间码契约 + 事实白名单 |
| `backend/.../creation/template/FactGuard.java` | 事实闸门（数字归一、弱数字跳过、标识符豁免） |
| `backend/.../creation/template/TemplateContractController.java` | 契约/事实/单幕模板接口 |
| `backend/.../creation/execution/ExecutionService.java` | 执行视图（含 qualityPassed / quality[]） |
| `backend/.../creation/service/CreationRuntimeService.java` | 工作区（字号、风格、预算、质量落库） |
| `renderer-node/server.mjs` | 侧车：/health、/render（check → 编码 → 抽帧） |
| `renderer-node/vendor/kit.css` | 设计系统（全部变量化） |
| `backend/.../creation/template/TemplateRegistry.java` | 模板版本读写、编译期投影、派生素材登记 |
| `backend/.../creation/template/CreationTemplate.java` | 模板行模型 + `bindable()` 状态语义（唯一判定点） |
| `backend/.../creation/template/CreationTemplateMapper.java` | 版本表与派生素材 SQL（含 `bindable` 修订号联表） |
| `backend/.../creation/template/TemplateArtifactVerifier.java` | ffprobe 帧数校验 + 单幕质量门调用 |
| `backend/.../creation/template/TemplateSpecs.java` | 生成缓存键 / 渲染规格摘要 / 文件摘要三者的算法 |
| `backend/.../creation/template/TemplateProjector.java` | 投影接口，编译器只依赖这个 |
| `renderer-node/lib.mjs` | 侧车纯函数：静态扫描、报告解析、任务名校验（可单测） |
| `renderer-node/test.mjs` | `node --test` 用例 |
| `backend/.../creation/agent/CreationAgentJournal.java` | Agent 账本：预算、用量、逐步工具记录、可续跑状态 |
| `backend/.../creation/agent/CreationAgentRunMapper.java` | 运行/步骤/按幕用量 SQL |
| `backend/.../creation/template/SceneTemplateAgent.java` | 模板生成 Agent 循环（决策协议、预算收敛、规则选版） |
| `backend/.../creation/template/TemplateCandidateSelector.java` | 版本选择规则（不按模型偏好） |
| `backend/.../creation/template/SceneTemplateGenerator.java` | 入口：Agent 优先，无合格版本时回退固定循环 |
| `backend/.../creation/template/SceneRerenderService.java` | 单幕重渲（复用/重渲/重新生成）与按幕费用 |
| `backend/.../creation/template/VisualStyleOverrides.java` | 强调色/圆角/网格覆盖值与 kit 变量折算 |
| `backend/.../creation/storyboard/agent/StoryboardAgent.java` | 大纲、逐幕、整片检查与修复 |
| `backend/.../creation/storyboard/draft/StoryboardDraftMapper.java` | 分幕草稿落库与续跑 |
| `backend/.../creation/revision/RevisionSchema.java` | 修订结构校验（操作白名单、场景、时长、素材） |
| `backend/.../creation/revision/RevisionModelInterpreter.java` | 自然语言修订的模型兜底与重试 |
| `backend/.../suggestion/service/PrePublishSelfCheck.java` | 发布方案生成后自检（必填/证据/事实） |
| `backend/.../workflow/service/ManuscriptDraftValidator.java` | 文稿草稿自检 |
| `renderer/linkagent_renderer/quality.py` | 成片质量门 |
| `renderer/linkagent_renderer/craft.py` | 渲染期内建自检（死镜头/可读性/对比度） |
| `renderer/linkagent_renderer/engine.py` | 渲染主循环（写 manifest.quality） |

---

## 4. 运行与部署

### 4.1 容器

```bash
cd E:/linkAgent/linkAgent
docker compose up -d node-render          # 模板渲染侧车（重启机器后必须确认它在跑）
docker compose up -d backend frontend
```

侧车镜像首次构建要装 ffmpeg + 中文字体 + chrome-headless-shell，约 20 分钟；之后有缓存。

> 已知：机器重启后 `node-render` 不会自动起来（本期观察过一次），排查顺序是
> `docker compose ps node-render` → `docker compose up -d node-render` → 接口 `scene-templates:status`。
>
> 侧车只加入 `template-net`（`internal: true`），没有默认路由：模板里的外链在运行时会直接失败，
> 而不是悄悄变成画面里的未知内容。改网络后 `backend` 必须同时在 `default` 与 `template-net` 上，
> 否则后端再也连不上侧车。容器 1 号进程是 `tini`，被强杀的 Chrome 会被回收，不会攒僵尸进程。

### 4.2 关键配置

| 配置 | 默认 | 说明 |
|---|---|---|
| `creator.template.vision.enabled` | `true` | 画面审片开关（`TEMPLATE_VISION_ENABLED`） |
| `creator.template.vision.model` | `${VISION_MODEL:${LLM_MODEL}}` | 需支持识图，当前部署为 `deepseek-v4-flash` |
| `creator.template.vision.max-frames` | `3` | 每次审片送几帧 |
| `creator.template.render-url` | `http://node-render:8099` | 侧车地址 |
| `creator.template.work-root` | `/var/lib/linkagent-template-work` | 共享卷（后端写 HTML，侧车写 MP4） |
| `creator.template.agent.enabled` | `true` | 关闭后退回固定重写循环 |
| `creator.template.agent.fallback-to-loop` | `true` | 仅「没有任何合格版本」时回退；基础设施异常不回退 |
| `creator.template.agent.max-rounds/max-tokens/max-cost-cny/max-wall-seconds` | `5 / 60000 / 0.30 / 900` | 模板 Agent 四维硬上限 |
| `creator.creation.storyboard.agent.enabled` | `true` | 关闭后退回一次性生成 |
| `creator.creation.storyboard.agent.max-scenes/max-calls` | `24 / 50` | 大纲最多幕数与总调用硬上限；50 覆盖 180 秒 23 幕 + 每幕一次重写 |
| `creator.creation.storyboard.agent.max-repair-rounds` | `2` | 单幕与整片修复轮次 |
| `creator.creation.storyboard.agent.cost-per-call-cny` | `0.05` | 账本估算单价，用于停止判断；真实扣费仍按 token 结算 |
| `creator.revision.model-interpret-enabled` | `true` | 固定写法命中不了时是否调用模型兜底 |
| `creator.template.render-timeout-seconds` | `300` | 后端等侧车的上限，超时断开即触发侧车取消 |
| `TEMPLATE_RENDER_QUEUE` | `8` | 侧车排队上限，满了直接 503，不无限排队 |
| `TEMPLATE_RENDER_CHECK_TIMEOUT_MS` | `180000` | 布局检查 deadline |
| `TEMPLATE_RENDER_TIMEOUT_MS` | `300000` | 编码 deadline |
| `TEMPLATE_RENDER_FRAMES_TIMEOUT_MS` | `60000` | 抽帧 deadline |
| `MEDIA_S3_*_ENDPOINT` | `https://s3.oss-accelerate.aliyuncs.com` | 香港区域端点会被 TLS 阻断，必须用加速域名 |

### 4.3 数据库（本期新增）

| 表 | 列 | 说明 |
|---|---|---|
| `creator_creation_workspace` | `subtitle_size` | 字幕字号（渲染设置） |
| `creator_creation_workspace` | `visual_style` / `visual_style_prompt` | 画面风格（默认 `free`） |
| `creator_creation_run` | `quality_json` | 质量门结论（旧执行为空） |
| `creator_creation_template` | 整表 | 模板版本：`render_spec_hash`/`cache_key`/`artifact_sha256`、状态与确认位、原场景快照、check/quality/vision 三份结论；唯一键 `(storyboard_id,scene_id,render_spec_hash)` |
| `creator_creation_asset` | 新增行 | 模板派生成片，`kind=VIDEO_CLIP`、幂等键 `template-<specHash>`、`metadata.generated.kind=SCENE_TEMPLATE` |
| `creator_creation_workspace` | `visual_accent/visual_radius/visual_grid` | 风格覆盖值；为空表示跟随预设 |
| `creator_creation_template` | 新增列 | `generation_mode/agent_run_id/agent_rounds/prompt_tokens/completion_tokens/llm_cost_cny`；新增 `SUPERSEDED` 状态 |
| `creator_creation_agent_run` | 整表 | 每个业务对象一条运行：状态、模式、轮次、token、费用、预算、可续跑 state |
| `creator_creation_agent_step` | 整表 | 追加式工具日志：动作、结论、用量、耗时；按 `scene_id` 可汇总按幕费用 |
| `creator_creation_storyboard_draft` | 整表 | 逐幕草稿与 `(run_id,scene_id)` 幂等；中断后可跳过已完成幕 |

---

## 5. 接口现状

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/creation/runtime` | 工作区快照（含 subtitleSize / visualStyle / visualStylePrompt / visualAccent / visualRadius / visualGrid） |
| GET | `/creation/styles` | 风格预设列表 |
| PATCH | `/creation/style` | 保存风格 `{expectedWorkspaceRevision, styleId, stylePrompt, accent, radius, grid}`；覆盖项为空表示跟随预设 |
| PATCH | `/creation/subtitle` | 保存字号 |
| GET | `/creation/storyboards/{id}/template-contract?sceneId=` | 时间码契约（含 style 段） |
| GET | `/creation/storyboards/{id}/facts` | 事实白名单与越界项 |
| POST | `/creation/storyboards/{id}/scene-templates` | **生成并登记单幕动画** `{sceneId, regenerate?}` → `{templateId,status,bound,videoAssetId,attempts,elapsedMs,reused,reason,qualityIssues,visionIssues,notes,videoUrl,generationMode,agentRounds,costCny}`；默认复用同一批输入的冻结版本 |
| POST | `/creation/storyboards/{id}/scenes/{sceneId}:rerender` | 只重渲一幕 `{mode:AUTO/REUSE/REBUILD/REGENERATE}` → `{mode,templateId,status,bound,reused,costCny,note}` |
| GET | `/creation/storyboards/{id}/scenes:usage` | 按幕费用与版本数 `[{sceneId,versions,promptTokens,completionTokens,costCny,elapsedMs}]` |
| GET | `/creation/storyboards/{id}/scene-templates` | 每一版的状态：`status/confirmed/bound/assetReady/currentRevision/qualityChecked...` |
| POST | `/creation/storyboards/{id}/scene-templates/{tid}:confirm` | 确认使用 WARNING / 未检查版本（记录确认位即审计） |
| POST | `/creation/storyboards/{id}/scene-templates/{tid}:disable` | 停用：整片回到原场景，不删历史 |
| POST | `/creation/storyboards/{id}/scene-templates/{tid}:enable` | 重新启用已停用版本 |
| GET | `/creation/scene-templates:status` | 侧车是否就绪 + 侧车版本 + 依赖哈希 |
| POST | `/creation/storyboard-preparations/{runId}:resume` | 失败/取消后原地续跑 `{expectedWorkspaceRevision}`；沿用大纲、草稿与原授权 |

---

## 6. 已知坑（都踩过，别再踩）

1. **识图必须关思考**：不带 `"thinking":{"type":"disabled"}` 时推理 token 吃满 `max_tokens`，`content` 返回空。
2. **`application.yml` 顶层 `creator:` 只能有一个**：新增段必须并进已有块，否则启动即失败。
3. **侧车 CSS 变量会被 kit.css 反覆盖**：注入的 `:root` 必须放在 `</head>` 之前（同优先级后者胜）。
4. **`@font-face` 必须始终注入**：模型自写字体族时，缺声明会被 lint 判「字体不可保证」。
5. **`.hf-panel::after` 高光层必须 `z-index:0`**，内容 `z-index:1`，否则布局检查判「文字被不透明元素盖住」。
6. **退后面板不能整体 `opacity`**：文字对比度会掉到 4:1 以下；只减边框与底色。
7. **移动元素不许压面板**：请求包 `left ≤ 620`（右边缘 ≤740，面板左边缘 840）；到达即淡出、状态交给面板。
8. **模型会在 HTML 前后加说明文字**：必须只截 `<html>…</html>`。
9. **画幅不能交给模型**：它按竖屏排过 1080×1920；必须清掉 `data-*` 并包固定舞台。
10. **侧车以非 root 运行**：共享卷里的任务目录要 `chmod 777`，否则复制 gsap 失败。
11. **子进程 cwd 是任务目录**：`node_modules/...` 要用 `/app/...` 绝对路径。
12. **`hyperframes check` 采样 5 帧会漏判**：已改 8 帧，仍可能漏「一闪而过的遮挡」，所以加了视觉审片。
13. **从后往前找 JSON 会截错层**：ffprobe 的 `format` 段是最后一个对象，它的收尾 `}` 与最外层相同；
    必须从前往后试第一个能解析的对象，否则解析「成功」但拿不到 `streams`，表现为「产物没有画面流」。
14. **派生文件清单必须是数组**：`objects_json` 少一层 `[]` 时，写入正常、生成正常、只有真正预览或投影时才报
    「派生文件记录无法读取」；模板素材因此会被当成不可用而静默回落到 PIL。
15. **侧车 PID 1 需要 reaper**：被 SIGKILL 的 Chrome 会挂到 1 号进程下变僵尸；容器里装 `tini` 做 ENTRYPOINT。
16. **改 Dockerfile 的 apt 层可能极慢**：实测一次 tini 安装跑了 25 分钟；只是验证逻辑时可以先 `docker cp`
    热更新 `/app/*.mjs` 再 `docker restart`，不必等镜像。
17. **多轮计费必须一次调用一个 charge key**：续跑时如果沿用固定序号，第二次会撞上已结算的 key 并报
    `ALREADY_SENT`；改用每次随机 key，宁可对「真实发生过的调用」重复记账，也不要漏记。
18. **授权按「一次通过 + 每幕一次重写」预留**：`reservationCny` 是「单次上界 × 调用上限」；
    按 8 秒一幕估算（`ceil(秒/8) × 2 + 4`，默认上限 50），不要固定按上限预留，否则短视频会被估高。
    代码仍允许更多修复轮次，但总调用以 `max-calls` 硬封顶；超出后保留草稿并停止，不再声称覆盖无限重试。
19. **Agent 的 token 只能记一处**：Agent 模式下模板行只记状态与轮次，token/费用记在步骤日志；
    两边都记会让「按幕费用」翻倍。
20. **只有 ACCEPTED 或已确认的版本能替换当前版本**：多轮生成后如果拿 WARNING 去 `supersede`，
    整片会从「已接入」退回「原场景」——用户看到的是画面突然变朴素，却不知道为什么。
21. **`SUPERSEDED` 不是失败**：同幕多版里没被选中的合格版本降级保留，便于追溯；它不参与投影、
    不能再被确认，也不应显示成「生成失败」。
22. **风格覆盖必须同时进缓存键和 CSS 变量**：只改变量不改缓存键，会复用旧皮肤；
    只改缓存键不改变量，会生成一份「看起来没变」的新版本。网格透明度要替换预设 rgba 的 alpha，
    不能在浅色风格上直接写白色。
23. **`ObjectMapper.writeValueAsString` 是受检异常**：在紧凑写法的服务里会突然编译失败；
    日志/状态这类短 JSON 用 `json.valueToTree(...).toString()` 更省事。
24. **一个类有多个构造器时 Spring 不会猜**：兼容旧调用的重载构造器必须把主构造器标 `@Autowired`，
    否则启动时报「没有默认构造器」。
25. **Agent 主体标识会超 64 位**：`subject_id` 是「前缀 + 摘要」（如 `template:` + 64 位 hash），
    列必须 128；建表时用了 64 会以 `Data too long` 直接 500，而且只在第一次真正生成时暴露。
26. **Agent 版本的成本要回填到选中版本**：模板行本身只记状态，若不回填 `llm_cost_cny/agent_rounds`，
    列表会显示「这一版 0 元」，与按幕汇总对不上。回填后按幕汇总只累加 Agent 步骤，不重复加模板行。
27. **record 装不下模型的重复键**：模型有时把同一字段输出两次（实测 `thought` 在同一份 JSON 里出现两遍），
    record 没有 setter，Jackson 抛 `No fallback setter/field defined for creator property`，
    整次生成直接失败，而且只在「模型恰好重复」时才复现。传给 `chatStructured` 的决策类型要用
    可变 POJO + `@JsonIgnoreProperties(ignoreUnknown = true)`，让重复键按「后者覆盖」消化掉。
28. **按幕费用只能有一个数据源**：模板行只负责「这一幕有哪些版本、几版」，token 与费用只取 `LOOP` 行；
    `AGENT` 的钱在 `creator_creation_agent_step`。曾经的写法是「模板行只查 LOOP」，
    结果纯 Agent 生成的幕连列表都进不去（`scene1_hook` 花了 0.0749 元但显示不出来）；
    反过来如果两边都加，费用会翻倍。
29. **重渲的 `mode` 要描述实际发生了什么**：`AUTO` / `REGENERATE` 只是请求意图，Agent 命中同一份输入的
    冻结版本时会直接复用。返回 `REGENERATE + reused=true` 会让界面说「重新生成」，
    而事实是没调模型、没花钱。`mode` 按 `reused` 归一，备注也换成对应文案。
30. **`AUTO` 不等于「有版本就复用」**：只判 `current != null` 会让「只重渲这一幕」永远什么都不做。
    正确语义是先比规格（HTML + 依赖 + 渲染器 + 画幅帧长 + 当前风格），不匹配才按冻结 HTML 重渲；
    只有明确 `REUSE` 才无条件返回。
31. **长视频的调用预留要按 8 秒最短幕长估**：生成阶段单幕最多 8 秒，150 秒必然要 19 幕；
    原来按 `ceil(秒/5)` 再 `min(12)` 封顶，只估出 12 幕（28 次调用），`maxCalls=32` 只比一次过
    （20 次）多 8 次——任何一幕要重写就会 `BUDGET_EXCEEDED` 整单失败。改成按 8 秒算幕数、
    每幕留一次重写（19×2+4=42），配置上限提到 50（180 秒 23 幕需要 50 次）。短视频不受影响（30 秒仍是 12 次预留）。
32. **长视频的实际费用远低于预留**：150 秒按 42 次估算约 2.1 元，实际只花 0.05 元。
    预留是「最坏情况上界」，不要拿它当报价给用户看；给用户的估算应该用「幕数 × 单幕实测价」。
33. **侧栏里写死两列会算出 0 宽**：`grid-template-columns: minmax(200px,260px) minmax(0,1fr)` 在 320px
    侧栏里，第二列被算成 `0px`，控件宽度为 0、按钮被推到视口外（实测按钮右边界 1647 > 视口 1600）。
    类型检查完全看不出来，只有真渲染才暴露。这块固定单列，控件改成「标签在上、滑块独占一行」。

---

## 7. 实现明细与验收

> 原则：先完成「可接入、可回退、可追溯」的整片闭环，再做 Agent 化。
> Agent 是优化手段，不是验收目标；所有 Agent 版本都必须与固定流程比较质量、成功率、费用和耗时。

### P0-1 模板通道接进整片（已完成）

原计划是「把候选场景写回故事板」。实现时改了：**不写回故事板，改成编译期投影**。
理由有两条——故事板是作者意图，模板是一次渲染产物，混在一起解绑就没有干净的恢复点；
更重要的是工程摘要在三个入口（估算 / 整片授权 / 实际渲染）必须一致，投影挂在编译器上才只有一份口径。

1. `creator_creation_template` 一行一个版本，状态 `GENERATING / GENERATED / ACCEPTED / WARNING / FAILED / DISABLED / SUPERSEDED`，
   外加 `confirmed` 位。**唯一判定点是 `CreationTemplate.bindable()`**：只有 `ACCEPTED`，或确认过的
   `WARNING` / `GENERATED`，才会被投影。
2. 三个标识分开：`cache_key`（生成输入）、`render_spec_hash`（HTML + 依赖哈希 + 渲染器版本 + 画幅帧长）、
   `artifact_sha256`（文件完整性）。唯一键 `(storyboard_id, scene_id, render_spec_hash)`。
3. 产物先 ffprobe 量编码 / 画幅 / 帧率 / 帧数 / 时长，再登记成 `VIDEO_CLIP` 素材；素材与模板状态同事务提交。
4. 投影形状：`layout=VIDEO_CLIP`、`body=[]`、`sourceEndMs=round(frames*1000/30)`、`fit=CONTAIN`、片段 `MUTE`。
5. 失效规则写进 SQL：`bindable` 联表比对 `b.revision = t.storyboard_revision`；时长与冻结帧数不一致时逐幕回落。
6. 回退就是 `:disable`。实测同一块故事板：绑定后工程摘要 `99aca48a…`，停用后回到基线 `6905a276…`。
7. 原声场景（`audioMode=ORIGINAL`）直接拒绝生成：换静音动画等于悄悄删掉声音。

### P0-2 侧车可靠性与运行隔离（已完成）

fail-closed（报告解析不出即失败）、三段独立 deadline 并杀进程组、取消传播、队列上限 503、
静态二次扫描、渲染 `--strict`、只挂 `internal` 网络断网、1 号进程 `tini`。

### P0-3 质量、审片与最小操作入口（已完成）

单幕复用 `quality.py` 的适用规则（空场景 + 字号 0，跳过字幕规则）；check/quality/vision 三份结论落库；
状态语义只在 `describe()` 一处；执行视图与场景卡片读同一份结论。
`WARNING` 与未检查版本**根本进不了整片**，除非用户显式确认；确认位就是审计记录。

---

### P1-1 模板生成 Agent（已完成）

固定循环保留为 `creator.template.agent.enabled=false` 的部署开关；默认走 Agent。

**工具协议**（`SceneTemplateAgent`）：
- `READ_CONTRACT`：读取完整契约（逐句时间码、tokens、安全区、风格与全部约束）；
- `RENDER`：提交完整 HTML，后端归一化画幅/时长，依次做静态检查、渲染、ffprobe、质量门、审片；
- `FINISH`：声明想保留的版本号，但最终选哪一版由 `TemplateCandidateSelector` 按规则决定。

**硬上限**：轮次、token、费用、墙钟四维，任一超限立刻停止，并带着已产出的合格版本收敛。
每轮决策与工具结论写入 `creator_creation_agent_run` / `creator_creation_agent_step`，不保存模型原文。

**选版规则**：`ACCEPTED`（4）> `WARNING`（2）> `GENERATED`（1）；同级比问题数，再比生成先后（更早优先）。
模型偏好只在「与规则一致」时被记录，不改变结果。落选但合格的版本降级为 `SUPERSEDED`，保留追溯。

**回退**：只有「一个可用版本都没有」才回退固定循环；模型超时、数据库异常等基础设施问题不回退，
避免掩盖真实原因、也不重复花钱。产物仍需通过同一条质量门；没有合格版本就回退 PIL。

实测（`scene3_solution`，真实模型与侧车）：4 轮决策、1 个可用版本、第 1 版被对比度检查打回、
第 2 版 `ACCEPTED`，费用 0.054536 元，用时约 54 秒；账本与 `scenes:usage` 数值一致。

第二次在控制台点「生成动画」时失败了：模型把 `thought` 输出两次，`Decision` 是 record，
Jackson 直接抛异常。改成 POJO 后可正常解析（见坑 27）。**这类问题只有真的点一遍才会遇到**，
接口测通、单测通过都不代表模型不会换个形状回来。

### P1-2 故事板生成 Agent（已完成）

一次性生成保留为 `creator.creation.storyboard.agent.enabled=false` 的部署开关。

1. **大纲**：幕数、顺序、布局、时长、声音方案、每幕职责；时长由 `balance()` 按帧对齐到目标，
   模型不需要擅长算术。相邻幕不同布局、4 幕以上至少 3 种布局、没有图片就不能排图片布局，都在大纲阶段拦。
2. **逐幕**：每幕单独一次调用，只允许写这一幕的内容；id / 时长 / 声音方案由大纲锁定，模型改不了。
   结果立即写入 `creator_creation_storyboard_draft`；同一运行重启后跳过已完成幕。
3. **整片检查**：`StoryboardCompiler.check` 全片跑一次；语音/视频素材缺失属于「待准备」，
   文字、布局、时长、事实问题按幕定向修复，最多 2 轮；仍不通过则整单失败，草稿保留可续跑。
4. **计费**：每次模型调用独立 `charge_key`、独立预留与结算；授权按「单次上界 × 调用上限」预留，
   调用上限按 8 秒一幕估成 `ceil(秒/8) × 2 + 4`（默认最多 50），覆盖每幕一次重写；
   更多重试共享剩余硬上限，超出后停止。未用完的预留随运行关闭释放。
5. **续跑**：失败或取消后调用 `POST /storyboard-preparations/{runId}:resume` 原地重开同一运行，
   沿用授权、大纲与逐幕草稿；已结束任务续跑会重置本次尝试的轮次，但 token、费用和授权总额继续累加。
6. **验收**：局部违规可修复且不引入其他幕违规；失败保留已生成幕；最终必须通过一次全片检查。

实测（67.7 秒、TTS、无图片素材）：大纲 9 幕、每幕 5.5–8 秒、总时长精确 67733ms；
12 次调用、7399 输入 token / 3979 输出 token、费用 0.031082 元，用时约 40 秒。
整片检查只剩 `TTS_AUDIO_MISSING` / `TTS_CUES_MISSING`（属于后续配音准备），没有文字、布局、时长或事实问题。

实测（150 秒，`targetDurationMs=150000`，连跑两次）：两次都是 **19 幕**、总时长精确 150000ms、
每幕 7.0–8.0 秒、布局 TITLE_CARD / COMPARE_CARD 严格交替（无素材自动降级）。
第一次 20 次调用 / ¥0.051210 / 约 58 秒；第二次 21 次调用 / ¥0.052161 / 约 50 秒。
两次都只剩 TTS 缺失。**结论：长视频的单位成本与短视频基本一致**，不会因为幕数多而指数上升；
150 秒约 5 分钱，比按 67.7 秒线性外推的估计还低一点。

### P1-3 修订解释器结构化校验与重试（已完成）

`RevisionInterpreter` 仍是固定写法的第一道解析；新增两层：
1. `RevisionSchema` 在应用前校验操作白名单、场景必填、场景存在性、时长/区间/枚举/长度；
   校验失败不进入逐项应用，避免「改了一半才报错」。
2. 固定写法命中不了时，`RevisionModelInterpreter` 把整句翻成结构化修改；失败把具体错误喂回重试，
   最多两次；仍不合法就返回澄清，不猜一个近似修改。
   模型输出必须过同一份 schema 与素材存在性校验，且整句全中或全不中。

### P1-4 发布前方案 / 文稿草稿自检（已完成）

- **发布方案**：生成后自检 `contentSummary`、标题、修改项、证据引用与数字可追溯性；
  缺标题/修改/摘要或引用不存在的 evidenceId 会带错误重写，最多三次；三次仍不过就不保存。
  叙述字段缺失（困境/受众/定位/简介）记为提示，不触发重写。
  自检提示合并进 `audit_report`（`SELF_CHECK_*`），审查通过但有提示时降为 `AUDIT_WARNED`。
- **文稿草稿**：`ManuscriptDraftValidator` 拦空稿、Markdown 围栏、占位符、AI 开场白；
  重复句与结尾助手口吻只提示。失败带错误重写，最多三次。

### P2-1 可视化风格编辑（已完成）

- 工作区新增 `visual_accent / visual_radius / visual_grid`；接口一次提交预设 + 三项覆盖。
- 覆盖值折算成 kit CSS 变量（强调色、`--kit-radius`、网格 alpha），并写入提示词；
  同时进入 `cache_key`：改风格后旧版本不再被复用，下一次生成/重渲会产出新皮肤；
  已经接入的旧版本仍可用，直到新版本通过检查被替换——不会因为改了一个颜色就让整片突然没有动画。
- 控制台提供实时预览卡片（纯 CSS 变量，不发请求）与「应用 / 恢复预设」。
- 已生成的动画不会自动套用新皮肤，需要重渲或重新生成；界面对此有明确提示。

### P2-2 场景级重渲染与费用（已完成）

`POST /storyboards/{id}/scenes/{sceneId}:rerender`：

| 模式 | 行为 | 费用 |
|---|---|---|
| `REUSE` | 当前版本仍与时长匹配，直接返回（不比规格） | 0 |
| `AUTO` | 先比规格，匹配就复用，不匹配按冻结 HTML 重渲；无历史版本才交给 Agent | 通常 0 |
| `REBUILD` | 用版本里冻结的 HTML 重新渲染；依赖未变则直接复用 | 0（不调模型） |
| `REGENERATE` | 重新走模板 Agent（命中冻结版本时同样会复用） | 按 token 结算 |

返回值里的 `mode` 表示实际发生的事：`reused=true` 时一定是 `REUSE`，不会报成 `REGENERATE`。

- 重渲同样要过产物校验、质量门与审片；「只重渲一幕」不代表可以跳过检查。
- 只有 `ACCEPTED` 或已确认的新版本才替换当前版本；待确认版本不能把已接入的版本顶掉。
- `GET /storyboards/{id}/scenes:usage` 按幕汇总模板行与 Agent 步骤的 token/费用/耗时；
  Agent 模式下模板行不重复记 token，避免翻倍。
- 整片最终质量门仍在整片渲染时执行，单幕重渲不替它下结论。
- 实测：改风格后 `REBUILD` 一幕 18 秒、0 元、`ACCEPTED` 并替换当前版本；依赖未变时 0.2 秒返回复用。
- 控制台实测：场景 1「生成动画」60.6 秒产出 `WARNING`（2 轮，审片指出字幕区遮挡与标签对比度），
  卡片显示「待确认（有警告）」与「重新生成 / 只重渲这一幕 / 确认使用 / 停用」；
  点「只重渲这一幕」返回 `AUTO + reused=true`，0 元，未重复渲染。

---

## 8. 验证脚本

```bash
# 侧车是否就绪
docker compose exec -T backend curl -s \
  http://localhost:8080/api/creator/tasks/<taskId>/creation/scene-templates:status

# 契约（看逐句时间码与风格）
docker compose exec -T backend curl -s \
  "http://localhost:8080/api/creator/tasks/<taskId>/creation/storyboards/<boardId>/template-contract?sceneId=scene3_solution"

# 生成一幕（会调用模型 + 渲染 + 审片）
docker compose exec -T backend python3 -c "
import json,urllib.request
u='http://localhost:8080/api/creator/tasks/<taskId>/creation/storyboards/<boardId>/scene-templates'
req=urllib.request.Request(u,data=json.dumps({'sceneId':'scene3_solution'}).encode(),
  method='POST',headers={'Content-Type':'application/json'})
d=json.loads(urllib.request.urlopen(req,timeout=1200).read())
print(d['attempts'], d['visionChecked'], d['visionIssues'])
print(d['videoUrl'])
"

# 只重渲一幕（AUTO：有可用版本就复用，否则重新生成）
docker compose exec -T backend curl -s -X POST \
  "http://localhost:8080/api/creator/tasks/<taskId>/creation/storyboards/<boardId>/scenes/scene2_definition:rerender" \
  -H 'Content-Type: application/json' -d '{"mode":"AUTO"}'

# 按幕费用（模板版本 + Agent 步骤合并）
docker compose exec -T backend curl -s \
  "http://localhost:8080/api/creator/tasks/<taskId>/creation/storyboards/<boardId>/scenes:usage"

# Agent 运行记录（最近一次）
docker exec linkagent-mysql-1 sh -lc 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 link_agent \
  -e "SELECT subject_type,subject_id,status,round_count,prompt_tokens,completion_tokens,cost_cny FROM creator_creation_agent_run ORDER BY update_time DESC LIMIT 5;"'
```

---

## 9. 需要拍板的决策

> 下表是本期已经落地的决定，留作依据：改这些之前先看对应实现与验收。

| 问题 | 选项 | 已定 |
|---|---|---|
| 整片默认走代码动画还是 PIL | A 全量替换 / B 先替换 1~2 幕 / C 保持 PIL | **B**：先替换「机制类」场景（如第 3 幕），标题页仍用 PIL |
| 生成失败怎么办 | A 报错让人点重试 / B 自动回落 PIL | **B**：宁可这一幕朴素，也不要整片出不来 |
| 审片权重 | A 硬阻断 / B 软提示 | **B**：仅 `ACCEPTED` 自动接入；`WARNING` 需确认并审计，观察 20 条后再决定是否硬拦 |
| 故事板或风格变更 | A 复用旧模板 / B 使旧绑定失效 | **B**：按 revision 与渲染规格判断，不能静默复用 |
| 模板 Agent 上线方式 | A 直接替换 / B 对照实验 + 固定流程兜底 | **A**：用户明确不做对照实验，直接上线；固定循环保留为 `enabled=false` 的开关，质量门与审片仍是硬约束 |
| 风格默认 | A 自由（现状）/ B 预设 | **A**（用户已定） |

---

## 10. 新会话开场提示（可直接粘贴）

```
继续 E:/linkAgent/linkAgent 的 feature/production-system 分支。
先读 docs/develop/视频模板通道与Agent化-待开发清单.md。

当前状态：P0/P1/P2 全部实现。模板 Agent（read_contract / render_scene / finish，四维预算，规则选版）、
故事板 Agent（大纲 → 逐幕 → 整片检查，草稿续跑，逐次计费）、修订结构化校验与模型兜底、
发布方案 / 文稿草稿自检、风格覆盖（强调色/圆角/网格 + 预览）、单幕重渲与按幕费用都已接入。

下一步优先做实测，不要再堆功能：
1. 用真实任务跑一遍逐幕故事板生成，记录调用次数、token、费用、失败幕；
2. 跑一遍模板 Agent + 单幕重渲，确认 `scenes:usage` 与 `creator_creation_agent_run` 对得上；
3. 跑完整 9 幕整片渲染与发布链路，确认单幕投影没有绕过整片质量门。
长视频已实测：150 秒任务连跑两次，19 幕、20/21 次调用、¥0.0512/¥0.0522、50–58 秒，
总时长精确 150000ms，只剩 TTS 缺失。仍未验证：>150 秒（例如 3 分钟）的幕数会接近
`max-scenes=24` 上限，180 秒正好卡在 23 幕，再长需要提高该配置。

控制台已在真实浏览器里点过（headless Edge + 真实登录态页面）：风格覆盖的预览、滑块、
「应用风格」（PATCH 200、workspaceRevision 递增）、「恢复预设」、场景卡片的「生成动画」
与「只重渲这一幕」都验证过；其中暴露并修掉了 4 个问题：侧栏两列布局把控件算成 0 宽、
`Decision` 遇重复键整次失败、`mode` 与实际行为不符、AUTO 有版本就什么都不做、按幕费用漏算纯 Agent 幕。
```
