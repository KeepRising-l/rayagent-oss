# ══════════════════════════════════════════════════════════════════
#  演示账号播种（答辩 / 上线演示用，可重复执行）
#
#  作用：确保存在一个普通用户与一个管理员，密码固定，方便演示与验收。
#       已存在的账号会跳过注册，只校正角色，不会改密码。
#
#  用法：
#    powershell -ExecutionPolicy Bypass -File scripts\seed-demo.ps1
#    powershell -ExecutionPolicy Bypass -File scripts\seed-demo.ps1 -Base http://127.0.0.1:9090
#
#  前置：后端已启动；数据库可连（用于读验证码与校正角色）
# ══════════════════════════════════════════════════════════════════
[CmdletBinding()]
param(
    [string]$Base = 'http://127.0.0.1:9090',
    [string]$UserEmail = 'demo@ray.local',
    [string]$UserPassword = 'Demo-pass-2026',
    [string]$AdminEmail = 'admin@ray.local',
    [string]$AdminPassword = 'Admin-pass-2026'
)

$ErrorActionPreference = 'Stop'

$driver = Get-ChildItem "$env:USERPROFILE\.m2\repository\org\postgresql" -Recurse -Filter 'postgresql-*.jar' -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1
if (-not $driver) { throw '找不到 postgresql 驱动 jar' }
$tool = Join-Path $PSScriptRoot 'tools\DbQuery.java'
if (-not (Test-Path -LiteralPath $tool)) { throw "缺少查询工具: $tool" }

function Invoke-Sql([string]$sql, [string[]]$params) {
    $all = @('-cp', $driver.FullName, $tool, $sql) + $params
    return (& java @all) -join "`n"
}

function Invoke-Json([string]$method, [string]$path, $body) {
    $a = @{
        Uri             = "$Base$path"
        Method          = $method
        ContentType     = 'application/json'
        UseBasicParsing = $true
    }
    if ($null -ne $body) { $a['Body'] = ($body | ConvertTo-Json -Depth 6) }
    try {
        $r = Invoke-WebRequest @a
        $raw = [System.Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
    } catch {
        $wr = $_.Exception.Response
        $reader = New-Object System.IO.StreamReader($wr.GetResponseStream(), [System.Text.Encoding]::UTF8)
        $raw = $reader.ReadToEnd()
    }
    return ($raw | ConvertFrom-Json)
}

function Ensure-Account([string]$email, [string]$password, [string]$role) {
    $existing = Invoke-Sql 'SELECT id, username, role FROM sys_user WHERE email = ?' @($email)
    if ($existing -notmatch '^\(0 rows\)') {
        Write-Host "  已存在，跳过注册: $existing"
    } else {
        $code = $null
        $sent = Invoke-Json POST '/api/auth/register/code' @{ email = $email }
        if ($sent.code -ne 200) { throw "发送验证码失败: $($sent.message)" }
        $row = Invoke-Sql 'SELECT code FROM sys_email_code WHERE email = ? ORDER BY id DESC LIMIT 1' @($email)
        if ($row -match 'code=(\d+)') { $code = $Matches[1] } else { throw "读不到验证码: $row" }

        $name = ($email -split '@')[0]
        $reg = Invoke-Json POST '/api/auth/register' @{
            username = $name
            email    = $email
            password = $password
            code     = $code
        }
        if ($reg.code -ne 200) { throw "注册失败: $($reg.message)" }
        Write-Host "  已注册: userId=$($reg.data.userId) username=$($reg.data.username)"
    }

    $want = if ($role -eq 'ADMIN') { 'ADMIN' } else { 'USER' }
    $null = Invoke-Sql "UPDATE sys_user SET role = ?, updated_at = now() WHERE email = ?" @($want, $email)
    $after = Invoke-Sql 'SELECT id, username, role FROM sys_user WHERE email = ?' @($email)
    Write-Host "  角色校正: $after"
}

Write-Host "==> 播种演示账号（$Base）" -ForegroundColor Cyan

Write-Host "[普通用户] $UserEmail"
Ensure-Account $UserEmail $UserPassword 'USER'

Write-Host "[管理员] $AdminEmail"
Ensure-Account $AdminEmail $AdminPassword 'ADMIN'

Write-Host ''
Write-Host '演示账号：' -ForegroundColor Green
Write-Host "  普通用户  $UserEmail / $UserPassword"
Write-Host "  管理员    $AdminEmail / $AdminPassword"
Write-Host ''
Write-Host '提示：改密码后请用新密码；角色变更后需重新登录以刷新前端缓存的角色。' -ForegroundColor Cyan
