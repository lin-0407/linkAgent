---
name: skill-creator
description: 创建、修改和校验 Agent Skills：结构、frontmatter 规范、渐进式披露、脚本与参考资料拆分、打包前的验证。Use when creating a new skill, restructuring an existing one, writing or fixing SKILL.md frontmatter, or validating a skill directory before packaging.
license: Complete terms in LICENSE.txt
---

# 创建技能

技能是自包含的能力包：一段写给另一个 agent 读的操作说明，加上需要时才会加载的脚本和资料。

## 什么时候值得做成技能

满足其中两条再动手：

- 同一套步骤会反复执行
- 有容易做错的细节（格式、顺序、边界、字段约束）
- 需要写死约定（目录、命令、schema），靠通用能力推不出来

不需要做的：一次性的任务、通用编程知识、能被一行命令解决的事。

## 目录结构

```
skill-name/                 # 目录名必须与 frontmatter 的 name 完全一致
├── SKILL.md                # 必需：frontmatter + 正文
├── scripts/                # 可选：确定性执行的代码
├── references/             # 可选：按需加载的文档
└── assets/                 # 可选：产出用的模板、图片、字体
```

不要在技能目录里放 README、CHANGELOG、安装说明、快速参考之类的东西。

## Frontmatter

只有 `name` 和 `description` 是必需的。

| 字段 | 约束 |
| --- | --- |
| `name` | ≤64 字符，只能小写字母、数字、连字符；不能以连字符开头结尾，不能有连续连字符；**必须与父目录名相同** |
| `description` | ≤1024 字符，非空；写清"做什么"和"什么时候用"，把触发词都写进来 |
| `license` | 可选，许可证名或包内 LICENSE 文件名 |
| `compatibility` | 可选，≤500 字符；环境要求（目标产品、系统依赖、网络） |
| `metadata` | 可选，字符串键值对 |
| `allowed-tools` | 可选，实验性；空格分隔的预授权工具列表 |

`description` 是唯一的触发依据：正文只在技能被激活后才加载，所以"什么时候用"必须写在 description 里，正文里的 "When to Use" 章节对触发没有帮助。

好例子：

```yaml
description: 处理代码评审意见的规则：先验证再动手，不明确的先问。Use when receiving code review feedback, answering PR comments, or deciding whether to push back.
```

坏例子：`description: Helps with code review.`（没有触发词，看不出边界）

## 正文写法

- 用祈使句写指令，不写背景介绍。
- **默认另一个 agent 已经足够聪明**，只写它推不出来的东西：项目约定、易错点、判断标准、具体命令。
- 每段都自问一句：删掉它 agent 会不会做错？不会就删。
- 正文控制在 500 行、5000 token 以内。超了就往 `references/` 拆。
- 只引用技能目录内的相对路径，一层深，不要链式引用。

## 三种打包方式

**脚本（`scripts/`）**：确定性强、每次都重写、或者需要精确控制的操作。脚本可以不读进上下文直接执行，但保留注释，方便以后改。

**参考资料（`references/`）**：只在特定子任务需要的细节。单个文件超过 100 行就在顶部加目录；大文件在 SKILL.md 里写清检索方式（比如 grep 模式）。

**产出资产（`assets/`）**：模板、样板工程、字体、图标。这些不进上下文，只在生成产出时被复制或引用。

同一个信息只放一处。SKILL.md 放核心流程和选择规则，细节放 references，不要两边都写。

## 自由度的把握

| 情况 | 写法 |
| --- | --- |
| 多种做法都行、依赖上下文判断 | 文字说明原则，让 agent 自己选 |
| 有推荐做法、允许微调 | 伪代码或带参数的脚本 |
| 步骤脆弱、必须完全一致 | 固定脚本，参数尽量少 |

## 创建流程

### 1. 先定使用场景

要能举出具体的请求例子：用户会怎么说、要产出什么、什么算做完。说不清就先问，不要开始写。

### 2. 判断要带什么资源

逐条推演每个例子的执行过程：哪一步会重复写同样的代码（→ 脚本）、哪一步需要查固定资料（→ references）、哪一步要复制模板（→ assets）。推不出来就不带，空目录比空文件好。

### 3. 初始化

```bash
skills/skill-creator/scripts/init_skill.py 技能名 --path skills
```

生成 SKILL.md 骨架和空目录。目录名、name 都用小写连字符。

### 4. 写内容

先写 scripts/references/assets，最后写 SKILL.md，因为正文要描述这些资源怎么用。

脚本必须真跑一遍。同类脚本只测一个代表就够。

### 5. 校验

```bash
skills/skill-creator/scripts/quick_validate.py skills/技能名
```

检查项：frontmatter 合法、name 符合字符集且与目录同名、description 长度、正文行数、引用的文件是否存在。

也可以用官方参考实现：

```bash
skills-ref validate ./skills/技能名
```

### 6. 打包（按需）

```bash
skills/skill-creator/scripts/package_skill.py skills/技能名 ./dist
```

先校验再打包，输出 `.skill`（zip）。只在需要分发给别人时打包；本仓库内部使用不需要。

### 7. 迭代

真跑一次，看哪里卡住、哪里来回翻文件，再回来改。改完重跑校验。

## 参考

- 结构与输出模板：`references/output-patterns.md`
- 多步与分支流程的写法：`references/workflows.md`
- 完整规范：https://agentskills.io/specification
