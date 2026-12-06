<div align="center">

# LinkAgent

**面向 B 站创作者的自托管 AI 视频创作工作台**

从一句话想法生成可观看的视频初稿，完成发布前成片试映与发布后观众复盘。

<p>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-2563eb.svg" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/Java-21-orange.svg" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5-6db33f.svg" alt="Spring Boot 3.5" />
  <img src="https://img.shields.io/badge/Spring%20AI-1.1-6db33f.svg" alt="Spring AI 1.1" />
  <img src="https://img.shields.io/badge/Vue-3-42b883.svg" alt="Vue 3" />
  <img src="https://img.shields.io/badge/Docker%20Compose-Ready-2496ed.svg" alt="Docker Compose" />
</p>

<p>
  <a href="#工作流程">工作流程</a> ·
  <a href="#核心能力与界面">核心能力</a> ·
  <a href="#系统架构">系统架构</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#dify-集成">Dify 集成</a> ·
  <a href="#本地开发">本地开发</a> ·
  <a href="#常见问题">常见问题</a>
</p>

</div>

---

**LinkAgent** 是一个可个人自托管的 AI 视频制作与创作管理工作台。

不需要在文案工具、剪辑软件和数据分析表格之间来回切换——输入选题想法并设定预算上限，AI 自动整理制作简报、多幕故事板与动画画面，通过本地 FFmpeg 合成带字幕的 MP4 视频初稿；后续可在同一任务中反复提意见改版、做发布前全片试映，发布到 B 站后再绑定 BV 号采集评论弹幕做深度复盘。

<p align="center">
  <img src="docs/assets/screenshots/creator-workspace.png" alt="LinkAgent 制作蓝图、多幕故事板与样片预览" width="100%" />
  <br />
  <sub>制作简报、多幕故事板编排、质量提示、样片预览与累计预算控制</sub>
</p>

## 工作流程

LinkAgent 将视频创作的五个阶段串联在同一条任务线里：素材、历次版本、试映问题清单和观众反馈持续沉淀，复盘结论可直接带入下一期选题。已有成片也可以跳过制作，直接进入发布前试映。

<p align="center">
  <img src="docs/assets/diagrams/creator-workflow.svg" alt="LinkAgent 创作者全链路闭环图" width="100%" />
</p>

## 核心能力与界面

### 1. 从想法起步，策划与分镜一体化

- **低门槛起稿**：写下想法、拖入图片/视频/音频或参考文档，设定目标时长和累计预算上限即可开拍；全程受预算门禁约束，费用待核实时自动暂停。
- **AI 对话策划**：可选打开策划工具，由 AI 生成多组候选标题、视频简介、推荐标签与分区建议，保留完整沟通与执行过程。
- **多版迭代与断点续跑**：基于故事板通过 HTML 代码动画侧车 + Python/FFmpeg 合成 MP4 与 SRT 字幕，可按需开启配音和 AI 视频素材；分镜准备或合成中断后可沿用原授权与进度续跑。

| 新建视频入口 | AI 对话策划与发布方案 |
| :---: | :---: |
| <img src="docs/assets/screenshots/creator-start.png" alt="新建视频入口" width="100%" /> | <img src="docs/assets/screenshots/publishing-plan.png" alt="AI 对话策划与发布方案" width="100%" /> |

### 2. 发布前成片试映，问题定位到具体片段

上传已有成片或选中初稿后，一次提交即可在后台完成媒体探测、语音转写（ASR）、全片多模态分析（VL）与重点片段复核：

- 在报告中直接播放问题片段、查看转写依据并按优先级逐条确认；
- 采纳的待修改项自动整理为带时间戳的清单，一键带回创作台生成新版；
- 试映确认后可直接从报告入口绑定并核对 B 站 BV 号。

<p align="center">
  <img src="docs/assets/screenshots/media-preflight.png" alt="成片试映与问题定位复核" width="100%" />
  <br />
  <sub>成片试映流水线：成片预览、全片分析结论、分优先级问题确认与发布后 BV 绑定入口</sub>
</p>

### 3. 发布后观众反馈复盘与多项目统筹

- **后台采集与分类**：绑定 BV 后在后台读取评论与弹幕（也支持文件导入），原文立即可查，模型分类、反馈分析与总体复盘在后台运行并支持刷新恢复进度。
- **可追溯的复盘建议**：每条行动建议可展开对应的观众评论或弹幕原文，支持一键带入下一期视频构思。
- **参考案例库、创作助手与长期记忆**：支持 B 站同类热门案例采集与向量语义检索；创作助手可查询项目状态并调用平台工具（附带证据置信度审计）；长期记忆自动沉淀创作偏好。

<p align="center">
  <img src="docs/assets/screenshots/projects-list.png" alt="项目列表与多阶段进度追踪" width="100%" />
  <br />
  <sub>按创作、成片试映、观众反馈、总体复盘筛选全部项目，实时追踪后台任务进度</sub>
</p>

## 系统架构

后端采用 Spring Boot 3.5 + Spring AI 负责多 Agent 编排、RAG 检索与后台任务调度；HTML 代码动画渲染独立运行于无外网的 `template-net` 隔离侧车容器，成片由后端容器内的 Python + FFmpeg 合成，不依赖本机 GPU。

<p align="center">
  <img src="docs/assets/diagrams/architecture.svg" alt="LinkAgent 系统技术架构图" width="100%" />
</p>

### 技术栈与目录结构

| 目录 / 模块 | 技术实现 | 职责 |
| :--- | :--- | :--- |
| [frontend/](frontend/) | Vue 3、TypeScript、Vite、Pinia、Nginx | 创作台、试映播放器、反馈复盘、案例库与记忆管理界面 |
| [backend/](backend/) | Java 21、Spring Boot 3.5、Spring AI 1.1 | REST/SSE 接口、多 Agent 编排、RAG、预算账本与后台任务 |
| [renderers/ffmpeg/](renderers/ffmpeg/) | Python 3.12、FFmpeg / FFprobe、Noto CJK | 音视频探测、画面拼接、混音、字幕对齐与 MP4/SRT 合成 |
| [renderers/html/](renderers/html/) | Node.js、HyperFrames、本地 GSAP | 无外网隔离侧车，将冻结 HTML 渲染为无声动画片段 |
| [integrations/](integrations/) | B 站采集脚本、Dify DSL (`1.18.0`) | 参考案例/反馈数据采集与外部 Dify 工作流接入 |
| [tools/evaluation/deepeval_gui/](tools/evaluation/deepeval_gui/) | DeepEval、独立 Compose 环境 | 记忆与 Agent 能力的本地自动化评测工具 |
| 数据存储 | MySQL 8.4、Redis 7.4、Milvus 2.4、私有 S3/OSS | 业务状态、短期记忆、1024 维向量索引与私有媒体存储 |

## 快速开始

推荐使用 **Docker Compose** 部署。你需要准备：

- 一个 OpenAI 兼容的文本推理模型 API Key（默认使用 DeepSeek）；
- 阿里云百炼 `DASHSCOPE_API_KEY`（用于语音转写、视频多模态分析与文本向量化）；
- 一个私有 S3 兼容对象存储 Bucket（如阿里云 OSS、MinIO、RustFS）。

### 1. 克隆仓库并准备配置文件

```bash
git clone https://github.com/lin-0407/linkAgent.git
cd linkAgent
cp .env.example .env
```

Windows PowerShell 使用 `Copy-Item .env.example .env`。

### 2. 填写模型、存储与加密凭据

编辑 `.env`，填写必填项（同时修改默认数据库密码 `MYSQL_ROOT_PASSWORD`、`MYSQL_PASSWORD`；完整参数说明见 [.env.example](.env.example)）：

```dotenv
LLM_API_KEY=your-model-api-key
DASHSCOPE_API_KEY=your-dashscope-api-key

MEDIA_S3_ACCESS_KEY=your-storage-access-key
MEDIA_S3_SECRET_KEY=your-storage-secret-key
MEDIA_S3_BUCKET=your-private-bucket

# 用于 AES 加密保存在数据库中的供应商 API Key，可用 openssl rand -base64 32 生成
LINKAGENT_AES_KEY=your-base64-encryption-key
```

<details>
<summary>对象存储地址与 CORS 配置说明</summary>

Bucket 保持**私有权限**，按不同访问方配置访问地址：

| 配置项 | 访问方 |
| :--- | :--- |
| `MEDIA_S3_INTERNAL_ENDPOINT` | LinkAgent 后端容器 |
| `MEDIA_S3_BROWSER_ENDPOINT` | 浏览器预签名直传与视频播放 |
| `MEDIA_S3_PROVIDER_ENDPOINT` | 语音转写、视频分析等外部模型服务（短时签名读取） |
| `MEDIA_S3_REGION` | 对象存储地域 |

Bucket 的 CORS 规则需允许前端访问地址执行 `PUT`、`GET`、`HEAD`，允许请求头 `*`，并暴露 `ETag` 响应头。

</details>

### 3. 一键启动服务

```bash
docker compose up -d --build
```

启动完成后访问 **[http://localhost:8088](http://localhost:8088)**（端口可通过 `.env` 中的 `FRONTEND_PORT` 调整）。

> 自动配音与 AI 视频素材生成默认关闭。如需启用，可在页面右上角设置页填写供应商参数并保存，重启后端后再开启对应能力。

<details>
<summary>仅体验选题策划与文本功能（无需配置 DashScope 与对象存储）</summary>

如果只想先体验选题策划、发布方案和文本对话能力，可在 `.env` 中关闭媒体、制作和向量检索：

```dotenv
CREATOR_MEDIA_ENABLED=false
CREATOR_CREATION_WORKER_ENABLED=false
CREATOR_CREATION_RENDERER_ENABLED=false
CREATOR_CREATION_MEDIA_ENABLED=false
VECTOR_STORE_TYPE=none
EMBEDDING_MODEL_TYPE=none
CREATOR_FEEDBACK_RAG_ENABLED=false
KNOWLEDGE_RAG_ENABLED=false
```

> 默认 `docker-compose.yml` 仍会拉起 Milvus 容器，该模式下不会向其写入或查询数据。

</details>

<details>
<summary>查看日志与版本升级</summary>

```bash
# 查看各容器状态（db-init 为一次性初始化任务，退出码 0 即成功）
docker compose ps -a

# 跟踪后端日志
docker compose logs -f backend
```

更新代码升级前请先备份 MySQL 数据，保留现有 `.env` 并对照 `.env.example` 补齐新增项：

```bash
docker compose up -d --wait mysql redis milvus
docker compose run --rm db-init
docker compose up -d --build backend node-render frontend
```

</details>

## Dify 集成

仓库内置可直接导入的 [视频初稿工作流](integrations/dify/video-draft.yml)（适配 Dify `1.18.0` / DSL `0.7.0`），支持把 Dify 作为外部编排入口发起、查询或取消 LinkAgent 的后台视频制作。

<details>
<summary>展开查看 Dify 集成配置与调用参数</summary>

1. 在 LinkAgent 的 `.env` 中开启开关并重启后端：

```dotenv
LINKAGENT_DIFY_ENABLED=true
```

2. 将 `integrations/dify/video-draft.yml` 导入 Dify，并将环境变量 `LINKAGENT_BASE_URL` 设为 Dify 容器可访问的 LinkAgent 地址（末尾不带斜杠）。如访问宿主机或内网地址，需在 Dify 的 SSRF 代理白名单中添加 `SSRF_PROXY_ALLOW_PRIVATE_DOMAINS` 或 `SSRF_PROXY_ALLOW_PRIVATE_IPS`。

3. 先在 LinkAgent 中创建任务获取 `task_id`，通过工作流的 `action` 参数执行操作：

| `action` | 说明 |
| :--- | :--- |
| `workspace` | 获取版本列表与当前 `runtime.workspaceRevision` |
| `start` | 传入唯一 `request_key` 与 `start_json`，发起初稿或修改版制作 |
| `status` | 通过 `draft_id` 查询后台制作状态（`COMPLETED` / `WAITING_USER` 等） |
| `cancel` | 请求取消指定版本的后台制作 |

`start_json` 参数示例：

```json
{
  "expectedWorkspaceRevision": -1,
  "baseDraftId": null,
  "instruction": "",
  "budgetLimitCny": 5,
  "targetDurationMs": 30000,
  "assetIds": []
}
```

网络超时或结果不确定时，可使用相同的 `request_key` 和原始 `start_json` 幂等重试。完整接口契约见 [DifyDraftController.java](backend/src/main/java/com/link/linkagent/integration/dify/DifyDraftController.java)。

</details>

## 本地开发

<details>
<summary>展开查看本机前后端与渲染器开发步骤</summary>

本机开发需准备 **JDK 21**、**Maven** 和 **Node.js**（`^20.19.0 || >=22.12.0`）。

**1. 启动本地依赖服务**（MySQL `:3306`、Redis `:6380`、Milvus `:19530`）：

```bash
docker compose -f docker-compose.yml -f deploy/compose.local.yml up -d --wait mysql redis milvus
docker compose -f docker-compose.yml -f deploy/compose.local.yml run --rm db-init
```

**2. 启动后端**（通过环境变量或本机 `backend/src/main/resources/application-dev.yml` 配置数据库、Redis 与模型；默认端口 `8081`）：

```bash
cd backend
mvn spring-boot:run
```

> 从旧目录布局更新后，建议先在 `backend` 目录执行一次 `mvn clean`。

**3. 启动前端**（在 `frontend/.env.local` 中设置 `VITE_API_PROXY_TARGET=http://localhost:8081`）：

```bash
cd frontend
npm ci
npm run dev
```

**4. 本机视频渲染依赖**：如需在本机直接跑通视频合成，还需安装 [renderers/ffmpeg/requirements.txt](renderers/ffmpeg/requirements.txt)、FFmpeg/FFprobe 与中文字体，并配置 `CREATOR_CREATION_RENDERER_*` 指向 `renderers/ffmpeg`。

**常用验证命令**：
- 后端测试：`cd backend && mvn test`（部分集成测试依赖 Docker / Testcontainers）
- 前端构建：`cd frontend && npm run build-only`

</details>

## 常见问题

**需要本地 GPU 吗？**  
不需要。大模型推理与多模态分析通过 API 调用，成片在本地由 FFmpeg 合成，普通 CPU 机器即可运行。

**支持制作多长的视频？**  
新建对话创作入口支持 1–180 秒目标时长；对于已有更长成片，可以直接上传进入成片试映和复盘链路。

**如何避免 AI 调用费用失控？**  
所有模型与素材调用均在任务累计预算上限内执行；系统维护独立费用账本，预算不足或账单待核实时会自动暂停。高成本的自动配音和 AI 视频素材生成默认关闭，需手动授权开启。

**可以自动投稿到 B 站吗？**  
不支持自动投稿。视频仍由创作者人工确认试映结果后自行发布，发布完成后在 LinkAgent 中绑定 BV 号，即可继续采集评论弹幕并进行复盘。

## 参与项目

欢迎通过 [Issues](https://github.com/lin-0407/linkAgent/issues) 反馈 Bug、提出功能建议或提交 Pull Request。提交问题时请尽量附上复现步骤、运行环境和日志片段，并注意移除 API Key、对象存储密钥等敏感信息。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。部分内置动画技能与组件参考了开源项目的结构并保留了独立归属说明，详见 [NOTICE.md](backend/src/main/resources/creator-animation/licenses/NOTICE.md)。
