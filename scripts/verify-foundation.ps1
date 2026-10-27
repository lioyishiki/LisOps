#Requires -Version 7.0
# 基础验证入口：创建隔离且依赖锁定的 Python 环境，再调用验证器并恢复进程环境。
[CmdletBinding()]
param(
    [string]$ReportDirectory = '.build/foundation-report',
    [string]$ConfigurationFile,
    [string]$PythonExecutable = 'python',
    [string]$JavaHome,
    [string]$MavenSettingsFile,
    [ValidateSet('full', 'build')][string]$Profile = 'full',
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$repository = Split-Path -Parent $PSScriptRoot
$report = [IO.Path]::GetFullPath($ReportDirectory)
if (Test-Path -LiteralPath $report) {
    [pscustomobject]@{ status = 'FAIL'; reason = 'FRESH_REPORT_DIRECTORY_REQUIRED' } | ConvertTo-Json -Compress
    exit 2
}
$bootstrapRoot = Join-Path $repository ('.build/foundation-verifier-' + [Guid]::NewGuid().ToString('N'))
$bootstrapReport = Join-Path $bootstrapRoot 'verification-bootstrap.json'
[void][IO.Directory]::CreateDirectory((Join-Path $bootstrapRoot 'logs'))
$savedEnvironment = @{}
$exitCode = 2

# 以有限超时运行引导命令，隔离输出日志并在任何路径释放子进程。
function Invoke-BootstrapCommand([string]$Executable, [string[]]$Arguments, [string]$Stage, [int]$TimeoutSeconds = 180) {
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = $Executable
    $start.WorkingDirectory = $repository
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    foreach ($argument in $Arguments) { $start.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $start
    try {
        if (-not $process.Start()) { throw 'BOOTSTRAP_PROCESS_START_FAILED' }
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit($TimeoutSeconds * 1000)) {
            $process.Kill($true)
            $process.WaitForExit()
            throw 'BOOTSTRAP_COMMAND_DEADLINE_EXCEEDED'
        }
        [IO.File]::WriteAllText((Join-Path $bootstrapRoot "logs/$Stage.stdout.log"), $stdout.GetAwaiter().GetResult())
        [IO.File]::WriteAllText((Join-Path $bootstrapRoot "logs/$Stage.stderr.log"), $stderr.GetAwaiter().GetResult())
        if ($process.ExitCode -ne 0) { throw ($Stage + '_FAILED') }
    } finally { $process.Dispose() }
}

try {
    # 环境调整仅作用于当前调用及其子进程，结束时恢复原值。
    $names = @('PYTHONPATH', 'PYTHONHOME', 'PYTHONNOUSERSITE', 'PYTHONUTF8', 'LISOPS_VERIFIER_BOOTSTRAP_REPORT',
        'PIP_CONFIG_FILE', 'PIP_DISABLE_PIP_VERSION_CHECK', 'PIP_REQUIRE_VIRTUALENV')
    $names += @([Environment]::GetEnvironmentVariables('Process').Keys | Where-Object { $_ -like 'PIP_*' })
    foreach ($name in ($names | Select-Object -Unique)) {
        $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $null, 'Process')
    }
    $env:PYTHONNOUSERSITE = '1'
    $env:PYTHONUTF8 = '1'
    $env:PIP_CONFIG_FILE = if ($IsWindows) { 'NUL' } else { '/dev/null' }
    $env:PIP_DISABLE_PIP_VERSION_CHECK = '1'
    $env:PIP_REQUIRE_VIRTUALENV = '1'
    Invoke-BootstrapCommand $PythonExecutable @('-I', '-c', 'import sys; assert sys.version_info[:3] == (3, 12, 10)') 'PYTHON_TOOLCHAIN'
    $venv = Join-Path $bootstrapRoot 'venv'
    Invoke-BootstrapCommand $PythonExecutable @('-I', '-m', 'venv', $venv) 'CREATE_VERIFIER_VENV'
    $python = Join-Path $venv $(if ($IsWindows) { 'Scripts/python.exe' } else { 'bin/python' })
    $requirements = Join-Path $PSScriptRoot 'verify/requirements-infrastructure.txt'
    Invoke-BootstrapCommand $python @('-I', '-m', 'pip', 'install', '--no-cache-dir', '--require-hashes', '--only-binary=:all:',
        '--index-url', 'https://pypi.org/simple', '--timeout', '20', '--retries', '2', '-r', $requirements) 'INSTALL_VERIFIER_DEPENDENCIES' 900
    Invoke-BootstrapCommand $python @('-I', '-m', 'pip', 'check') 'VERIFIER_PIP_CHECK'
    $attestation = @'
import hashlib, importlib.metadata, json, pathlib, re, sys
lock = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
versions = {}
for name, expected in re.findall(r"^([A-Za-z0-9_-]+)==([^\s\\;]+)", lock, re.MULTILINE):
    if name == "tzdata" and sys.platform != "win32":
        continue
    actual = importlib.metadata.version(name)
    assert actual == expected
    versions[name] = actual
report = {"status": "PASS", "python": sys.version.split()[0], "freshVirtualEnvironment": True,
          "hashLockedInstallation": True, "packageCacheUsed": False, "pipCheck": "PASS",
          "requirementsSha256LF": hashlib.sha256(lock.encode()).hexdigest(), "packages": versions}
pathlib.Path(sys.argv[2]).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
'@
    Invoke-BootstrapCommand $python @('-I', '-c', $attestation, $requirements, $bootstrapReport) 'VERIFIER_ATTESTATION'
    $env:LISOPS_VERIFIER_BOOTSTRAP_REPORT = $bootstrapReport
    $arguments = @('-B', (Join-Path $PSScriptRoot 'verify/verify_foundation.py'), '--report-directory', $report, '--profile', $Profile)
    if ($ConfigurationFile) { $arguments += @('--configuration-file', $ConfigurationFile) }
    if ($JavaHome) { $arguments += @('--java-home', $JavaHome) }
    if ($MavenSettingsFile) { $arguments += @('--maven-settings-file', [IO.Path]::GetFullPath($MavenSettingsFile)) }
    if ($SkipBuild) { $arguments += '--skip-build' }
    & $python @arguments
    $exitCode = $LASTEXITCODE
} catch {
    $reason = if ($_.Exception.Message -cmatch '^[A-Z_]+$') { $_.Exception.Message } else { 'VERIFIER_BOOTSTRAP_FAILED' }
    [void][IO.Directory]::CreateDirectory($report)
    [pscustomobject]@{ status = 'FAIL'; reason = $reason } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $report 'verification-entrypoint.json') -Encoding utf8NoBOM
    [pscustomobject]@{ status = 'FAIL'; reason = $reason } | ConvertTo-Json -Compress
} finally {
    if (Test-Path -LiteralPath $bootstrapReport -PathType Leaf) {
        [void][IO.Directory]::CreateDirectory($report)
        Copy-Item -LiteralPath $bootstrapReport -Destination (Join-Path $report 'verification-bootstrap.json')
    }
    foreach ($name in $savedEnvironment.Keys) { [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process') }
}
exit $exitCode
