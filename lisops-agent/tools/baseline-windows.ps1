# Windows 探针基线入口：运行一个真实探针和十身份模拟器，采集资源并清理自有进程。
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AgentExecutable,
    [Parameter(Mandatory)][string]$SimulatorExecutable,
    [Parameter(Mandatory)][string]$AgentConfig,
    [Parameter(Mandatory)][string]$SimulatorManifest,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [ValidateSet('baseline', 'stress-1hz')][string]$Profile = 'baseline',
    [ValidateRange(0, 86400)][int]$DurationSeconds = 0
)
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'This runner requires native Windows.' }
if ($DurationSeconds -eq 0) { $DurationSeconds = if ($Profile -eq 'baseline') { 1800 } else { 600 } }
$agentPath = (Resolve-Path -LiteralPath $AgentExecutable).Path
$simulatorPath = (Resolve-Path -LiteralPath $SimulatorExecutable).Path
$agentConfigPath = (Resolve-Path -LiteralPath $AgentConfig).Path
$manifestPath = (Resolve-Path -LiteralPath $SimulatorManifest).Path
$outputPath = [IO.Path]::GetFullPath($OutputDirectory)
[IO.Directory]::CreateDirectory($outputPath) | Out-Null
$ownedProcesses = @()
try {
    @{ profile = $Profile; durationSeconds = $DurationSeconds; simulators = 10; realWindowsAgents = 1; productionHeartbeatSeconds = 10 } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $outputPath 'run.json')
    $realProcess = Start-Process -FilePath $agentPath -ArgumentList @('-config', ('"' + $agentConfigPath + '"')) -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $outputPath 'real.stdout.jsonl') -RedirectStandardError (Join-Path $outputPath 'real.events.jsonl')
    $ownedProcesses += $realProcess
    $simulatorProcess = Start-Process -FilePath $simulatorPath -ArgumentList @('-configs', ('"' + $manifestPath + '"'), '-profile', $Profile, '-duration', ($DurationSeconds.ToString() + 's')) -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $outputPath 'simulator.statistics.jsonl') -RedirectStandardError (Join-Path $outputPath 'simulator.events.jsonl')
    $ownedProcesses += $simulatorProcess
    # 仅采样本脚本启动的进程，资源计数不读取或停止其他服务。
    while (-not $simulatorProcess.HasExited) {
        if ($realProcess.HasExited) { throw 'Real Windows agent exited before the run completed.' }
        foreach ($ownedProcess in $ownedProcesses) {
            $current = Get-Process -Id $ownedProcess.Id -ErrorAction SilentlyContinue
            if ($null -eq $current) { continue }
            $socketCount = @(Get-NetTCPConnection -OwningProcess $ownedProcess.Id -State Established -ErrorAction SilentlyContinue).Count
            @{ utc = [DateTime]::UtcNow.ToString('o'); pid = $ownedProcess.Id; cpuSeconds = $current.CPU; rssBytes = $current.WorkingSet64; handles = $current.HandleCount; establishedSockets = $socketCount } | ConvertTo-Json -Compress | Add-Content -LiteralPath (Join-Path $outputPath 'resources.jsonl')
        }
        Start-Sleep -Seconds 5
        $simulatorProcess.Refresh()
        $realProcess.Refresh()
    }
    $simulatorProcess.WaitForExit()
    if ($simulatorProcess.ExitCode -ne 0) { throw ('Simulator failed with exit code ' + $simulatorProcess.ExitCode) }
} finally {
    # 无论运行成功或异常都清理本次创建的进程，并记录进程和 socket 是否回到基线。
    foreach ($ownedProcess in $ownedProcesses) {
        $ownedProcess.Refresh()
        if (-not $ownedProcess.HasExited) { Stop-Process -Id $ownedProcess.Id; $ownedProcess.WaitForExit(10000) | Out-Null }
    }
    $remainingProcesses = @($ownedProcesses | Where-Object { -not $_.HasExited }).Count
    $remainingSockets = 0
    foreach ($ownedProcess in $ownedProcesses) {
        $remainingSockets += @(Get-NetTCPConnection -OwningProcess $ownedProcess.Id -State Established -ErrorAction SilentlyContinue).Count
    }
    @{ ownedProcesses = $remainingProcesses; ownedActiveSockets = $remainingSockets } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $outputPath 'cleanup.json')
    if ($remainingProcesses -ne 0 -or $remainingSockets -gt 2) { throw 'Owned process/socket cleanup did not return to baseline.' }
}
