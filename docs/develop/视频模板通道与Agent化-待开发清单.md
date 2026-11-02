# 视频模板通道与 Agent 化 —— 待开发清单

> 状态：分支 `feature/production-system`，最后一个提交 `c0336d7`（多模态审片接入）。
> 本文档用于交接：已完成的部分有哪些、下一步做什么、每一步的验收标准与已知坑。

---

## 0. 一句话现状

整片制作链路（配音 → 故事板 → 渲染 → 质量门 → 发布包）已经能跑通；
**画面正在从「PIL 文字卡」升级为「模型写代码渲染」**，目前只做到「单幕预览」，还没有接进整片；
风格已从写死一套改为「自由发挥（默认）+ 5 个预设 + 自定义补充」。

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
   │      │  └─ 视觉审片 VisionReviewer（看帧，判遮挡/字号/过空/看不懂）→ 不过则回灌重写
   │      └─ 产出：单幕 MP4（无声、无字幕）+ 预签名地址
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

### 4.2 关键配置

| 配置 | 默认 | 说明 |
|---|---|---|
| `creator.template.vision.enabled` | `true` | 画面审片开关（`TEMPLATE_VISION_ENABLED`） |
| `creator.template.vision.model` | `${VISION_MODEL:${LLM_MODEL}}` | 需支持识图，当前部署为 `deepseek-v4-flash` |
| `creator.template.vision.max-frames` | `3` | 每次审片送几帧 |
| `creator.template.render-url` | `http://node-render:8099` | 侧车地址 |
| `creator.template.work-root` | `/var/lib/linkagent-template-work` | 共享卷（后端写 HTML，侧车写 MP4） |
| `MEDIA_S3_*_ENDPOINT` | `https://s3.oss-accelerate.aliyuncs.com` | 香港区域端点会被 TLS 阻断，必须用加速域名 |

### 4.3 数据库（本期新增）

| 表 | 列 | 说明 |
|---|---|---|
| `creator_creation_workspace` | `subtitle_size` | 字幕字号（渲染设置） |
| `creator_creation_workspace` | `visual_style` / `visual_style_prompt` | 画面风格（默认 `free`） |
| `creator_creation_run` | `quality_json` | 质量门结论（旧执行为空） |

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
| POST | `/creation/storyboards/{id}/scene-templates` | **生成单幕动画** `{sceneId}` → `{templateHash, videoUrl, attempts, notes, visionChecked, visionIssues}` |
| GET | `/creation/scene-templates:status` | 侧车是否就绪 |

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

---

## 7. 待开发（按优先级）

### P0-1 模板通道接进整片（当前只到预览）

**现状**：`scene-templates` 只返回一个 MP4 地址，不写库、不改故事板，整片仍全用 PIL 文字卡。

**目标**：让通过检查的模板成为整片的一部分。

**做法（建议）**：
1. 新表 `creator_creation_template`：`task_id, owner_id, storyboard_id, scene_id, template_hash, html, kit_version, style_id, status, video_asset_id, created_at`。`template_hash = sha256(html)`，冻结后不再重新生成。
2. 生成成功后把 MP4 登记成**视频素材**（走现有 `creator_creation_asset`，类型 VIDEO，`audioMode=MUTE`）。
3. 在故事板候选里给该幕写 `scene.clip = {assetId, sourceStartMs:0, sourceEndMs:<场景时长>, fit:"COVER", audioMode:"MUTE", gainDb:0}`，
   这是渲染器 v2 schema 已经支持的字段（`contract.py:284` 起有校验）。
4. 主渲染器已支持「片段 + 旁白 + 字幕」组合（`clips.py`），无需改渲染逻辑。
5. 失败回退：生成或审片失败 → 该幕保持 `layout`，由 PIL 照旧渲染。

**验收**：
- 整片渲染产物里，被替换的幕是代码动画，其余仍是文字卡；
- 同一输入重复渲染，该幕像素一致（模板已冻结）；
- 删掉模板记录后重跑，该幕自动回退文字卡。

**风险**：素材登记与冻结校验（sha256、时长）要走对，否则渲染器会判 `CLIP_DURATION` 类错误。

---

### P0-2 模板生成改为 agent 循环（替换 Java 固定 4 次）

**现状**：`SceneTemplateService` 里是 `for attempt in 1..4` 的固定循环，每次把 `hyperframes check` 的错误文本拼进提示词重写；模型不能自己决定「改哪里、再验一次什么」。

**目标**：模型自己驱动「写 → 渲染 → 看（数值 + 视觉）→ 改」。

**做法**：
1. 复用 `com.link.linkagent.tool.Tool` 契约，新增三个工具（任务级，不进全局对话工具集，或用 `isAvailable()` 收窄）：
   - `read_contract`：返回契约 JSON（场景、逐句时间码、tokens、风格）
   - `render_scene`：提交一版 HTML → 返回 `{check: {errors[], layout[], contrast[]}, frames: [url], vision: {ok, issues[]}}`
   - `finish`：提交最终 HTML
2. 循环由模型调用工具驱动，Java 只负责：预算（轮次 ≤ 5、token 上限）、超时、失败兜底（沿用现有 kit 提示词单次生成）。
3. 每一步写进 `MultiAgentJournal`（复用现有 run journal），前端可在 `PlanTracePanel` 看到「第几轮改了什么」。

**验收**：
- 同一条提示词，模型自己改 3 轮以内收敛；
- 轮次与 token 都记进费用台账；
- 达到轮次上限时，用当前最好一版出片，不抛错。

**风险**：工具调用次数不可控 → 必须硬上限；模型可能「只看数值不看帧」→ 提示词要求每次 render 后必须读 vision 结论。

---

### P0-3 故事板生成 agent 化（子 agent 盘点第一名）

**现状**：`StoryboardTextGenerator` 一次性生成 9 幕（`maxAttempts(1)`），失败整单作废；`StoryboardCompiler.check` 已有 20+ 违规码但只报错不重写。

**目标**：分幕生成 + 自检 + 只重写不合格的那一幕。

**做法**：
1. 工具：`read_brief`、`write_scene(sceneId, …)`、`check_storyboard`（复用 `StoryboardCompiler.check`）、`finish`。
2. 流程：先出大纲（9 幕标题+目标）→ 逐幕写 → 每 3 幕跑一次 check（时长、图文配比、事实白名单）→ 只重写违规幕。
3. 计费：按幕记账（现有 chargeKey 是「每任务一次」，需要改成每轮/每幕）。

**验收**：
- 违规码（如 `TARGET_DURATION_MISMATCH`、`LAYOUT_INVALID`）在 2 轮内消除；
- 失败时保留已生成幕，支持续跑；
- 费用不超单次生成的两倍。

---

### P1-1 修订解释器 agent 化

`RevisionInterpreter` 是「自然语言 → 修订 JSON」的单次结构化调用，解析失败整次修订作废。
建议：加 `validate_revision` 工具（schema + 目标幕存在性 + 时长不越界），失败带错误重试 ≤2 次。

### P1-2 发布前方案 / 文稿草稿 agent 化

`PrePublishSuggestionService:338` 已经用 `AgentExecutor.PLAN_EXECUTE` 取证，但生成段仍是一次盲写；
`CreatorWorkflowService:1462` 生成文稿草稿连校验都只有判空。
建议：接「按 evidenceRefs + 必填字段自检 → 重写」。

### P1-3 质量门覆盖模板产物

现在 `quality.py` 只跑整片（PIL 产物）。模板单幕也要跑一遍：
死镜头（模板可能有大段静止）、字幕字号（模板不画字幕，跳过）、以及「镜头是否一直在动」。
放在侧车渲染后、审片前，零额外成本（帧已经在手上）。

### P2-1 视觉审片结果进 UI + 作为发布门

现在审片结论只在接口返回里。建议：
- 执行视图/预览面板显示「审片：通过 / N 条意见」；
- 发布前把「审片未通过」作为软阻断（可勾选忽略并记录审计）。

### P2-2 前端入口缺失

`scene-templates` 只有 API，没有按钮。
建议在故事板每个场景卡片上加「生成动画 / 重新生成」，并显示耗时与轮次。

### P2-3 模板 hash 未含风格与 kit 版本

换风格、改 kit.css 都不会让旧模板失效，会出现「同一份模板在不同皮肤下走样」。
建议 `template_hash = sha256(html + styleId + kitVersion)`，`kitVersion` 用 CSS 内容哈希。

### P2-4 可视化风格编辑

现在「风格补充」是自然语言输入。若要精细控制，给三个滑杆（强调色、圆角、网格强度）+ 实时预览更可控。

### P2-5 场景级重渲染与费用

整片重渲染一次成本高。建议支持「只重渲染第 N 幕并替换」，费用按幕记。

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

| 问题 | 选项 | 建议 |
|---|---|---|
| 整片默认走代码动画还是 PIL | A 全量替换 / B 先替换 1~2 幕 / C 保持 PIL | **B**：先替换「机制类」场景（如第 3 幕），标题页仍用 PIL |
| 生成失败怎么办 | A 报错让人点重试 / B 自动回落 PIL | **B**：宁可这一幕朴素，也不要整片出不来 |
| 审片权重 | A 硬阻断 / B 软提示 | **B**：先软提示，观察 20 条再决定是否硬拦 |
| 风格默认 | A 自由（现状）/ B 预设 | **A**（用户已定） |

---

## 10. 新会话开场提示（可直接粘贴）

```
继续 E:/linkAgent/linkAgent 的 feature/production-system 分支。
先读 docs/develop/视频模板通道与Agent化-待开发清单.md。

当前状态：模板通道只做到单幕预览，整片仍是 PIL 文字卡；风格已放开（默认 free）。
下一步按文档 P0-1：把冻结的模板作为 scene.clip 注入故事板，走现有 v2 渲染通道。
要求：先做数据库表与素材登记，再改候选生成，最后跑一次整片验证并对比替换前后。
```
