param([string]$Python = 'python', [switch]$Check)
$ErrorActionPreference = 'Stop'
$arguments = @((Join-Path $PSScriptRoot 'generate-proto.py'))
if ($Check) { $arguments += '--check' }
& $Python @arguments
exit $LASTEXITCODE
