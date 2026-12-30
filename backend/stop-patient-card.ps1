# 只停止命令行含完整 jar 路径的 java 进程，不影响机器上其他 Java 程序
# （含同名 jar 的其它部署目录）。脚本位于 backend\，jar 在 backend\target\。
param(
  [string]$JarPath = (Join-Path $PSScriptRoot 'target\patient-card-0.0.11-preview.9.jar')
)
$fullJar = [System.IO.Path]::GetFullPath($JarPath)
$normalized = $fullJar -replace '/', '\'
$procs = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
  Where-Object {
    $_.CommandLine -and
    (($_.CommandLine -replace '/', '\').IndexOf($normalized, [System.StringComparison]::OrdinalIgnoreCase) -ge 0)
  }
if ($procs) {
  $procs | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
  Start-Sleep -Seconds 2
  Write-Output ("stopped: " + (($procs | Select-Object -ExpandProperty ProcessId) -join ','))
} else {
  Write-Output 'no patient-card process running'
}
