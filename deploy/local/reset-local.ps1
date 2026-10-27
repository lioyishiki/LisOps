# 隔离环境重置入口：核验容器和卷归属后，按 ShouldProcess 语义清理指定验证项目。
[CmdletBinding(SupportsShouldProcess, ConfirmImpact = 'Medium')]
param(
    [Parameter(Mandatory)][string]$ProjectName,
    [string]$EnvFile = (Join-Path $PSScriptRoot '.env'),
    [string]$DockerContext,
    [string]$DockerHost
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'LisOps.Local.psm1') -Force -DisableNameChecking
$failureCode = 'RESET_REFUSED'
$approvedVolumes = @()
$approvedContainers = @()

# 读取 Docker 归属检查结果，任何检查失败都中止重置流程。
function Get-SafeDockerOutput {
    param([string[]]$Command)
    $result = Invoke-LisOpsDocker -Arguments $Command @target
    if ($result.ExitCode -ne 0) { throw 'Docker ownership inspection failed.' }
    return $result.Output.Trim()
}

try {
    if (-not (Test-LisOpsProjectName -ProjectName $ProjectName -VerificationOnly)) {
        $failureCode = 'ISOLATED_PROJECT_REQUIRED'
        throw 'Only an isolated lisops-verify project may be reset.'
    }
    if ($DockerContext -and $DockerHost) {
        $failureCode = 'DOCKER_TARGET_CONFLICT'
        throw 'Choose one Docker target.'
    }
    $EnvFile = Resolve-LisOpsEnvFile -EnvFile $EnvFile
    $null = Get-LisOpsEnvironment -EnvFile $EnvFile
    $target = @{}
    if ($DockerContext) { $target.DockerContext = $DockerContext }
    if ($DockerHost) { $target.DockerHost = $DockerHost }
    $expectedServices = @('postgres', 'redis', 'rabbitmq', 'nacos', 'victoriametrics', 'minio')
    $containerText = Get-SafeDockerOutput -Command @('container', 'ls', '--all', '--filter', "label=com.docker.compose.project=$ProjectName", '--format', '{{.ID}}')
    $containerIds = @($containerText -split '\r?\n' | Where-Object { $_ })
    $mountedVolumes = @()
    foreach ($containerId in $containerIds) {
        if ($containerId -notmatch '^[a-f0-9]{12,64}$') { throw 'Unexpected container identifier.' }
        $identity = Get-SafeDockerOutput -Command @('container', 'inspect', '--format', '{{index .Config.Labels "com.docker.compose.project"}}|{{index .Config.Labels "com.docker.compose.service"}}', $containerId)
        $parts = $identity -split '\|'
        if ($parts.Count -ne 2 -or $parts[0] -ne $ProjectName -or $parts[1] -notin $expectedServices) {
            $failureCode = 'CONTAINER_OWNERSHIP_MISMATCH'
            throw 'A container does not belong to the expected project and service set.'
        }
        $mountText = Get-SafeDockerOutput -Command @('container', 'inspect', '--format', '{{json .Mounts}}', $containerId)
        $mounts = @($mountText | ConvertFrom-Json)
        foreach ($mount in $mounts) {
            if ($mount.Type -eq 'volume') { $mountedVolumes += [string]$mount.Name }
        }
        $approvedContainers += $containerId
    }
    $ownedVolumeText = Get-SafeDockerOutput -Command @('volume', 'ls', '--filter', "label=com.docker.compose.project=$ProjectName", '--format', '{{.Name}}')
    $namedVolumeText = Get-SafeDockerOutput -Command @('volume', 'ls', '--filter', "name=^${ProjectName}_", '--format', '{{.Name}}')
    $candidates = @(@($ownedVolumeText -split '\r?\n') + @($namedVolumeText -split '\r?\n') + $mountedVolumes | Where-Object { $_ } | Sort-Object -Unique)
    foreach ($volume in $candidates) {
        if (-not $volume.StartsWith("${ProjectName}_", [System.StringComparison]::Ordinal) -or $volume -notmatch '^[a-z0-9][a-z0-9_.-]*$') {
            $failureCode = 'VOLUME_NAME_MISMATCH'
            throw 'A referenced volume is outside the isolated project prefix.'
        }
        $identity = Get-SafeDockerOutput -Command @('volume', 'inspect', '--format', '{{index .Labels "com.docker.compose.project"}}|{{index .Labels "com.docker.compose.volume"}}', $volume)
        $parts = $identity -split '\|'
        if ($parts.Count -ne 2 -or $parts[0] -ne $ProjectName -or -not $parts[1] -or $parts[1] -eq '<no value>' -or $volume -ne "${ProjectName}_$($parts[1])") {
            $failureCode = 'VOLUME_OWNERSHIP_MISMATCH'
            throw 'A volume label does not prove isolated project ownership.'
        }
        $approvedVolumes += $volume
    }
    # Compose 使用相同的已校验文件和项目；清理仅限已确认归属的资源。
    if ($PSCmdlet.ShouldProcess($ProjectName, 'Remove isolated project containers, network and owned named volumes')) {
        $result = Invoke-LisOpsCompose -ProjectName $ProjectName -EnvFile $EnvFile -Arguments @('down', '--volumes', '--remove-orphans', '--timeout', '30') @target
        if ($result.ExitCode -ne 0) {
            $failureCode = 'RESET_FAILED'
            throw 'Docker did not complete isolated project cleanup.'
        }
        foreach ($volume in $approvedVolumes) {
            $remaining = Invoke-LisOpsDocker -Arguments @('volume', 'inspect', '--format', '{{.Name}}', $volume) @target
            if ($remaining.ExitCode -eq 0) {
                $failureCode = 'OWNED_VOLUME_REMAINS'
                throw 'An owned isolated project volume remains after cleanup.'
            }
        }
        [pscustomobject]@{ status = 'RESET'; project = $ProjectName; ownershipVerified = $true; checkedContainers = $approvedContainers.Count; deletedVolumes = $approvedVolumes.Count; outsideProjectTouched = $false } | ConvertTo-Json
    } else {
        [pscustomobject]@{ status = 'PREVIEW'; project = $ProjectName; ownershipVerified = $true; checkedContainers = $approvedContainers.Count; checkedVolumes = $approvedVolumes.Count; outsideProjectTouched = $false } | ConvertTo-Json
    }
    exit 0
} catch {
    [pscustomobject]@{ status = 'REFUSED'; project = $ProjectName; reason = $failureCode; outsideProjectTouched = $false } | ConvertTo-Json
    exit 1
}
