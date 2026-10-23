#Requires -Version 5.1
<#
.SYNOPSIS
    准备一份可离线使用的依赖包（Maven 仓库 + npm 缓存 + Node 安装包 + 文档 + 清单）。

.DESCRIPTION
    默认输出到仓库根目录的 offline/：
        offline/
          m2/          本工程构建所需的完整 Maven 本地仓库（含插件与测试依赖）
          npm-cache/   dbdesk 前端依赖的 npm 缓存（供 npm ci --offline 使用）
          node/        Node 安装包（Windows x64 zip；可用 -NodeUrl 换成内网镜像）
          docs/        离线环境说明（dbdesk-docs/offline-dev-environment.md）
          MANIFEST.txt 版本、生成时间、各目录大小、恢复步骤

    典型用法（在仓库根目录）：
        mvn -Poffline-bundle validate
        mvn -Poffline-bundle validate -Doffline.dir=D:\slackerdb-offline

    注意：本脚本会再跑一遍 Maven 构建（写进 offline/m2），**不要在默认构建里执行**。
    重复执行会复用已有的 m2/npm-cache，只补齐缺失内容；需要从零开始加 -Clean。

.PARAMETER OutputDir
    输出目录，默认 <仓库根>/offline。

.PARAMETER NodeVersion
    Node 版本（只影响下载的文件名），默认 24.19.0。

.PARAMETER NodeUrl
    Node 安装包完整 URL（内网镜像时使用）。默认取 nodejs.org 的 win-x64 zip。

.PARAMETER SkipBuild
    跳过 Maven 构建（只整理目录/文档/Node）。

.PARAMETER SkipNpm
    跳过 npm ci（不预热 npm 缓存）。

.PARAMETER SkipNode
    跳过 Node 安装包下载。

.PARAMETER Clean
    先删除输出目录再重新生成。

.PARAMETER Zip
    额外打一个 zip（输出目录同级，slackerdb-offline-<version>.zip）。
#>
[CmdletBinding()]
param(
    [string]$OutputDir,
    [string]$NodeVersion = '24.22.1',
    [string]$NodeUrl,
    [switch]$SkipBuild,
    [switch]$SkipNpm,
    [switch]$SkipNode,
    [switch]$Clean,
    [switch]$Zip
)

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if ([string]::IsNullOrWhiteSpace($OutputDir)) {
    $OutputDir = Join-Path $repoRoot 'offline'
}
$OutputDir = [System.IO.Path]::GetFullPath($OutputDir)

$m2Dir     = Join-Path $OutputDir 'm2'
$npmCache  = Join-Path $OutputDir 'npm-cache'
$nodeDir   = Join-Path $OutputDir 'node'
$docsDir   = Join-Path $OutputDir 'docs'
$isWindows = ($env:OS -eq 'Windows_NT')

function Write-Step([string]$Message) {
    Write-Host ''
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Resolve-CommandPath([string]$Name) {
    $command = Get-Command $Name -ErrorAction SilentlyContinue
    if (-not $command) {
        throw "找不到命令 [$Name]。请先安装并加入 PATH。"
    }
    return $command.Source
}

function Get-DirectorySizeMb([string]$Path) {
    if (-not (Test-Path $Path)) { return 0 }
    $sum = (Get-ChildItem $Path -Recurse -File -ErrorAction SilentlyContinue |
            Measure-Object -Property Length -Sum).Sum
    if (-not $sum) { return 0 }
    return [math]::Round($sum / 1MB, 1)
}

# 原生程序（mvn/npm/java）会往 stderr 写进度与警告；PowerShell 5.1 在
# $ErrorActionPreference='Stop' 下会把 stderr 当成终止错误，所以这里局部降级，
# 成败一律以退出码判断。
function Invoke-NativeCommand([string]$Exe, [string[]]$Arguments) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        # Out-Host：子进程输出直接上屏，但**不进入函数返回值**。
        # 否则 `$exitCode = Invoke-NativeCommand ...` 会拿到"输出行 + 退出码"的数组。
        & $Exe @Arguments | Out-Host
        return $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
}

# 捕获原生程序的输出（例如 `java -version` 把版本行写到 stderr）。
function Get-NativeOutput([string]$Exe, [string[]]$Arguments) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        return ((& $Exe @Arguments 2>&1 | Out-String).Trim())
    } finally {
        $ErrorActionPreference = $previous
    }
}

# ------------------------------------------------------------------ 0. 前置检查
Write-Step '检查工具链'
$java = Resolve-CommandPath 'java'
$mvn  = Resolve-CommandPath 'mvn'
$node = $null
$npm  = $null
try {
    $node = Resolve-CommandPath 'node'
    $npm  = Resolve-CommandPath $(if ($isWindows) { 'npm.cmd' } else { 'npm' })
} catch {
    if (-not $SkipBuild -or -not $SkipNpm) {
        throw "构建控制台需要 Node/npm：$($_.Exception.Message)"
    }
}

[xml]$pomXml = Get-Content (Join-Path $repoRoot 'pom.xml') -Raw
$projectVersion = $pomXml.project.version
if ([string]::IsNullOrWhiteSpace($projectVersion)) { $projectVersion = 'unknown' }

Write-Host ("  仓库版本: {0}" -f $projectVersion)
Write-Host ("  输出目录: {0}" -f $OutputDir)
Write-Host ("  Maven   : {0}" -f $mvn)
if ($node) { Write-Host ("  Node    : {0} ({1})" -f $node, (Get-NativeOutput $node @('-v'))) }

# ------------------------------------------------------------------ 1. 目录
if ($Clean -and (Test-Path $OutputDir)) {
    Write-Step "清理输出目录 $OutputDir"
    Remove-Item -Path $OutputDir -Recurse -Force
}
foreach ($dir in @($OutputDir, $nodeDir, $docsDir)) {
    if (-not (Test-Path $dir)) {
        New-Item -ItemType Directory -Path $dir -Force | Out-Null
    }
}
# 只在真要写入时才建目录：交付目录可能"只留 zip"（m2/、npm-cache/ 已删），
# 无脑 New-Item 会造出空目录，让 MANIFEST 误报"已解包"。
if (-not $SkipNpm -and -not (Test-Path $npmCache)) {
    New-Item -ItemType Directory -Path $npmCache -Force | Out-Null
}
if (-not $SkipBuild -and -not (Test-Path $m2Dir)) {
    New-Item -ItemType Directory -Path $m2Dir -Force | Out-Null
}

# npm 缓存固定指向包内目录：npm ci 与后面的 Vaadin 构建都复用它
$env:NPM_CONFIG_CACHE = $npmCache

# ------------------------------------------------------------------ 2. npm 依赖
if (-not $SkipNpm) {
    $dbdeskDir = Join-Path $repoRoot 'dbdesk'
    $lockFile  = Join-Path $dbdeskDir 'package-lock.json'
    if (-not (Test-Path $lockFile)) {
        throw "缺少 $lockFile，无法按锁文件预热 npm 缓存。"
    }

    Write-Step "npm ci（缓存写入 $npmCache）"
    Push-Location $dbdeskDir
    try {
        $exitCode = Invoke-NativeCommand $npm @('ci', '--cache', $npmCache, '--ignore-scripts')
        if ($exitCode -ne 0) {
            throw "npm ci 失败（exit $exitCode）。"
        }
    } finally {
        Pop-Location
    }

    # npm ci 只会把 **当前平台** 的原生可选依赖写进缓存（rolldown / lightningcss /
    # typescript 都有平台专属包）。在 Windows 上做包、到 Linux 上离线构建就会缺
    # @rolldown/binding-linux-x64-gnu 之类的 tarball，npm install 直接失败。
    # 这里按 lockfile 把 Linux 的可选包也灌进缓存（Windows 已在上面覆盖）。
    # 本项目只支持 Windows / Linux；macOS 不处理。
    if ($node) {
        Write-Step '补齐 Linux 原生可选依赖（rolldown/lightningcss/typescript）'
        $platformScript = @'
const lock = require('./dbdesk/package-lock.json');
const out = [];
for (const [key, value] of Object.entries(lock.packages || {})) {
  if (!key.startsWith('node_modules/')) continue;
  const os = value.os || [];
  if (os.includes('linux')) out.push({ name: key.slice('node_modules/'.length), version: value.version });
}
process.stdout.write(JSON.stringify(out));
'@
        Push-Location $repoRoot
        try {
            $platformJson = & $node '-e' $platformScript 2>$null
            $platformPackages = $platformJson | ConvertFrom-Json
            foreach ($package in $platformPackages) {
                $spec = '{0}@{1}' -f $package.name, $package.version
                $cacheExit = Invoke-NativeCommand $npm @('cache', 'add', $spec, '--cache', $npmCache, '--ignore-scripts')
                if ($cacheExit -ne 0) {
                    Write-Host ("  [警告] 缓存 {0} 失败（离线机 Linux 构建可能缺这个包）" -f $spec) -ForegroundColor Yellow
                }
            }
            Write-Host ("  已处理 {0} 个 Linux 可选包" -f @($platformPackages).Count)
        } finally {
            Pop-Location
        }
    }
}

# ------------------------------------------------------------------ 3. Maven 仓库
if (-not $SkipBuild) {
    if (-not $node) {
        throw '构建 dbdesk 需要 Node（并且要在 PATH 里），否则 Vaadin 会尝试联网下载自己的 Node。'
    }

    Write-Step "Maven 全量构建（依赖写入 $m2Dir）"
    # 用 package 而不是 install：离线包只需要"第三方依赖 + 插件"，
    # install 会把本工程的 standalone fat jar（dbserver 一个就 100+ MB）也塞进 m2，白白撑大离线包。
    $mvnArgs = @(
        "-Dmaven.repo.local=$m2Dir",
        '-Pdbdesk',
        '-DskipTests',
        '-Dassembly.skipAssembly=true',
        '-Dasciidoctor.skip=true',
        'package'
    )
    Push-Location $repoRoot
    try {
        $exitCode = Invoke-NativeCommand $mvn $mvnArgs
        if ($exitCode -ne 0) {
            throw "Maven 构建失败（exit $exitCode）。"
        }
    } finally {
        Pop-Location
    }

    # 一次 package 只会解析"本次构建实际用到的"插件；再跑一遍 go-offline，把测试/运行期
    # 可能用到的依赖补齐（离线机上 `mvn test` 需要它们）。
    Write-Step "补齐依赖（dependency:go-offline）"
    Push-Location $repoRoot
    try {
        $exitCode = Invoke-NativeCommand $mvn @("-Dmaven.repo.local=$m2Dir", '-Pdbdesk', 'dependency:go-offline', '-Dasciidoctor.skip=true')
        if ($exitCode -ne 0) {
            Write-Host '  dependency:go-offline 失败（部分插件可能缺失），继续生成包。' -ForegroundColor Yellow
        }
    } finally {
        Pop-Location
    }
}

# ------------------------------------------------------------------ 3b. surefire provider
# surefire 的测试 provider（JUnit 5 用 surefire-junit-platform）是 **运行时按测试框架动态解析** 的：
# `package -DskipTests` 与 `dependency:go-offline` 都不会把它拉下来。
# 离线机上跑 `mvn test` 会直接报
#   surefire-junit-platform ... has not been downloaded from it before
# 所以这里按根 pom 里钉住的 surefire 版本单独补一次。
# 只在真正构建（或复用已解包的 m2）时执行；zip-only 的交付目录不需要再动网络。
if (-not $SkipBuild -and (Test-Path $m2Dir)) {
    $pomText = Get-Content (Join-Path $repoRoot 'pom.xml') -Raw
    $surefireVersion = if ($pomText -match '<artifactId>maven-surefire-plugin</artifactId>\s*<version>([^<]+)</version>') {
        $matches[1].Trim()
    } else { '3.5.5' }

    Write-Step "补齐 surefire provider（surefire-junit-platform:$surefireVersion）"
    Push-Location $repoRoot
    try {
        $exitCode = Invoke-NativeCommand $mvn @(
            "-Dmaven.repo.local=$m2Dir",
            'dependency:get',
            "-Dartifact=org.apache.maven.surefire:surefire-junit-platform:$surefireVersion"
        )
        if ($exitCode -ne 0) {
            Write-Host '  [警告] 未能补齐 surefire provider；离线机跑 `mvn test` 可能失败。' -ForegroundColor Yellow
        }
    } finally {
        Pop-Location
    }
}

# ------------------------------------------------------------------ 4. Node 安装包
if (-not $SkipNode) {
    if (-not $isWindows) {
        Write-Host '  非 Windows：跳过 Node 安装包下载（请手工把对应平台的包放进 node/）。' -ForegroundColor Yellow
    } else {
        $nodeZip = Join-Path $nodeDir ("node-v{0}-win-x64.zip" -f $NodeVersion)
        if (Test-Path $nodeZip) {
            Write-Host ("  Node 安装包已存在，跳过下载: {0}" -f $nodeZip)
        } else {
            $url = $NodeUrl
            if ([string]::IsNullOrWhiteSpace($url)) {
                $url = "https://nodejs.org/dist/v$NodeVersion/node-v$NodeVersion-win-x64.zip"
            }
            Write-Step "下载 Node 安装包: $url"
            $client = New-Object System.Net.WebClient
            try {
                $client.DownloadFile($url, $nodeZip)
            } finally {
                $client.Dispose()
            }
        }
    }
}

# ------------------------------------------------------------------ 5. 文档与自检脚本
$docSource = Join-Path $repoRoot 'dbdesk-docs\offline-dev-environment.md'
if (Test-Path $docSource) {
    Copy-Item $docSource (Join-Path $docsDir 'offline-dev-environment.md') -Force
}
# 自检脚本与浏览器准备脚本跟包走：离线机器上不用回仓库就能验证/补齐 UI 测试前置条件
foreach ($checkScript in @('check-playwright.ps1', 'check-playwright.sh', 'fetch-playwright-browsers.ps1')) {
    $checkSource = Join-Path $PSScriptRoot $checkScript
    if (Test-Path $checkSource) {
        Copy-Item $checkSource (Join-Path $OutputDir $checkScript) -Force
    }
}

# ------------------------------------------------------------------ 6. 清单
Write-Step '生成 MANIFEST.txt'
$javaRaw = Get-NativeOutput $java @('-version')
$javaVersion = if ($javaRaw -match 'version "([^"]+)"') { $matches[1] } else { $javaRaw.Split("`n")[0].Trim() }
$mvnVersion  = (Get-NativeOutput $mvn @('-v')).Split("`n")[0].Trim()
$nodeVersion = if ($node) { Get-NativeOutput $node @('-v') } else { '(未安装)' }
$createdAt   = Get-Date -Format 'yyyy-MM-dd HH:mm:ss'

# 离线机实际安装的 Node 由 node/ 里的安装包决定（可能与生成机器的 Node 不同）。
$nodePackage = Get-ChildItem $nodeDir -File -Filter 'node-v*-win-x64.zip' -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1
$nodePackageLine = if ($nodePackage) { $nodePackage.Name } else { '（未放入）' }

# zip 路径与"交付形态"判断（目录已删、只留 zip 时要如实标注）
$distDir = Join-Path $OutputDir 'dist'
$m2ZipName = "slackerdb-{0}-m2.zip" -f $projectVersion
$npmZipName = "slackerdb-{0}-npm-cache.zip" -f $projectVersion
$m2Zip = Join-Path $distDir $m2ZipName
$npmZip = Join-Path $distDir $npmZipName

$m2DirSize = Get-DirectorySizeMb $m2Dir
$npmDirSize = Get-DirectorySizeMb $npmCache
$m2ZipSize = if (Test-Path $m2Zip) { [math]::Round((Get-Item $m2Zip).Length / 1MB, 1) } else { 0 }
$npmZipSize = if (Test-Path $npmZip) { [math]::Round((Get-Item $npmZip).Length / 1MB, 1) } else { 0 }
# 目录存在但为空（例如 Maven 在 --offline 失败时建出的空 m2/）不能算"已解包"，
# 否则 MANIFEST 会写"已解包（0 MB）"，误导离线使用。
$m2FileCount = if (Test-Path $m2Dir) { (Get-ChildItem $m2Dir -Recurse -File -ErrorAction SilentlyContinue | Measure-Object).Count } else { 0 }
$npmFileCount = if (Test-Path $npmCache) { (Get-ChildItem $npmCache -Recurse -File -ErrorAction SilentlyContinue | Measure-Object).Count } else { 0 }
$hasM2Dir = $m2FileCount -gt 0
$hasNpmDir = $npmFileCount -gt 0
$m2ZipOnly = (-not $hasM2Dir) -and ($m2ZipSize -gt 0)

# 同目录下可能已经放了 JDK/Maven/Node/Git 安装包（手工准备的离线工具链），一并列出。
$toolchainPackages = Get-ChildItem $OutputDir -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^(jdk|apache-maven|PortableGit)' } |
    Sort-Object Name
$toolchainLine = if ($toolchainPackages) {
    ($toolchainPackages | ForEach-Object {
        if ($_.PSIsContainer) { '  - ' + $_.Name + '\（目录）' } else { '  - ' + $_.Name }
    }) -join "`r`n"
} else { '  （无）' }

# UI 测试（Playwright）：driver-bundle 里带各平台 Node，所以离线机不需要 Node；
# 需要的是 m2 里的构件 + 一个 Chromium 内核浏览器（默认系统 Edge）。
$playwrightJar = Get-ChildItem (Join-Path $m2Dir 'com\microsoft\playwright\playwright') `
        -Recurse -File -Filter 'playwright-*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch '(sources|javadoc)' } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
$driverJar = Get-ChildItem (Join-Path $m2Dir 'com\microsoft\playwright\driver-bundle') `
        -Recurse -File -Filter 'driver-bundle-*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch '(sources|javadoc)' } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
$browserPath = $null
foreach ($candidate in @(
        'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe',
        'C:\Program Files\Microsoft\Edge\Application\msedge.exe')) {
    if (Test-Path $candidate) { $browserPath = $candidate; break }
}
$playwrightLine = if ($playwrightJar) { $playwrightJar.Name }
    elseif ($m2ZipOnly) { "在 dist\$m2ZipName 内（未解包）" }
    else { '未找到（UI 测试不可用）' }
$driverLine = if ($driverJar) {
    '{0}（{1} MB，内含各平台 Node）' -f $driverJar.Name, [math]::Round($driverJar.Length / 1MB, 1)
} elseif ($m2ZipOnly) { "在 dist\$m2ZipName 内（未解包；解包后约 205 MB）" }
else { '未找到（UI 测试不可用）' }
$browserLine = if ($browserPath) {
    '{0}（{1}）' -f $browserPath, (Get-Item $browserPath).VersionInfo.ProductVersion
} else { "未找到（用 -Ddbdesk.ui.edge=... 指定 Chrome/Edge）" }
if (-not $driverJar -and -not $m2ZipOnly) {
    Write-Host '  [警告] m2 里没有 playwright driver-bundle，离线机上 UI 测试会失败。' -ForegroundColor Yellow
}

# 浏览器二进制（browsers/，由 fetch-playwright-browsers.ps1 准备；Windows 也可用系统 Edge）
$browserZips = Get-ChildItem (Join-Path $OutputDir 'browsers') -File -Filter '*.zip' -ErrorAction SilentlyContinue |
    Sort-Object Name
$browserZipsLine = if ($browserZips) {
    ($browserZips | ForEach-Object { '  - {0}（{1} MB）' -f $_.Name, [math]::Round($_.Length / 1MB, 1) }) -join "`r`n"
} else {
    '  （无；Windows 用系统 Edge；Linux 可用 fetch-playwright-browsers.ps1 准备）'
}

# dist/ 里的分发件（m2、npm-cache、源码 zip、部署 zip、git bundle）逐个列出来
$distFiles = Get-ChildItem $distDir -File -ErrorAction SilentlyContinue | Sort-Object Name
$distFilesLine = if ($distFiles) {
    ($distFiles | ForEach-Object { '  - {0}（{1} MB）' -f $_.Name, [math]::Round($_.Length / 1MB, 1) }) -join "`r`n"
} else { '  （无）' }

$m2ContentLine = if ($hasM2Dir) { "m2/         已解包（$m2DirSize MB）" }
    elseif ($m2ZipSize -gt 0) { "dist\$m2ZipName（$m2ZipSize MB，未解包）" }
    else { 'm2 缺失' }
$npmContentLine = if ($hasNpmDir) { "npm-cache/  已解包（$npmDirSize MB）" }
    elseif ($npmZipSize -gt 0) { "dist\$npmZipName（$npmZipSize MB，未解包）" }
    else { 'npm-cache 缺失' }

$m2Usage = if ($hasM2Dir) {
    '     mvn -o -Dmaven.repo.local=<本目录>\m2 -DskipTests package'
} else {
    "     1) Expand-Archive dist\$m2ZipName -DestinationPath <目标>\m2`r`n" +
    '     2) mvn -o -Dmaven.repo.local=<目标>\m2 -DskipTests package'
}
$npmUsage = if ($hasNpmDir) {
    "     `$env:NPM_CONFIG_CACHE = `"<本目录>\npm-cache`"`r`n" +
    "     `$env:NPM_CONFIG_OFFLINE = `"true`"`r`n" +
    '     mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package'
} else {
    "     1) Expand-Archive dist\$npmZipName -DestinationPath <目标>\npm-cache`r`n" +
    "     2) `$env:NPM_CONFIG_CACHE = `"<目标>\npm-cache`"`r`n" +
    "        `$env:NPM_CONFIG_OFFLINE = `"true`"`r`n" +
    '     3) mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package'
}

$manifest = @"
SlackerDB 离线依赖包
====================

工程版本 : $projectVersion
生成时间 : $createdAt
生成机器 : $env:COMPUTERNAME

工具链（生成机器）
------------------
Java  : $javaVersion
Maven : $mvnVersion
Node  : $nodeVersion

内容
----
$m2ContentLine
$npmContentLine
node/       $nodePackageLine（离线机安装后加入 PATH）
$(if ($browserZips) { 'browsers/   Chrome for Testing（win64/linux64/linux-arm64；未解包）' } else { 'browsers/   （未准备；Windows 用系统 Edge）' })
docs/       离线环境说明
dist/       分发包（m2/npm-cache/源码/部署/git bundle）
check-playwright.ps1 / .sh   UI 测试前置条件自检
fetch-playwright-browsers.ps1   重新准备浏览器（需联网）

离线工具链安装包（根目录，若已放入）
------------------------------------
$toolchainLine

dist/ 内容
----------
$distFilesLine

UI 测试（Playwright）
--------------------
playwright    : $playwrightLine
driver-bundle : $driverLine
浏览器        : $browserLine
说明          : driver-bundle 内含各平台 Node，**不需要系统 Node**；运行 UI 用例前
                建议设置 PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1（测试代码里也会设），
                否则 Playwright 会去 cdn.playwright.dev 下载约 180 MB 的浏览器。
                自检：powershell -File check-playwright.ps1（或 ./check-playwright.sh）

浏览器二进制（browsers/，Windows 可用系统 Edge，Linux 建议用这里的）
-------------------------------------------------------------------
$browserZipsLine
解包命令与 -Ddbdesk.ui.edge 用法见 browsers/README.txt。

大小
----
m2        : $(if ($hasM2Dir) { "$m2DirSize MB（目录）" } else { "未解包；zip $m2ZipSize MB" })
npm-cache : $(if ($hasNpmDir) { "$npmDirSize MB（目录）" } else { "未解包；zip $npmZipSize MB" })
node      : $((Get-DirectorySizeMb $nodeDir)) MB
browsers  : $((Get-DirectorySizeMb (Join-Path $OutputDir 'browsers'))) MB

在离线机器上使用
----------------
1) 安装 JDK 21、Maven 3.9+，并把 Node（node/ 目录里的安装包）装好、加入 PATH。
2) Maven 仓库（本项目按真实构建抓取，含插件、测试依赖与 surefire provider）：
$m2Usage
3) 前端依赖缓存（无 Nexus 时）：
$npmUsage
4) UI 测试（可选）：
     java -jar dbdesk\target\slackerdb-dbdesk-0.2.2.jar
     mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/"
   浏览器不是默认路径时追加 "-Ddbdesk.ui.edge=<Chrome/Edge 路径>"。
5) 有 Nexus 时，把 registry / mirror 指向 Nexus（见 docs/offline-dev-environment.md），
   不需要 npm-cache。
"@
Set-Content -Path (Join-Path $OutputDir 'MANIFEST.txt') -Value $manifest -Encoding UTF8

# ------------------------------------------------------------------ 7. 可选打包
# 不是把 offline/ 整个打成一个 zip，而是按用途分成两个包：
#   slackerdb-<version>-m2.zip          Maven 本地仓库（给 -Dmaven.repo.local=... 用）
#   slackerdb-<version>-npm-cache.zip   npm 缓存（给 NPM_CONFIG_CACHE + --offline 用）
# 解包/使用/上传见 dbdesk-docs/offline-dev-environment.md。
if ($Zip) {
    New-Item -ItemType Directory -Path $distDir -Force | Out-Null

    Write-Step "打包 Maven 仓库 -> $m2Zip"
    & (Join-Path $PSScriptRoot 'pack-maven-repo.ps1') -Source $m2Dir -Output $m2Zip -Force

    if ((Get-ChildItem $npmCache -Recurse -File -ErrorAction SilentlyContinue | Measure-Object).Count -gt 0) {
        Write-Step "打包 npm 缓存 -> $npmZip"
        & (Join-Path $PSScriptRoot 'pack-npm-repo.ps1') -Source $npmCache -Output $npmZip -Force
    } else {
        Write-Host '  npm 缓存为空（可能用了 -SkipNpm），跳过 npm 包。' -ForegroundColor Yellow
    }
}

# ------------------------------------------------------------------ 8. 汇总
Write-Step '完成'
Write-Host ("  输出目录 : {0}" -f $OutputDir)
Write-Host ("  m2       : {0}" -f $(if ($hasM2Dir) { "$m2DirSize MB（目录）" } else { "未解包（zip $m2ZipSize MB）" }))
Write-Host ("  npm-cache: {0}" -f $(if ($hasNpmDir) { "$npmDirSize MB（目录）" } else { "未解包（zip $npmZipSize MB）" }))
Write-Host ("  node     : {0} MB" -f (Get-DirectorySizeMb $nodeDir))
if (Test-Path $m2Zip) { Write-Host ("  m2 zip   : {0} ({1} MB)" -f $m2Zip, $m2ZipSize) }
if (Test-Path $npmZip) { Write-Host ("  npm zip  : {0} ({1} MB)" -f $npmZip, $npmZipSize) }
