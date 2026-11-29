# Stops the demo backends and the gateway started by run-local.ps1.
# Optional: .\scripts\stop-local.ps1 -Port 8082   stops only the demo backend on that port (to test failover).
param([int]$Port = 0)

$procs = Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" | Where-Object {
    $_.CommandLine -match "demo-backend-.*\.jar" -or $_.CommandLine -match "gateway-.*\.jar"
}
if ($Port -ne 0) {
    $procs = $procs | Where-Object { $_.CommandLine -match ('\.jar"?\s+' + $Port + '\s*$') }
}
foreach ($p in $procs) {
    Write-Host "Stopping PID $($p.ProcessId)"
    Stop-Process -Id $p.ProcessId
}
