# 本地部署公共入口：校验项目和私有配置，以有界子进程执行 Docker 并脱敏输出。
Set-StrictMode -Version Latest

$script:RequiredVariables = @(
    'POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD', 'REDIS_PASSWORD',
    'RABBITMQ_DEFAULT_USER', 'RABBITMQ_DEFAULT_PASS', 'RABBITMQ_DEFAULT_VHOST',
    'NACOS_ADMIN_USERNAME', 'NACOS_ADMIN_PASSWORD', 'NACOS_AUTH_TOKEN',
    'NACOS_AUTH_IDENTITY_KEY', 'NACOS_AUTH_IDENTITY_VALUE',
    'MINIO_ROOT_USER', 'MINIO_ROOT_PASSWORD', 'MINIO_IMAGE'
)

# 将显式环境文件位置归一为绝对路径，供各部署入口一致使用。
function Resolve-LisOpsEnvFile {
    param([string]$EnvFile = (Join-Path $PSScriptRoot '.env'))
    return [IO.Path]::GetFullPath($EnvFile)
}

# 读取并校验受限格式的本地配置，拒绝缺项、重复键和不合规身份。
function Get-LisOpsEnvironment {
    param([string]$EnvFile = (Join-Path $PSScriptRoot '.env'))
    $path = Resolve-LisOpsEnvFile -EnvFile $EnvFile
    if (-not [IO.File]::Exists($path)) { throw 'Environment file missing; run init-local.ps1.' }
    $values = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
    foreach ($line in [IO.File]::ReadAllLines($path)) {
        if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }
        if ($line -notmatch '^([A-Z][A-Z0-9_]*)=([A-Za-z0-9_./:@+=-]*)$') {
            throw 'Environment file contains an invalid assignment.'
        }
        if ($values.ContainsKey($Matches[1])) { throw "Duplicate environment variable: $($Matches[1])" }
        $values.Add($Matches[1], $Matches[2])
    }
    foreach ($name in $script:RequiredVariables) {
        if (-not $values.ContainsKey($name) -or [string]::IsNullOrWhiteSpace($values[$name])) {
            throw "Missing environment variable: $name"
        }
    }
    if ($values['POSTGRES_DB'] -notmatch '^[a-z][a-z0-9_]{0,40}$' -or
        $values['POSTGRES_USER'] -notmatch '^[a-z][a-z0-9_]{0,40}$') { throw 'Invalid database identity format.' }
    if ($values['MINIO_IMAGE'] -notmatch '^lisops/minio:[A-Za-z0-9_.-]+$') { throw 'Invalid local MinIO image reference.' }
    return ,$values
}

# 限制操作范围为日常项目或指定格式的隔离验证项目。
function Test-LisOpsProjectName {
    param([Parameter(Mandatory)][string]$ProjectName, [switch]$VerificationOnly)
    $verification = $ProjectName -cmatch '^lisops-verify-[a-z0-9]{6,32}$'
    return ($verification -or (-not $VerificationOnly -and $ProjectName -ceq 'lisops-local'))
}

# 移除已知秘密原文，避免 Docker 输出将私有配置写入日志。
function Protect-LisOpsText {
    param([string]$Text, [object]$Secrets)
    $safe = $Text
    if ($null -ne $Secrets) {
        foreach ($entry in $Secrets.GetEnumerator()) {
            if ($entry.Key -match 'PASSWORD|PASS$|TOKEN|IDENTITY_VALUE' -and $entry.Value.Length -gt 0) {
                $safe = $safe.Replace($entry.Value, '[REDACTED]')
            }
        }
    }
    return $safe
}

# 以显式参数和有限超时运行本地 Docker，回收进程并返回脱敏结果。
function Invoke-LisOpsDocker {
    param(
        [Parameter(Mandatory)][string[]]$Arguments,
        [string]$DockerContext, [string]$DockerHost,
        [object]$Secrets, [object]$ChildEnvironment,
        [ValidateRange(1, 3600)][int]$TimeoutSeconds = 60
    )
    if ($DockerContext -and $DockerHost) { throw 'DockerContext and DockerHost are mutually exclusive.' }
    if ($DockerHost -and $DockerHost -notmatch '^(tcp://127\.0\.0\.1:[0-9]+|npipe://.+|unix:///.+)$') {
        throw 'DockerHost must identify an explicit local Docker daemon.'
    }
    $docker = Get-Command docker -ErrorAction SilentlyContinue
    if (-not $docker) { return [pscustomobject]@{ ExitCode = 127; Output = 'Docker CLI missing.' } }
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $docker.Source
    $info.UseShellExecute = $false
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.CreateNoWindow = $true
    if ($null -ne $ChildEnvironment) {
        foreach ($entry in $ChildEnvironment.GetEnumerator()) {
            $info.Environment[$entry.Key] = $entry.Value
        }
    }
    if ($DockerContext) { $info.ArgumentList.Add('--context'); $info.ArgumentList.Add($DockerContext) }
    if ($DockerHost) { $info.ArgumentList.Add('--host'); $info.ArgumentList.Add($DockerHost) }
    foreach ($argument in $Arguments) { $info.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $info
    try {
        [void]$process.Start()
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit($TimeoutSeconds * 1000)) {
            $process.Kill($true)
            [void]$process.WaitForExit(5000)
            return [pscustomobject]@{ ExitCode = 124; Output = 'Docker command deadline exceeded.' }
        }
        $output = $stdout.GetAwaiter().GetResult() + $stderr.GetAwaiter().GetResult()
        return [pscustomobject]@{ ExitCode = $process.ExitCode; Output = (Protect-LisOpsText -Text $output -Secrets $Secrets) }
    }
    finally { $process.Dispose() }
}

# 固定项目、配置文件和子进程变量后调用 Compose，防止继承配置覆盖。
function Invoke-LisOpsCompose {
    param(
        [Parameter(Mandatory)][string]$ProjectName,
        [string]$EnvFile = (Join-Path $PSScriptRoot '.env'),
        [Parameter(Mandatory)][string[]]$Arguments,
        [string]$DockerContext, [string]$DockerHost,
        [ValidateRange(1, 3600)][int]$TimeoutSeconds = 60
    )
    if (-not (Test-LisOpsProjectName -ProjectName $ProjectName)) { throw 'Unapproved Compose project name.' }
    $path = Resolve-LisOpsEnvFile -EnvFile $EnvFile
    $values = Get-LisOpsEnvironment -EnvFile $path
    # Compose 优先使用进程变量；固定子进程配置，使实际连接值与校验、脱敏所用配置一致。
    $composeEnvironment = @{}
    foreach ($name in $script:RequiredVariables) { $composeEnvironment[$name] = $values[$name] }
    $command = @('compose', '--project-name', $ProjectName, '--env-file', $path,
        '--file', (Join-Path $PSScriptRoot 'compose.yaml')) + $Arguments
    return Invoke-LisOpsDocker -Arguments $command -DockerContext $DockerContext -DockerHost $DockerHost -Secrets $values -ChildEnvironment $composeEnvironment -TimeoutSeconds $TimeoutSeconds
}

Export-ModuleMember -Function Resolve-LisOpsEnvFile, Get-LisOpsEnvironment, Test-LisOpsProjectName, Protect-LisOpsText, Invoke-LisOpsDocker, Invoke-LisOpsCompose
