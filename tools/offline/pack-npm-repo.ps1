#Requires -Version 5.1
<#
.SYNOPSIS
    把 npm 依赖缓存（离线包里的 npm-cache）打包成 zip（Windows）。

.DESCRIPTION
    离线机器需要的是"npm 能从里面离线安装"的缓存目录（npm ci --offline 使用），
    不是 node_modules：node_modules 与平台/架构绑定，且没有索引，换机器不可靠。
    本脚本默认打包 offline/npm-cache，输出到 offline/dist/slackerdb-<version>-npm-cache.zip。

    解包（Windows PowerShell）：
        Expand-Archive .\slackerdb-0.2.2-npm-cache.zip -DestinationPath D:\offline\npm-cache
    解包（Linux/macOS）：
        unzip slackerdb-0.2.2-npm-cache.zip -d /opt/offline/npm-cache
    使用：
        $env:NPM_CONFIG_CACHE = "D:\offline\npm-cache"
        $env:NPM_CONFIG_OFFLINE = "true"
        mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package

.PARAMETER Source
    要打包的目录，默认 <仓库根>/offline/npm-cache。

.PARAMETER Output
    输出 zip 路径，默认 <仓库根>/offline/dist/slackerdb-<version>-npm-cache.zip。

.PARAMETER Force
    目标 zip 已存在时覆盖。
#>
[CmdletBinding()]
param(
    [string]$Source,
    [string]$Output,
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path

[xml]$pomXml = Get-Content (Join-Path $repoRoot 'pom.xml') -Raw
$version = $pomXml.project.version
if ([string]::IsNullOrWhiteSpace($version)) { $version = 'unknown' }

if ([string]::IsNullOrWhiteSpace($Source)) { $Source = Join-Path $repoRoot 'offline\npm-cache' }
$Source = [System.IO.Path]::GetFullPath($Source)
if ([string]::IsNullOrWhiteSpace($Output)) {
    $Output = Join-Path $repoRoot ("offline\dist\slackerdb-{0}-npm-cache.zip" -f $version)
}
$Output = [System.IO.Path]::GetFullPath($Output)

if (-not (Test-Path $Source)) {
    throw "源目录不存在: $Source（先运行 mvn -Poffline-bundle validate 生成）"
}
$fileCount = (Get-ChildItem $Source -Recurse -File -ErrorAction SilentlyContinue | Measure-Object).Count
if ($fileCount -eq 0) { throw "源目录是空的: $Source" }

if ((Test-Path $Output) -and -not $Force) {
    throw "目标已存在: $Output（加 -Force 覆盖）"
}
$outputDir = Split-Path $Output -Parent
if (-not (Test-Path $outputDir)) {
    New-Item -ItemType Directory -Path $outputDir -Force | Out-Null
}
if (Test-Path $Output) { Remove-Item $Output -Force }

$jar = Get-Command 'jar' -ErrorAction SilentlyContinue
if (-not $jar) { throw '需要 JDK 自带的 jar 命令（把 JDK 21 的 bin 放进 PATH）' }

Write-Host "打包 npm 缓存: $Source"
Write-Host "          -> $Output"
$stopwatch = [System.Diagnostics.Stopwatch]::StartNew()

$previous = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & $jar.Source '--create' '--file' $Output '--no-manifest' '-C' $Source '.'
    $exitCode = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $previous
}
if ($exitCode -ne 0) { throw "jar 打包失败（exit $exitCode）" }
$stopwatch.Stop()

$entries = 0
$previous = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $entries = (& $jar.Source '--list' '--file' $Output | Measure-Object -Line).Lines
} finally {
    $ErrorActionPreference = $previous
}

$sizeMb = [math]::Round((Get-Item $Output).Length / 1MB, 1)
$sha256 = (Get-FileHash $Output -Algorithm SHA256).Hash.ToLower()
Write-Host ("完成: 源文件 {0} 个，zip 条目 {1} 个，{2} MB，用时 {3:N1}s" -f `
        $fileCount, $entries, $sizeMb, $stopwatch.Elapsed.TotalSeconds)
Write-Host "SHA256: $sha256"
