param([switch]$Apply)

$ErrorActionPreference = 'Stop'
$promptRepoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$promptTarget = 'http://127.0.0.1:18081'
$promptKeys = @('long_term_memory.system', 'long_term_memory.user', 'long_term_memory_decision.system', 'long_term_memory_importance.system',
    'summary_fact.system', 'summary_memory.system', 'summary_review.system', 'summary_review.user')

function Read-PromptJson([string]$Uri) {
    # Spring 的 JSON 响应可能不带 charset，Windows PowerShell 5 必须按 UTF-8 解码中文。
    $promptResponse = Invoke-WebRequest -UseBasicParsing -Uri $Uri -TimeoutSec 10
    $promptReader = [IO.StreamReader]::new($promptResponse.RawContentStream, [Text.Encoding]::UTF8)
    try { return ($promptReader.ReadToEnd() | ConvertFrom-Json) } finally { $promptReader.Dispose() }
}

# 只允许同步隔离评测实例，不能把测试操作写到作者的创作数据库。
$promptCapabilities = Invoke-RestMethod -Uri ($promptTarget + '/api/evaluation/capabilities') -TimeoutSec 10
if ($promptCapabilities.protocol_version -ne 'memory-eval-v1' -or $promptCapabilities.memory_adapter -ne $true) {
    throw '目标不是隔离记忆评测实例，未修改提示词。'
}

$promptSql = [IO.File]::ReadAllText((Join-Path $promptRepoRoot 'backend/src/main/resources/sql/init.sql')).Replace("`r`n", "`n")
$promptExpected = @{}
foreach ($promptKey in $promptKeys) {
    # 只读统一种子的这五条正文；不执行 Schema、其他提示词或业务数据的初始化语句。
    $promptPattern = "\('" + [regex]::Escape($promptKey) + "',\s*'[^']*',\s*'[^']*',\s*'((?:\\.|''|[^'])*)'"
    $promptMatches = [regex]::Matches($promptSql, $promptPattern, [Text.RegularExpressions.RegexOptions]::Singleline)
    if ($promptMatches.Count -ne 1) { throw ('无法唯一定位提示词种子：' + $promptKey) }
    $promptLiteral = $promptMatches[0].Groups[1].Value.Replace("''", "'")
    $promptExpected[$promptKey] = [regex]::Replace($promptLiteral, '\\(.)', {
        param($promptEscape)
        switch -CaseSensitive ($promptEscape.Groups[1].Value) {
            'n' { return "`n" }
            'r' { return "`r" }
            't' { return "`t" }
            '\' { return '\' }
            "'" { return "'" }
            '"' { return '"' }
            default { throw '种子包含未支持的 SQL 转义，未修改提示词。' }
        }
    })
}
$promptTemplates = @(Read-PromptJson ($promptTarget + '/api/prompt-templates'))
$promptCurrent = @{}
foreach ($promptTemplate in $promptTemplates) { $promptCurrent[$promptTemplate.promptKey] = $promptTemplate.content }
$promptDifferent = @($promptKeys | Where-Object { -not $promptCurrent.ContainsKey($_) -or $promptCurrent[$_].Replace("`r`n", "`n") -cne $promptExpected[$_] })
if ($promptDifferent.Count -eq 0) {
    Write-Host '评测库的记忆提示词与当前源码一致。'
    return
}
if (-not $Apply) {
    throw ('评测库仍有不同版本的记忆提示词：' + ($promptDifferent -join ', ') + '。请先核对人工改词，再运行 .\tools\evaluation\Sync-EvaluationMemoryPrompts.ps1 -Apply，或 tools\evaluation\启动评测环境.cmd -SyncMemoryPrompts。构建后端不会更新持久化库中的提示词。')
}

# 正在回放时改词会让同一份报告混用两个版本，先检查已有 GUI 的运行状态。
try { $promptGui = Invoke-RestMethod -Uri 'http://127.0.0.1:8768/api/status' -TimeoutSec 3 } catch { $promptGui = $null }
if ($promptGui -and $promptGui.active_run) { throw 'GUI 有评测正在运行，请结束后再同步提示词。' }
foreach ($promptKey in $promptDifferent) {
    if (-not $promptCurrent.ContainsKey($promptKey)) { throw ('评测库缺少提示词，请先完成 Schema 初始化：' + $promptKey) }
}
$promptBackupDirectory = Join-Path $promptRepoRoot '.tmp/linkagent-evaluation/prompt-backups'
[IO.Directory]::CreateDirectory($promptBackupDirectory) | Out-Null
$promptBackupPath = Join-Path $promptBackupDirectory ((Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '.json')
$promptBackup = @{}
foreach ($promptKey in $promptKeys) { $promptBackup[$promptKey] = $promptCurrent[$promptKey] }
[IO.File]::WriteAllText($promptBackupPath, ($promptBackup | ConvertTo-Json -Depth 4), [Text.UTF8Encoding]::new($false))
foreach ($promptKey in $promptDifferent) {
    $promptBody = [Text.Encoding]::UTF8.GetBytes((@{ content = $promptExpected[$promptKey] } | ConvertTo-Json -Compress))
    Invoke-RestMethod -Uri ($promptTarget + '/api/prompt-templates/' + $promptKey) -Method Put -ContentType 'application/json; charset=utf-8' -Body $promptBody -TimeoutSec 10 | Out-Null
}
$promptActual = @(Read-PromptJson ($promptTarget + '/api/prompt-templates'))
foreach ($promptKey in $promptKeys) {
    $promptSaved = @($promptActual | Where-Object { $_.promptKey -eq $promptKey })
    if ($promptSaved.Count -ne 1 -or $promptSaved[0].content.Replace("`r`n", "`n") -cne $promptExpected[$promptKey]) {
        throw ('提示词回读不一致：' + $promptKey + '；原内容备份：' + $promptBackupPath)
    }
}
Write-Host ('已同步并回读验证 ' + $promptDifferent.Count + ' 条提示词；原内容备份：' + $promptBackupPath)
