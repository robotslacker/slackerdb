#!/usr/bin/env bash
# installer-framework 通用打包脚本：把产品安装程序、发行物和发布者准备的平台资源打成离线安装包。
#
# 用法见 usage()，或执行 pack.sh --help。提示信息按系统 locale（LC_ALL、LC_MESSAGES、LANG）用中文或英文。
# 退出码：0 成功；1 缺少文件或校验失败；2 参数不对。
#
# pack.conf 是一个 bash 片段（会被 source），其中的相对路径相对于 pack.conf 所在目录，绝对路径可以写 /x/y 或 C:/x/y：
#
#   PRODUCT_ID=demo                         # 包名前缀、缓存目录名
#   PRODUCT_NAME="Demo"                     # 显示名
#   VERSION=1.0.0                           # 可以写成命令替换；--version 优先
#   INSTALLER_JAR=../target/demo-installer.jar   # 安装程序（Spring Boot 可执行 jar）
#   COMMON_DIST=../../release/target/demo-*-dist.zip   # 与平台无关的程序文件：zip / tar.gz / 目录（glob 取第一个；路径可含空格）
#   RESOURCE_DIR=../resource                # 发布者准备的平台资源：<RESOURCE_DIR>/<资源平台>/<目录>/...，见下
#   PLATFORM_DIRS="extensions"              # 可选：标配之外，还要从 <RESOURCE_DIR>/<资源平台>/<目录>/ 打进平台 payload 的目录
#   PLATFORM_DIRS_WINDOWS="extensions"      # 可选：Windows 平台的附加目录（缺省同 PLATFORM_DIRS）
#   OPTIONAL_DIRS="silo"                    # 可选：可有可无的附加目录：<RESOURCE_DIR>/<资源平台>/<目录>/ 里有文件才打进包里
#   SAMPLES_DIR=../src/main/resources/samples   # 可选：复制到包里的 samples/
#   README=README.txt                       # 可选：包里的 README.txt（缺省用 pack.conf 旁边的 README.txt，没有就自动生成）
#   JAVA_OPTS="-Xmx512m"                    # 可选：安装程序自身的 JVM 参数
#   HOOK=pack-hook.sh                       # 可选：产品专有校验，非 0 退出即失败（缺省用 pack.conf 旁边的 pack-hook.sh）
#
# 资源目录先按平台分，再按内容分，平台名用 DuckDB 的写法（与 --host / --targets 的对应关系）：
#   linux_amd64 = linux-x64，linux_arm64 = linux-aarch64，windows_amd64 = windows-x64
#   <RESOURCE_DIR>/linux_amd64/jdk/bin/java ...
#   <RESOURCE_DIR>/windows_amd64/winsw/WinSW-x64.exe
#   <RESOURCE_DIR>/linux_amd64/<附加目录>/...
# 打进平台 payload 时去掉平台这一层：jdk/bin/java、winsw/WinSW-x64.exe、<附加目录>/...
#
# 标配（内置，不需要也不能在 pack.conf 里配置）：
#   - 每个平台 payload 都带 jdk/：既用来运行安装程序，也安装到 <安装目录>/jdk 供产品运行；
#   - Windows 平台 payload 还带 winsw/（注册 Windows 服务）；
#   - 必须存在：<资源平台>/jdk/bin/java（Windows 为 windows_amd64/jdk/bin/java.exe 和 windows_amd64/winsw/WinSW-x64.exe）；
#   - 安装包输出到仓库根目录的 dist/（本脚本所在的 installer-framework/pack 往上两级），--out 可以另指。
#
# 占位文件：<RESOURCE_DIR> 下可以放 <实际文件名>.placeholder，写明这个位置要放什么。它们不算实际文件，也不会打进安装包；
# 缺少实际文件时，报错信息会指向它。
#
# hook 可用的环境变量：HOST、TARGETS、RESOURCE_DIR、COMMON_DIR（解压后的通用程序文件）、STAGE（包目录）、
# PAYLOAD_DIR（<PAYLOAD_DIR>/<平台>/<附加目录>/ 是即将打进平台 payload 的副本，hook 可以调整）、PACK_LANG（zh 或 en）。
#
# 依赖：bash、tar、unzip、sha256sum 或 shasum；打 Windows 包时需要 zip，
# 没有 zip 时用 Windows 10 / Server 2019+ 自带的 tar.exe 生成 zip。
set -euo pipefail

FRAMEWORK_PACK_DIR="$(cd "$(dirname "$0")" && pwd)"

# 语言：按 locale 的优先级取第一个非空的值，zh 开头用中文，其他（包括没有设置）用英文
case "${LC_ALL:-${LC_MESSAGES:-${LANG:-}}}" in
    zh*|ZH*) PACK_LANG=zh ;;
    *) PACK_LANG=en ;;
esac
export PACK_LANG

# t <中文> <英文>
t() {
    if [ "$PACK_LANG" = zh ]; then printf '%s\n' "$1"; else printf '%s\n' "$2"; fi
}

die() {
    echo "pack: $(t "$1" "$2")" >&2
    exit 1
}

info() {
    echo "pack: $(t "$1" "$2")"
}

usage() {
    if [ "$PACK_LANG" = zh ]; then
        cat <<'TXT'
用法：
  pack.sh --conf <pack.conf> --host <平台> [--targets <平台,平台>] [--version <版本>] [--out <目录>]

把产品安装程序、发行物和平台资源（JDK 等）打成离线安装包。

必需参数：
  --conf <文件>       产品的 pack.conf
  --host <平台>       运行安装程序的平台：linux-x64 | linux-aarch64 | windows-x64

可选参数：
  --targets <平台,…>  安装包里包含哪些平台的程序，逗号分隔；缺省只含 host，host 总会加入
  --version <版本>    版本号；缺省取 pack.conf 里的 VERSION
  --out <目录>        输出目录；缺省是仓库根目录的 dist/，相对路径相对于 pack.conf 所在目录
  -h, --help          显示本说明

示例：
  pack.sh --conf dbInstall/pack/pack.conf --host linux-x64
  pack.sh --conf dbInstall/pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64
  pack.sh --conf dbInstall/pack/pack.conf --host linux-x64 --targets windows-x64
TXT
    else
        cat <<'TXT'
Usage:
  pack.sh --conf <pack.conf> --host <platform> [--targets <platform,platform>] [--version <version>] [--out <directory>]

Packs the installer, the distribution and the platform resources (JDK etc.) into an offline installer package.

Required:
  --conf <file>          pack.conf of the product
  --host <platform>      platform the installer runs on: linux-x64 | linux-aarch64 | windows-x64

Optional:
  --targets <platform,…> platforms to include in the package, comma-separated; only the host by default,
                         the host is always added
  --version <version>    version; VERSION in pack.conf by default
  --out <directory>      output directory; dist/ in the repository root by default, a relative path is
                         relative to the directory of pack.conf
  -h, --help             show this help

Examples:
  pack.sh --conf dbInstall/pack/pack.conf --host linux-x64
  pack.sh --conf dbInstall/pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64
  pack.sh --conf dbInstall/pack/pack.conf --host linux-x64 --targets windows-x64
TXT
    fi
}

# 参数不对：先说哪里不对，再给用法
bad_usage() {
    {
        echo "pack: $(t "$1" "$2")"
        echo
        usage
    } >&2
    exit 2
}

CONF=""
HOST=""
TARGETS=""
VERSION_ARG=""
OUT_ARG=""
[ $# -gt 0 ] || bad_usage "缺少参数 --conf 和 --host" "missing options --conf and --host"
while [ $# -gt 0 ]; do
    case "$1" in
        -h|--help) usage; exit 0 ;;
        --conf|--host|--targets|--version|--out)
            # 后面没有值，或紧跟着另一个参数，都是漏写了值
            case "${2:-}" in
                ""|--*) bad_usage "参数 $1 缺少值" "option $1 needs a value" ;;
            esac
            case "$1" in
                --conf) CONF="$2" ;;
                --host) HOST="$2" ;;
                --targets) TARGETS="$2" ;;
                --version) VERSION_ARG="$2" ;;
                --out) OUT_ARG="$2" ;;
            esac
            shift 2 ;;
        *) bad_usage "未知参数：$1" "unknown option: $1" ;;
    esac
done

[ -n "$CONF" ] || bad_usage "缺少参数 --conf" "missing option --conf"
[ -n "$HOST" ] || bad_usage "缺少参数 --host" "missing option --host"
[ -f "$CONF" ] || die "找不到 --conf 指定的文件：$CONF" "the file given with --conf does not exist: $CONF"

CONF_DIR="$(cd "$(dirname "$CONF")" && pwd)"
PRODUCT_ID="" PRODUCT_NAME="" VERSION="" INSTALLER_JAR="" COMMON_DIST="" RESOURCE_DIR=""
PLATFORM_DIRS="" PLATFORM_DIRS_WINDOWS="" OPTIONAL_DIRS=""
SAMPLES_DIR="" README="" JAVA_OPTS="" HOOK=""
# 已内置的旧配置项：读到时提示并忽略
PRODUCT_JDK="" REQUIRED_POSIX="" REQUIRED_WINDOWS="" OUTPUT_DIR=""
cd "$CONF_DIR"
# shellcheck disable=SC1090
# 兼容 core.autocrlf=true 的 Windows 工作区：pack.conf 可能是 CRLF，变量末尾的 \r 会让路径找不到
CONF_FILE="$CONF_DIR/$(basename "$CONF")"
# 先写到临时文件再 source：macOS 自带的 bash 3.2 从 source <(...) 读不到内容
CONF_CLEAN="$(mktemp "${TMPDIR:-/tmp}/pack-conf.XXXXXX")"
sed 's/\r$//' "$CONF_FILE" > "$CONF_CLEAN"
# pack.conf 里的命令替换可能失败（例如发行物还没构建，取不到版本）：不能让 set -e 在这里悄悄退出，缺什么由后面统一报告
set +eo pipefail
# shellcheck disable=SC1090
source "$CONF_CLEAN"
set -eo pipefail
rm -f "$CONF_CLEAN"

[ -n "$VERSION_ARG" ] && VERSION="$VERSION_ARG"
[ -n "$PRODUCT_ID" ] || die "pack.conf 缺少 PRODUCT_ID" "PRODUCT_ID is not set in pack.conf"
[ -n "$PRODUCT_NAME" ] || PRODUCT_NAME="$PRODUCT_ID"
[ -n "$INSTALLER_JAR" ] || die "pack.conf 缺少 INSTALLER_JAR" "INSTALLER_JAR is not set in pack.conf"
[ -n "$RESOURCE_DIR" ] || die "pack.conf 缺少 RESOURCE_DIR" "RESOURCE_DIR is not set in pack.conf"
[ -n "$PLATFORM_DIRS_WINDOWS" ] || PLATFORM_DIRS_WINDOWS="$PLATFORM_DIRS"
for old in PRODUCT_JDK REQUIRED_POSIX REQUIRED_WINDOWS OUTPUT_DIR; do
    [ -z "${!old}" ] || info "pack.conf 的 $old 已是内置标配，忽略（可以删掉这一行）" "$old in pack.conf is built in now and ignored (the line can be removed)"
done
[ -n "$README" ] || { [ -f "$CONF_DIR/README.txt" ] && README=README.txt; } || true
[ -n "$HOOK" ] || { [ -f "$CONF_DIR/pack-hook.sh" ] && HOOK=pack-hook.sh; } || true
# 输出目录是标配：仓库根目录的 dist/；--out 优先（相对路径相对于 pack.conf 所在目录）
OUTPUT_DIR="$(cd "$FRAMEWORK_PACK_DIR/../.." && pwd)/dist"
[ -n "$OUT_ARG" ] && OUTPUT_DIR="$OUT_ARG"

# 标配目录与必需文件
BUILTIN_DIRS_POSIX="jdk"
BUILTIN_DIRS_WINDOWS="jdk winsw"
BUILTIN_REQUIRED_POSIX="jdk/bin/java"
BUILTIN_REQUIRED_WINDOWS="jdk/bin/java.exe winsw/WinSW-x64.exe"

# 平台 payload 的目录：标配在前，附加目录去重后追加
payload_dirs() {
    local builtin extra d out
    if is_windows "$1"; then builtin="$BUILTIN_DIRS_WINDOWS"; extra="$PLATFORM_DIRS_WINDOWS"; else builtin="$BUILTIN_DIRS_POSIX"; extra="$PLATFORM_DIRS"; fi
    out="$builtin"
    for d in $extra; do
        case " $out " in *" $d "*) ;; *) out="$out $d" ;; esac
    done
    for d in $OPTIONAL_DIRS; do
        case " $out " in *" $d "*) continue ;; esac
        ! has_files "$(res_dir "$1" "$d")" || out="$out $d"
    done
    echo "$out"
}

required_files() {
    if is_windows "$1"; then echo "$BUILTIN_REQUIRED_WINDOWS"; else echo "$BUILTIN_REQUIRED_POSIX"; fi
}

abs() {
    local p="${1//\\//}"
    case "$p" in
        /*|[A-Za-z]:/*) ;;   # POSIX 绝对路径，或 Windows 盘符路径（C:/x、C:\x）
        *) p="$CONF_DIR/$p" ;;
    esac
    # 去掉 "目录/../"，提示里的路径才好认；目录可能还不存在，所以不用 cd
    echo "$p" | sed -e ':a' -e 's|/[^/][^/]*/\.\./|/|' -e 'ta'
}

# 展开 glob，取第一个存在的匹配。用 compgen -G 而不是让 shell 对未加引号的变量分词，路径里的空格才不会出错。
first_glob() {
    local pattern f
    pattern="$(abs "$1")"
    while IFS= read -r f; do
        if [ -e "$f" ]; then
            echo "$f"
            return
        fi
    done < <(compgen -G "$pattern" || true)
}

sha256() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

is_windows() {
    case "$1" in windows-*) return 0 ;; *) return 1 ;; esac
}

# 资源目录里的平台名
res_platform() {
    case "$1" in
        linux-x64) echo linux_amd64 ;;
        linux-aarch64) echo linux_arm64 ;;
        windows-x64) echo windows_amd64 ;;
    esac
}

# 资源目录：<RESOURCE_DIR>/<资源平台>/<目录>
res_dir() {   # <平台> <目录>
    echo "$RES/$(res_platform "$1")/$2"
}

# 以前用过的资源目录，文件还在那里时提示移动：<目录>/<资源平台>、<平台>/<目录>
old_res_dirs() {   # <平台> <目录>
    echo "$RES/$2/$(res_platform "$1")"
    echo "$RES/$1/$2"
}

valid_platform() {
    case "$1" in linux-x64|linux-aarch64|windows-x64) return 0 ;; *) return 1 ;; esac
}

# ---------------------------------------------------------------- 参数与平台
valid_platform "$HOST" || bad_usage "--host 不支持 $HOST" "--host does not support $HOST"
[ -n "$TARGETS" ] || TARGETS="$HOST"
TARGET_LIST=()
IFS=',' read -r -a RAW_TARGETS <<< "$TARGETS"
for p in "${RAW_TARGETS[@]}"; do
    p="$(echo "$p" | tr -d ' ')"
    [ -n "$p" ] || continue
    valid_platform "$p" || bad_usage "--targets 不支持 $p" "--targets does not support $p"
    TARGET_LIST+=("$p")
done
[ ${#TARGET_LIST[@]} -gt 0 ] || bad_usage "--targets 里没有平台：$TARGETS" "no platform in --targets: $TARGETS"
# host 平台的 payload 必须在包里（安装程序要用其中的 JDK）
has_host=0
for p in "${TARGET_LIST[@]}"; do
    [ "$p" = "$HOST" ] && has_host=1
done
if [ $has_host -eq 0 ]; then
    info "加入 host 平台 $HOST 的 payload" "adding the payload of the host platform $HOST"
    TARGET_LIST+=("$HOST")
fi
# ---------------------------------------------------------------- 输入校验
# 缺少的文件全部找出来再一起报告，每一项写明：放到哪里（含文件名）、是什么、怎么准备
MISSING=0
missing() {   # <完整路径> <是什么：中文> <英文> <怎么准备：中文> <英文>
    MISSING=$((MISSING + 1))
    {
        [ $MISSING -gt 1 ] || echo "pack: $(t "缺少以下文件：" "the following files are missing:")"
        echo
        echo "  $MISSING. $1"
        echo "     $(t "内容：$2" "What: $3")"
        echo "     $(t "准备：$4" "How:  $5")"
        [ ! -f "$1.placeholder" ] || echo "     $(t "说明：$1.placeholder" "See:  $1.placeholder")"
    } >&2
}

# 目录里有没有实际文件（占位文件不算）
has_files() {
    [ -d "$1" ] && [ -n "$(find "$1" ! -type d ! -name '*.placeholder' ! -name .DS_Store | head -n 1 || true)" ]
}

[ -z "$HOOK" ] || [ -f "$(abs "$HOOK")" ] || die "找不到 pack.conf 里 HOOK 指定的文件：$(abs "$HOOK")" "the HOOK of pack.conf does not exist: $(abs "$HOOK")"

JAR="$(abs "$INSTALLER_JAR")"
[ -f "$JAR" ] || missing "$JAR" "安装程序 jar" "the installer jar" \
    "在源码根目录执行 mvn clean package -DskipTests" "run mvn clean package -DskipTests in the source root"
SRC=""
if [ -n "$COMMON_DIST" ]; then
    SRC="$(first_glob "$COMMON_DIST")"
    [ -n "$SRC" ] || missing "$(abs "$COMMON_DIST")" "产品的发行物（与平台无关的程序文件）" "the product distribution (platform-independent program files)" \
        "在源码根目录执行 mvn clean package -DskipTests" "run mvn clean package -DskipTests in the source root"
fi
RES="$(abs "$RESOURCE_DIR")"
for p in "${TARGET_LIST[@]}"; do
    for f in $(required_files "$p"); do
        d="${f%%/*}"
        dir="$(res_dir "$p" "$d")"
        path="$dir/${f#*/}"
        [ ! -f "$path" ] || continue
        old=""
        while IFS= read -r o; do
            [ -n "$old" ] || [ ! -f "$o/${f#*/}" ] || old="$o"
        done < <(old_res_dirs "$p" "$d")
        if [ -n "$old" ]; then
            missing "$path" "$p 平台的 $d" "the $d for $p" \
                "文件还在旧的目录里，移过来：mkdir -p \"$dir\" && cp -a \"$old/.\" \"$dir/\" && rm -r \"$old\"" \
                "the files are still in the old directory, move them: mkdir -p \"$dir\" && cp -a \"$old/.\" \"$dir/\" && rm -r \"$old\""
            continue
        fi
        case "$f" in
            jdk/*)
                nested="$(compgen -G "$dir/*/${f#*/}" | head -n 1 || true)"
                if [ -n "$nested" ]; then
                    missing "$path" "$p 平台的 JDK" "the JDK for $p" \
                        "JDK 多套了一层目录（找到 ${nested}），把里面的内容移到 $dir/ 下" \
                        "the JDK is one directory too deep (found $nested); move its contents to $dir/"
                else
                    missing "$path" "$p 平台的 JDK（完整内容，不只是这一个文件）" "the JDK for $p (all of it, not just this file)" \
                        "把该平台的 JDK 解压，内容放到 $dir/ 下" "unpack the JDK for this platform and put its contents into $dir/"
                fi ;;
            winsw/*)
                missing "$path" "WinSW 64 位可执行文件，用来注册 Windows 服务" "the 64-bit WinSW executable, which hosts the Windows services" \
                    "从 https://github.com/winsw/winsw/releases 下载，按这个文件名保存" "download it from https://github.com/winsw/winsw/releases and save it under this name" ;;
        esac
    done
    # 产品附加的目录：有 hook 时由它检查（下面执行）；hook 需要发行物，发行物也缺时先按占位文件列出
    if [ -z "$HOOK" ] || { [ -n "$COMMON_DIST" ] && [ -z "$SRC" ]; }; then
        for d in $(payload_dirs "$p"); do
            case "$d" in jdk|winsw) continue ;; esac
            dir="$(res_dir "$p" "$d")"
            ! has_files "$dir" || continue
            listed=0
            while IFS= read -r f; do
                [ -n "$f" ] || continue
                listed=1
                missing "${f%.placeholder}" "$p 平台的 $d 文件" "a file of $d for $p" "见说明文件" "see the file below"
            done < <(find "$dir" -name '*.placeholder' 2>/dev/null | sort)
            [ $listed -eq 1 ] || missing "$dir/" "$p 平台的 $d 目录（pack.conf 的 PLATFORM_DIRS）" "the $d directory for $p (PLATFORM_DIRS in pack.conf)" \
                "建立这个目录并放入产品需要的文件" "create the directory and put the files the product needs into it"
        done
    fi
done
# 发行物缺失时上面已经报告，版本号多半也是因此取不到，不重复报
if [ -z "$VERSION" ] && { [ -z "$COMMON_DIST" ] || [ -n "$SRC" ]; }; then
    die "没有版本号：请在 pack.conf 里设置 VERSION，或使用 --version" "no version: set VERSION in pack.conf or use --version"
fi
stop_if_missing() {
    [ $MISSING -gt 0 ] || return 0
    {
        echo
        echo "pack: $(t "没有生成安装包：请按上面的说明补齐文件，再重新执行" "no package was built: provide the files listed above and run again")"
    } >&2
    exit 1
}
# 没有发行物就无法解压和执行产品校验，到此为止；只缺平台资源时继续执行产品校验，一次报全
{ [ -z "$COMMON_DIST" ] || [ -n "$SRC" ]; } || stop_if_missing

WORK="$(mktemp -d "${TMPDIR:-/tmp}/pack.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

COMMON_DIR=""
if [ -n "$COMMON_DIST" ]; then
    COMMON_DIR="$WORK/common"
    mkdir -p "$COMMON_DIR"
    if [ -d "$SRC" ]; then
        cp -R "$SRC/." "$COMMON_DIR/"
    else
        case "$SRC" in
            *.zip) unzip -q "$SRC" -d "$COMMON_DIR" ;;
            *.tar.gz|*.tgz) tar -xzf "$SRC" -C "$COMMON_DIR" ;;
            *) die "不认识的发行物格式（支持 zip、tar.gz、目录）：$SRC" "unknown distribution format (zip, tar.gz or a directory is supported): $SRC" ;;
        esac
        # 去掉压缩包里唯一的顶层目录
        if [ "$(ls -A "$COMMON_DIR" | wc -l | tr -d ' ')" = "1" ] && [ -d "$COMMON_DIR/$(ls -A "$COMMON_DIR")" ]; then
            entries=("$COMMON_DIR"/*)
            top="${entries[0]}"
            mv "$top" "$WORK/common.top"
            rmdir "$COMMON_DIR"
            mv "$WORK/common.top" "$COMMON_DIR"
        fi
    fi
    info "通用程序文件：$SRC" "program files: $SRC"
fi

PKG="$PRODUCT_ID-installer-$VERSION-$HOST"
STAGE="$WORK/$PKG"
mkdir -p "$STAGE/installer" "$STAGE/payload"

# 平台 payload 先摆成安装后的样子（<目录>/...），产品的 hook 可以调整附加目录；标配目录校验通过后再复制
PAYLOAD_DIR="$WORK/payload"
copy_resource() {   # <平台> <目录>
    local dir
    dir="$(res_dir "$1" "$2")"
    mkdir -p "$PAYLOAD_DIR/$1/$2"
    ! has_files "$dir" || cp -Rp "$dir/." "$PAYLOAD_DIR/$1/$2/"
}
for p in "${TARGET_LIST[@]}"; do
    for d in $(payload_dirs "$p"); do
        case "$d" in jdk|winsw) ;; *) copy_resource "$p" "$d" ;; esac
    done
done

if [ -n "$HOOK" ]; then
    HOOK_PATH="$(abs "$HOOK")"
    info "执行产品校验 $HOOK" "running the product check $HOOK"
    HOST="$HOST" TARGETS="${TARGET_LIST[*]}" RESOURCE_DIR="$RES" COMMON_DIR="$COMMON_DIR" STAGE="$STAGE" PAYLOAD_DIR="$PAYLOAD_DIR" \
        bash "$HOOK_PATH" || { stop_if_missing; die "产品校验未通过（${HOOK}），没有生成安装包" "the product check failed (${HOOK}), no package was built"; }
fi
stop_if_missing

# ---------------------------------------------------------------- payload
export COPYFILE_DISABLE=1   # macOS tar 不要打入 ._ 文件
# 也不要带扩展属性（com.apple.provenance 等），否则在 Linux 上解压时每个文件都有一条警告
NO_XATTRS=""
if tar --no-xattrs -cf /dev/null -C "$WORK" . 2>/dev/null; then NO_XATTRS="--no-xattrs"; fi
if [ -n "$COMMON_DIR" ]; then
    # 不打入 "./" 条目：解压时它会改动安装目录本身的权限
    (cd "$COMMON_DIR" && ls -A | tr '\n' '\0' | xargs -0 tar $NO_XATTRS -czf "$STAGE/payload/common.tar.gz")
    info "payload/common.tar.gz" "payload/common.tar.gz"
fi
for p in "${TARGET_LIST[@]}"; do
    dirs="$(payload_dirs "$p")"
    for d in $dirs; do
        case "$d" in jdk|winsw) copy_resource "$p" "$d" ;; esac
    done
    # shellcheck disable=SC2086
    tar $NO_XATTRS -czf "$STAGE/payload/$p.tar.gz" --exclude='*.placeholder' -C "$PAYLOAD_DIR/$p" $dirs
    rm -rf "${PAYLOAD_DIR:?}/$p"
    info "payload/${p}.tar.gz（${dirs}）" "payload/${p}.tar.gz (${dirs})"
done

# ---------------------------------------------------------------- 安装程序与脚本
JAR_NAME="$(basename "$JAR")"
cp "$JAR" "$STAGE/installer/$JAR_NAME"
render() {
    sed -e 's/\r$//' -e "s|@PRODUCT_ID@|$PRODUCT_ID|g" -e "s|@PRODUCT_NAME@|$PRODUCT_NAME|g" -e "s|@VERSION@|$VERSION|g" \
        -e "s|@JAR@|$JAR_NAME|g" -e "s|@JAVA_OPTS@|$JAVA_OPTS|g" "$1"
}
if is_windows "$HOST"; then
    render "$FRAMEWORK_PACK_DIR/install.bat.tmpl" | sed 's/$/\r/' > "$STAGE/install.bat"
else
    render "$FRAMEWORK_PACK_DIR/install.sh.tmpl" > "$STAGE/install.sh"
    chmod 755 "$STAGE/install.sh"
fi
if [ -n "$SAMPLES_DIR" ] && [ -d "$(abs "$SAMPLES_DIR")" ]; then
    mkdir -p "$STAGE/samples"
    cp -R "$(abs "$SAMPLES_DIR")/." "$STAGE/samples/"
fi
if [ -n "$README" ] && [ -f "$(abs "$README")" ]; then
    cp "$(abs "$README")" "$STAGE/README.txt"
else
    launcher="./install.sh"
    is_windows "$HOST" && launcher="install.bat"
    cat > "$STAGE/README.txt" <<TXT
$PRODUCT_NAME $VERSION 离线安装包（${HOST}）

  $launcher                     启动 Web 安装向导
  $launcher -f <响应文件>       在终端安装（响应文件必须完整）
  $launcher --print-sample install   输出响应文件模板
  $launcher --help              查看全部参数

包含的平台：${TARGET_LIST[*]}
TXT
fi

# ---------------------------------------------------------------- 校验和与归档
(
    cd "$STAGE"
    : > SHA256SUMS
    for f in payload/*.tar.gz "installer/$JAR_NAME"; do
        echo "$(sha256 "$f")  $f" >> SHA256SUMS
    done
)

OUT="$(abs "$OUTPUT_DIR")"
mkdir -p "$OUT"
if is_windows "$HOST"; then
    rm -f "$OUT/$PKG.zip"
    if command -v zip >/dev/null 2>&1; then
        (cd "$WORK" && zip -qr "$OUT/$PKG.zip" "$PKG")
    else
        # Windows 自带的 bsdtar（Windows 10 / Server 2019+）可以直接写 zip，不要求另外安装 zip
        WIN_TAR="${WINDIR:-C:\\Windows}\\system32\\tar.exe"
        [ -x "$WIN_TAR" ] || die "打 Windows 包需要 zip 命令（或 Windows 自带的 tar.exe）" "a Windows package needs the zip command (or the tar.exe that ships with Windows)"
        "$WIN_TAR" -a -c -f "$OUT/$PKG.zip" -C "$WORK" "$PKG"
    fi
    info "完成：$OUT/$PKG.zip" "done: $OUT/$PKG.zip"
else
    tar $NO_XATTRS -czf "$OUT/$PKG.tar.gz" -C "$WORK" "$PKG"
    info "完成：$OUT/$PKG.tar.gz" "done: $OUT/$PKG.tar.gz"
fi
