# 视频模板通道与 Agent 化 —— 待开发清单

> 状态：分支 `feature/production-system`，文档基线提交 `ef8fa56`。
> P0-1（模板接进整片）、P0-2（侧车可靠性）已完成并实测；P0-3 已完成质量门与状态展示，剩余发布门与入口打磨。
> 本文档用于交接：已完成的部分有哪些、下一步做什么、每一步的验收标准与已知坑。

---

## 0. 一句话现状

整片制作链路（配音 → 故事板 → 渲染 → 质量门 → 发布包）已经能跑通；
**画面已能按幕从「PIL 文字卡」换成「模型写代码渲染」，并真正接进整片**：
模板先冻结成带状态的版本记录，再在编译期投影成 `VIDEO_CLIP` 场景，停用即恢复原场景；
风格仍是「自由发挥（默认）+ 5 个预设 + 自定义补充」。
下一步不再是「让它能接」，而是 P1-1：验证模板生成 Agent 化是否真的比固定重写循环更好。

---

## 1. 架构总览

```
简报 + 素材
   │
   ├─ 故事板生成（StoryboardTextGenerator：一次文本调用）──► 场景 JSON（9 幕）
   │
   ├─ 事实闸门 FactGuard（简报/素材里的数字与专名 → allowlist；模型写的旁白/标题/正文受检）
   │
   ├─ 时间码契约 TemplateContractService（逐句 startMs/endMs、tokens、安全区、风格）
   │
   ├─ 模板生成 SceneTemplateService（模型写 HTML）
   │      │  ├─ 静态检查（禁外链/联网/iframe/@import）
   │      │  ├─ 侧车 node-render：hyperframes check（布局/对比度/动效）→ 渲染 → 抽 3 帧
   │      │  ├─ 单幕质量门（复用 quality.py：死镜头/解码/开场，跳过字幕规则）
   │      │  ├─ 视觉审片 VisionReviewer（看帧，判遮挡/字号/过空/看不懂）→ 不过则回灌重写
   │      │  └─ ffprobe 量编码/画幅/帧率/帧数 → 登记素材 + 模板版本（ACCEPTED/WARNING/未检查）
   │      └─ 投影：编译期把 ACCEPTED 的那一幕换成 VIDEO_CLIP，停用即恢复原场景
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

---

## 5. 接口现状

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/creation/runtime` | 工作区快照（含 subtitleSize / visualStyle / visualStylePrompt） |
| GET | `/creation/styles` | 风格预设列表 |
| PATCH | `/creation/style` | 保存风格 `{expectedWorkspaceRevision, styleId, stylePrompt}` |
| PATCH | `/creation/subtitle` | 保存字号 |
| GET | `/creation/storyboards/{id}/template-contract?sceneId=` | 时间码契约（含 style 段） |
| GET | `/creation/storyboards/{id}/facts` | 事实白名单与越界项 |
| POST | `/creation/storyboards/{id}/scene-templates` | **生成并登记单幕动画** `{sceneId, regenerate?}` → `{templateId,status,bound,videoAssetId,attempts,elapsedMs,reused,reason,qualityIssues,visionIssues,notes,videoUrl}`；默认复用同一批输入的冻结版本 |
| GET | `/creation/storyboards/{id}/scene-templates` | 每一版的状态：`status/confirmed/bound/assetReady/currentRevision/qualityChecked...` |
| POST | `/creation/storyboards/{id}/scene-templates/{tid}:confirm` | 确认使用 WARNING / 未检查版本（记录确认位即审计） |
| POST | `/creation/storyboards/{id}/scene-templates/{tid}:disable` | 停用：整片回到原场景，不删历史 |
| POST | `/creation/storyboards/{id}/scene-templates/{tid}:enable` | 重新启用已停用版本 |
| GET | `/creation/scene-templates:status` | 侧车是否就绪 + 侧车版本 + 依赖哈希 |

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

---

## 7. 进度（P0 已完成，P1 待做）

> 原则：先完成「可接入、可回退、可追溯」的整片闭环，再做 Agent 化。
> Agent 是优化手段，不是验收目标；所有 Agent 版本都必须与固定流程比较质量、成功率、费用和耗时。
>
> 下面 P0 三段已按此原则做完并实测，保留实现细节便于复查；P1/P2 仍是待开发。

### P0-1 模板通道接进整片（已完成）

原计划是「把候选场景写回故事板」。实现时改了：**不写回故事板，改成编译期投影**。
理由有两条——故事板是作者意图，模板是一次渲染产物，混在一起解绑就没有干净的恢复点；
更重要的是工程摘要在三个入口（估算 / 整片授权 / 实际渲染）必须一致，投影挂在编译器上才只有一份口径。

实际落地的东西：

1. `creator_creation_template` 一行一个版本，状态 `GENERATING / GENERATED / ACCEPTED / WARNING / FAILED / DISABLED`，
   外加 `confirmed` 位。**唯一判定点是 `CreationTemplate.bindable()`**：只有 `ACCEPTED`，或确认过的
   `WARNING` / `GENERATED`，才会被投影；`FAILED`、`DISABLED`、生成中一律不接入。
2. 三个标识分开：`cache_key`（生成输入，决定能不能复用）、`render_spec_hash`（HTML + 依赖哈希 + 渲染器版本 + 画幅帧长）、
   `artifact_sha256`（文件完整性）。唯一键 `(storyboard_id, scene_id, render_spec_hash)`。
3. 产物先 ffprobe 量编码 / 画幅 / 帧率 / 帧数 / 时长，再登记成 `VIDEO_CLIP` 素材；
   素材与模板状态同事务提交，任一步失败都不会留下可被整片引用的片段。
4. 投影形状：`layout=VIDEO_CLIP`、`body=[]`、`sourceEndMs=round(frames*1000/30)`、`fit=CONTAIN`、片段 `MUTE`；
   旁白与字幕原样保留，主渲染器继续负责混音与字幕。
5. 失效规则写进 SQL：`bindable` 联表比对 `b.revision = t.storyboard_revision`，故事板一改版旧模板连候选都不是；
   场景时长与冻结帧数不一致时逐幕回落，不拿旧片段硬凑。
6. 回退就是 `:disable`。实测同一块故事板：绑定后工程摘要 `99aca48a…`，停用后回到基线 `6905a276…`，与从未绑定完全一致。
7. 原声场景（`audioMode=ORIGINAL`）直接拒绝生成：换静音动画等于悄悄删掉声音。

验收结果（真实链路，不是 mock）：

- 生成 `scene2_definition`：第 1、2 轮被侧车检查打回，第 3 轮 `202 帧 / 6733ms / h264`，质量门与审片都通过，`ACCEPTED` 并自动接入；
- 再点一次：`reused=true`，`templateId` 与 `videoAssetId` 都不变，没有重新调模型、没有重新编码；
- 用冻结片段手工拼一个单幕工程跑主渲染器：`status=COMPLETED`，产物 `202 帧 / 6.733s`，音轨静音（`decodedPeak=0`），`fullDecodePassed=true`。

---

### P0-2 侧车可靠性与运行隔离（已完成）

1. **fail-closed**：检查报告为空、解析失败、退出码非零、超时，全部判失败；只有明确 `ok=true` 才继续。
2. **三段独立 deadline**：检查 180s / 编码 300s / 抽帧 60s，超时杀整个进程组（`detached` + 负 pid）。
3. **取消传播**：调用方断开连接时 `AbortController` 触发，排队中与运行中的任务都会停下。
4. **队列上限**：`MAX_QUEUE` 满了直接 503，不无限排队。
5. **job 名独立**：Java 侧每次提交生成随机 `renderJobId`，HTML 摘要只用于版本识别，相同模板并发不共目录。
6. **静态二次扫描**：侧车自己再扫一遍外链、`fetch`、`iframe`、`@import`，上游规则被改松也不会直接进浏览器。
7. **渲染加 `--strict`**：渲染期 lint 错误直接失败，不靠「8 帧采样没抽到」去赌。
8. **运行时断网**：侧车只挂 `internal` 网络的 `template-net`，实测容器内 DNS 与 HTTP 出站全部失败。
9. **僵尸进程**：容器 1 号进程换成 `tini`，被强杀的 Chrome 会被回收。

验证：`node --test test.mjs` 7/7 通过（报告解析、静态扫描、任务名）；真实渲染在断网容器里跑通；
人为造外链模板返回 `CHECK_FAILED` 且带结构化 `check.findings`；客户端 2 秒断开后容器内没有新增常驻进程。

---

### P0-3 质量、审片与最小操作入口（基本完成）

1. 单幕复用 `quality.py` 的适用规则：传空场景 + 字号 0 的契约，只跑「能不能解码 / 开头有没有变化 / 有没有长时间静止」，
   不判模板不负责的字幕规则。质量门跑不起来时状态是 `GENERATED`（未检查），不假装通过。
2. 状态语义统一在 `describe()`：全部可用检查通过 → `ACCEPTED`；任一检查判定不通过 → `WARNING`；检查环境缺失 → `GENERATED`。
   这三份结论（check / quality / vision）都落库，执行视图与故事板卡片读同一份。
3. 执行视图新增 `templates[]`（每幕 status / bound / qualityPassed / visionPassed），故事板场景卡片加了
   「生成动画 / 重新生成 / 确认使用 / 停用 / 重新启用」与状态徽标。
4. 发布门没有另做软阻断：`WARNING` 与未检查版本**根本进不了整片**，除非用户显式确认；确认位就是审计记录。
   这比「软提示 + 允许忽略」更严格，也不再需要额外审计表。

还没做的：可视化风格编辑（P2-1）、场景级重渲染与费用（P2-2）。

---

### P1-1 模板生成 Agent 对照实验

**现状**：`SceneTemplateService` 是固定重写循环：自由模式最多 4 次，预设模式最多 3 次；
每次把侧车检查 / 质量门 / 审片意见拼进提示词。状态语义已由 P0-1 统一（最后一轮仍不过就记 `WARNING`，不自动接入），
所以现在可以放心做对照实验，不会出现「实验版本悄悄进了整片」。

**目标**：验证模型自主驱动「写 → 渲染 → 读检查/审片结论 → 改」是否优于固定循环。

**做法**：
1. 复用 `com.link.linkagent.tool.Tool`，提供任务级工具：
   `read_contract`、`render_scene`、`finish`；通过 `isAvailable()` 限制作用域。
2. `render_scene` 返回结构化 check/quality/vision 结论与版本 ID。
   当前 Agent 读取的是 VisionReviewer 的文字结论，不代表 Agent 自己直接看帧。
3. Java 强制轮次、token、费用、wall-clock 上限，并支持取消；所有工具调用写入 `MultiAgentJournal`。
4. 保留固定循环作为 feature flag 兜底。候选版本只能按明确规则选择：
   `ACCEPTED` 优先，其次按质量分；不得把最后一版默认称为最好一版。
5. 建立固定测试集，记录一次通过率、最终通过率、平均轮次、token、费用、耗时、回退率和人工视觉评分。

**验收**：Agent 版本在相同测试集上质量不降、最终通过率提升，且费用/耗时增幅在预设预算内；
达到上限时选择已验证的最佳合格版本，没有合格版本则回退 PIL。

---

### P1-2 故事板生成 Agent 化

**现状**：`StoryboardTextGenerator` 一次性生成 9 幕，失败整单作废；`StoryboardCompiler.check` 只报错不重写。

**做法**：
1. 工具：`read_brief`、`write_scene`、`check_storyboard`、`finish`；按幕保存状态，支持幂等续跑。
2. 先出全片大纲，再逐幕生成；局部检查只修违规幕，但重写必须携带大纲与相邻幕上下文。
3. 每轮局部修复后仍要执行全片检查，覆盖总时长、重复/遗漏、叙事衔接、事实白名单和布局约束。
4. 按幕/轮次记账，并与当前一次性生成建立相同测试集的质量、费用和耗时基线。

**验收**：局部违规可修复且不会引入其他幕违规；失败保留已生成幕并可续跑；
最终必须通过一次全片 check，费用预算以实测 token 基线定义，不沿用拍脑袋的「两倍」。

---

### P1-3 修订解释器改为结构化校验重试（不必强行 Agent 化）

`RevisionInterpreter` 是「自然语言 → 修订 JSON」的单次调用。
优先实现 `schema + 目标幕存在性 + 时长范围` 校验，失败带错误重试不超过 2 次；
只有确实需要动态选择工具时再升级为 Agent。

### P1-4 发布前方案 / 文稿草稿自检

`PrePublishSuggestionService` 已用 `AgentExecutor.PLAN_EXECUTE` 取证，但生成段仍是一次盲写；
`CreatorWorkflowService` 的文稿草稿校验不足。增加 evidenceRefs、必填字段和事实一致性校验，失败有限重写。

### P2-1 可视化风格编辑

在自然语言补充之外，提供强调色、圆角、网格强度控制与实时预览；变更后按 P0-1 的版本规则使旧模板失效。

### P2-2 场景级重渲染与费用

支持只重渲染第 N 幕并替换，复用模板版本与质量状态，费用按幕记；不得绕过整片最终质量门。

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
| 模板 Agent 上线方式 | A 直接替换 / B 对照实验 + 固定流程兜底 | **B**：先证明质量、成功率、费用和耗时收益 |
| 风格默认 | A 自由（现状）/ B 预设 | **A**（用户已定） |

---

## 10. 新会话开场提示（可直接粘贴）

```
继续 E:/linkAgent/linkAgent 的 feature/production-system 分支。
先读 docs/develop/视频模板通道与Agent化-待开发清单.md。

当前状态：模板已接进整片（编译期投影），P0-1 / P0-2 完成，P0-3 基本完成；
侧车断网、fail-closed、有 deadline 与队列上限；风格仍默认 free。
下一步是 P1-1 模板生成 Agent 对照实验：固定循环保留做兜底，Agent 版本只当候选。
实现顺序：任务级工具（read_contract / render_scene / finish）→ Java 侧强制轮次与费用上限 →
所有工具调用进 MultiAgentJournal → 固定测试集上比较一次通过率、最终通过率、轮次、token、费用、耗时。
硬要求：Agent 没有合格产物时回退 PIL，不得把最后一版当最好一版。
```
