# 独立 LinkAgent 评测环境

在 tools/evaluation/ 下双击 `启动评测环境.cmd`。启动器会构建一个独立后端，连上独立 MySQL、Redis，等记忆适配接口就绪后打开评测 GUI。启动本身不调用模型；在 GUI 点击运行评测后才会产生模型请求。

先自行启动 Docker Desktop，等它显示已就绪。启动器不会代开 Docker Desktop，也不会操作作者已有的容器。

| 用途 | 地址或名称 |
| --- | --- |
| GUI | `http://127.0.0.1:8768` |
| 评测后端 | `http://127.0.0.1:18081` |
| 就绪检查 | `GET /api/evaluation/capabilities`，不调用模型 |
| Compose 项目 | `linkagent-evaluation` |
| MySQL 库 | `link_agent_evaluation`，独立数据卷 |
| Redis | 专用容器，数据库 `15`，独立数据卷 |

MySQL 和 Redis 不发布宿主机端口。后端只发布本机 `18081`，不占用作者的 `8081`。容器名、卷和网络由固定 Compose 项目名隔离。

## 打开后怎么用

1. 等启动窗口显示“评测后端已就绪”。首次构建会下载 Maven、JRE 和 Java 依赖，可能较慢。
2. GUI 中选择 LongMemEval 数据集，目标地址填写 `http://127.0.0.1:18081`。
3. 按 GUI 的步骤检查连接、选择策略和裁判，再启动评测、查看结果。

如果 `8768` 已经是兼容的新 GUI 且保存目录相同，启动器直接复用。旧 GUI 或其他程序占用端口时保留原进程，在后续十个端口中寻找可用界面或已运行的兼容界面，终端显示实际地址。可显式指定起始端口：

```powershell
.\tools\evaluation\Start-Evaluation.ps1 -GuiPort 8769
```

## 模型配置和依赖

默认通过 `docker compose --env-file` 读取仓库根 `.env`，只传递回答模型 `LLM_API_KEY`、`LLM_BASE_URL`、`LLM_MODEL`，以及记忆需要的 `EMBEDDING_MODEL_TYPE`、`LLM_EMBEDDING_*`（Key 未单配时沿用现有 Compose 的 `DASHSCOPE_API_KEY` 回退）。摘要开关、阈值和保留条数也与主 Compose 的默认值一致。不会把整份 `.env` 作为容器 `env_file`，不会转交业务数据库、OSS 或其他凭证。可用 `-EnvFile` 指向单独的本地模型配置文件。不要把真实凭证提交到 Git。

后端使用独立的 `tools/evaluation/deepeval_gui/Dockerfile`，构建上下文为仓库根目录。它复用后端相同的 Maven 3.9.9/JDK 21 构建和 Spring Boot 展开布局，不要求宿主机安装 Maven。评测不需要采集和媒体处理，因此镜像不安装 Python/FFmpeg；健康检查用基础镜像的 Bash 读取协议，启动器再完整解析 JSON。

GUI 复用 `Start-EvalGui.ps1` 的独立 Python 虚拟环境。后端固定启用 `evaluation` profile 与 `AGENT_EVALUATION_ENABLED=true`，关闭媒体、知识库 RAG、网页搜索、后台记忆提取消费者和参考库维护。长期记忆仍用真实向量模型，向量保存在自己的 SQL 表中，不启动 Milvus。基准测试按题目受控调用记忆流程，避免后台任务混入对照策略。

## Schema 和数据保留

启动时从 `backend/src/main/resources/sql/init.sql` 生成 `.tmp/linkagent-evaluation/init/01-init.sql`。替换建库及 `USE` 的库名，并把幂等补列中写死的 `TABLE_SCHEMA = 'link_agent'` 改为 `TABLE_SCHEMA = DATABASE()`，让元数据检查使用同一个评测库；其余内容保持原样。初始化目录只读挂载给独立 MySQL。不会修改统一 SQL 原文件。

MySQL 官方镜像只在数据卷首次为空时执行初始化 SQL。重启环境会保留已有评测数据；以后统一 Schema 有变化时，需要对评测库明确执行升级，不会静默删除旧卷重新建库。启动器从不自动执行 `down -v`。

启动器会额外比较评测库与统一种子中的五条长期记忆相关提示词正文，不一致时停止进入 GUI。构建后端不代表提示词已经更新。核对人工改词后，可以执行 `启动评测环境.cmd -SyncMemoryPrompts`，或对已运行的评测后端执行：

```powershell
.\tools\evaluation\Sync-EvaluationMemoryPrompts.ps1 -Apply
```

不带 `-Apply` 只检查。同步仅作用于固定本机端口 `18081` 且提供隔离评测协议的实例，通过已有提示词接口更新五条正文，不执行完整 Schema 或其他种子。旧正文保存在 `.tmp/linkagent-evaluation/prompt-backups/`；同步后逐条回读验证。默认端口 `8768` 的 GUI 正在评测时拒绝同步；如果 GUI 使用其他端口，须先自行结束该界面的运行。已有历史报告不会因此改变，必须另开一轮复测。

GUI 数据集和结果仍保存在 `export/deepeval-gui/`，与数据库卷分开。

## 停止与检查

停止独立容器，保留数据：

```powershell
.\tools\evaluation\Start-Evaluation.ps1 -Stop
```

也可以在命令行运行 `启动评测环境.cmd -Stop`。该操作只针对 `linkagent-evaluation` 项目，不停止其他 Compose 项目，不终止可能被复用的 GUI。GUI 在它的窗口按 `Ctrl+C` 关闭。

只读检查 Compose 配置和仓库路径，不启动 Docker、容器或 GUI：

```powershell
.\tools\evaluation\Start-Evaluation.ps1 -CheckOnly
```

排查专用后端日志：

```powershell
docker compose --project-name linkagent-evaluation --file tools/evaluation/deepeval_gui/docker-compose.evaluation.yml --env-file .env logs --tail 100 backend
```

## 本轮验证边界

已检查 Dockerfile、统一初始化 SQL、现有配置变量及 Compose CLI 参数。Compose 配置使用 `config --quiet` 验证，不打印渲染后的密钥。PowerShell 脚本按 Windows PowerShell 兼容的 UTF-8 BOM 保存。

最初验收时 Docker daemon 离线，只有静态与协议替身检查。2026-10-16 后续已在实际 Docker 上构建并启动独立 MySQL/Redis/Java，通过真实供应商完成一题完整历史对照和长期记忆召回。首次冷启动暴露的 Schema 检查库名错误已修复。短用例用于链路验收，不代表正式准确率或压缩节省；后续结果与清理情况保存在 `历史归档中的 deepeval-memory-live-validation-2026-10-16.json`。
