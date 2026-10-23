#Requires -Version 5.1
<#
.SYNOPSIS
    把 Maven 本地仓库目录打包成 zip（Windows）。

.DESCRIPTION
    Maven 本身没有"导出整个本地仓库"的能力（deploy 是上传单个构件、install 是写本地仓库），
    所以离线包用本脚本打包。默认打包 offline/m2（prepare-offline-bundle.ps1 的产物），
    输出到 offline/dist/slackerdb-<version>-m2.zip。

    解包（Windows PowerShell）：
        Expand-Archive .\slackerdb-0.2.2-m2.zip -DestinationPath D:\offline\m2
    解包（Linux/macOS）：
        unzip slackerdb-0.2.2-m2.zip -d /opt/offline/m2
    使用：
        mvn -o -Dmaven.repo.local=D:\offline\m2 -DskipTests package

.PARAMETER Source
    要打包的目录，默认 <仓库根>/offline/m2。

.PARAMETER Output
    输出 zip 路径，默认 <仓库根>/offline/dist/slackerdb-<version>-m2.zip。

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

if ([string]::IsNullOrWhiteSpace($Source)) { $Source = Join-Path $repoRoot 'offline\m2' }
$Source = [System.IO.Path]::GetFullPath($Source)
if ([string]::IsNullOrWhiteSpace($Output)) {
    $Output = Join-Path $repoRoot ("offline\dist\slackerdb-{0}-m2.zip" -f $version)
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

Write-Host "打包 Maven 仓库: $Source"
Write-Host "            -> $Output"
$stopwatch = [System.Diagnostics.Stopwatch]::StartNew()

# jar 创建的是标准 zip（支持 Zip64），且不依赖 zip/7z；--no-manifest 避免多出 META-INF。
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
