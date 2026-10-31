<h1 align="center">LinkAgent</h1>

<p align="center"><strong>面向 B 站创作者的 AI 视频创作工作台</strong></p>
<p align="center">用对话完成视频创作，从第一版初稿，到下一期的灵感。</p>

<p align="center">
  <a href="#功能特性">功能特性</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#dify-集成">Dify 集成</a> ·
  <a href="#开发">开发</a> ·
  <a href="https://github.com/lin-0407/linkAgent/issues">问题反馈</a>
</p>

---

LinkAgent 是一个支持个人自托管的 AI 视频创作项目。输入想法，AI 组织文稿、分镜和素材，生成可以观看的视频初稿；提出修改意见后，继续制作新版本。已有成片也可以直接导入，进行发布前试映和发布后的评论、弹幕分析。

素材、修改意见、视频版本和观众反馈都保存在同一个创作任务中，让创作过程可以持续积累。

![LinkAgent 对话创作与视频预览](assets/readme/screenshots/creator-workspace.png)

<p align="center"><sub>对话创作与视频版本预览 · 演示任务</sub></p>

## 功能特性

### 🎬 从想法生成视频

描述主题、风格和目标时长，AI 完成文稿组织、分镜编排与视频合成，并给出这一版的创作说明。支持上传图片、视频、音频和参考文档，也支持接入配音与视频生成服务，导出 MP4 视频和 SRT 字幕。

### 💬 通过对话反复打磨

“开头短一点”“把这一段换成我上传的素材”——观看初稿后，直接用自然语言提出修改意见。每次制作保留独立版本，可以回看历史结果、继续补充素材，在同一个任务中完成多轮创作。

### 🔎 发布前试映，发布后复盘

通过语音转写、全片分析和重点片段复核，检查成片内容、字幕与表达问题。发布到 B 站后绑定 BV，采集或导入评论和弹幕，分析高频观点、争议与误解，并围绕具体反馈继续追问。

### 📚 为创作积累参考

参考案例库支持同类视频采集、主题检索和语义检索，帮助查找选题、标题与内容结构。创作助手可以查询作品状态、协助执行操作；长期记忆保存创作偏好与历史反馈，为后续创作提供上下文。

| 开始一次创作 | 浏览参考案例 |
|:---:|:---:|
| ![输入想法与素材，开始视频制作](assets/readme/screenshots/creator-start.png) | ![参考视频案例库](assets/readme/screenshots/knowledge-current.png) |

## 快速开始

推荐使用 Docker Compose 部署。需要准备文本模型 API Key、DashScope API Key 和私有 S3 兼容对象存储；默认配置使用 DeepSeek、阿里云百炼和 OSS。Python 渲染器、FFmpeg 和中文字体已包含在后端镜像中。

**1. 克隆项目并创建配置文件**

```bash
git clone https://github.com/lin-0407/linkAgent.git
cd linkAgent
cp .env.example .env
```

Windows PowerShell 使用 `Copy-Item .env.example .env`。

**2. 配置模型与存储**

编辑 `.env`，填写以下凭据。模型地址、对象存储地域和访问地址请按所用服务调整，完整参数见 [.env.example](.env.example)。

```dotenv
LLM_API_KEY=your-model-api-key
DASHSCOPE_API_KEY=your-dashscope-api-key

MEDIA_S3_ACCESS_KEY=your-storage-access-key
MEDIA_S3_SECRET_KEY=your-storage-secret-key
MEDIA_S3_BUCKET=your-private-bucket

LINKAGENT_AES_KEY=your-base64-encryption-key
```

使用 `openssl rand -base64 32` 生成 `LINKAGENT_AES_KEY`，用于加密保存的 API Key。同时修改示例中的 `MYSQL_ROOT_PASSWORD` 和 `MYSQL_PASSWORD`。

<details>
<summary>对象存储配置</summary>

Bucket 保持私有，按访问方配置地址：

| 配置项 | 访问方 |
|---|---|
| `MEDIA_S3_INTERNAL_ENDPOINT` | LinkAgent 后端 |
| `MEDIA_S3_BROWSER_ENDPOINT` | 浏览器上传和播放 |
| `MEDIA_S3_PROVIDER_ENDPOINT` | 语音转写、视频分析等模型服务 |
| `MEDIA_S3_REGION` | 对象存储地域 |

Bucket 的 CORS 需允许前端地址执行 `PUT`、`GET`、`HEAD`，允许请求头 `*`，并暴露 `ETag` 响应头。

</details>

**3. 启动服务**

```bash
docker compose up -d --build
```

打开 **[http://localhost:8088](http://localhost:8088)**，即可进入创作台。入口端口可通过 `FRONTEND_PORT` 修改。

输入想法，设置目标时长和任务预算，即可开始制作。自动配音与 AI 视频素材生成按需启用：在设置页填写供应商参数，保存后重启后端，再开启对应能力。

<details>
<summary>仅使用策划与文本功能</summary>

只体验选题讨论、发布方案等文本功能时，可以先不配置 DashScope 和对象存储。在 `.env` 中设置：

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

此模式关闭视频制作、媒体上传、试映和向量检索。默认 Compose 仍会启动 Milvus 容器。

</details>

<details>
<summary>查看日志与更新部署</summary>

```bash
docker compose ps -a
docker compose logs -f backend
```

`db-init` 是一次性数据库初始化任务，退出码为 `0` 表示执行成功。

更新前先备份数据库，保留 `.env` 并对照新版本的示例补齐配置。更新代码后执行数据库初始化：

```bash
docker compose up -d --wait mysql redis milvus
docker compose run --rm db-init
```

确认初始化成功，再构建并启动新版服务：

```bash
docker compose up -d --build backend frontend
```

</details>

## 常见问题

**需要本地 GPU 吗？**

默认通过 API 调用模型，视频在本地使用 FFmpeg 合成，不要求本机部署模型或配备 GPU。

**支持多长的视频？**

对话制作入口支持 1–180 秒的目标时长。已有视频可直接上传进入成片试映。

**如何控制制作费用？**

模型与素材生成费用由所接入的服务商收取。每个任务设置累计预算上限，内容准备和多轮制作共用这一额度；预算不足或费用待核实时会暂停。自动配音与 AI 视频素材生成默认关闭。

**可以自动投稿到 B 站吗？**

投稿由创作者自行完成。生成初稿后，仍需经过完整试映；发布后绑定 BV，即可继续收集观众反馈和复盘。

## Dify 集成

提供可直接导入的 [视频初稿工作流](integrations/dify/video-draft.yml)，支持从 Dify 发起、查询和取消制作。视频制作由 LinkAgent 后台执行，Dify 可作为外部工作流入口。工作流使用 Dify 1.18.0 / DSL 0.7.0 格式。

<details>
<summary>配置与调用</summary>

在 LinkAgent 的 `.env` 中启用集成，重启后端：

```dotenv
LINKAGENT_DIFY_ENABLED=true
```

导入工作流后，将 `LINKAGENT_BASE_URL` 设置为 Dify 容器可访问的 LinkAgent 地址，不带末尾斜杠。

Docker Desktop 可通过 `host.docker.internal` 访问宿主机服务；同一 Docker 网络可使用服务名。访问内部地址时，还需配置 Dify SSRF 代理的 `SSRF_PROXY_ALLOW_PRIVATE_DOMAINS` 或 `SSRF_PROXY_ALLOW_PRIVATE_IPS` 白名单。

先在 LinkAgent 创建任务，再使用工作流的 `task_id` 选择操作：

| `action` | 用途 |
|---|---|
| `workspace` | 获取版本列表与 `runtime.workspaceRevision` |
| `start` | 按指定时长与预算发起初稿或修改版 |
| `status` | 通过 `draft_id` 查询制作状态 |
| `cancel` | 请求取消指定版本的制作 |

`start` 需要唯一的 `request_key` 和 `start_json`。参数示例：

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

`expectedWorkspaceRevision` 使用 `workspace` 的查询结果，预算填写实际授权的任务累计金额。制作修改版时，将 `baseDraftId` 设为最新版本 ID，并在 `instruction` 中填写修改意见。

工作流返回 `http_status` 和 JSON 字符串 `response`。`202` 表示已受理，后续通过 `status` 查询；`COMPLETED` 表示初稿完成，`WAITING_USER` 表示需要处理返回的问题后继续。取消请求不代表供应商立即停止或退费。

请求结果不确定时，使用相同的 `request_key` 和原始 `start_json` 重试。每次工作流只执行一次操作。接口定义见 [DifyDraftController](backend/src/main/java/com/link/linkagent/integration/dify/DifyDraftController.java)。

</details>

## 开发

前后端分离：Vue 提供创作界面，Spring Boot 负责 API、Agent 编排和后台任务，Python 与 FFmpeg 负责视频合成。

| 模块 | 技术 |
|---|---|
| [前端](frontend/) | Vue 3、TypeScript、Vite、Pinia |
| [后端](backend/) | Java 21、Spring Boot 3.5、Spring AI |
| [视频渲染](renderer/) | Python 3.12、FFmpeg / FFprobe |
| 数据存储 | MySQL、Redis、Milvus、S3 兼容对象存储 |
| [部署](docker-compose.yml) | Docker Compose、Nginx |

<details>
<summary>本地运行</summary>

准备 JDK 21、Maven 和 Node.js `^20.19.0 || >=22.12.0`，在仓库根目录启动依赖服务：

```bash
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --wait mysql redis milvus
docker compose -f docker-compose.yml -f docker-compose.local.yml run --rm db-init
```

通过环境变量或本机 `backend/src/main/resources/application-dev.yml` 配置数据库、Redis 和模型。Maven 不会自动读取根目录 `.env`；数据库密码与 Compose 的 `MYSQL_PASSWORD` 保持一致，MySQL、Redis、Milvus 的本地端口分别为 `3306`、`6380`、`19530`。

启动后端：

```bash
cd backend
mvn spring-boot:run
```

后端默认端口为 `8081`。在 `frontend/.env.local` 中设置 `VITE_API_PROXY_TARGET=http://localhost:8081`，另开终端启动前端：

```bash
cd frontend
npm ci
npm run dev
```

本机运行视频制作还需安装 [渲染依赖](renderer/requirements.txt)、FFmpeg/FFprobe 和中文字体，并配置 `CREATOR_CREATION_RENDERER_*` 对应的解释器、模块、工作目录和字体路径。

后端测试：在 `backend` 目录执行 `mvn test`，部分集成测试需要 Docker/Testcontainers。前端构建：在 `frontend` 目录执行 `npm run build-only`。

</details>

## 参与项目

欢迎通过 [Issues](https://github.com/lin-0407/linkAgent/issues) 反馈问题、提出功能建议，或提交 Pull Request。

报告问题时，请附上复现步骤、运行环境和相关日志，并移除 API Key、存储凭据等敏感信息。
