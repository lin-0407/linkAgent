param(
    [switch]$Stop,
    [switch]$CheckOnly,
    [switch]$SyncMemoryPrompts,
    [ValidateRange(1024, 65535)][int]$GuiPort = 8768,
    [string]$EnvFile,
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
$evalRepoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$evalComposeFile = Join-Path $PSScriptRoot 'deepeval_gui\docker-compose.evaluation.yml'
$evalGuiLauncher = Join-Path $PSScriptRoot 'Start-EvalGui.ps1'
$evalPromptSyncScript = Join-Path $PSScriptRoot 'Sync-EvaluationMemoryPrompts.ps1'
$evalSchemaSource = Join-Path $evalRepoRoot 'backend\src\main\resources\sql\init.sql'
$evalProjectName = 'linkagent-evaluation'
$evalBackendUrl = 'http://127.0.0.1:18081'
$evalGuiUrl = 'http://127.0.0.1:' + $GuiPort
if (-not $EnvFile) { $EnvFile = Join-Path $evalRepoRoot '.env' }

function Test-EvalPortListening([int]$Port) {
    return [bool](Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
}

try {
    if ($Stop -and $CheckOnly) { throw '-Stop 和 -CheckOnly 不能同时使用。' }
    if ($SyncMemoryPrompts -and ($Stop -or $CheckOnly)) { throw '-SyncMemoryPrompts 不能与 -Stop 或 -CheckOnly 同时使用。' }
    foreach ($evalRequiredPath in @($evalComposeFile, $evalGuiLauncher, $evalPromptSyncScript, $evalSchemaSource)) {
        if (-not (Test-Path -LiteralPath $evalRequiredPath -PathType Leaf)) {
            throw ('缺少评测启动文件：' + $evalRequiredPath)
        }
    }
    $evalDocker = (Get-Command docker -ErrorAction Stop).Source
    $evalComposeArguments = @('compose', '--project-name', $evalProjectName, '--file', $evalComposeFile)
    if (Test-Path -LiteralPath $EnvFile -PathType Leaf) {
        $evalComposeArguments += @('--env-file', [IO.Path]::GetFullPath($EnvFile))
    } elseif (-not $Stop) {
        throw '找不到根目录 .env。请先提供 LLM_API_KEY、LLM_BASE_URL、LLM_MODEL，或用 -EnvFile 指定模型配置文件。'
    }

    # 只检查配置，不输出渲染后的环境变量，避免模型密钥出现在终端或日志里。
    & $evalDocker @evalComposeArguments config --quiet
    if ($LASTEXITCODE -ne 0) { throw '独立评测 Compose 配置检查失败，未启动服务。' }
    if ($CheckOnly) {
        Write-Host 'Compose 配置及源码路径检查通过。未检查 Docker 服务状态，未启动容器、GUI 或模型调用。'
        exit 0
    }

    $evalDockerReady = $false
    try {
        & $evalDocker info --format '{{.ServerVersion}}' *> $null
        $evalDockerReady = $LASTEXITCODE -eq 0
    } catch {
        # Windows PowerShell 会把原生命令的 stderr 变成异常，统一给出可操作的离线提示。
        $evalDockerReady = $false
    }
    if (-not $evalDockerReady) {
        throw 'Docker 服务没有运行。请自行打开 Docker Desktop，等它就绪后重试；启动器不会替你启动或调整现有 Docker 环境。'
    }

    if ($Stop) {
        # stop 只影响固定项目名下的容器；不删除数据卷，也不终止可能被复用的 GUI。
        & $evalDocker @evalComposeArguments stop
        if ($LASTEXITCODE -ne 0) { throw '停止独立评测容器失败。' }
        Write-Host '独立评测容器已停止。数据库、Redis 持久数据和评测结果均保留；GUI 可在它的窗口按 Ctrl+C 关闭。'
        exit 0
    }

    if (Test-EvalPortListening 18081) {
        $evalOwnBackend = & $evalDocker @evalComposeArguments ps --status running --quiet backend
        if ($LASTEXITCODE -ne 0 -or -not $evalOwnBackend) {
            throw '18081 端口被其他服务占用。未停止该服务，也未启动评测容器。'
        }
    }
    $evalSchema = [IO.File]::ReadAllText($evalSchemaSource)
    $evalCreatePattern = '(?im)^(\s*CREATE\s+DATABASE\s+IF\s+NOT\s+EXISTS\s+)link_agent(\s+DEFAULT\b)'
    $evalUsePattern = '(?im)^(\s*USE\s+)link_agent(\s*;)'
    if ([regex]::Matches($evalSchema, $evalCreatePattern).Count -ne 1 -or [regex]::Matches($evalSchema, $evalUsePattern).Count -ne 1) {
        throw '统一 init.sql 的建库语句发生变化，无法安全生成评测库初始化文件。未启动容器。'
    }
    $evalSchema = [regex]::Replace($evalSchema, $evalCreatePattern, '${1}link_agent_evaluation${2}')
    $evalSchema = [regex]::Replace($evalSchema, $evalUsePattern, '${1}link_agent_evaluation${2}')
    # 幂等补列也必须检查评测库，否则新库会被误判为缺列并重复执行 ALTER TABLE。
    $evalMetadataPattern = '(?i)(\bTABLE_SCHEMA\s*=\s*)''link_agent'''
    $evalSchema = [regex]::Replace($evalSchema, $evalMetadataPattern, '${1}DATABASE()')
    $evalInitDirectory = [IO.Path]::GetFullPath((Join-Path $evalRepoRoot '.tmp\linkagent-evaluation\init'))
    $evalTempRoot = [IO.Path]::GetFullPath((Join-Path $evalRepoRoot '.tmp')) + [IO.Path]::DirectorySeparatorChar
    if (-not $evalInitDirectory.StartsWith($evalTempRoot, [StringComparison]::OrdinalIgnoreCase)) {
        throw '评测 SQL 输出路径不在项目临时目录内，已中止。'
    }
    [IO.Directory]::CreateDirectory($evalInitDirectory) | Out-Null
    [IO.File]::WriteAllText((Join-Path $evalInitDirectory '01-init.sql'), $evalSchema, [Text.UTF8Encoding]::new($false))

    Write-Host '正在构建并启动独立评测后端、MySQL 和 Redis。第一次构建需要下载依赖。'
    & $evalDocker @evalComposeArguments up --detach --build --wait --wait-timeout 240
    if ($LASTEXITCODE -ne 0) {
        throw '独立环境未全部就绪。请查看 linkagent-evaluation 项目的容器日志；启动器没有停止或改动作者的其他服务。'
    }
    $evalCapabilities = Invoke-RestMethod -Uri ($evalBackendUrl + '/api/evaluation/capabilities') -TimeoutSec 10
    if ($evalCapabilities.protocol_version -ne 'memory-eval-v1' -or $evalCapabilities.memory_adapter -ne $true) {
        throw '评测后端没有返回要求的记忆适配协议，未进入 GUI。'
    }
    # 数据卷会保留旧提示词；启动成功前核对实际正文，显式选择同步时才覆盖并备份。
    & $evalPromptSyncScript -Apply:$SyncMemoryPrompts
    Write-Host ('评测后端已就绪：' + $evalBackendUrl)
    Write-Host 'GUI 启动器接下来会显示实际界面地址，再按页面步骤检查连接并运行。'
    Write-Host '关闭 GUI 窗口不会停止独立容器。停止容器请运行 tools\evaluation\启动评测环境.cmd -Stop'

    # 是否可复用及空闲端口统一交给 GUI 启动器，旧版 GUI 不能冒充新的适配接口。
    $evalGuiArguments = @{ Port = $GuiPort }
    if ($NoBrowser) { $evalGuiArguments.NoBrowser = $true }
    & $evalGuiLauncher @evalGuiArguments
    exit $LASTEXITCODE
} catch {
    Write-Host ('评测环境未启动完成：' + $_.Exception.Message) -ForegroundColor Red
    exit 1
}
