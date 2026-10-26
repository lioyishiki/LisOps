#Requires -Version 7.0
# 基础设施验证命令入口：核对 Python 与锁定依赖，将明确的运行参数交给验证器。
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ReportDirectory,
    [string]$GoProxy = 'https://goproxy.cn',
    [ValidateSet('full', 'fresh')][string]$Mode = 'full',
    [switch]$KeepOnFailure,
    [string]$DockerContext,
    [string]$DockerHost
)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$python = Join-Path $repository '.venv/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $python -PathType Leaf)) { $python = Join-Path $repository '.venv/bin/python' }
$bootstrap = 'python -m venv .venv; .venv/Scripts/python -m pip install --require-hashes -r scripts/verify/requirements-infrastructure.txt'
if (-not (Test-Path -LiteralPath $python -PathType Leaf)) {
    [pscustomobject]@{ status = 'FAIL'; reason = 'REPOSITORY_VENV_MISSING'; nextStep = $bootstrap } | ConvertTo-Json
    exit 2
}
if ($DockerContext -and $DockerHost) {
    [pscustomobject]@{ status = 'FAIL'; reason = 'DOCKER_TARGET_CONFLICT' } | ConvertTo-Json
    exit 2
}
$dependencyCheck = @'
import importlib.metadata, pathlib, re, sys
lock = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
try:
    if sys.version_info[:2] != (3, 12):
        raise ValueError("python version mismatch")
    for name, expected in re.findall(r"^([A-Za-z0-9_-]+)==([^\s\\;]+)", lock, re.MULTILINE):
        if name == "tzdata" and sys.platform != "win32":
            continue
        if importlib.metadata.version(name) != expected:
            raise ValueError("dependency version mismatch")
except (ValueError, importlib.metadata.PackageNotFoundError):
    sys.exit(1)
'@
$null = & $python -c $dependencyCheck (Join-Path $PSScriptRoot 'verify/requirements-infrastructure.txt') 2>&1
if ($LASTEXITCODE -ne 0) {
    [pscustomobject]@{ status = 'FAIL'; reason = 'PINNED_DEPENDENCIES_MISSING_OR_MISMATCHED'; nextStep = $bootstrap } | ConvertTo-Json
    exit 2
}
$arguments = @((Join-Path $PSScriptRoot 'verify/verify_infrastructure.py'), '--report-directory', $ReportDirectory,
    '--go-proxy', $GoProxy, '--mode', $Mode)
if ($KeepOnFailure) { $arguments += '--keep-on-failure' }
if ($DockerContext) { $arguments += @('--docker-context', $DockerContext) }
if ($DockerHost) { $arguments += @('--docker-host', $DockerHost) }
& $python @arguments
exit $LASTEXITCODE
