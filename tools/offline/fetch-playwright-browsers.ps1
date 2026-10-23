#Requires -Version 5.1
<#
.SYNOPSIS
    把 Playwright 使用的 Chrome for Testing 下载到离线包的 browsers/（Windows x64 / Linux x64 / Linux arm64）。

.DESCRIPTION
    先澄清一个常见误解：Playwright Java 的 driver-bundle **只带 Node 驱动，不带浏览器**。
    本仓库的 UI 测试默认用系统 Edge，并设置 PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1，
    所以默认**不会**下载任何浏览器（本机 %LOCALAPPDATA%\ms-playwright 是空的）。
    没有 Edge 的机器（尤其 Linux x64/arm64）需要自己准备一个 Chromium 内核浏览器，
    并通过 -Ddbdesk.ui.edge=<可执行文件> 告诉测试。

    本脚本从 Playwright CDN 显式下载 Chrome for Testing / Chromium：
      * win64       : Chrome for Testing（chrome-win64.zip）
      * linux64     : Chrome for Testing（chrome-linux64.zip）
      * linux-arm64 : Playwright chromium（chromium-linux-arm64.zip）
    版本号从 driver-bundle 里的 browsers.json 读取（与 Playwright 1.59 匹配），
    所以产物和测试驱动是同一代，不会出现"浏览器协议不匹配"。

    下载后**只保留 zip**（与 m2/npm-cache 的交付形态一致），解包命令写在 browsers/README.txt。

    用法（仓库根）：
        powershell -NoProfile -ExecutionPolicy Bypass -File tools\offline\fetch-playwright-browsers.ps1
    离线包根目录（脚本随包拷贝时）：
        powershell -NoProfile -ExecutionPolicy Bypass -File .\fetch-playwright-browsers.ps1

.PARAMETER OutputDir
    输出目录，默认 <离线包根>/browsers。

.PARAMETER M2
    Maven 仓库目录（用来读 driver-bundle 里的 browsers.json），默认自动识别；
    zip-only 交付（只有 dist/*-m2.zip）时会自动从 zip 里取。

.PARAMETER Platforms
    默认 win64, linux64, linux-arm64。

.PARAMETER Force
    已存在的 zip 也重新下载。

.PARAMETER Mirror
    下载源：official（Playwright 官方 CDN）或 npmmirror（国内镜像，通常快 5 倍）。
#>
[CmdletBinding()]
param(
    [string]$OutputDir,
    [string]$M2,
    [string[]]$Platforms = @('win64', 'linux64', 'linux-arm64'),
    [string]$BrowserVersion,
    [string]$ChromiumRevision,
    [ValidateSet('official', 'npmmirror')]
    [string]$Mirror = 'official',
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

# 与 check-playwright 相同的"包根目录"识别：m2/dist/MANIFEST 任一存在即视为离线包根。
if ((Test-Path (Join-Path $PSScriptRoot 'm2')) -or
        (Test-Path (Join-Path $PSScriptRoot 'dist')) -or
        (Test-Path (Join-Path $PSScriptRoot 'MANIFEST.txt'))) {
    $bundleRoot = $PSScriptRoot
} else {
    $bundleRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\offline'))
}
if ([string]::IsNullOrWhiteSpace($OutputDir)) { $OutputDir = Join-Path $bundleRoot 'browsers' }
$OutputDir = [System.IO.Path]::GetFullPath($OutputDir)
if ([string]::IsNullOrWhiteSpace($M2)) {
    $M2 = if (Test-Path (Join-Path $bundleRoot 'm2')) { Join-Path $bundleRoot 'm2' } else { $M2 }
}

function Write-Step([string]$Message) {
    Write-Host ''
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Read-EntryText($ZipArchive, [string]$EntryName) {
    $entry = $ZipArchive.GetEntry($EntryName)
    if (-not $entry) {
        $entry = $ZipArchive.Entries |
            Where-Object { $_.FullName -like "*/package/$EntryName" -or $_.FullName -like "*/$EntryName" } |
            Select-Object -First 1
    }
    if (-not $entry) { return $null }
    $reader = New-Object System.IO.StreamReader($entry.Open())
    try { return $reader.ReadToEnd() } finally { $reader.Dispose() }
}

# 从 driver-bundle 里读 browsers.json，拿到 chromium 的 browserVersion / revision。
function Get-ChromiumVersions {
    param([string]$M2Dir)

    $driverJar = $null
    if ($M2Dir -and (Test-Path $M2Dir)) {
        $driverJar = Get-ChildItem (Join-Path $M2Dir 'com\microsoft\playwright\driver-bundle') `
                -Recurse -File -Filter 'driver-bundle-*.jar' -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending | Select-Object -First 1
    }

    if ($driverJar) {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($driverJar.FullName)
        try { return (Read-EntryText $zip 'browsers.json') } finally { $zip.Dispose() }
    }

    # zip-only 交付：从 dist/*-m2.zip 里取 driver-bundle（解到临时文件，读完即删）。
    $m2Zip = Get-ChildItem (Join-Path $bundleRoot 'dist') -File -Filter '*-m2.zip' -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if (-not $m2Zip) { return $null }

    $outer = [System.IO.Compression.ZipFile]::OpenRead($m2Zip.FullName)
    $tempJar = Join-Path ([System.IO.Path]::GetTempPath()) ("driver-bundle-{0}.jar" -f [guid]::NewGuid())
    try {
        $entry = $outer.Entries |
            Where-Object { $_.FullName -like 'com/microsoft/playwright/driver-bundle/*/driver-bundle-*.jar' } |
            Select-Object -First 1
        if (-not $entry) { return $null }
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $tempJar, $true)
    } finally {
        $outer.Dispose()
    }

    try {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($tempJar)
        try { return (Read-EntryText $zip 'browsers.json') } finally { $zip.Dispose() }
    } finally {
        Remove-Item $tempJar -Force -ErrorAction SilentlyContinue
    }
}

# ------------------------------------------------------------------ 版本
if (-not $BrowserVersion -or -not $ChromiumRevision) {
    $raw = Get-ChromiumVersions -M2Dir $M2
    if (-not $raw) {
        throw '读不到 driver-bundle 里的 browsers.json；请用 -BrowserVersion/-ChromiumRevision 显式指定。'
    }
    $json = $raw | ConvertFrom-Json
    $chromium = $json.browsers | Where-Object { $_.name -eq 'chromium' } | Select-Object -First 1
    if (-not $chromium) { throw 'browsers.json 里没有 chromium 条目。' }
    if (-not $BrowserVersion) { $BrowserVersion = $chromium.browserVersion }
    if (-not $ChromiumRevision) { $ChromiumRevision = $chromium.revision }
}

Write-Step 'Playwright 浏览器版本'
Write-Host ("  Chrome for Testing: {0}（chromium revision {1}）" -f $BrowserVersion, $ChromiumRevision)

# Playwright 1.59 的下载规则（取自 driver 的 registry/index.js）：
#   x64（win/linux）→ Chrome for Testing：<cftBase>/<browserVersion>/<platform>/<file>.zip
#   linux-arm64    → chromium 构建：<chromiumBase>/<revision>/chromium-linux-arm64.zip
# npmmirror 的目录结构与官方不同（chrome-for-testing/、playwright/builds/chromium/），
# 国内网络实测快 5 倍左右。
$cftBase = if ($Mirror -eq 'npmmirror') {
    'https://registry.npmmirror.com/-/binary/chrome-for-testing'
} else {
    'https://cdn.playwright.dev/builds/cft'
}
$chromiumBase = if ($Mirror -eq 'npmmirror') {
    'https://registry.npmmirror.com/-/binary/playwright/builds/chromium'
} else {
    'https://cdn.playwright.dev/builds/chromium'
}

$targets = @{
    'win64'       = @{ url = "$cftBase/$BrowserVersion/win64/chrome-win64.zip"
                       file = 'chrome-win64.zip'; exe = 'chrome-win64\chrome.exe' }
    'linux64'     = @{ url = "$cftBase/$BrowserVersion/linux64/chrome-linux64.zip"
                       file = 'chrome-linux64.zip'; exe = 'chrome-linux64/chrome' }
    'linux-arm64' = @{ url = "$chromiumBase/$ChromiumRevision/chromium-linux-arm64.zip"
                       file = 'chromium-linux-arm64.zip'; exe = 'chrome-linux/chrome' }
}

if (-not (Test-Path $OutputDir)) { New-Item -ItemType Directory -Path $OutputDir -Force | Out-Null }

$curl = Get-Command 'curl.exe' -ErrorAction SilentlyContinue
foreach ($platform in $Platforms) {
    $target = $targets[$platform]
    if (-not $target) { throw "不支持的平台: $platform（可选 win64 / linux64 / linux-arm64）" }
    $path = Join-Path $OutputDir $target.file

    if ((Test-Path $path) -and -not $Force) {
        Write-Host ("  {0}: 已存在 {1}" -f $platform, $target.file)
        continue
    }

    Write-Step ("下载 {0}: {1}" -f $platform, $target.url)
    if ($curl) {
        $previous = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            & $curl.Source '-L' '--fail' '--show-error' '-o' $path $target.url
            $exitCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $previous
        }
        if ($exitCode -ne 0) { throw "下载失败（exit $exitCode）: $($target.url)" }
    } else {
        $client = New-Object System.Net.WebClient
        try { $client.DownloadFile($target.url, $path) } finally { $client.Dispose() }
    }
    Write-Host ("  -> {0}（{1} MB）" -f $path, [math]::Round((Get-Item $path).Length / 1MB, 1))
}

# ------------------------------------------------------------------ 说明
$readme = @"
Playwright 浏览器（Chrome for Testing $BrowserVersion / chromium $ChromiumRevision）
================================================================================

为什么需要：Playwright Java 的 driver-bundle 只带 Node 驱动，**不带浏览器**；
仓库的 UI 测试默认用系统 Edge，并设置 PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1。
没有 Edge 的机器（Linux x64/arm64）需要这里的浏览器，并通过 -Ddbdesk.ui.edge 指定。

解包（zip 与 m2/npm-cache 一致，只保留压缩包）：

  Windows x64:
    Expand-Archive chrome-win64.zip -DestinationPath win64
    可执行文件: win64\chrome-win64\chrome.exe

  Linux x64:
    unzip chrome-linux64.zip -d linux64
    可执行文件: linux64/chrome-linux64/chrome

  Linux arm64:
    unzip chromium-linux-arm64.zip -d linux-arm64
    可执行文件: linux-arm64/chrome-linux/chrome

运行 UI 用例时指定浏览器：

  mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/" ^
      "-Ddbdesk.ui.edge=<可执行文件绝对路径>"

Linux 运行库（Chrome 需要；--with-deps 的等价物）：
  libnss3 libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 libgbm1 libasound2
  libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 libpango-1.0-0 libcairo2
"@
Set-Content -Path (Join-Path $OutputDir 'README.txt') -Value $readme -Encoding UTF8

Write-Step '完成'
Get-ChildItem $OutputDir -File | Sort-Object Name |
    ForEach-Object { Write-Host ("  {0}  {1} MB" -f $_.Name, [math]::Round($_.Length / 1MB, 1)) }
