[CmdletBinding()]
param(
    [string]$ProjectName = 'lisops-local',
    [string]$EnvFile = (Join-Path $PSScriptRoot '.env'),
    [string]$DockerContext,
    [string]$DockerHost,
    [string]$ReportFile
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'LisOps.Local.psm1') -Force -DisableNameChecking
$failureCode = 'DIAGNOSTIC_FAILED'
$report = [ordered]@{
    schemaVersion = 1
    checkedAtUtc = [DateTime]::UtcNow.ToString('o')
    project = $ProjectName
    status = 'FAILED'
    dockerVersion = $null
    composeVersion = $null
    services = @()
    reason = $null
}

function Test-LocalTcpPort {
    param([int]$Port)
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        $connection = $client.ConnectAsync('127.0.0.1', $Port)
        if (-not $connection.Wait(1000)) { return $false }
        return $client.Connected
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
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
    $environment = Get-LisOpsEnvironment -EnvFile $EnvFile
    $target = @{}
    if ($DockerContext) { $target.DockerContext = $DockerContext }
    if ($DockerHost) { $target.DockerHost = $DockerHost }
    $version = Invoke-LisOpsDocker -Arguments @('version', '--format', '{{.Server.Version}}') @target
    if ($version.ExitCode -ne 0) {
        $failureCode = 'DOCKER_UNAVAILABLE'
        throw 'Docker is unavailable.'
    }
    $report.dockerVersion = $version.Output.Trim()
    $composeVersion = Invoke-LisOpsDocker -Arguments @('compose', 'version', '--short') @target
    if ($composeVersion.ExitCode -ne 0) {
        $failureCode = 'COMPOSE_UNAVAILABLE'
        throw 'Docker Compose is unavailable.'
    }
    $report.composeVersion = $composeVersion.Output.Trim()
    $failureCode = 'IMAGE_LOCK_UNREADABLE'
    $lock = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'images.lock.json') -Raw | ConvertFrom-Json
    # The command field is unnecessary for diagnosis and may contain shell
    # quoting or environment-derived values. Request only the public fields.
    $serviceFormat = '{"Service":{{json .Service}},"State":{{json .State}},"Health":{{json .Health}},"Image":{{json .Image}},"Publishers":{{json .Publishers}}}'
    $inspection = Invoke-LisOpsCompose -ProjectName $ProjectName -EnvFile $EnvFile -Arguments @('ps', '--all', '--format', $serviceFormat) @target
    if ($inspection.ExitCode -ne 0) {
        $failureCode = 'SERVICE_INSPECTION_FAILED'
        throw 'The project state could not be inspected.'
    }
    $failureCode = 'SERVICE_STATE_PARSE_FAILED'
    $containers = @()
    if ($inspection.Output.Trim().StartsWith('[')) {
        $containers = @($inspection.Output | ConvertFrom-Json)
    } else {
        $containers = @($inspection.Output -split '\r?\n' | Where-Object { $_.Trim() } | ForEach-Object { $_ | ConvertFrom-Json })
    }
    $failureCode = 'SERVICE_DIAGNOSTIC_FAILED'
    $ports = [ordered]@{
        postgres = @(15432)
        redis = @(16379)
        rabbitmq = @(15673, 15672)
        nacos = @(18080, 18848, 19848)
        victoriametrics = @(18428)
        minio = @(19000, 19001)
    }
    foreach ($name in $ports.Keys) {
        $matches = @($containers | Where-Object { $_.Service -eq $name })
        $container = if ($matches.Count -eq 1) { $matches[0] } else { $null }
        $reason = 'READY'
        if ($matches.Count -eq 0) { $reason = 'MISSING_CONTAINER' }
        elseif ($matches.Count -ne 1) { $reason = 'DUPLICATE_SERVICE_CONTAINERS' }
        elseif ($container.State -ne 'running') { $reason = 'NOT_RUNNING' }
        elseif ($container.Health -eq 'unhealthy') { $reason = 'UNHEALTHY' }
        elseif ($container.Health -eq 'starting') { $reason = 'HEALTH_STARTING' }
        elseif ($container.Health -ne 'healthy') { $reason = 'HEALTHCHECK_MISSING' }
        $portResults = @()
        foreach ($port in $ports[$name]) {
            $binding = @($container.Publishers | Where-Object { $_.PublishedPort -eq $port })
            $loopbackOnly = $binding.Count -gt 0 -and @($binding | Where-Object { $_.URL -ne '127.0.0.1' }).Count -eq 0
            $reachable = Test-LocalTcpPort -Port $port
            $portResults += [pscustomobject]@{ port = $port; bindAddress = '127.0.0.1'; bindingVerified = [bool]$loopbackOnly; reachable = $reachable }
            if ($reason -eq 'READY' -and -not $loopbackOnly) { $reason = 'LOOPBACK_BINDING_MISMATCH' }
            if ($reason -eq 'READY' -and -not $reachable) { $reason = 'PORT_UNREACHABLE' }
        }
        $nacosHttpReady = $null
        if ($name -eq 'nacos') {
            $nacosHttpReady = $false
            if ($container -and $container.State -eq 'running') {
                try {
                    $state = Invoke-RestMethod -Uri 'http://127.0.0.1:18848/nacos/v3/admin/core/state' -Method Get -TimeoutSec 3 -MaximumRedirection 0
                    $nacosHttpReady = $state.code -eq 0 -and $state.data.version -eq $lock.services.nacos.version
                } catch { $nacosHttpReady = $false }
            }
            if ($reason -eq 'READY' -and -not $nacosHttpReady) { $reason = 'NACOS_HTTP_NOT_READY' }
        }
        $httpHealthReady = $null
        if ($name -eq 'victoriametrics') {
            $httpHealthReady = $false
            if ($container -and $container.State -eq 'running') {
                try {
                    $health = Invoke-WebRequest -Uri 'http://127.0.0.1:18428/health' -Method Get -TimeoutSec 3 -MaximumRedirection 0
                    $httpHealthReady = $health.StatusCode -eq 200
                } catch { $httpHealthReady = $false }
            }
            if ($reason -eq 'READY' -and -not $httpHealthReady) { $reason = 'VICTORIAMETRICS_HTTP_NOT_READY' }
        }
        $report.services += [pscustomobject]@{
            service = $name
            state = if ($container) { [string]$container.State } else { 'missing' }
            health = if ($container) { [string]$container.Health } else { 'unknown' }
            lockedVersion = [string]$lock.services.$name.version
            configuredImage = [string]$lock.services.$name.reference
            runningImage = if ($container) { [string]$container.Image } else { $null }
            ports = $portResults
            nacosHttpReady = $nacosHttpReady
            httpHealthReady = $httpHealthReady
            ready = $reason -eq 'READY'
            reason = $reason
        }
    }
    $unsupported = @($containers | Where-Object { $_.Service -notin $ports.Keys })
    $allReady = @($report.services | Where-Object { -not $_.ready }).Count -eq 0 -and $unsupported.Count -eq 0
    $report.status = if ($allReady) { 'READY' } else { 'DEGRADED' }
    $report.reason = if ($unsupported.Count -gt 0) { 'UNEXPECTED_SERVICE' } elseif (-not $allReady) { 'SERVICE_UNAVAILABLE' } else { $null }
} catch {
    $report.reason = $failureCode
    $report.failureType = $_.Exception.GetType().Name
    $report.failureLine = $_.InvocationInfo.ScriptLineNumber
}

$json = $report | ConvertTo-Json -Depth 8
if ($ReportFile) {
    $reportPath = [System.IO.Path]::GetFullPath($ReportFile)
    $environmentPath = [System.IO.Path]::GetFullPath($EnvFile)
    if ($reportPath -eq $environmentPath -or (Test-Path -LiteralPath $reportPath -PathType Container)) {
        [pscustomobject]@{ status = 'FAILED'; reason = 'INVALID_REPORT_PATH' } | ConvertTo-Json
        exit 1
    }
    $parent = Split-Path -Parent $reportPath
    if (-not (Test-Path -LiteralPath $parent)) { $null = New-Item -ItemType Directory -Path $parent -Force }
    [System.IO.File]::WriteAllText($reportPath, $json + [Environment]::NewLine, [System.Text.UTF8Encoding]::new($false))
}
$json
if ($report.status -eq 'READY') { exit 0 }
exit 1
