---
name: self-improvement
description: 把踩过的坑、用户的纠正、缺失的能力记进 .learnings/，供后续会话复用并沉淀到 AGENTS.md。Use when a command or tool fails, the user corrects you ("不对，应该是…"), a requested capability does not exist, or a better way to do a recurring task is found; also before starting a large task in an area with past entries.
---

# 持续改进记录

把纠正、错误和缺失能力记成短条目。代价很低，作用是让同一个坑不踩第二次。

## 记什么

| 情况 | 写到哪 |
| --- | --- |
| 命令、构建、测试失败 | `.learnings/ERRORS.md` |
| 用户纠正你 | `.learnings/LEARNINGS.md`，category `correction` |
| 用户要的能力现在没有 | `.learnings/FEATURE_REQUESTS.md` |
| 外部 API、供应商、工具报错 | `.learnings/ERRORS.md`，附集成细节 |
| 你的知识过时了 | `.learnings/LEARNINGS.md`，category `knowledge_gap` |
| 找到更好的常规做法 | `.learnings/LEARNINGS.md`，category `best_practice` |

**不要记**：密钥、令牌、完整环境变量、整份源码或配置、完整命令输出与对话记录。需要细节时给短摘要或脱敏片段。

写中文，字段名保持英文（下面的模板与现有文件一致）。

## 初始化

`.learnings/` 已存在于仓库根目录，缺少文件时按下面补齐，不要覆盖已有内容：

```bash
mkdir -p .learnings
[ -f .learnings/LEARNINGS.md ] || printf "# Learnings\n\nCorrections, insights, and knowledge gaps captured during development.\n\n**Categories**: correction | insight | knowledge_gap | best_practice\n\n---\n" > .learnings/LEARNINGS.md
[ -f .learnings/ERRORS.md ] || printf "# Errors\n\nCommand failures and integration errors.\n\n---\n" > .learnings/ERRORS.md
[ -f .learnings/FEATURE_REQUESTS.md ] || printf "# Feature Requests\n\nCapabilities requested by the user.\n\n---\n" > .learnings/FEATURE_REQUESTS.md
```

新条目追加到文件末尾，用 `---` 与上一条分隔。

## 条目格式

### Learning

```markdown
## [LRN-YYYYMMDD-001] correction | insight | knowledge_gap | best_practice

**Logged**: 2026-10-27T14:00:00+08:00
**Priority**: low | medium | high | critical
**Status**: pending
**Area**: frontend | backend | infra | tests | docs | config

### Summary
一句话说清学到了什么。

### Details
发生了什么、错在哪、正确的是什么。

### Suggested Action
下次该怎么做，具体到命令或文件。

### Metadata
- Source: conversation | error | user_feedback
- Related Files: 相对路径
- Tags: tag1, tag2
- See Also: LRN-20260717-001（相关时填）
```

### Error

````markdown
## [ERR-YYYYMMDD-001] 出错的对象或命令

**Logged**: 2026-10-27T14:00:00+08:00
**Priority**: high
**Status**: pending
**Area**: backend

### Summary
什么失败了。

### Error
```text
关键报错行（截断，不要整份日志）
```

### Context
- 执行的命令与参数
- 环境差异（版本、端口、服务状态）

### Suggested Fix
可能的原因和改法。

### Metadata
- Reproducible: yes | no | unknown
- Related Files: 相对路径
````

### Feature Request

```markdown
## [FEAT-YYYYMMDD-001] 能力名

**Logged**: 2026-10-27T14:00:00+08:00
**Priority**: medium
**Status**: pending
**Area**: backend

### Requested Capability
用户想做什么。

### User Context
为什么要这个，解决什么问题。

### Suggested Implementation
大致怎么做，能扩展哪个现有实现。
```

ID 规则：`TYPE-YYYYMMDD-序号`，TYPE 为 `LRN`、`ERR`、`FEAT`，序号在同一天内递增。

## 处理已有条目

**先搜再写**，同一个问题不要开两条：

```bash
grep -rn "关键词" .learnings/
```

同类已存在就加 `**See Also**: ERR-20260717-001`，不重复记录。反复出现的把 Priority 提上去。

状态流转：`pending` → `in_progress` → `resolved` / `wont_fix` / `promoted`。解决后在条目末尾补：

```markdown
### Resolution
- **Resolved**: 2026-10-27T14:00:00+08:00
- **Commit/PR**: abc1234
- **Notes**: 改了什么
```

## 提升为长期规则

条目只解决"我记得"，重复出现的问题要落到会被自动读到的文件里：

| 内容 | 落到哪 |
| --- | --- |
| 项目事实、约定、命令 | `AGENTS.md` |
| 协作入口的极短提示 | `CLAUDE.md` |
| 个人偏好、跨项目习惯 | 用户级记忆文件 |

判断标准：影响多个文件或模块、任何 contributor 都该知道、能防住重复犯错。同时把原条目改为 `**Status**: promoted` 并注明提升到哪。

提升时写成一句可执行的规则，不要搬整段事故记录。例：

```text
- 前端只跑排版和样式检查，禁止 `npm run type-check`。
```

## 定期回顾

新开大任务前、做完一个功能后、进入有历史记录的模块时，看一眼：

```bash
grep -h "Status\*\*: pending" .learnings/*.md | wc -l          # 待处理数量
grep -B5 "Priority\*\*: high" .learnings/*.md | grep "^## \["   # 高优先级
grep -l "Area\*\*: backend" .learnings/*.md                     # 按区域找
```

回顾时做四件事：关掉已解决的、提升可复用的、合并重复的、把反复出现的升级处理。

## 可选：自动提醒

用 Claude Code 时可在 `.claude/settings.local.json` 里挂脚本，在每次提交提示后注入一次提醒（约 50-100 token）：

```json
{
  "hooks": {
    "UserPromptSubmit": [{
      "matcher": "",
      "hooks": [{ "type": "command", "command": "./skills/self-improvement/scripts/activator.sh" }]
    }],
    "PostToolUse": [{
      "matcher": "Bash",
      "hooks": [{ "type": "command", "command": "./skills/self-improvement/scripts/error-detector.sh" }]
    }]
  }
}
```

默认只挂 `UserPromptSubmit` 就够。`PostToolUse` 会读命令输出做错误匹配，不需要就别开。

## 把条目变成技能

同一类做法反复用、已验证、且与具体项目无关时，可以抽成技能：

```bash
./skills/self-improvement/scripts/extract-skill.sh 技能名 --dry-run
./skills/self-improvement/scripts/extract-skill.sh 技能名
```

抽之前确认：方案跑通过、脱离原上下文能看懂、示例自包含、没有写死本项目的路径或取值。
