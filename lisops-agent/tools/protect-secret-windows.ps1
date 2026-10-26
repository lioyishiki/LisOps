# Windows 秘密文件权限入口：只保留当前用户、管理员和 SYSTEM 的访问权。
[CmdletBinding()]
param([Parameter(Mandatory)][string]$Path)
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'This command requires native Windows.' }
$resolvedPath = (Resolve-Path -LiteralPath $Path).Path
if (-not [IO.File]::Exists($resolvedPath)) { throw 'An existing regular file is required.' }
$serviceIdentity = [Security.Principal.WindowsIdentity]::GetCurrent().User
$administrators = [Security.Principal.SecurityIdentifier]::new('S-1-5-32-544')
$systemIdentity = [Security.Principal.SecurityIdentifier]::new('S-1-5-18')
$acl = [Security.AccessControl.FileSecurity]::new()
$acl.SetOwner($serviceIdentity)
# 关闭继承并丢弃继承规则，防止父目录的宽授权传入引导令牌或身份文件。
$acl.SetAccessRuleProtection($true, $false)
foreach ($allowedIdentity in @($serviceIdentity, $administrators, $systemIdentity)) {
    $rule = [Security.AccessControl.FileSystemAccessRule]::new($allowedIdentity, [Security.AccessControl.FileSystemRights]::FullControl, [Security.AccessControl.AccessControlType]::Allow)
    $acl.AddAccessRule($rule)
}
Set-Acl -LiteralPath $resolvedPath -AclObject $acl
