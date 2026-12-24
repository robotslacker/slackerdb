<#
.SYNOPSIS
  installer-framework 的 Windows 原生打包脚本（不需要 Git Bash / WSL）：把安装程序、发行物和平台资源打成离线安装包 zip。

.DESCRIPTION
  与 pack.sh 读取同一份 pack.conf，产物相同（windows-x64 的 zip 包）。只支持 --host windows-x64，
  且包里只含 windows-x64 payload：在 NTFS 上打包会丢掉 Linux JDK 的可执行位。需要包含 Linux 平台
  （例如 Windows 上的安装程序安装 Linux 集群）或打 Linux 安装包时，请在 Linux/macOS/WSL 上用 pack.sh。

  标配（内置，不需要也不能配置）：payload 带 jdk/ 和 winsw/，资源目录里必须有
  windows_amd64\jdk\bin\java.exe 和 windows_amd64\winsw\WinSW-x64.exe（附加目录同样是 windows_amd64\<目录>\...）；
  README 缺省用 pack.conf 旁边的 README.txt，HOOK 缺省用 pack.conf 旁边的 pack-hook.sh；
  安装包输出到仓库根目录的 dist/（本脚本所在的 installer-framework\pack 往上两级），-Out 可以另指。

  资源目录里的 <实际文件名>.placeholder 是占位说明，不算实际文件，也不会打进安装包。

  pack.conf 里只读取单行的 KEY=value / KEY="value"（可以引用前面定义过的 $VAR 或 ${VAR}），其他 bash 语法一律忽略。
  VERSION 不能写命令替换（$(...)），请改成字面值或用 -Version 传入。路径可以写 C:/x/y、C:\x\y，也可以含空格；
  相对路径相对于 pack.conf 所在目录。HOOK 是 bash 脚本，只有机器上有 bash 时才会执行。

  依赖：Windows 10 / Server 2019 及以上（自带 tar.exe），PowerShell 5.1 或 7。

.EXAMPLE
  .\pack.ps1 -Conf ..\example\pack\pack.conf
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Conf,
    [string]$HostPlatform = 'windows-x64',
    [string]$Version,
    [string]$Out
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0

function Die([string]$msg) { throw "pack: $msg" }
function Info([string]$msg) { Write-Host "pack: $msg" }

if ($HostPlatform -ne 'windows-x64') { Die "pack.ps1 只支持 -HostPlatform windows-x64（Linux 包请用 pack.sh）" }
if (-not (Test-Path -LiteralPath $Conf -PathType Leaf)) { Die "找不到 $Conf" }

$TarExe = Join-Path $env:WINDIR 'System32\tar.exe'
if (-not (Test-Path -LiteralPath $TarExe)) {
    $cmd = Get-Command tar.exe -ErrorAction SilentlyContinue
    if (-not $cmd) { Die '需要 tar.exe（Windows 10 / Server 2019 及以上自带）' }
    $TarExe = $cmd.Source
}

function Invoke-Tar([string[]]$TarArgs) {
    & $TarExe @TarArgs
    if ($LASTEXITCODE -ne 0) { Die "tar 失败（退出码 $LASTEXITCODE）：tar $($TarArgs -join ' ')" }
}

$ConfPath = (Resolve-Path -LiteralPath $Conf).Path
$ConfDir = Split-Path -Parent $ConfPath

# ---------------------------------------------------------------- 读取 pack.conf
function Read-PackConf([string]$path) {
    $vars = @{}
    foreach ($line in [System.IO.File]::ReadAllLines($path, [System.Text.Encoding]::UTF8)) {
        $l = $line.Trim()
        if ($l -eq '' -or $l.StartsWith('#')) { continue }
        if ($l -notmatch '^([A-Za-z_][A-Za-z0-9_]*)=(.*)$') { continue }
        $key = $Matches[1]
        $v = $Matches[2].Trim()
        if ($v -match '^"(.*?)"\s*(#.*)?$') { $v = $Matches[1] }
        elseif ($v -match "^'(.*?)'\s*(#.*)?$") { $v = $Matches[1] }
        else { $v = ($v -replace '\s+#.*$', '').Trim() }
        if ($v -match '\$\(' -or $v.Contains('`')) {
            Die "pack.conf 的 $key 使用了命令替换，pack.ps1 不支持；请写成字面值（VERSION 可用 -Version 传入）"
        }
        $evaluator = [System.Text.RegularExpressions.MatchEvaluator] {
            param($m)
            $name = $m.Groups[1].Value
            if ($vars.ContainsKey($name)) { $vars[$name] } else { $m.Value }
        }
        $vars[$key] = [regex]::Replace($v, '\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?', $evaluator)
    }
    return $vars
}

$C = Read-PackConf $ConfPath
function Conf([string]$name, [string]$default = '') {
    if ($C.ContainsKey($name) -and $C[$name] -ne '') { return $C[$name] }
    return $default
}

$ProductId = Conf 'PRODUCT_ID'
$ProductName = Conf 'PRODUCT_NAME' $ProductId
$Ver = if ($Version) { $Version } else { Conf 'VERSION' }
$InstallerJar = Conf 'INSTALLER_JAR'
$CommonDist = Conf 'COMMON_DIST'
$ResourceDir = Conf 'RESOURCE_DIR'
function Get-AbsPath([string]$p) {
    $n = $p -replace '/', '\'
    if ([System.IO.Path]::IsPathRooted($n)) { return $n }
    return [System.IO.Path]::GetFullPath((Join-Path $ConfDir $n))
}

# 标配目录在前，pack.conf 的附加目录去重后追加
$PlatformDirsWin = @('jdk', 'winsw')
foreach ($d in ((Conf 'PLATFORM_DIRS_WINDOWS' (Conf 'PLATFORM_DIRS')) -split '\s+' | Where-Object { $_ })) {
    if ($PlatformDirsWin -notcontains $d) { $PlatformDirsWin += $d }
}
foreach ($d in ((Conf 'OPTIONAL_DIRS') -split '\s+' | Where-Object { $_ })) {
    # 可有可无的目录：有实际文件才打进包里
    $optDir = Join-Path (Join-Path (Get-AbsPath $ResourceDir) 'windows_amd64') $d
    if (($PlatformDirsWin -contains $d) -or -not (Test-Path -LiteralPath $optDir -PathType Container)) { continue }
    if (Get-ChildItem -LiteralPath $optDir -Recurse -Force | Where-Object { -not $_.PSIsContainer -and $_.Name -notlike '*.placeholder' }) { $PlatformDirsWin += $d }
}
$RequiredWin = @('jdk/bin/java.exe', 'winsw/WinSW-x64.exe')
foreach ($old in @('PRODUCT_JDK', 'REQUIRED_POSIX', 'REQUIRED_WINDOWS', 'OUTPUT_DIR')) {
    if ($C.ContainsKey($old)) { Info "pack.conf 的 $old 已是内置标配，忽略（可以删掉这一行）" }
}
$SamplesDir = Conf 'SAMPLES_DIR'
$Readme = Conf 'README'
if (-not $Readme -and (Test-Path -LiteralPath (Join-Path $ConfDir 'README.txt') -PathType Leaf)) { $Readme = 'README.txt' }
$JavaOpts = Conf 'JAVA_OPTS'
$Hook = Conf 'HOOK'
if (-not $Hook -and (Test-Path -LiteralPath (Join-Path $ConfDir 'pack-hook.sh') -PathType Leaf)) { $Hook = 'pack-hook.sh' }
$OutputDir = if ($Out) { $Out } else { Join-Path ([System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))) 'dist' }

if (-not $ProductId) { Die 'pack.conf 缺少 PRODUCT_ID' }
if (-not $Ver) { Die 'pack.conf 缺少 VERSION（或使用 -Version）' }
if (-not $InstallerJar) { Die 'pack.conf 缺少 INSTALLER_JAR' }
if (-not $ResourceDir) { Die 'pack.conf 缺少 RESOURCE_DIR' }

function Get-FirstMatch([string]$pattern) {
    $items = @(Get-Item -Path (Get-AbsPath $pattern) -Force -ErrorAction SilentlyContinue)
    if ($items.Count -gt 0) { return $items[0].FullName }
    return $null
}

# ---------------------------------------------------------------- 输入校验
$Jar = Get-AbsPath $InstallerJar
if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) { Die "找不到安装程序 jar：$Jar（请先 mvn package）" }
$Res = Get-AbsPath $ResourceDir
# 资源目录：<RESOURCE_DIR>\windows_amd64\<目录>\...，打进 payload 时去掉平台这一层
$ResPlatform = 'windows_amd64'
function Get-ResDir([string]$d) { return (Join-Path (Join-Path $Res $ResPlatform) $d) }
# 缺少的一次列全；旁边有占位文件（<文件名>.placeholder）时指出来，里面写明要放什么、从哪里取
$missing = @()
foreach ($f in $RequiredWin) {
    $top, $rest = $f -split '/', 2
    $path = Join-Path (Get-ResDir $top) ($rest -replace '/', '\')
    if (Test-Path -LiteralPath $path -PathType Leaf) { continue }
    $line = "  $path"
    # 以前用过的资源目录：<目录>\windows_amd64、windows-x64\<目录>
    foreach ($old in @((Join-Path (Join-Path $Res $top) $ResPlatform), (Join-Path (Join-Path $Res $HostPlatform) $top))) {
        if (Test-Path -LiteralPath (Join-Path $old ($rest -replace '/', '\')) -PathType Leaf) {
            $line += "`n     文件还在旧的目录里，把 $old 下的内容移到 $(Get-ResDir $top)"
            break
        }
    }
    if (Test-Path -LiteralPath "$path.placeholder" -PathType Leaf) { $line += "`n     说明：$path.placeholder" }
    $missing += $line
}
foreach ($d in $PlatformDirsWin) {
    if (@('jdk', 'winsw') -contains $d) { continue }
    $dir = Get-ResDir $d
    $real = $null
    if (Test-Path -LiteralPath $dir -PathType Container) {
        $real = Get-ChildItem -LiteralPath $dir -Recurse -Force | Where-Object { -not $_.PSIsContainer -and $_.Name -notlike '*.placeholder' } | Select-Object -First 1
    }
    if (-not $real) { $missing += "  $dir（pack.conf 的 PLATFORM_DIRS，里面没有实际文件）" }
}
if ($missing.Count -gt 0) { Die ("缺少以下文件：`n" + ($missing -join "`n")) }

$Work = Join-Path ([System.IO.Path]::GetTempPath()) ("pack." + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $Work | Out-Null
try {
    $CommonDir = $null
    if ($CommonDist) {
        $src = Get-FirstMatch $CommonDist
        if (-not $src) { Die "找不到通用程序文件：$CommonDist（请先构建发行物）" }
        $CommonDir = Join-Path $Work 'common'
        New-Item -ItemType Directory -Path $CommonDir | Out-Null
        if (Test-Path -LiteralPath $src -PathType Container) {
            Copy-Item -Path (Join-Path $src '*') -Destination $CommonDir -Recurse -Force
        } elseif ($src -like '*.zip') {
            Expand-Archive -LiteralPath $src -DestinationPath $CommonDir -Force
        } elseif ($src -like '*.tar.gz' -or $src -like '*.tgz') {
            Invoke-Tar @('-xzf', $src, '-C', $CommonDir)
        } else {
            Die "不认识的发行物格式：$src"
        }
        # 去掉压缩包里唯一的顶层目录
        $top = @(Get-ChildItem -LiteralPath $CommonDir -Force)
        if ($top.Count -eq 1 -and $top[0].PSIsContainer) {
            $inner = Join-Path $Work 'common.top'
            Move-Item -LiteralPath $top[0].FullName -Destination $inner
            Remove-Item -LiteralPath $CommonDir -Force
            Move-Item -LiteralPath $inner -Destination $CommonDir
        }
        Info "通用程序文件：$src"
    }

    $Pkg = "$ProductId-installer-$Ver-$HostPlatform"
    $Stage = Join-Path $Work $Pkg
    New-Item -ItemType Directory -Path (Join-Path $Stage 'installer') -Force | Out-Null
    New-Item -ItemType Directory -Path (Join-Path $Stage 'payload') -Force | Out-Null

    # 平台 payload 先摆成安装后的样子，产品的 hook 可以调整附加目录
    $PayloadWork = Join-Path $Work 'payload'
    $PlatWork = Join-Path $PayloadWork $HostPlatform
    foreach ($d in $PlatformDirsWin) {
        $dest = Join-Path $PlatWork $d
        New-Item -ItemType Directory -Path $dest -Force | Out-Null
        Get-ChildItem -LiteralPath (Get-ResDir $d) -Force | Copy-Item -Destination $dest -Recurse -Force
    }

    if ($Hook) {
        $hookPath = Get-AbsPath $Hook
        if (-not (Test-Path -LiteralPath $hookPath -PathType Leaf)) { Die "找不到 hook：$hookPath" }
        $bash = Get-Command bash.exe -ErrorAction SilentlyContinue
        if (-not $bash) { Die "pack.conf 配置了 HOOK（bash 脚本），但这台机器上没有 bash；请安装 Git for Windows，或改用 pack.sh" }
        Info "执行产品校验 $Hook"
        $env:HOST = $HostPlatform; $env:TARGETS = $HostPlatform; $env:RESOURCE_DIR = $Res
        $env:COMMON_DIR = $CommonDir; $env:STAGE = $Stage; $env:PAYLOAD_DIR = $PayloadWork; $env:PACK_LANG = 'zh'
        & $bash.Source $hookPath
        if ($LASTEXITCODE -ne 0) { Die "产品校验未通过（$Hook）" }
    }

    # ------------------------------------------------------------ payload
    $PayloadDir = Join-Path $Stage 'payload'
    if ($CommonDir) {
        $names = @(Get-ChildItem -LiteralPath $CommonDir -Force | ForEach-Object { $_.Name })
        if ($names.Count -gt 0) {
            Invoke-Tar (@('-czf', (Join-Path $PayloadDir 'common.tar.gz'), '-C', $CommonDir) + $names)
            Info 'payload/common.tar.gz'
        }
    }
    $platTar = Join-Path $PayloadDir "$HostPlatform.tar.gz"
    Invoke-Tar (@('-czf', $platTar, '--exclude=*.placeholder', '-C', $PlatWork) + $PlatformDirsWin)
    Info "payload/$HostPlatform.tar.gz（$($PlatformDirsWin -join ' ')）"

    # ------------------------------------------------------------ 安装程序与脚本
    $JarName = Split-Path -Leaf $Jar
    Copy-Item -LiteralPath $Jar -Destination (Join-Path $Stage "installer\$JarName")
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $tmpl = [System.IO.File]::ReadAllText((Join-Path $PSScriptRoot 'install.bat.tmpl'), $utf8)
    $tmpl = $tmpl.Replace('@PRODUCT_ID@', $ProductId).Replace('@PRODUCT_NAME@', $ProductName).Replace('@VERSION@', $Ver).
        Replace('@JAR@', $JarName).Replace('@JAVA_OPTS@', $JavaOpts)
    $tmpl = [regex]::Replace($tmpl, "`r?`n", "`r`n")
    [System.IO.File]::WriteAllText((Join-Path $Stage 'install.bat'), $tmpl, $utf8)

    if ($SamplesDir) {
        $samples = Get-AbsPath $SamplesDir
        if (Test-Path -LiteralPath $samples -PathType Container) {
            New-Item -ItemType Directory -Path (Join-Path $Stage 'samples') | Out-Null
            Copy-Item -Path (Join-Path $samples '*') -Destination (Join-Path $Stage 'samples') -Recurse -Force
        }
    }
    $readmeSrc = if ($Readme) { Get-AbsPath $Readme } else { $null }
    if ($readmeSrc -and (Test-Path -LiteralPath $readmeSrc -PathType Leaf)) {
        Copy-Item -LiteralPath $readmeSrc -Destination (Join-Path $Stage 'README.txt')
    } else {
        $text = @"
$ProductName $Ver 离线安装包（$HostPlatform）

  install.bat                     启动 Web 安装向导
  install.bat -f <响应文件>       在终端安装（响应文件必须完整）
  install.bat --print-sample      输出响应文件模板
  install.bat --uninstall --install-dir <目录> --yes   卸载本机（数据目录默认保留，加 --remove-data 才删除）
  install.bat --uninstall -f <响应文件> --yes         按安装用的响应文件卸载（集群：每个节点）
  install.bat --help              查看全部参数

包含的平台：$HostPlatform
"@
        [System.IO.File]::WriteAllText((Join-Path $Stage 'README.txt'), ($text -replace "`r?`n", "`r`n"), $utf8)
    }

    # ------------------------------------------------------------ 校验和与归档
    $sums = New-Object System.Text.StringBuilder
    $files = @(Get-ChildItem -LiteralPath $PayloadDir -Filter '*.tar.gz' | Sort-Object Name | ForEach-Object { "payload/$($_.Name)" }) + @("installer/$JarName")
    foreach ($rel in $files) {
        $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $Stage ($rel -replace '/', '\'))).Hash.ToLower()
        [void]$sums.Append("$hash  $rel`n")
    }
    [System.IO.File]::WriteAllText((Join-Path $Stage 'SHA256SUMS'), $sums.ToString(), $utf8)

    $OutAbs = Get-AbsPath $OutputDir
    New-Item -ItemType Directory -Path $OutAbs -Force | Out-Null
    $zip = Join-Path $OutAbs "$Pkg.zip"
    if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
    # 用 tar.exe 写 zip：Compress-Archive 在 PowerShell 5.1 下会把路径分隔符写成反斜杠，且有 2GB 限制
    Invoke-Tar @('-a', '-c', '-f', $zip, '-C', $Work, $Pkg)
    Info "完成：$zip"
} finally {
    Remove-Item -LiteralPath $Work -Recurse -Force -ErrorAction SilentlyContinue
}
