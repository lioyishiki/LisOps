Set-StrictMode -Version Latest

$script:RequiredVariables = @(
    'POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD', 'REDIS_PASSWORD',
    'RABBITMQ_DEFAULT_USER', 'RABBITMQ_DEFAULT_PASS', 'RABBITMQ_DEFAULT_VHOST',
    'NACOS_ADMIN_USERNAME', 'NACOS_ADMIN_PASSWORD', 'NACOS_AUTH_TOKEN',
    'NACOS_AUTH_IDENTITY_KEY', 'NACOS_AUTH_IDENTITY_VALUE',
    'MINIO_ROOT_USER', 'MINIO_ROOT_PASSWORD', 'MINIO_IMAGE'
)

function Resolve-LisOpsEnvFile {
    param([string]$EnvFile = (Join-Path $PSScriptRoot '.env'))
    return [IO.Path]::GetFullPath($EnvFile)
}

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

function Test-LisOpsProjectName {
    param([Parameter(Mandatory)][string]$ProjectName, [switch]$VerificationOnly)
    $verification = $ProjectName -cmatch '^lisops-verify-[a-z0-9]{6,32}$'
    return ($verification -or (-not $VerificationOnly -and $ProjectName -ceq 'lisops-local'))
}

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
    # Compose gives process variables priority over --env-file. Pin this child
    # to the same validated values used by protocol checks and redaction.
    $composeEnvironment = @{}
    foreach ($name in $script:RequiredVariables) { $composeEnvironment[$name] = $values[$name] }
    $command = @('compose', '--project-name', $ProjectName, '--env-file', $path,
        '--file', (Join-Path $PSScriptRoot 'compose.yaml')) + $Arguments
    return Invoke-LisOpsDocker -Arguments $command -DockerContext $DockerContext -DockerHost $DockerHost -Secrets $values -ChildEnvironment $composeEnvironment -TimeoutSeconds $TimeoutSeconds
}

Export-ModuleMember -Function Resolve-LisOpsEnvFile, Get-LisOpsEnvironment, Test-LisOpsProjectName, Protect-LisOpsText, Invoke-LisOpsDocker, Invoke-LisOpsCompose
