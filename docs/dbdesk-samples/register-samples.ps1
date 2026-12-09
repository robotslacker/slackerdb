# 把 services\*.json 注册到 dbserver 的数据服务（D2 样例仪表板用）。
# 用法：powershell -ExecutionPolicy Bypass -File register-samples.ps1 http://127.0.0.1:8080
param([string]$Base = "http://127.0.0.1:8080")
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
Get-ChildItem (Join-Path $dir "services") -Filter *.json | ForEach-Object {
    $name = $_.BaseName
    $un = @{ serviceName = $name; serviceVersion = "1.0"; serviceType = "GET" } | ConvertTo-Json -Compress
    try { Invoke-RestMethod -Method Post -Uri "$Base/api/unRegisterService" -ContentType "application/json" -Body $un | Out-Null } catch { }
    $body = [System.IO.File]::ReadAllText($_.FullName, [System.Text.Encoding]::UTF8)
    $result = Invoke-RestMethod -Method Post -Uri "$Base/api/registerService" -ContentType "application/json; charset=utf-8" `
        -Body ([System.Text.Encoding]::UTF8.GetBytes($body))
    Write-Output ("{0}: retCode={1} {2}" -f $name, $result.retCode, $result.retMsg)
}
