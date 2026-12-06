param(
    [ValidateRange(1024, 65535)][int]$Port = 8768,
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
$evalRepoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$evalVenvRoot = Join-Path $PSScriptRoot '.venv'
$evalPython = Join-Path $evalVenvRoot 'Scripts\python.exe'
$evalRequirements = Join-Path $PSScriptRoot 'deepeval_gui\requirements.lock.txt'
if (-not (Test-Path -LiteralPath $evalRequirements)) {
    $evalRequirements = Join-Path $PSScriptRoot 'deepeval_gui\requirements.txt'
}

# 使用独立环境，避免评测依赖改变作者现有 Agent 服务的依赖版本。
if (-not (Test-Path -LiteralPath $evalPython)) {
    $evalBundledPython = Join-Path $env:USERPROFILE '.cache\codex-runtimes\codex-primary-runtime\dependencies\python\python.exe'
    $evalBasePython = if (Test-Path -LiteralPath $evalBundledPython) { $evalBundledPython } else { (Get-Command python -ErrorAction Stop).Source }
    & $evalBasePython -m venv $evalVenvRoot
    if ($LASTEXITCODE -ne 0) { throw '创建评测虚拟环境失败，请检查 Python 是否可用。' }
}
$evalInstalled = & $evalPython -c "import importlib.metadata as m; print(m.version('deepeval') if m.packages_distributions().get('deepeval') else 'missing')"
if ($evalInstalled -ne '4.3.0') {
    & $evalPython -m pip install -r $evalRequirements
    if ($LASTEXITCODE -ne 0) { throw '安装 DeepEval 失败，评测工具没有启动。' }
}

$env:PYTHONUTF8 = '1'
$evalExistingListener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
if ($evalExistingListener) {
    $evalExistingStatus = $null
    try { $evalExistingStatus = Invoke-RestMethod -Uri ('http://127.0.0.1:' + $Port + '/api/status') -TimeoutSec 3 } catch { }
    $evalExpectedDirectory = Join-Path $evalRepoRoot 'export\deepeval-gui'
    if ($evalExistingStatus.framework -eq 'DeepEval' -and $evalExistingStatus.adapters.memory_adapter.available -eq $true -and $evalExistingStatus.data_directory -eq $evalExpectedDirectory) {
        $evalExistingUrl = 'http://127.0.0.1:' + $Port
        Write-Host ('复用已运行的评测界面：' + $evalExistingUrl)
        if (-not $NoBrowser) { Start-Process -FilePath $evalExistingUrl }
        exit 0
    }
    # 旧 GUI 或其他程序继续保留，新的评测界面另选空闲端口，避免替作者结束进程。
    $evalRequestedPort = $Port
    $evalPortFound = $false
    for ($evalCandidatePort = $Port + 1; $evalCandidatePort -le [Math]::Min(65535, $Port + 10); $evalCandidatePort++) {
        $evalCandidateListener = Get-NetTCPConnection -LocalPort $evalCandidatePort -State Listen -ErrorAction SilentlyContinue
        if ($evalCandidateListener) {
            $evalCandidateStatus = $null
            try { $evalCandidateStatus = Invoke-RestMethod -Uri ('http://127.0.0.1:' + $evalCandidatePort + '/api/status') -TimeoutSec 2 } catch { }
            if ($evalCandidateStatus.framework -eq 'DeepEval' -and $evalCandidateStatus.adapters.memory_adapter.available -eq $true -and $evalCandidateStatus.data_directory -eq $evalExpectedDirectory) {
                $evalCandidateUrl = 'http://127.0.0.1:' + $evalCandidatePort
                Write-Host ('复用已运行的评测界面：' + $evalCandidateUrl)
                if (-not $NoBrowser) { Start-Process -FilePath $evalCandidateUrl }
                exit 0
            }
        } else {
            $Port = $evalCandidatePort
            $evalPortFound = $true
            break
        }
    }
    if (-not $evalPortFound) { throw '没有可用的评测界面端口，请使用 -Port 指定其他端口。' }
    Write-Host ('原端口 ' + $evalRequestedPort + ' 的进程保持运行，新界面使用 http://127.0.0.1:' + $Port)
}
$evalArguments = @('-m', 'tools.evaluation.deepeval_gui.server', '--port', $Port)
if (-not $NoBrowser) { $evalArguments += '--open-browser' }
Push-Location -LiteralPath $evalRepoRoot
try {
    Write-Host 'DeepEval 本地评测界面。关闭此窗口或按 Ctrl+C 停止。'
    & $evalPython @evalArguments
} finally {
    Pop-Location
}
exit $LASTEXITCODE
