# Starts 3 demo backends (8081-8083) and the gateway (8080) in the background. Windows PowerShell.
# Usage:  .\scripts\run-local.ps1            (after .\mvnw.cmd clean package)
# Stop:   .\scripts\stop-local.ps1
# Extra gateway settings can be passed as environment variables first, e.g.
#   $env:GATEWAY_LOADBALANCING_ALGORITHM = "LEAST_CONNECTIONS"
$root = Split-Path -Parent $PSScriptRoot
$logs = Join-Path $root "logs"
New-Item -ItemType Directory -Force $logs | Out-Null

foreach ($port in 8081, 8082, 8083) {
    Start-Process java -WindowStyle Hidden `
        -ArgumentList "-Xmx128m", "-jar", "$root\demo-backend\target\demo-backend-0.0.1-SNAPSHOT.jar", "$port" `
        -RedirectStandardOutput "$logs\demo-$port.log" -RedirectStandardError "$logs\demo-$port.err"
}
Start-Process java -WindowStyle Hidden `
    -ArgumentList "-Xmx128m", "-jar", "$root\gateway\target\gateway-0.0.1-SNAPSHOT.jar" `
    -RedirectStandardOutput "$logs\gateway.log" -RedirectStandardError "$logs\gateway.err"

Write-Host "Started. Logs in $logs. Try: curl.exe http://localhost:8080/api/hello"
