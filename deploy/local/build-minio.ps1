#Requires -Version 7.0
[CmdletBinding()]
param(
    [string]$Image = 'lisops/minio:RELEASE.2025-10-15T17-29-55Z-local',
    [string]$GoExecutable = 'go',
    [string]$GoProxy = 'https://proxy.golang.org',
    [string]$DockerContext,
    [string]$DockerHost,
    [string]$BuildRoot,
    [string]$LockFile = (Join-Path $PSScriptRoot 'minio/source.lock.json'),
    [string]$BuildInfoPath = (Join-Path $PSScriptRoot 'minio/build-info.json'),
    [string]$DependencyManifestPath = (Join-Path $PSScriptRoot 'minio/dependencies.json'),
    [switch]$ValidateOnly,
    [switch]$CheckTools,
    [ValidateRange(30, 1800)][int]$TimeoutSeconds = 1800
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$timer = [Diagnostics.Stopwatch]::StartNew()
$savedEnvironment = @{}
$succeeded = $false
$workRoot = $null
$workRootCreated = $false

function Assert-Hash([string]$Path, [string]$Expected, [string]$Name) {
    if ($Expected -notmatch '^[a-f0-9]{64}$') { throw "Invalid checksum in lock: $Name" }
    if ((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant() -cne $Expected) {
        throw "Checksum mismatch: $Name"
    }
}

function Write-Json([string]$Path, $Value) {
    $parent = Split-Path -Parent ([IO.Path]::GetFullPath($Path))
    [void][IO.Directory]::CreateDirectory($parent)
    $Value | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath $Path -Encoding utf8NoBOM
}

function Resolve-Executable([string]$Name) {
    $candidates = @(Get-Command $Name -CommandType Application -ErrorAction Stop)
    # Windows Docker can expose both docker.exe and an extensionless shell wrapper.
    $command = $candidates | Where-Object { [IO.Path]::GetExtension($_.Source) -ieq '.exe' } | Select-Object -First 1
    if (-not $command) { $command = $candidates | Select-Object -First 1 }
    return [string]$command.Source
}

function Invoke-Tool([string]$Executable, [string[]]$Arguments, [string]$Stage) {
    $remaining = [int][Math]::Floor(($TimeoutSeconds - $timer.Elapsed.TotalSeconds) * 1000)
    if ($remaining -le 0) { throw 'Build exceeded its time budget.' }
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $Executable
    $startInfo.WorkingDirectory = (Get-Location).Path
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.CreateNoWindow = $true
    foreach ($argument in $Arguments) { $startInfo.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) { throw "Could not start: $Stage" }
        $stdoutTask = $process.StandardOutput.ReadToEndAsync()
        $stderrTask = $process.StandardError.ReadToEndAsync()
        $timedOut = -not $process.WaitForExit($remaining)
        if ($timedOut) {
            $process.Kill($true)
            $process.WaitForExit()
        }
        $stdout = $stdoutTask.GetAwaiter().GetResult()
        $stderr = $stderrTask.GetAwaiter().GetResult()
        if ($workRootCreated) {
            [IO.File]::WriteAllText((Join-Path $workRoot "logs/$Stage.stdout.log"), $stdout)
            [IO.File]::WriteAllText((Join-Path $workRoot "logs/$Stage.stderr.log"), $stderr)
        }
        if ($timedOut) { throw "Build exceeded its time budget during: $Stage" }
        if ($process.ExitCode -ne 0) {
            # Inputs prohibit credentials in proxy URLs; logs contain only public build inputs.
            $tail = $stderr.Substring([Math]::Max(0, $stderr.Length - 3000)).Trim()
            throw "$Stage failed (exit $($process.ExitCode)). $tail"
        }
        return $stdout.Trim()
    } finally { $process.Dispose() }
}

function Invoke-Docker([string[]]$Arguments, [string]$Stage) {
    return Invoke-Tool $script:dockerExecutable ($script:dockerArguments + $Arguments) $Stage
}

function Assert-WithinBuild([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path)
    if (-not $full.StartsWith($workRoot + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Downloaded build input is outside the isolated build directory.'
    }
    return $full
}

function Assert-SumExtension([string]$OriginalPath, [string]$ResolvedPath) {
    $original = @(Get-Content -LiteralPath $OriginalPath | Where-Object { $_.Trim() })
    $resolved = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($line in (Get-Content -LiteralPath $ResolvedPath)) {
        if ($line.Trim()) { [void]$resolved.Add($line) }
    }
    foreach ($line in $original) {
        if (-not $resolved.Contains($line)) { throw 'Dependency resolution changed or removed an upstream go.sum entry.' }
    }
    return $resolved.Count - $original.Count
}

try {
    if ($DockerContext -and $DockerHost) { throw 'Specify DockerContext or DockerHost, not both.' }
    if ($Image -notmatch '^[a-z0-9][a-z0-9./_-]*:[A-Za-z0-9_][A-Za-z0-9_.-]*$' -or $Image.EndsWith(':latest')) {
        throw 'Image must have an explicit non-latest local tag.'
    }
    $proxyUri = $null
    if (-not [Uri]::TryCreate($GoProxy, [UriKind]::Absolute, [ref]$proxyUri) -or
        $proxyUri.Scheme -notin @('https', 'http') -or $proxyUri.UserInfo -or $proxyUri.Query -or $proxyUri.Fragment) {
        throw 'GoProxy must be an HTTP(S) URL without credentials, query or fragment.'
    }
    if ($proxyUri.Scheme -eq 'http' -and -not $proxyUri.IsLoopback) {
        throw 'Non-loopback Go module proxies must use HTTPS.'
    }
    $lockText = Get-Content -LiteralPath $LockFile -Raw
    $lock = $lockText | ConvertFrom-Json
    # ConvertFrom-Json can deserialize ISO timestamps as DateTime. Read this
    # build-version string verbatim on all PowerShell 7 releases.
    $lockDocument = [Text.Json.JsonDocument]::Parse($lockText)
    try { $lock.version = $lockDocument.RootElement.GetProperty('version').GetString() }
    finally { $lockDocument.Dispose() }
    if ($lock.schemaVersion -ne 1 -or
        $lock.release -cne 'RELEASE.2025-10-15T17-29-55Z' -or
        $lock.version -cne '2025-10-15T17:29:55Z' -or
        $lock.sourceCommit -cne '9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a' -or
        $lock.module -cne 'github.com/minio/minio' -or
        $lock.moduleVersion -cne 'v0.0.0-20251015172955-9e49d5e7a648' -or
        $lock.goVersion -cne 'go1.27.3' -or $lock.platform -cne 'linux/amd64' -or
        $lock.uid -ne 10001 -or $lock.gid -ne 10001 -or $lock.license -cne 'AGPL-3.0-only') {
        throw 'Unsupported source release, compiler, license, platform or runtime identity in lock.'
    }
    $dockerfile = Join-Path $PSScriptRoot 'minio/Dockerfile'
    $from = (Get-Content -LiteralPath $dockerfile -TotalCount 1).Trim()
    if ($lock.baseImage -notmatch '^alpine:3\.22@sha256:[a-f0-9]{64}$' -or $from -cne "FROM $($lock.baseImage)") {
        throw 'Dockerfile base image must exactly match the pinned lock digest.'
    }
    Assert-Hash (Join-Path $PSScriptRoot 'minio/LICENSE') $lock.licenseSha256 'bundled LICENSE'
    if ($ValidateOnly -and -not $CheckTools) {
        Write-Host 'Source lock, Dockerfile and license validation passed.'
        return
    }
    $goPath = Resolve-Executable $GoExecutable
    $script:dockerExecutable = Resolve-Executable 'docker'
    $script:dockerArguments = @()
    if ($DockerContext) { $script:dockerArguments = @('--context', $DockerContext) }
    if ($DockerHost) { $script:dockerArguments = @('--host', $DockerHost) }
    if ($CheckTools) {
        foreach ($name in @('GOTOOLCHAIN', 'GOENV', 'GOWORK')) {
            $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        }
        $env:GOTOOLCHAIN = 'local'; $env:GOENV = 'off'; $env:GOWORK = 'off'
        $compiler = Invoke-Tool $goPath @('version') 'compiler'
        if ($compiler -notmatch '^go version go1\.27\.3 [a-z0-9]+/[a-z0-9]+$') {
            throw 'Go 1.27.3 is required. Automatic toolchain installation is disabled.'
        }
        $serverPlatform = Invoke-Docker @('version', '--format', '{{.Server.Os}}/{{.Server.Arch}}') 'docker-platform'
        if ($serverPlatform -cne 'linux/amd64') { throw 'The selected Docker daemon must be linux/amd64.' }
        Write-Host "Tool executable checks passed: $compiler; Docker $serverPlatform."
        return
    }

    if (-not $BuildRoot) {
        $BuildRoot = Join-Path $PSScriptRoot ('.build/minio-' + [Guid]::NewGuid().ToString('N'))
    }
    $workRoot = [IO.Path]::GetFullPath($BuildRoot)
    if (Test-Path -LiteralPath $workRoot) { throw 'BuildRoot already exists. Choose a new empty path; failed builds are retained.' }
    foreach ($outputPath in @($BuildInfoPath, $DependencyManifestPath)) {
        $outputFull = [IO.Path]::GetFullPath($outputPath)
        if ($outputFull.StartsWith($workRoot + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
            throw 'Persistent metadata outputs must be outside BuildRoot.'
        }
    }
    [void][IO.Directory]::CreateDirectory((Join-Path $workRoot 'logs'))
    $workRootCreated = $true
    $ownerToken = [Guid]::NewGuid().ToString('N')
    $marker = Join-Path $workRoot '.lisops-minio-build.json'
    Write-Json $marker @{ ownerToken = $ownerToken; sourceCommit = $lock.sourceCommit }
    $buildEnvironment = @{
        GOOS = 'linux'; GOARCH = 'amd64'; CGO_ENABLED = '0'; GOTOOLCHAIN = 'local'
        GOPROXY = $GoProxy; GOSUMDB = 'sum.golang.org'; GONOSUMDB = ''; GOPRIVATE = ''; GONOPROXY = ''
        GOMODCACHE = (Join-Path $workRoot 'modules'); GOCACHE = (Join-Path $workRoot 'cache')
        GOPATH = (Join-Path $workRoot 'gopath'); GOTMPDIR = (Join-Path $workRoot 'tmp')
        GOWORK = 'off'; GOENV = 'off'; GOFLAGS = ''; GOTELEMETRY = 'off'; GOMAXPROCS = '6'
    }
    foreach ($name in $buildEnvironment.Keys) {
        $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $buildEnvironment[$name], 'Process')
    }
    [void][IO.Directory]::CreateDirectory($buildEnvironment.GOTMPDIR)
    $compiler = Invoke-Tool $goPath @('version') 'compiler'
    if ($compiler -notmatch '^go version go1\.27\.3 [a-z0-9]+/[a-z0-9]+$') {
        throw 'Go 1.27.3 is required. Automatic toolchain installation is disabled.'
    }
    $serverPlatform = Invoke-Docker @('version', '--format', '{{.Server.Os}}/{{.Server.Arch}}') 'docker-platform'
    if ($serverPlatform -cne 'linux/amd64') { throw 'The selected Docker daemon must be linux/amd64.' }

    Write-Host 'Downloading the fixed MinIO source into an isolated module cache...'
    $moduleReference = "$($lock.module)@$($lock.moduleVersion)"
    $download = (Invoke-Tool $goPath @('mod', 'download', '-json', $moduleReference) 'source-download') | ConvertFrom-Json
    if ($download.Sum -cne $lock.moduleSum -or $download.GoModSum -cne $lock.goModSum) {
        throw 'MinIO module checksum does not match source.lock.json.'
    }
    $moduleSourceRoot = Assert-WithinBuild $download.Dir
    $archive = Assert-WithinBuild $download.Zip
    Assert-Hash $archive $lock.sourceArchiveSha256 'source archive'
    Assert-Hash (Join-Path $moduleSourceRoot 'go.mod') $lock.goModSha256 'source go.mod'
    Assert-Hash (Join-Path $moduleSourceRoot 'go.sum') $lock.goSumSha256 'source go.sum'
    Assert-Hash (Join-Path $moduleSourceRoot 'LICENSE') $lock.licenseSha256 'source LICENSE'

    # Module-cache source is intentionally read-only. Work only on a private copy;
    # Go may add authenticated missing checksums without modifying the cache.
    $sourceRoot = Join-Path $workRoot 'source'
    Copy-Item -LiteralPath $moduleSourceRoot -Destination $sourceRoot -Recurse -Force
    Get-ChildItem -LiteralPath $sourceRoot -Recurse -File -Force | ForEach-Object { $_.IsReadOnly = $false }
    Assert-Hash (Join-Path $sourceRoot 'go.mod') $lock.goModSha256 'copied go.mod'
    Assert-Hash (Join-Path $sourceRoot 'go.sum') $lock.goSumSha256 'copied go.sum'
    Assert-Hash (Join-Path $sourceRoot 'LICENSE') $lock.licenseSha256 'copied LICENSE'

    $context = Join-Path $workRoot 'context'
    [void][IO.Directory]::CreateDirectory($context)
    $binary = Join-Path $context 'minio'
    $linkFlags = '-s -w -buildid= -X github.com/minio/minio/cmd.Version=' + $lock.version +
        ' -X github.com/minio/minio/cmd.ReleaseTag=' + $lock.release +
        ' -X github.com/minio/minio/cmd.CommitID=' + $lock.sourceCommit +
        ' -X github.com/minio/minio/cmd.ShortCommitID=9e49d5e7a648' +
        ' -X github.com/minio/minio/cmd.CopyrightYear=2025'
    Push-Location $sourceRoot
    try {
        Write-Host 'Verifying all locked Go modules and compiling linux/amd64...'
        [void](Invoke-Tool $goPath @('mod', 'download', 'all') 'dependencies-download')
        [void](Invoke-Tool $goPath @('mod', 'verify') 'dependencies-verify')
        Assert-Hash (Join-Path $sourceRoot 'go.mod') $lock.goModSha256 'go.mod after download'
        $addedSumEntries = Assert-SumExtension (Join-Path $moduleSourceRoot 'go.sum') (Join-Path $sourceRoot 'go.sum')
        $moduleLines = Invoke-Tool $goPath @('list', '-mod=readonly', '-m', '-f', '{{.Path}}|{{.Version}}|{{.Sum}}|{{if .Replace}}{{.Replace.Path}}|{{.Replace.Version}}|{{.Replace.Sum}}{{end}}', 'all') 'dependency-manifest'
        $dependencies = @($moduleLines -split '\r?\n' | ForEach-Object {
            $parts = $_ -split '\|'
            $entry = [ordered]@{ path = $parts[0]; version = $parts[1]; sum = $parts[2] }
            if ($parts.Length -gt 4) {
                if (-not $parts[4]) { throw 'Local module replacements are prohibited.' }
                $entry.replacement = @{ path = $parts[3]; version = $parts[4]; sum = $parts[5] }
            }
            $entry
        })
        Write-Json (Join-Path $context 'dependencies.json') $dependencies
        [void](Invoke-Tool $goPath @('build', '-p', '4', '-trimpath', '-buildvcs=false', '-mod=readonly', '-ldflags', $linkFlags, '-o', $binary, '.') 'compile')
        Assert-Hash (Join-Path $sourceRoot 'go.mod') $lock.goModSha256 'go.mod after compile'
        $addedSumEntries = Assert-SumExtension (Join-Path $moduleSourceRoot 'go.sum') (Join-Path $sourceRoot 'go.sum')
        Copy-Item -LiteralPath (Join-Path $sourceRoot 'go.sum') -Destination (Join-Path $context 'resolved-go.sum')
        $embeddedBuildInfo = Invoke-Tool $goPath @('version', '-m', $binary) 'binary-build-info'
    } finally { Pop-Location }

    Write-Host 'Pulling and checking the pinned base image...'
    [void](Invoke-Docker @('pull', '--platform', $lock.platform, $lock.baseImage) 'base-pull')
    $baseDigests = (Invoke-Docker @('image', 'inspect', '--format', '{{json .RepoDigests}}', $lock.baseImage) 'base-digest') | ConvertFrom-Json
    $expectedBaseDigest = 'alpine@' + ($lock.baseImage -split '@')[1]
    if ($expectedBaseDigest -cnotin $baseDigests) { throw 'Pulled base image digest differs from the source lock.' }
    $basePlatform = Invoke-Docker @('image', 'inspect', '--format', '{{.Os}}/{{.Architecture}}', $lock.baseImage) 'base-platform'
    if ($basePlatform -cne $lock.platform) { throw 'Pulled base image architecture differs from the source lock.' }
    $buildInfo = [ordered]@{
        schemaVersion = 1; image = $Image; release = $lock.release; sourceCommit = $lock.sourceCommit
        sourceUrl = $lock.sourceUrl; module = $moduleReference; moduleSum = $download.Sum; goModSum = $download.GoModSum
        sourceArchiveSha256 = $lock.sourceArchiveSha256; goModSha256 = $lock.goModSha256; goSumSha256 = $lock.goSumSha256
        resolvedGoSumSha256 = (Get-FileHash -LiteralPath (Join-Path $context 'resolved-go.sum') -Algorithm SHA256).Hash.ToLowerInvariant()
        resolvedGoSumAddedEntries = $addedSumEntries
        sourceLockSha256 = (Get-FileHash -LiteralPath $LockFile -Algorithm SHA256).Hash.ToLowerInvariant()
        binarySha256 = (Get-FileHash -LiteralPath $binary -Algorithm SHA256).Hash.ToLowerInvariant()
        dockerfileSha256 = (Get-FileHash -LiteralPath $dockerfile -Algorithm SHA256).Hash.ToLowerInvariant()
        dependencyManifestSha256 = (Get-FileHash -LiteralPath (Join-Path $context 'dependencies.json') -Algorithm SHA256).Hash.ToLowerInvariant()
        compiler = $compiler; platform = $lock.platform; baseImage = $lock.baseImage
        uid = $lock.uid; gid = $lock.gid; license = $lock.license; licenseSha256 = $lock.licenseSha256
        buildFlags = @('-p', '4', '-trimpath', '-buildvcs=false', '-mod=readonly', '-ldflags', $linkFlags)
        embeddedBuildInfo = @($embeddedBuildInfo -split '\r?\n' | Select-Object -Skip 1)
        builtAtUtc = [DateTime]::UtcNow.ToString('o')
    }
    Write-Json (Join-Path $context 'build-info.json') $buildInfo
    Copy-Item -LiteralPath (Join-Path $sourceRoot 'LICENSE') -Destination (Join-Path $context 'LICENSE')
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'minio/NOTICE.md') -Destination (Join-Path $context 'NOTICE.md')
    Copy-Item -LiteralPath $LockFile -Destination (Join-Path $context 'source.lock.json')

    Write-Host "Building and verifying image $Image ..."
    [void](Invoke-Docker @('build', '--platform', $lock.platform, '--no-cache', '--pull', '--network=none', '-t', $Image, '-f', $dockerfile, $context) 'image-build')
    $identity = Invoke-Docker @('run', '--rm', '--network', 'none', '--entrypoint', '/bin/sh', $Image, '-c', 'printf "%s:%s" "$(id -u)" "$(id -g)"') 'runtime-identity'
    if ($identity -cne '10001:10001') { throw 'Image runtime UID/GID is not 10001:10001.' }
    $versionOutput = Invoke-Docker @('run', '--rm', '--network', 'none', $Image, '--version') 'runtime-version'
    if (-not $versionOutput.Contains($lock.release) -or -not $versionOutput.Contains($lock.sourceCommit)) {
        throw 'Built MinIO version does not match the fixed release and commit.'
    }
    $imageId = Invoke-Docker @('image', 'inspect', '--format', '{{.Id}}', $Image) 'image-id'
    if ($imageId -notmatch '^sha256:[a-f0-9]{64}$') { throw 'Built image has no valid immutable image ID.' }
    $buildInfo.verifiedImageId = $imageId
    $buildInfo.runtimeUidGid = $identity
    $buildInfo.versionOutput = $versionOutput
    $buildInfo.status = 'verified'
    Write-Json $DependencyManifestPath $dependencies

    # Remove only the exact new directory created by this invocation, after rechecking ownership.
    $resolvedRoot = (Resolve-Path -LiteralPath $workRoot).Path
    $rootItem = Get-Item -LiteralPath $resolvedRoot -Force
    $savedMarker = Get-Content -LiteralPath $marker -Raw | ConvertFrom-Json
    if (-not [string]::Equals($resolvedRoot, $workRoot, [StringComparison]::OrdinalIgnoreCase) -or
        ($rootItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        $savedMarker.ownerToken -cne $ownerToken -or $savedMarker.sourceCommit -cne $lock.sourceCommit) {
        throw 'Refusing cleanup: build directory ownership or resolved path changed.'
    }
    Remove-Item -LiteralPath $resolvedRoot -Recurse -Force
    $buildInfo.temporarySourceAndCachesRemoved = -not (Test-Path -LiteralPath $workRoot)
    $buildInfo.elapsedSeconds = [Math]::Round($timer.Elapsed.TotalSeconds, 3)
    Write-Json $BuildInfoPath $buildInfo
    $succeeded = $true
    Write-Host 'Build complete. Temporary source, binary and isolated Go caches were removed.'
    [pscustomobject]@{ image = $Image; imageId = $imageId; buildInfo = [IO.Path]::GetFullPath($BuildInfoPath); elapsedSeconds = $buildInfo.elapsedSeconds }
} finally {
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
    if (-not $succeeded -and $workRootCreated -and (Test-Path -LiteralPath $workRoot)) {
        Write-Json $BuildInfoPath @{
            schemaVersion = 1; status = 'failed'; image = $Image
            sourceCommit = '9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a'
            temporarySourceAndCachesRemoved = $false
            elapsedSeconds = [Math]::Round($timer.Elapsed.TotalSeconds, 3)
        }
        Write-Warning "Build failed. Diagnostic logs, source and isolated caches were retained at: $workRoot"
    }
}
