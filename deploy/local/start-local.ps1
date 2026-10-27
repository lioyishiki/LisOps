# 本地服务启动入口：在统一时间预算内完成初始化、前置检查、Compose 启动及就绪诊断。
[CmdletBinding()]
param(
    [string]$ProjectName = 'lisops-local',
    [string]$EnvFile = (Join-Path $PSScriptRoot '.env'),
    [string]$DockerContext,
    [string]$DockerHost,
    [string]$DockerDataPath,
    [ValidateRange(1, 300)][int]$TimeoutSeconds = 300
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'LisOps.Local.psm1') -Force -DisableNameChecking
$clock = [System.Diagnostics.Stopwatch]::StartNew()
$failureCode = 'START_FAILED'
$lastDiagnosis = $null
$diagnosisAttempts = 0

# 计算全流程剩余启动时间，耗尽时设置明确失败码并终止。
function Get-RemainingStartupSeconds {
    $remaining = [int][Math]::Floor($TimeoutSeconds - $clock.Elapsed.TotalSeconds)
    if ($remaining -lt 1) {
        $script:failureCode = 'START_TIMEOUT'
        throw 'The startup time budget was exhausted.'
    }
    return $remaining
}

# 在剩余预算内运行部署子脚本，采集结果并确保回收进程。
function Invoke-LocalScript {
    param([string]$Script, [string[]]$Arguments)
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $pwsh
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    foreach ($argument in (@('-NoProfile', '-File', (Join-Path $PSScriptRoot $Script)) + $Arguments)) {
        $info.ArgumentList.Add($argument)
    }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $info
    try {
        $deadline = Get-RemainingStartupSeconds
        $null = $process.Start()
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit($deadline * 1000)) {
            $process.Kill($true)
            $null = $process.WaitForExit(5000)
            $script:failureCode = 'START_TIMEOUT'
            throw 'The startup time budget was exhausted.'
        }
        return [pscustomobject]@{ ExitCode = $process.ExitCode; Output = $stdout.GetAwaiter().GetResult() + $stderr.GetAwaiter().GetResult() }
    } finally { $process.Dispose() }
}

try {
    if (-not (Test-LisOpsProjectName -ProjectName $ProjectName)) {
        $failureCode = 'INVALID_PROJECT_NAME'
        throw 'Unsupported project name.'
    }
    if ($DockerContext -and $DockerHost) {
        $failureCode = 'DOCKER_TARGET_CONFLICT'
        throw 'Choose one Docker target.'
    }
    $EnvFile = Resolve-LisOpsEnvFile -EnvFile $EnvFile
    $pwsh = Join-Path $PSHOME 'pwsh.exe'
    if (-not (Test-Path -LiteralPath $pwsh)) { $pwsh = Join-Path $PSHOME 'pwsh' }
    $initialization = Invoke-LocalScript -Script 'init-local.ps1' -Arguments @('-EnvFile', $EnvFile, '-Quiet')
    if ($initialization.ExitCode -ne 0) {
        $failureCode = 'INITIALIZATION_FAILED'
        throw 'Run init-local.ps1 to inspect missing variable names.'
    }
    $environment = Get-LisOpsEnvironment -EnvFile $EnvFile
    $target = @{}
    if ($DockerContext) { $target.DockerContext = $DockerContext }
    if ($DockerHost) { $target.DockerHost = $DockerHost }
    $preflightArguments = @('-ProjectName', $ProjectName, '-EnvFile', $EnvFile)
    if ($DockerContext) { $preflightArguments += @('-DockerContext', $DockerContext) }
    if ($DockerHost) { $preflightArguments += @('-DockerHost', $DockerHost) }
    $diagnosticArguments = @($preflightArguments)
    if ($DockerDataPath) { $preflightArguments += @('-DockerDataPath', $DockerDataPath) }
    $preflight = Invoke-LocalScript -Script 'preflight-local.ps1' -Arguments $preflightArguments
    if ($preflight.ExitCode -ne 0) {
        $failureCode = 'PREFLIGHT_FAILED'
        throw 'Run preflight-local.ps1 for the redacted prerequisite report.'
    }
    $expectedServices = @('minio', 'nacos', 'postgres', 'rabbitmq', 'redis', 'victoriametrics')
    $configuration = Invoke-LisOpsCompose -ProjectName $ProjectName -EnvFile $EnvFile -Arguments @('config', '--services') -TimeoutSeconds (Get-RemainingStartupSeconds) @target
    $configuredServices = @($configuration.Output -split '\r?\n' | Where-Object { $_.Trim() } | Sort-Object)
    if ($configuration.ExitCode -ne 0 -or (Compare-Object $expectedServices $configuredServices)) {
        $failureCode = 'SERVICE_SET_MISMATCH'
        throw 'The local environment must contain exactly the six supported services.'
    }
    $image = Invoke-LisOpsDocker -Arguments @('image', 'inspect', '--format', '{{.Id}}', $environment['MINIO_IMAGE']) -TimeoutSeconds (Get-RemainingStartupSeconds) @target
    if ($image.ExitCode -ne 0 -or -not $image.Output.Trim()) {
        $failureCode = 'MINIO_IMAGE_MISSING'
        throw 'Build the pinned local image with deploy/local/build-minio.ps1 before starting.'
    }
    $remaining = Get-RemainingStartupSeconds
    $startup = Invoke-LisOpsCompose -ProjectName $ProjectName -EnvFile $EnvFile -Arguments @('up', '--detach', '--wait', '--wait-timeout', "$remaining") -TimeoutSeconds $remaining @target
    if ($startup.ExitCode -ne 0) {
        $failureCode = 'SERVICES_NOT_READY'
        throw 'Run diagnose-local.ps1 for service readiness details.'
    }
    $ready = $false
    while (-not $ready) {
        $null = Get-RemainingStartupSeconds
        $readiness = Invoke-LocalScript -Script 'diagnose-local.ps1' -Arguments $diagnosticArguments
        $diagnosisAttempts++
        $diagnosis = $null
        try { $diagnosis = $readiness.Output | ConvertFrom-Json } catch { }
        $lastDiagnosis = [ordered]@{
            exitCode = $readiness.ExitCode
            status = if ($diagnosis.status -in @('READY', 'DEGRADED', 'FAILED')) { [string]$diagnosis.status } else { 'INVALID_RESPONSE' }
            reason = if ($diagnosis.reason -match '^[A-Z][A-Z0-9_]{0,63}$') { [string]$diagnosis.reason } elseif (-not $diagnosis) { 'DIAGNOSTIC_RESPONSE_INVALID' } else { $null }
            failureType = if ($diagnosis.failureType -match '^[A-Za-z][A-Za-z0-9.]{0,95}$') { [string]$diagnosis.failureType } else { $null }
            services = @($diagnosis.services | Where-Object { $_.service -in $expectedServices } | ForEach-Object {
                [pscustomobject]@{
                    service = [string]$_.service
                    ready = $_.ready -eq $true
                    reason = if ($_.reason -match '^[A-Z][A-Z0-9_]{0,63}$') { [string]$_.reason } else { 'DIAGNOSTIC_RESPONSE_INVALID' }
                }
            })
        }
        $ready = $readiness.ExitCode -eq 0 -and $diagnosis -and $diagnosis.status -eq 'READY' -and @($diagnosis.services).Count -eq 6 -and
            @($diagnosis.services | Where-Object { -not $_.ready }).Count -eq 0
        if (-not $ready) {
            $null = Get-RemainingStartupSeconds
            Start-Sleep -Milliseconds 500
        }
    }
    if ($clock.Elapsed.TotalSeconds -gt $TimeoutSeconds) {
        $failureCode = 'START_TIMEOUT'
        throw 'The startup time budget was exhausted.'
    }
    [pscustomobject]@{
        status = 'READY'
        project = $ProjectName
        readyServices = 6
        totalServices = 6
        diagnosisAttempts = $diagnosisAttempts
        elapsedSeconds = [Math]::Round($clock.Elapsed.TotalSeconds, 2)
        dataPreserved = $true
    } | ConvertTo-Json -Depth 4
    exit 0
} catch {
    [pscustomobject]@{
        status = 'FAILED'
        project = $ProjectName
        reason = $failureCode
        elapsedSeconds = [Math]::Round($clock.Elapsed.TotalSeconds, 2)
        nextStep = if ($failureCode -eq 'MINIO_IMAGE_MISSING') { 'Run deploy/local/build-minio.ps1.' } else { 'Run deploy/local/preflight-local.ps1 and deploy/local/diagnose-local.ps1 for redacted details.' }
        dataPreserved = $true
        diagnosisAttempts = $diagnosisAttempts
        lastDiagnosis = $lastDiagnosis
    } | ConvertTo-Json -Depth 6
    exit 1
}
