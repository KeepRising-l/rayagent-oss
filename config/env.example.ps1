# ==============================================================================
# 环境变量脚本模板（env.example.ps1）
# 用法：
#   Copy-Item config\env.example.ps1 scripts\env.local.ps1
#   # 在 env.local.ps1 填入真实值（已被 gitignore）
#   . .\scripts\env.local.ps1
#   mvn spring-boot:run -pl ray-agent-runtime
# 本模板只含占位符，不含任何真实密钥。
# ==============================================================================

$env:SILICONFLOW_API_KEY = "REPLACE_ME"
$env:TAVILY_API_KEY      = "REPLACE_ME"
$env:MAIL_USERNAME       = "REPLACE_ME@qq.com"
$env:MAIL_PASSWORD       = "REPLACE_ME_AUTH_CODE"
# $env:APP_CRYPTO_SECRET  = "REPLACE_ME_WITH_A_LONG_RANDOM_SECRET"
# $env:PG_PASSWORD        = "REPLACE_ME"

Write-Host "[env.example] 请复制为 scripts/env.local.ps1 并填入真实密钥后再使用。" -ForegroundColor Yellow
