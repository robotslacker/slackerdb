#Requires -Version 5.1
<#
.SYNOPSIS
    检查离线环境下 UI 测试（Playwright）的前置条件（Windows）。

.DESCRIPTION
    UI 测试需要三样东西，本脚本逐项检查并给出结论：
      1) Maven 仓库里的 Playwright Java 构件（playwright + driver-bundle）；
         driver-bundle 约 205 MB，内含各平台的 Node 运行时，所以**不需要系统 Node**；
      2) 一个 Chromium 内核浏览器：默认用系统 Edge，可用 -Ddbdesk.ui.edge=... 覆盖；
      3) PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1（测试代码里也会设，这里检查环境里有没有）。
    离线机器不应触发 Playwright 去 cdn.playwright.dev 下载浏览器（约 180 MB）。

    用法（在仓库根）：
        powershell -NoProfile -ExecutionPolicy Bypass -File tools\offline\check-playwright.ps1
    在离线包根目录（脚本随包拷贝）：
        powershell -NoProfile -ExecutionPolicy Bypass -File .\check-playwright.ps1

    退出码：0 = 可以跑 UI 测试；1 = 有缺项（脚本会打印缺什么）。

.PARAMETER M2
    Maven 本地仓库目录，默认自动识别（离线包的 m2/，或仓库的 offline/m2）。

.PARAMETER Edge
    Chromium 内核浏览器路径，默认依次检查 Edge 的 x86/64 安装位置。
#>
[CmdletBinding()]
param(
    [string]$M2,
    [string]$Edge
)

$ErrorActionPreference = 'Stop'

# 兼容两种放置位置：tools/offline/（源码仓库）与离线包根目录（随包拷贝）。
# 离线包可能"只留 zip"（没有 m2/），所以不能只靠 m2/ 判断，dist/ 或 MANIFEST.txt 也算。
if ((Test-Path (Join-Path $PSScriptRoot 'm2')) -or
        (Test-Path (Join-Path $PSScriptRoot 'dist')) -or
        (Test-Path (Join-Path $PSScriptRoot 'MANIFEST.txt'))) {
    $bundleRoot = $PSScriptRoot
} else {
    $bundleRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\offline'))
}
if ([string]::IsNullOrWhiteSpace($M2)) { $M2 = Join-Path $bundleRoot 'm2' }
$M2 = [System.IO.Path]::GetFullPath($M2)

$ok = $true
$problems = New-Object System.Collections.Generic.List[string]

Write-Host '== Playwright 离线自检 ==' -ForegroundColor Cyan
Write-Host ("Maven 仓库: {0}" -f $M2)

# 交付形态可能只保留 zip（例如 D:\1024 删掉了原始 m2/ 目录）：先提示解包，而不是只报"缺 jar"。
# 空目录同样视为未解包（Maven 在 offline 失败时会留下空 m2/）。
$m2FileCount = if (Test-Path $M2) { (Get-ChildItem $M2 -Recurse -File -ErrorAction SilentlyContinue | Measure-Object).Count } else { 0 }
if ($m2FileCount -eq 0) {
    $m2Zip = Get-ChildItem (Join-Path $bundleRoot 'dist') -File -Filter '*-m2.zip' -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($m2Zip) {
        Write-Host ("  [未解包] Maven 仓库 zip：{0}" -f $m2Zip.FullName) -ForegroundColor Yellow
        Write-Host '  先解包再自检：'
        Write-Host ("    Expand-Archive `"{0}`" -DestinationPath <目标>\m2" -f $m2Zip.FullName)
        Write-Host '    powershell -File check-playwright.ps1 -M2 <目标>\m2'
    } else {
        Write-Host ("  [缺失] Maven 仓库不存在：{0}" -f $M2) -ForegroundColor Red
    }
    exit 1
}

# ------------------------------------------------------------------ 1. Maven 构件
$playwrightJar = Get-ChildItem (Join-Path $M2 'com\microsoft\playwright\playwright') `
        -Recurse -File -Filter 'playwright-*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch '(sources|javadoc)' } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
$driverJar = Get-ChildItem (Join-Path $M2 'com\microsoft\playwright\driver-bundle') `
        -Recurse -File -Filter 'driver-bundle-*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch '(sources|javadoc)' } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1

if ($playwrightJar) {
    Write-Host ("  [OK]   playwright      {0} ({1} KB)" -f $playwrightJar.Name, [math]::Round($playwrightJar.Length / 1KB))
} else {
    Write-Host '  [缺失] playwright（com.microsoft.playwright:playwright）' -ForegroundColor Red
    $problems.Add('Maven 仓库缺少 playwright jar')
    $ok = $false
}
if ($driverJar) {
    Write-Host ("  [OK]   driver-bundle   {0} ({1} MB，内含各平台 Node)" -f $driverJar.Name, [math]::Round($driverJar.Length / 1MB, 1))
} else {
    Write-Host '  [缺失] driver-bundle（com.microsoft.playwright:driver-bundle）' -ForegroundColor Red
    $problems.Add('Maven 仓库缺少 driver-bundle jar')
    $ok = $false
}

# ------------------------------------------------------------------ 2. 浏览器
$browser = $null
if (-not [string]::IsNullOrWhiteSpace($Edge)) {
    if (Test-Path $Edge) { $browser = $Edge }
} else {
    foreach ($candidate in @(
            'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe',
            'C:\Program Files\Microsoft\Edge\Application\msedge.exe')) {
        if (Test-Path $candidate) { $browser = $candidate; break }
    }
    if (-not $browser) {
        $command = Get-Command 'msedge.exe' -ErrorAction SilentlyContinue
        if ($command) { $browser = $command.Source }
    }
}
if (-not $browser) {
    # 离线包自带的 Chrome for Testing（browsers/ 解包后）
    $vendored = Get-ChildItem (Join-Path $bundleRoot 'browsers') -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -eq 'chrome.exe' -or $_.Name -eq 'chrome' } |
        Select-Object -First 1
    if ($vendored) { $browser = $vendored.FullName }
}
$browserZips = Get-ChildItem (Join-Path $bundleRoot 'browsers') -File -Filter '*.zip' -ErrorAction SilentlyContinue
if ($browser) {
    $version = (Get-Item $browser).VersionInfo.ProductVersion
    Write-Host ("  [OK]   浏览器         {0}（{1}）" -f $browser, $version)
    if (-not $browser.StartsWith('C:\Program Files (x86)\')) {
        Write-Host '        提示：这不是测试默认寻找的 Edge 路径，运行时用 -Ddbdesk.ui.edge=... 显式指定。' -ForegroundColor Yellow
    }
} elseif ($browserZips) {
    Write-Host ("  [未解包] browsers/: {0}" -f (($browserZips | ForEach-Object { $_.Name }) -join ', ')) -ForegroundColor Yellow
    Write-Host '        先按 browsers/README.txt 解包，再用 -Ddbdesk.ui.edge=<解包后的 chrome> 运行。' -ForegroundColor Yellow
    $problems.Add('browsers/ 里的浏览器尚未解包')
    $ok = $false
} else {
    Write-Host '  [缺失] 浏览器（Edge / Chromium）' -ForegroundColor Red
    Write-Host '        装 Edge，或用 -Ddbdesk.ui.edge=<chrome/msedge 路径> 指定一个 Chromium 内核浏览器。' -ForegroundColor Yellow
    Write-Host '        （离线包可用 fetch-playwright-browsers 脚本准备 Chrome for Testing，见文档 §3.7）' -ForegroundColor Yellow
    $problems.Add('找不到 Chromium 内核浏览器')
    $ok = $false
}

# ------------------------------------------------------------------ 3. 环境变量
$skipDownload = [Environment]::GetEnvironmentVariable('PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD')
if ($skipDownload -eq '1') {
    Write-Host '  [OK]   PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1'
} else {
    Write-Host ('  [提示] PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD={0}（测试代码会自己设；建议在 CI 里也设成 1）' -f `
            $(if ($null -eq $skipDownload) { '<未设置>' } else { $skipDownload })) -ForegroundColor Yellow
}

# ------------------------------------------------------------------ 结论
Write-Host ''
if ($ok) {
    Write-Host '结论：可以运行 UI 测试。' -ForegroundColor Green
    Write-Host '  1) 启动服务端与控制台（Launcher 会一起起）：'
    Write-Host '       java -jar dbdesk\target\slackerdb-dbdesk-0.2.2.jar'
    Write-Host '  2) 跑 UI 用例（默认跳过，必须给 dbdesk.ui.url）：'
    Write-Host '       mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/"'
    if ($browser -and -not $browser.StartsWith('C:\Program Files (x86)\')) {
        Write-Host ('       非默认路径时追加 "-Ddbdesk.ui.edge={0}"' -f $browser)
    }
} else {
    Write-Host '结论：缺少 UI 测试所需内容，见上面的 [缺失] 项。' -ForegroundColor Red
    foreach ($problem in $problems) { Write-Host ("  - {0}" -f $problem) }
    exit 1
}
