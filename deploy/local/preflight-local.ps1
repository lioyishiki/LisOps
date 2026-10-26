# 本地环境前置检查入口：校验工具、资源、镜像、映射及端口归属，不启动服务。
[CmdletBinding()]
param(
    [string]$ProjectName = 'lisops-local',
    [string]$EnvFile = (Join-Path $PSScriptRoot '.env'),
    [string]$DockerContext, [string]$DockerHost,
    [string]$DockerDataPath, [string]$ProbeFixture, [switch]$Quiet
)
$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'LisOps.Local.psm1') -Force -DisableNameChecking
$checks = [Collections.Generic.List[object]]::new()
# 向结构化报告追加检查名称、通过状态与允许展示的证据。
function Add-Check([string]$Name, [bool]$Passed, [object]$Details) {
    $checks.Add([pscustomobject]@{ check = $Name; status = $(if ($Passed) { 'PASS' } else { 'FAIL' }); details = $Details })
}
try {
    if (-not (Test-LisOpsProjectName -ProjectName $ProjectName)) { throw 'Unapproved Compose project name.' }
    $environment = Get-LisOpsEnvironment -EnvFile $EnvFile
    $lock = Get-Content (Join-Path $PSScriptRoot 'images.lock.json') -Raw | ConvertFrom-Json -AsHashtable
    $fixture = @{}
    if ($ProbeFixture) { $fixture = Get-Content $ProbeFixture -Raw | ConvertFrom-Json -AsHashtable }
    $dockerPresent = [bool](Get-Command docker -ErrorAction SilentlyContinue)
    if ($fixture.ContainsKey('dockerAvailable')) { $dockerPresent = [bool]$fixture.dockerAvailable }
    Add-Check 'docker-cli' $dockerPresent @{ required = $true }
    if (-not $dockerPresent) { throw 'Docker CLI missing.' }
    foreach ($tool in @('git', 'python', 'pwsh', 'go')) {
        Add-Check "tool-$tool" ([bool](Get-Command $tool -ErrorAction SilentlyContinue)) @{ required = $true }
    }
    $compose = Invoke-LisOpsDocker -Arguments @('compose', 'version', '--short') -DockerContext $DockerContext -DockerHost $DockerHost -TimeoutSeconds 15
    Add-Check 'compose-version' ($compose.ExitCode -eq 0 -and $compose.Output.Trim() -match '^v?(\d+\.\d+\.\d+)') @{ minimum = $lock.requiredTools.composeMinimum }
    if ($compose.ExitCode -ne 0) { throw 'Docker Compose unavailable.' }
    if ([version]$Matches[1] -lt [version]$lock.requiredTools.composeMinimum) { throw 'Docker Compose version below required minimum.' }
    $infoResult = Invoke-LisOpsDocker -Arguments @('info', '--format', '{{json .}}') -DockerContext $DockerContext -DockerHost $DockerHost -TimeoutSeconds 20
    if ($infoResult.ExitCode -ne 0) { throw 'Docker daemon unavailable.' }
    $info = $infoResult.Output | ConvertFrom-Json -AsHashtable
    Add-Check 'docker-platform' ($info.OSType -eq 'linux' -and $info.Architecture -in @('x86_64', 'amd64')) @{ required = $lock.platform; actual = "$($info.OSType)/$($info.Architecture)" }
    Add-Check 'docker-version' ([version]$info.ServerVersion -ge [version]$lock.requiredTools.dockerMinimum) @{ actual = $info.ServerVersion; minimum = $lock.requiredTools.dockerMinimum }
    $memoryBytes = [long]$info.MemTotal
    $cpus = [int]$info.NCPU
    if ($fixture.ContainsKey('dockerMemoryBytes')) { $memoryBytes = [long]$fixture.dockerMemoryBytes }
    if ($fixture.ContainsKey('dockerCpus')) { $cpus = [int]$fixture.dockerCpus }
    Add-Check 'docker-memory' ($memoryBytes -ge $lock.resources.minimumDockerMemoryGiB * 1GB) @{ actualBytes = $memoryBytes; minimumGiB = $lock.resources.minimumDockerMemoryGiB }
    Add-Check 'docker-cpus' ($cpus -ge $lock.resources.minimumDockerCpus) @{ actual = $cpus; minimum = $lock.resources.minimumDockerCpus }
    if (-not $DockerDataPath -and $IsWindows) {
        $settingsPath = Join-Path $env:APPDATA 'Docker/settings-store.json'
        if (Test-Path -LiteralPath $settingsPath) {
            $settings = Get-Content -LiteralPath $settingsPath -Raw | ConvertFrom-Json -AsHashtable
            foreach ($key in @('diskImageLocation', 'dataFolder', 'CustomWslDistroDir')) {
                if ($settings.ContainsKey($key) -and $settings[$key]) { $DockerDataPath = [string]$settings[$key]; break }
            }
        }
    }
    if (-not $DockerDataPath -and -not $IsWindows -and $info.ContainsKey('DockerRootDir')) {
        $DockerDataPath = [string]$info.DockerRootDir
    }
    if (-not $DockerDataPath) { throw 'Docker data location unknown; supply -DockerDataPath explicitly.' }
    if ($IsWindows) {
        $volumeRoot = [IO.Path]::GetPathRoot([IO.Path]::GetFullPath($DockerDataPath))
        $drive = [IO.DriveInfo]::new($volumeRoot)
        $freeBytes = $drive.AvailableFreeSpace
    } else {
        if (-not [IO.Path]::IsPathFullyQualified($DockerDataPath)) { throw 'Docker data path must be absolute.' }
        if (-not (Get-Command df -CommandType Application -ErrorAction SilentlyContinue)) { throw 'Linux disk probe requires df.' }
        $diskReading = @(& df --output=avail -B1 -- $DockerDataPath 2>$null)
        if ($LASTEXITCODE -ne 0 -or $diskReading.Count -lt 2 -or $diskReading[-1].Trim() -notmatch '^\d+$') {
            throw 'Docker data filesystem is unavailable; supply a host-visible -DockerDataPath.'
        }
        $volumeRoot = $DockerDataPath
        $freeBytes = [long]$diskReading[-1].Trim()
    }
    if ($fixture.ContainsKey('freeDiskBytes')) { $freeBytes = [long]$fixture.freeDiskBytes }
    Add-Check 'docker-data-disk' ($freeBytes -ge $lock.resources.minimumFreeDiskGiB * 1GB) @{ drive = $volumeRoot; availableBytes = $freeBytes; minimumGiB = $lock.resources.minimumFreeDiskGiB }
    $configured = Invoke-LisOpsCompose -ProjectName $ProjectName -EnvFile $EnvFile -Arguments @('config', '--format', 'json') -DockerContext $DockerContext -DockerHost $DockerHost -TimeoutSeconds 20
    if ($configured.ExitCode -ne 0) { throw 'Compose configuration invalid; check required variable names.' }
    $config = $configured.Output | ConvertFrom-Json -AsHashtable
    $expected = @('minio', 'nacos', 'postgres', 'rabbitmq', 'redis', 'victoriametrics')
    $names = @($config.services.Keys | Sort-Object)
    Add-Check 'six-services' (($names -join ',') -eq ($expected -join ',')) @{ count = $names.Count }
    $ports = [Collections.Generic.List[int]]::new()
    $memoryTotal = [long]0
    $expectedMappings = @{
        postgres = @('15432:5432'); redis = @('16379:6379')
        rabbitmq = @('15672:15672', '15673:5672')
        nacos = @('18080:8080', '18848:8848', '19848:9848')
        victoriametrics = @('18428:8428'); minio = @('19000:9000', '19001:9001')
    }
    foreach ($service in $config.services.GetEnumerator()) {
        $entry = $service.Value
        $memoryTotal += [long]$entry.mem_limit
        Add-Check "memory-limit-$($service.Key)" ([long]$entry.mem_limit -gt 0) @{ explicit = $true }
        $image = $(if ($service.Key -eq 'minio') { $environment['MINIO_IMAGE'] } else { $lock.services[$service.Key].reference })
        Add-Check "image-$($service.Key)" ($entry.image -ceq $image -and $entry.platform -eq $lock.platform) @{ locked = $true }
        $actualMappings = @($entry.ports | ForEach-Object { "$($_.published):$($_.target)" } | Sort-Object)
        $mappingsMatch = ($actualMappings -join ',') -ceq (@($expectedMappings[$service.Key] | Sort-Object) -join ',')
        Add-Check "port-mapping-$($service.Key)" $mappingsMatch @{ mappings = $actualMappings }
        foreach ($port in $entry.ports) {
            $ports.Add([int]$port.published)
            Add-Check "loopback-$($port.published)" ($port.host_ip -ceq '127.0.0.1') @{ port = [int]$port.published }
        }
    }
    Add-Check 'container-memory-limits' ($memoryTotal -eq $lock.resources.containerMemoryMiBTotal * 1MB) @{ totalBytes = $memoryTotal }
    Add-Check 'port-set' ((@($ports | Sort-Object) -join ',') -eq (@($lock.ports | Sort-Object) -join ',') -and $ports.Count -eq 10) @{ ports = @($ports) }
    $nacosApi = @($config.services.nacos.ports | Where-Object target -eq 8848)
    $nacosGrpc = @($config.services.nacos.ports | Where-Object target -eq 9848)
    $nacosOffset = if ($nacosApi.Count -eq 1 -and $nacosGrpc.Count -eq 1) { [int]$nacosGrpc[0].published - [int]$nacosApi[0].published } else { -1 }
    Add-Check 'nacos-port-offset' ($nacosOffset -eq 1000) @{ offset = $nacosOffset }
    foreach ($volume in $config.volumes.GetEnumerator()) {
        Add-Check "volume-$($volume.Key)" ($volume.Value.name.StartsWith("${ProjectName}_", [StringComparison]::Ordinal)) @{ projectScoped = $true }
    }
    $ownedPorts = [Collections.Generic.HashSet[int]]::new()
    $containers = Invoke-LisOpsDocker -Arguments @('ps', '-q', '--filter', "label=com.docker.compose.project=$ProjectName") -DockerContext $DockerContext -DockerHost $DockerHost -TimeoutSeconds 10
    if ($containers.ExitCode -ne 0) { throw 'Cannot inspect existing project ownership.' }
    foreach ($id in ($containers.Output -split '\s+' | Where-Object { $_ })) {
        $bindings = Invoke-LisOpsDocker -Arguments @('inspect', '--format', '{{json .NetworkSettings.Ports}}', $id) -DockerContext $DockerContext -DockerHost $DockerHost -TimeoutSeconds 10
        if ($bindings.ExitCode -ne 0) { throw 'Cannot inspect project port ownership.' }
        $map = $bindings.Output | ConvertFrom-Json -AsHashtable
        foreach ($binding in $map.Values) {
            foreach ($hostBinding in $binding) {
                if ($hostBinding.HostIp -eq '127.0.0.1') { [void]$ownedPorts.Add([int]$hostBinding.HostPort) }
            }
        }
    }
    foreach ($port in $lock.ports) {
        $available = $ownedPorts.Contains([int]$port)
        if (-not $available) {
            $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, [int]$port)
            try { $listener.Start(); $available = $true } catch { $available = $false } finally { $listener.Stop() }
        }
        if ($fixture.ContainsKey('occupiedPort') -and [int]$fixture.occupiedPort -eq [int]$port) { $available = $false }
        Add-Check "port-available-$port" $available @{ port = [int]$port; ownedByProject = $ownedPorts.Contains([int]$port) }
    }
    $passed = @($checks | Where-Object status -eq 'FAIL').Count -eq 0
    $result = @{ status = $(if ($passed) { 'PASS' } else { 'FAIL' }); simulated = [bool]$ProbeFixture; project = $ProjectName; checks = @($checks) }
    if (-not $Quiet -or -not $passed) { $result | ConvertTo-Json -Depth 8 -Compress }
    if (-not $passed) { exit 1 }
    exit 0
}
catch {
    @{ status = 'FAIL'; simulated = [bool]$ProbeFixture; project = $ProjectName; reason = $_.Exception.Message; checks = @($checks) } | ConvertTo-Json -Depth 8 -Compress
    exit 1
}
