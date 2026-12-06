# DeepEval 本地记忆评测 GUI

这是独立运行的本地开发工具。DeepEval 负责评分，网页负责数据、执行、进度、逐题结果和回归比较。Java 侧新增只在隔离 `evaluation` profile 开启的记忆适配接口，复用实际记忆管线；不进入创作者页面，不改变数据库 Schema，也不改 Python Agent 迁移代码。

## 推荐入口与四步流程

先启动 Docker Desktop，等待后台就绪，再在 tools/evaluation/ 下双击 `启动评测环境.cmd`。它构建独立的 Java 后端、MySQL 和 Redis，后端地址为 `http://127.0.0.1:18081`；读取现有根 `.env` 的回答模型和记忆向量化配置，不要求另填评分模型 Key。具体环境边界见 [独立环境说明](EVALUATION_ENVIRONMENT.md)。

1. **选择数据**：官方 LongMemEval oracle 已预装，500 道题包含原历史、日期、问题和标准答案。点击“用前 10 题检查连通”进入配置，不需要手工添加数据。
2. **连接与配置**：检查 `18081` 的隔离评测接口，确认目标实例和本次模型调用，再点击“开始评测”。接口检查和选题不调用模型。
3. **运行进度**：平台保留原始历史，通过项目真实记忆流程生成被测回答，再交 DeepEval 评分。逐条保存回答、分数、错误、用量和清理结果。
4. **报告与回归**：查看本次概览和逐题原文；选同一数据及评分条件的两次运行，比较改善、退步与完整可比的 token 用量。完整历史对照策略和外部裁判在高级设置中。

“0/500 条被测回答”表示尚未运行系统，不表示题目为空。官方文件本来就不包含被测系统的回答，平台自动生成，无需手写。前 10 题仅检查连通，不代表官方全量成绩。

旧 GUI 或其他程序占用 `8768` 时，启动器保留原进程，在后续十个端口内寻找可用界面；已运行且兼容、保存目录相同的新版 GUI 会直接复用，不创建第二个执行器。终端会显示实际地址。

## 启动

在 tools/evaluation/ 下双击 `启动评测GUI.cmd`，浏览器会打开 `http://127.0.0.1:8768`。终端按 Ctrl+C 停止。

也可以在项目根目录执行：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\tools\evaluation\Start-EvalGui.ps1
```

启动脚本将依赖安装到独立的 `tools/evaluation/.venv`。首次运行需要网络。DeepEval 固定为 4.3.0，完整依赖快照见 `requirements.lock.txt`。默认只监听 `127.0.0.1`，不连接 Confident AI 云平台。

自定义端口并禁止自动打开浏览器：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\tools\evaluation\Start-EvalGui.ps1 -Port 8769 -NoBrowser
```

## 构造样例：仅检查工具本身

1. 在“数据集”点击“载入样例”，审阅每条对话、探测问题和标准答案，再保存新快照。
2. 在“运行评测”选择该快照，执行方式使用“已有响应评分”，只勾选“事实核对”。
3. 开始评测，在“运行记录”查看每条实际回答和标准答案。
4. 样例会得到 3 条通过、1 条未通过。第二条录制响应故意把中文注释写成英文，用于验证失败结果能够被保留。这个结果不代表 LinkAgent 的实际表现。
5. 编辑第二条的录制响应，改成正确答案，保存新快照并再运行一次。在“回归对比”选择两次运行，可以看到 1 条改善、通过率增加 25 个百分点。

修改录制输出不改变题目指纹；修改题目、历史、证据或标准答案会改变指纹，不能和原基线直接比较。评分指标、阈值、裁判配置、重复次数、DeepEval 版本和评分规则也必须一致。

## 数据格式与审阅

`datasets/memory_draft.json` 是最小构造草案，不是正式金标准集。每条用例包括：

| 字段 | 含义 |
|---|---|
| `id`、`name`、`category` | 稳定题号、名称与分类 |
| `sessions[].turns[]` | 已有对话。普通轮用 `role`、`content`；工具步骤是成对两条：assistant 工具调用轮 `{"role":"assistant","content":"","tool_call_id","tool_name","tool_arguments"}` + tool 结果轮 `{"role":"tool","content","tool_call_id","tool_name"}`，同一 `tool_call_id` 配对；`role` 支持 `user` / `assistant` / `tool` |
| `query` | 最后发给被测系统的探测问题 |
| `expected_output` | 独立标准答案，只供评分 |
| `actual_output` | 录制结果评分时的真实响应；真实接口回放不读取它 |
| `assertion` | `json` 精确比较 JSON 值与字段；`exact` 做 NFKC、大小写和首尾空白归一化后精确比较 |
| `probe_session` | `new` 使用新会话；`last` 接续最后一个历史会话 |
| `notes` | 标注证据、被取代信息、一次性要求、数据来源及已知边界 |

支持 JSON 对象、JSON 用例数组和 JSONL。页面可直接编辑问题、答案和录制响应，完整历史及元数据可在 JSON 编辑器调整。保存会新建快照，不覆盖旧运行中的数据。

真实接口回放前必须把数据状态从 `draft` 改为 `approved`。这只是确认数据已审阅，不代表它已经通过评测。

### 官方 LongMemEval 数据

可导入含 `question_id`、`haystack_sessions`、`haystack_dates`、`answer` 的原始列表。工具保留原会话、日期、证据会话和轮次标记；若每条记录带有被测系统生成的 `hypothesis`，可以转成已有响应评分。

官方数据现在通过“LinkAgent 记忆评测”适配入口自动生成回答。历史中的助手回复保持原文，不再重新生成；导入任务不含标准答案、`has_answer` 或证据 ID。标准答案只在独立评分阶段交给裁判。旧聊天回放模式仍禁止处理原始官方历史。

预装数据固定为 cleaned 仓库 revision `98d7416c24c778c2fee6e6f3006e7a073259d48f`，原始文件 15,388,478 字节，SHA256 为 `821a2034d219ab45846873dd14c14f12cfe7776e73527a483f9dac095d38620c`。下载后先核对大小、SHA256 与 500 题数量，再保存快照；重启离线复用缓存，重复点击不会重复建同一数据。MIT 许可证随缓存保留。

oracle 仅保留证据会话，不能代替包含长历史干扰的 S/M 版本，也不能证明压缩节省。官方数据中整数答案、未排序会话、助手开头与相邻同角色均保留。题型评分沿用固定官方规则，输出改成严格 JSON；不是论文成绩复现。

单次导入限制为 64MB；更大的数据需先按固定题号提取子集并保留题号清单。

## 真实 LinkAgent 回放

下列旧聊天接口回放只适用于自建数据。主界面默认的原始历史适配见下一节。

1. 准备独立测试实例，填写后端地址，例如 `http://127.0.0.1:8081`。
2. 选择已审阅的自定义数据集、执行模式和“真实接口回放”。
3. 确认目标为独立测试实例并允许本次模型调用。
4. 工具按顺序向 `/api/agent/chat/stream` 发用户消息。历史中的助手消息不会作为用户请求发送；实际模型回答会保存到运行结果。
5. 每个用例、每次重复使用新的 `eval-…` 测试身份。同一用例内更换会话时保留身份，以验证跨会话记忆。
6. 只有收到 `done` 且没有 `error`、有完整回答时才评分。流中断单列为执行错误。
7. 报告保存实际会话 ID、测试身份、长期记忆快照和压缩事件，方便核对。

真实回放会在目标实例留下会话和记忆。当前工具不自动删除目标数据库记录；应使用可销毁的独立测试实例，或按照结果中的测试身份和会话 ID 清理。不要把作者日常实例当作测试实例。

“每个历史会话后的等待”只定义采样时机，不证明后台任务已经结束。正式评测需要额外确定异步任务完成条件，不能靠多等几秒推断已完成。

## 原始历史与真实记忆适配

专用 Java 接口为 `/api/evaluation/capabilities`、`/memory/cases`、`/memory/cases/{id}`、`/memory/cases/{id}/cancel`、`/judge`，均使用 `/api/evaluation` 前缀。默认部署不注册这些路由。独立实例必须显式启用 `evaluation` profile 与 `AGENT_EVALUATION_ENABLED=true`，使用 `link_agent_eval` 前缀数据库、非零 Redis 库，并关闭默认记忆消费者。

`long_term` 策略原样写入会话消息，复用 `AgentExecutor` 上下文组装、每轮重要性评分、预算、真实队列、两阶段抽取及写入决策。评测线程逐条消费实际入队任务，成功、失败、取消都有明确返回；未达到预算的尾部不强制提取，也不为基准改写只保存稳定偏好的业务提示词。探测使用新会话，只读实际召回记忆，不把旧历史重新塞回去。

`full_history` 使用原始带时间历史作对照。两种策略共用相同模型、文本 reader 和系统提示，避免把工具调用差异混入记忆效果。这里评测真实记忆管线，不宣称完成整套 Agent 工具能力验收。

### 工具执行记录（原生两条消息）

2026-10 起生产会话按 OpenAI/DeepSeek 原生协议记录工具步骤：assistant 工具调用一条（`content` 可以为空，带
`tool_call_id`、`tool_name`、`tool_arguments`）+ tool 结果一条（带同一个 `tool_call_id` 和 `tool_name`）。
评测协议同步支持这种回合：

- 导入时按消息表现有 `role` 和三个工具字段原样保留；`normalize_dataset` 校验 `tool_call_id` / `tool_name` 不超过 64 字符、
  `tool_arguments` 不超过 2000 字符，并校验每条 tool 结果和前面的调用一一配对、名字一致。
- assistant 只有带 `tool_call_id` 时 `content` 才允许空串；普通 user/assistant 轮 `content` 仍必须非空。未知 role 仍拒绝。
- 工具调用/结果轮不触发 `prepare` / `afterTurn`，不参与长期记忆重要性预算与消息区间；它们只是当初那一轮的执行记录。
- `KnowledgeRetentionMetric` 的 DeepEval `Turn` 只接受 user/assistant，构造 case 时过滤 tool 轮和带 `tool_call_id` 的
  assistant 调用轮；运行结果里的原始 turns 保留全部字段（供回看）。
- 摘要压缩后保留尾部的预算在 `/api/evaluation/capabilities` 的 `memory_config.summary_retained_tokens`（默认 16000）。

25 题「摘要压缩 · 25 题（工具原生消息形态）」已按这个形态重建：用户短句 + 每轮 8~15 对（assistant 工具调用、tool 结果）
+ assistant 最终回答（300~1500 字），工具结果 800~2000 字；事实原文埋在 tool 结果里，旧 25 题数据集保留作对照。
数据集注册在 `export/deepeval-gui/datasets/`，清单见 `export/deepeval-gui/analysis/summary-compression-tool-cases-2026-10-18.json`。

日期作为单独元数据传入提取、摘要和复核，原内容不变。线程中传播同一观察上下文；异步模型调用实际结束后才结算。Future 取消并不证明底层 HTTP 结束，超时未退出时会报错并保留清理问题，不把缺失费用当零。

每题生成独立 `eval-…` 身份。平台拿到回答、记忆快照和用量后自动删除该任务自己的 SQL/Redis/会话数据；失败和取消也尝试清理。运行中的任务不能删除，清理失败在结果里明确保存，不会删除其他身份。原始窗口采样仍为高级旧模式，不能替代逐题用量。

## DeepEval 指标与裁判

- **事实核对**：继承 DeepEval `BaseMetric`。适合结构化答案与明确短答案，不调用模型。JSON 字段顺序可变，但字段和值必须一致。自由文本的合理同义表达不宜使用精确比较。
- **LongMemEval 题型评分**：主默认指标，同样继承 `BaseMetric`。固定官方源码 commit `9e0b455f4ef0e2ab8f2e582289761153549043fc` 的六类与拒答规则，区分偏好、知识更新和时间误差容忍；严格解析 `is_correct` 与 `reason`，非法响应列为执行错误。
- **G-Eval 答案正确性**：使用 DeepEval 原生 `GEval`。根据标准答案评分，固定评分步骤，不在每次运行时重新生成评分口径。
- **Knowledge Retention**：使用 DeepEval 原生 `KnowledgeRetentionMetric`，检查整段对话的信息遗忘。它是模型评分，不能包装成客观准确率。

启用模型指标时，填写兼容接口 Base URL、模型名和 API Key。Base URL 包含供应商要求的 `/v1` 等路径，不是某个完整的 `chat/completions` 地址。API Key 只在本次后台任务中使用，不写入数据集、运行配置和结果文件；也可以设置 `EVAL_JUDGE_API_KEY`。

模型调用不会自动无限重试；失败会保留为执行错误。停止操作会停止后续请求，已经发送的网络请求可能要等返回或超时，供应商侧仍可能计费。

主默认 `judge.kind=linkagent` 通过隔离实例已有模型评分，不在 GUI 再填一套 Key。高级 `external` 才使用兼容接口 URL、模型和 Key。两种情况下评分 token 都独立记录，实际回答/评分模型变化时会拒绝将其直接解释为记忆策略优化。

## Token 口径

裁判模型的输入和输出 token 独立记录，不计入 LinkAgent 系统开销。用量缺失时会标明缺失。

向量模型没有文本输出，其 `completion_tokens` 在原始调用中仍为 null；汇总输出 Token 时只计文本模型，不能把“不适用”算成缺失。文本模型确实缺输出用量，或向量模型缺输入用量时，仍标为不完整。

真实回放可勾选“独立实例窗口用量采集”。工具记录运行开始前的调用日志 ID，在结束时读取 `/api/llm-usage/calls`，保存新增日志。这个数字是**运行窗口内采样**：

- 只有目标确为独立实例时，才有归因意义。
- 后台任务可能尚未结束，不能称为全部记忆维护开销。
- 原始日志保留模型分类、业务场景与缺失用量信息；TEXT、EMBEDDING 等需分开解读。
- 未采集或采集失败显示“未采集”，不能填成零。

原始历史适配由目标按任务身份回传实际调用明细，包含回答与记忆处理，评分独立。没有用量时保持 null；只有两次逐题用量都完整才计算候选减基准的 token 差。不同模型类别仍需看明细，token 合计不等于费用。旧模式窗口采样不自动推断节省。

## 本地保存与命令行回归

数据默认保存在 `export/deepeval-gui/datasets/`，运行快照和结果在 `export/deepeval-gui/runs/`。重启后会恢复历史记录，未结束的旧任务标为中断。目录位于已有的本地导出范围，不会混入 Java 业务表。

同一执行链也可从命令行运行，便于后续接 CI。以下示例故意包含一条错误响应，因此退出码为 1：

```powershell
.\tools\evaluation\.venv\Scripts\python.exe -X utf8 -m tools.evaluation.deepeval_gui.engine --dataset tools/evaluation/deepeval_gui/datasets/memory_draft.json --config tools/evaluation/deepeval_gui/datasets/rules_config.json
```

全部通过时退出码为 0。出现未通过、执行错误或中断时退出码非零。

真实对接的配置模板为 `datasets/linkagent_config.json`，默认未允许模型调用。正式方案确认后，在自己的配置副本中明确设置调用与隔离实例选项。官方原始缓存可直接作为 CLI 数据输入，程序会复核其哈希并自动适配，不需手写回答。CLI 与 GUI 共用执行链；并行 CI 请使用单独的 `--data-dir`，避免与交互界面共用运行目录。

## 初版工具验证

后续真实环境验收已经完成：独立 Docker MySQL/Redis/Java、实际文本与向量模型、DeepEval 规则与 G-Eval 评分、真实报告浏览器流程均已检查。新增 `datasets/memory_smoke.json` 为一题最小构造用例，不预填实际回答，不代表正式准确率。完整历史与长期记忆两种策略均答出 90 秒；短样本的长期记忆总开销更高，不能据此宣称 Token 优化。报告见 `历史归档中的 记忆系统真实联调记录.md` 与 `历史归档中的 deepeval-memory-live-validation-2026-10-16.json`。下面保留初版验证记录。

2026-10-16，Python 3.12.14、DeepEval 4.3.0：

```powershell
.\tools\evaluation\.venv\Scripts\python.exe -X utf8 -m pytest tools/evaluation/deepeval_gui/tests/test_tool.py -q -p no:cacheprovider --basetemp .tmp/deepeval-gui-validation-01
```

实际结果：10 项通过。覆盖真实 DeepEval 规则评分、原生 G-Eval 配合本地兼容协议模拟裁判、会话隔离、标准答案不进入目标请求、SSE 截断、停止后不再请求后续用例、回归条件检查、密钥不落盘、原始基准保护、本地接口与命令行退出码。

关闭执行器时增加线程锁保护后，另用 `-k 'cancel or http_roundtrip' --basetemp .tmp/deepeval-gui-validation-final` 定向复查，实际结果 2 项通过、8 项未选择。Windows PowerShell 实际执行 `Start-EvalGui.ps1 -Port 8769 -NoBrowser` 后，`GET /api/status` 返回 DeepEval 4.3.0、无活动任务、默认本地保存目录；未创建正式评测记录。

Edge 无头浏览器实际操作了载入、保存、编辑、运行、原文查看、导出和回归比较；构造结果为基准 3/4、候选 4/4，显示改善 1 条、提高 25 个百分点。390px 视口下四个页面均无整页横向溢出，无页面脚本错误。

验证没有访问作者的真实 Java 服务、数据库、Redis 或媒体，没有使用付费模型。没有验证真实供应商评分质量、真实异步记忆链路、官方基准全量成绩或并发吞吐量。验证进程和临时用例数据在交付前清理，预览截图与测试说明作为证据保留。

## 最新适配验证：2026-10-16

- Python：`python -X utf8 -m pytest tools/evaluation/deepeval_gui/tests -q -p no:cacheprovider --basetemp .tmp/deepeval-platform-final-tests`，47 项通过，覆盖官方缓存、完整性、无泄漏原始历史、生成/评分/清理、取消、严格裁判、回归、精简轮询与完整导出。
- Java：Maven `-f backend/pom.xml '-Dtest=MemoryEvaluationServiceTest,MemoryObservationContextTest,LongTermMemoryExtractionCoordinatorTest,SummaryMemoryTest,AgentExecutorLongTermMemoryTest,MemoryCallTimeoutTest,SummaryFactExtractorTest,SummaryReviewerTest,MemoryExtractionWorkerTest' test`，71 项通过。覆盖真实控制器 JSON 契约、默认 profile 无导入路由、隔离限制、原消息写入/真实管线入口、失败/取消、未知用量、观察时间与异步收尾；模型和持久层使用替身。
- Edge：500 题预装、10 题固定子集、分页与展开历史、目标检查、两次完整运行、评分、原文、JSON 导出、回归、390px 四页均已实际操作，无脚本错误。浏览器对接本地协议替身，界面明确标注“非真实成绩”。
- Windows PowerShell：保留旧 `8768` 和验证 `8769`，新 GUI 自动选 `8770`；第二次启动准确复用 `8770`，默认数据目录内已实际保存官方 500 题。
- Compose：`Start-Evaluation.ps1 -CheckOnly` 实际通过。Docker daemon 未运行，本轮未擅自启动 Docker Desktop，未验证镜像构建、真实 MySQL/Redis 容器启动或真实供应商记忆效果，也未跑付费全量评测。

正式评测范围与待确认事项见 `docs/reference/DeepEval正式评测待确认事项.md`。所有协议替身运行只用于验收平台，不作为 LinkAgent 的简历成绩。

完整交付核验记录保存在 `历史归档中的 deepeval-platform-validation-2026-10-16.json`，官方文件校验在 `export/deepeval-gui/benchmarks/verification.json`。本机实际 Maven 入口是 `D:\apache-maven-3.9.11-bin\apache-maven-3.9.11\bin\mvn.cmd`；时间保留修正后相关 Java 9 项、比较与 CLI 调整后 Python 2 项均另行通过。验证进程和临时协议数据已清理，正式目录只保留官方 500 题与固定 10 题，没有模拟运行结果。
