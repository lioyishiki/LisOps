# 本地配置初始化入口：仅在文件不存在时生成随机凭据，已有文件只校验而不覆盖。
[CmdletBinding()]
param([string]$EnvFile = (Join-Path $PSScriptRoot '.env'), [switch]$Quiet)
$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'LisOps.Local.psm1') -Force -DisableNameChecking
try {
    $path = Resolve-LisOpsEnvFile -EnvFile $EnvFile
    $created = $false
    if (-not [IO.File]::Exists($path)) {
        $parent = [IO.Path]::GetDirectoryName($path)
        [void][IO.Directory]::CreateDirectory($parent)
        # 使用密码学随机源生成本地服务凭据，不向控制台输出秘密。
        function New-HexSecret { [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)).ToLowerInvariant() }
        $values = [ordered]@{
            POSTGRES_DB = 'lisops'; POSTGRES_USER = 'lisops'; POSTGRES_PASSWORD = (New-HexSecret)
            REDIS_PASSWORD = (New-HexSecret)
            RABBITMQ_DEFAULT_USER = 'lisops'; RABBITMQ_DEFAULT_PASS = (New-HexSecret); RABBITMQ_DEFAULT_VHOST = 'lisops'
            NACOS_ADMIN_USERNAME = 'nacos'; NACOS_ADMIN_PASSWORD = (New-HexSecret)
            NACOS_AUTH_TOKEN = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
            NACOS_AUTH_IDENTITY_KEY = 'lisops-node'; NACOS_AUTH_IDENTITY_VALUE = (New-HexSecret)
            MINIO_ROOT_USER = 'lisopsadmin'; MINIO_ROOT_PASSWORD = (New-HexSecret)
            MINIO_IMAGE = 'lisops/minio:RELEASE.2025-10-15T17-29-55Z-local'
        }
        $text = '# Local credentials; keep this file private.' + "`n" + (($values.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" }) -join "`n") + "`n"
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($text)
        $stream = [IO.File]::Open($path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
        $created = $true
    }
    [void](Get-LisOpsEnvironment -EnvFile $path)
    if (-not $Quiet) { @{ status = 'PASS'; created = $created; credentialsPrinted = $false } | ConvertTo-Json -Compress }
    exit 0
}
catch { Write-Error $_.Exception.Message; exit 1 }
