# 本地服务停止入口：按显式项目停止服务，可选移除容器，始终保留数据卷。
[CmdletBinding()]
param(
    [string]$ProjectName = 'lisops-local',
    [string]$EnvFile = (Join-Path $PSScriptRoot '.env'),
    [string]$DockerContext,
    [string]$DockerHost,
    [switch]$RemoveContainers
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'LisOps.Local.psm1') -Force -DisableNameChecking
$failureCode = 'STOP_FAILED'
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
    $null = Get-LisOpsEnvironment -EnvFile $EnvFile
    $target = @{}
    if ($DockerContext) { $target.DockerContext = $DockerContext }
    if ($DockerHost) { $target.DockerHost = $DockerHost }
    $arguments = if ($RemoveContainers) { @('down', '--timeout', '30') } else { @('stop', '--timeout', '30') }
    $result = Invoke-LisOpsCompose -ProjectName $ProjectName -EnvFile $EnvFile -Arguments $arguments @target
    if ($result.ExitCode -ne 0) { throw 'Docker could not stop the selected project.' }
    [pscustomobject]@{
        status = 'STOPPED'
        project = $ProjectName
        containersRemoved = [bool]$RemoveContainers
        volumesDeleted = $false
        nextStep = 'Run start-local.ps1 with the same project, environment file and Docker target to restore.'
    } | ConvertTo-Json
    exit 0
} catch {
    [pscustomobject]@{ status = 'FAILED'; project = $ProjectName; reason = $failureCode; volumesDeleted = $false } | ConvertTo-Json
    exit 1
}
