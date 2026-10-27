# 协议生成命令入口：将显式 Python 路径和只读检查选项传递给统一生成器。
param([string]$Python = 'python', [switch]$Check)
$ErrorActionPreference = 'Stop'
$arguments = @((Join-Path $PSScriptRoot 'generate-proto.py'))
if ($Check) { $arguments += '--check' }
& $Python @arguments
exit $LASTEXITCODE
