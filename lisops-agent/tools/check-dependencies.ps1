param()

# 使用官方 depguard 检查两平台实际参与构建的源码，并证明违规依赖会被拒绝。
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$moduleDirectory = Split-Path -Parent $PSScriptRoot
$originalTargetOS = $env:GOOS
$originalTargetArch = $env:GOARCH
$originalCGO = $env:CGO_ENABLED
Push-Location -LiteralPath $moduleDirectory
try {
    if (-not (Test-Path -LiteralPath '.depguard.json' -PathType Leaf)) {
        throw '缺少 .depguard.json，拒绝使用分析器默认规则。'
    }
    Remove-Item Env:GOOS -ErrorAction SilentlyContinue
    Remove-Item Env:GOARCH -ErrorAction SilentlyContinue
    $nativeTool = (& go tool -n depguard).Trim()
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $nativeTool -PathType Leaf)) {
        throw '无法构建锁定的 depguard 工具。'
    }
    $env:GOARCH = 'amd64'
    $env:CGO_ENABLED = '0'
    foreach ($targetOS in @('linux', 'windows')) {
        $env:GOOS = $targetOS
        & $nativeTool -test=false ./cmd/... ./internal/...
        if ($LASTEXITCODE -ne 0) { throw "depguard $targetOS 依赖检查失败。" }
        $negativeOutput = (& $nativeTool -test=false ./tools/depguard/testdata/internal/strictjson 2>&1 | Out-String)
        if ($LASTEXITCODE -eq 0 -or -not $negativeOutput.Contains("not allowed from list 'strictjson'")) {
            throw "depguard $targetOS 未能按规则拒绝故意违规夹具。"
        }
        Write-Host "depguard $targetOS amd64：生产依赖通过，违规负例已拒绝。"
    }
}
finally {
    $env:GOOS = $originalTargetOS
    $env:GOARCH = $originalTargetArch
    $env:CGO_ENABLED = $originalCGO
    Pop-Location
}
