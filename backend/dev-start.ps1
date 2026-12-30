# 本地验证用启动脚本（连本机 MongoDB 快照库），仅测试环境使用
# 用法：powershell -File backend\dev-start.ps1 [-DeptCode 3439] [-Port 18088]
# 需先单独停止旧进程：powershell -File backend\stop-patient-card.ps1
param(
  [string]$DeptCode = '3439',
  [int]$Port = 18088
)
$ErrorActionPreference = 'Stop'
# 脚本位于 backend\，jar 在 backend\target\，配置在 backend\config\
$jar = Join-Path $PSScriptRoot 'target\patient-card-0.0.11-preview.9.jar'
$configDir = Join-Path $PSScriptRoot 'config'
if (-not (Test-Path $jar)) { throw "未找到 jar：$jar，请先构建" }
if (-not (Test-Path (Join-Path $configDir 'application.yml'))) {
  throw "未找到配置：$configDir\application.yml，请参照 application.yml.example 填写"
}
# 账号密码走 config\application.yml，不在命令行传（避免进程列表泄露/空账号覆盖）
$arg = '-jar "' + $jar + '"'
$arg += ' --spring.config.additional-location=file:' + ($configDir -replace '\\', '/') + '/'
$arg += " --server.port=$Port"
$arg += ' --mongo.host=127.0.0.1 --mongo.port=27017'
$arg += ' --mongo.center.database=DataCenter --vte.enabled=false'
Start-Process -FilePath 'java' -ArgumentList $arg `
  -RedirectStandardOutput (Join-Path $PSScriptRoot 'target\run-verify.log') `
  -RedirectStandardError (Join-Path $PSScriptRoot 'target\run-verify-err.log') `
  -WindowStyle Hidden
for ($i = 0; $i -lt 30; $i++) {
  Start-Sleep -Seconds 1
  try {
    Invoke-WebRequest -Uri "http://127.0.0.1:$Port/api/v1/icu-overview/context/$DeptCode" `
      -UseBasicParsing -TimeoutSec 2 | Out-Null
    Write-Output 'server ready'
    return
  } catch { }
}
Write-Output 'server failed to start'
Get-Content (Join-Path $PSScriptRoot 'target\run-verify.log') -Tail 30
