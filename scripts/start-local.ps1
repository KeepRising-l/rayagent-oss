<#
.SYNOPSIS
    RayAgent 本地一键启动脚本（含 WSL2 容器保活与本地配置加载）
.DESCRIPTION
    1. 检查目标端口是否已被占用（默认 9090），已占用则提示后退出
    2. 在后台保持 WSL2 会话存活并拉起 pgvector-db 与 ray-agent-rabbitmq，避免 Windows 自动休眠 WSL2 导致数据库/MQ 断连
    3. 调用 scripts/dev-check.ps1 验证 5432 / 5672 与 Embedding API Key 连通性
    4. 按需打包，并使用 --spring.config.additional-location 显式加载 application-local.yml 启动后端
#>
param(
    [switch]$Rebuild,
    [switch]$NoKeepAlive,
    [int]$Port = 9090
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

function Test-PortListening([int]$TargetPort) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect("127.0.0.1", $TargetPort, $null, $null)
        if ($iar.AsyncWaitHandle.WaitOne(800, $false) -and $client.Connected) {
            $client.EndConnect($iar)
            return $true
        }
        return $false
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

if (Test-PortListening $Port) {
    Write-Host "[WARN] 端口 $Port 已被占用，RayAgent 可能已在运行中（http://localhost:$Port/）。" -ForegroundColor Yellow
    exit 0
}

if (-not $NoKeepAlive) {
    Write-Host "[..] 正在启动 WSL2 保活会话并确认 Docker 容器..." -ForegroundColor Cyan
    Start-Process -FilePath "wsl.exe" `
        -ArgumentList @("-d", "Ubuntu-24.04", "-u", "root", "--", "sh", "-c", "docker start pgvector-db ray-agent-rabbitmq >/dev/null 2>&1; exec sleep infinity") `
        -WindowStyle Hidden
    Start-Sleep -Seconds 2
}

$devCheck = Join-Path $PSScriptRoot "dev-check.ps1"
if (Test-Path $devCheck) {
    & powershell -ExecutionPolicy Bypass -File $devCheck
}

$jarPath = Join-Path $root "ray-agent-runtime\target\ray-agent-runtime-1.0.0-SNAPSHOT.jar"
if ($Rebuild -or -not (Test-Path $jarPath)) {
    Write-Host "[..] 正在打包 RayAgent 后端..." -ForegroundColor Cyan
    & mvn clean package "-DskipTests"
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[FAIL] Maven 打包失败，已中止启动。" -ForegroundColor Red
        exit $LASTEXITCODE
    }
}

$localYml = Join-Path $root "ray-agent-runtime\src\main\resources\application-local.yml"
$javaArgs = @("-jar", $jarPath, "--server.port=$Port")
if (Test-Path $localYml) {
    # ray-agent-runtime/pom.xml 打包排除了 application-local.yml，需显式挂载外部配置
    $javaArgs += "--spring.config.additional-location=file:ray-agent-runtime/src/main/resources/application-local.yml"
} else {
    Write-Host "[WARN] 未找到 application-local.yml，将仅使用环境变量或 application.yml 默认配置。" -ForegroundColor Yellow
}

Write-Host "[OK] 正在启动 RayAgent（访问地址：http://localhost:$Port/ ，按 Ctrl+C 停止）" -ForegroundColor Green
& java @javaArgs
