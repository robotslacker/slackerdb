#!/usr/bin/env bash
# installer-framework 通用打包脚本：把产品安装程序、发行物和发布者准备的平台资源打成离线安装包。
#
# 用法：
#   pack.sh --conf <产品的 pack.conf> --host <平台> [--targets <平台,平台>] [--version <版本>] [--out <目录>]
#
#   --out      输出目录（缺省仓库根目录的 dist/）
#
#   --host     运行安装程序的平台（安装程序使用该平台 payload 里的 JDK）：linux-x64 | linux-aarch64 | windows-x64
#   --targets  安装包里包含哪些平台的 payload（逗号分隔，默认只含 host；host 总会加入）。平台可以任意组合，
#              例如 Linux 上的安装程序安装 Windows 集群：--host linux-x64 --targets windows-x64
#
# pack.conf 是一个 bash 片段（会被 source），其中的相对路径相对于 pack.conf 所在目录，绝对路径可以写 /x/y 或 C:/x/y：
#
#   PRODUCT_ID=demo                         # 包名前缀、缓存目录名
#   PRODUCT_NAME="Demo"                     # 显示名
#   VERSION=1.0.0                           # 可以写成命令替换；--version 优先
#   INSTALLER_JAR=../target/demo-installer.jar   # 安装程序（Spring Boot 可执行 jar）
#   COMMON_DIST=../../release/target/demo-*-dist.zip   # 与平台无关的程序文件：zip / tar.gz / 目录（glob 取第一个；路径可含空格）
#   RESOURCE_DIR=../resource                # 发布者准备的平台资源：<RESOURCE_DIR>/<平台>/...
#   PLATFORM_DIRS="extensions"              # 可选：标配之外，还要从 <RESOURCE_DIR>/<平台>/ 打进平台 payload 的目录
#   PLATFORM_DIRS_WINDOWS="extensions"      # 可选：Windows 平台的附加目录（缺省同 PLATFORM_DIRS）
#   SAMPLES_DIR=../src/main/resources/samples   # 可选：复制到包里的 samples/
#   README=README.txt                       # 可选：包里的 README.txt（缺省用 pack.conf 旁边的 README.txt，没有就自动生成）
#   JAVA_OPTS="-Xmx512m"                    # 可选：安装程序自身的 JVM 参数
#   HOOK=pack-hook.sh                       # 可选：产品专有校验，非 0 退出即失败（缺省用 pack.conf 旁边的 pack-hook.sh）
#
# 标配（内置，不需要也不能在 pack.conf 里配置）：
#   - 每个平台 payload 都带 jdk/：既用来运行安装程序，也安装到 <安装目录>/jdk 供产品运行；
#   - Windows 平台 payload 还带 winsw/（注册 Windows 服务）；
#   - 必须存在：<RESOURCE_DIR>/<平台>/jdk/bin/java（Windows 为 jdk/bin/java.exe 和 winsw/WinSW-x64.exe）；
#   - 安装包输出到仓库根目录的 dist/（本脚本所在的 installer-framework/pack 往上两级），--out 可以另指。
#
# hook 可用的环境变量：HOST、TARGETS、RESOURCE_DIR、COMMON_DIR（解压后的通用程序文件）、STAGE（包目录）。
#
# 依赖：bash、tar、unzip、sha256sum 或 shasum；打 Windows 包时需要 zip，
# 没有 zip 时用 Windows 10 / Server 2019+ 自带的 tar.exe 生成 zip。
set -euo pipefail

FRAMEWORK_PACK_DIR="$(cd "$(dirname "$0")" && pwd)"

die() {
    echo "pack: $*" >&2
    exit 1
}

info() {
    echo "pack: $*"
}

CONF=""
HOST=""
TARGETS=""
VERSION_ARG=""
OUT_ARG=""
while [ $# -gt 0 ]; do
    case "$1" in
        --conf) CONF="$2"; shift 2 ;;
        --host) HOST="$2"; shift 2 ;;
        --targets) TARGETS="$2"; shift 2 ;;
        --version) VERSION_ARG="$2"; shift 2 ;;
        --out) OUT_ARG="$2"; shift 2 ;;
        -h|--help) awk 'NR>1 && /^set -euo/{exit} NR>1' "$0"; exit 0 ;;
        *) die "未知参数：$1" ;;
    esac
done

[ -n "$CONF" ] || die "缺少 --conf"
[ -f "$CONF" ] || die "找不到 $CONF"
[ -n "$HOST" ] || die "缺少 --host"

CONF_DIR="$(cd "$(dirname "$CONF")" && pwd)"
PRODUCT_ID="" PRODUCT_NAME="" VERSION="" INSTALLER_JAR="" COMMON_DIST="" RESOURCE_DIR=""
PLATFORM_DIRS="" PLATFORM_DIRS_WINDOWS=""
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
# shellcheck disable=SC1090
source "$CONF_CLEAN"
rm -f "$CONF_CLEAN"

[ -n "$VERSION_ARG" ] && VERSION="$VERSION_ARG"
[ -n "$PRODUCT_ID" ] || die "pack.conf 缺少 PRODUCT_ID"
[ -n "$PRODUCT_NAME" ] || PRODUCT_NAME="$PRODUCT_ID"
[ -n "$VERSION" ] || die "pack.conf 缺少 VERSION（或使用 --version）"
[ -n "$INSTALLER_JAR" ] || die "pack.conf 缺少 INSTALLER_JAR"
[ -n "$RESOURCE_DIR" ] || die "pack.conf 缺少 RESOURCE_DIR"
[ -n "$PLATFORM_DIRS_WINDOWS" ] || PLATFORM_DIRS_WINDOWS="$PLATFORM_DIRS"
for old in PRODUCT_JDK REQUIRED_POSIX REQUIRED_WINDOWS OUTPUT_DIR; do
    [ -z "${!old}" ] || info "pack.conf 的 $old 已是内置标配，忽略（可以删掉这一行）"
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
    echo "$out"
}

required_files() {
    if is_windows "$1"; then echo "$BUILTIN_REQUIRED_WINDOWS"; else echo "$BUILTIN_REQUIRED_POSIX"; fi
}

abs() {
    local p="${1//\\//}"
    case "$p" in
        /*|[A-Za-z]:/*) echo "$p" ;;   # POSIX 绝对路径，或 Windows 盘符路径（C:/x、C:\x）
        *) echo "$CONF_DIR/$p" ;;
    esac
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

valid_platform() {
    case "$1" in linux-x64|linux-aarch64|windows-x64) return 0 ;; *) return 1 ;; esac
}

# ---------------------------------------------------------------- 参数与平台
valid_platform "$HOST" || die "不支持的 --host：$HOST"
[ -n "$TARGETS" ] || TARGETS="$HOST"
TARGET_LIST=()
IFS=',' read -r -a RAW_TARGETS <<< "$TARGETS"
for t in "${RAW_TARGETS[@]}"; do
    t="$(echo "$t" | tr -d ' ')"
    [ -n "$t" ] || continue
    valid_platform "$t" || die "不支持的平台：$t"
    TARGET_LIST+=("$t")
done
# host 平台的 payload 必须在包里（安装程序要用其中的 JDK）
has_host=0
for t in "${TARGET_LIST[@]}"; do
    [ "$t" = "$HOST" ] && has_host=1
done
if [ $has_host -eq 0 ]; then
    info "加入 host 平台 $HOST 的 payload"
    TARGET_LIST+=("$HOST")
fi
# ---------------------------------------------------------------- 输入校验
JAR="$(abs "$INSTALLER_JAR")"
[ -f "$JAR" ] || die "找不到安装程序 jar：${JAR}（请先 mvn package）"
RES="$(abs "$RESOURCE_DIR")"
for t in "${TARGET_LIST[@]}"; do
    [ -d "$RES/$t" ] || die "缺少平台资源目录 $RES/$t"
    for d in $(payload_dirs "$t"); do
        [ -d "$RES/$t/$d" ] || die "缺少 $RES/$t/$d"
        [ -n "$(ls -A "$RES/$t/$d")" ] || die "$RES/$t/$d 是空目录"
    done
    for f in $(required_files "$t"); do
        [ -f "$RES/$t/$f" ] || die "缺少 $RES/$t/$f"
    done
done

WORK="$(mktemp -d "${TMPDIR:-/tmp}/pack.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

COMMON_DIR=""
if [ -n "$COMMON_DIST" ]; then
    SRC="$(first_glob "$COMMON_DIST")"
    [ -n "$SRC" ] || die "找不到通用程序文件：${COMMON_DIST}（请先构建发行物）"
    COMMON_DIR="$WORK/common"
    mkdir -p "$COMMON_DIR"
    if [ -d "$SRC" ]; then
        cp -R "$SRC/." "$COMMON_DIR/"
    else
        case "$SRC" in
            *.zip) unzip -q "$SRC" -d "$COMMON_DIR" ;;
            *.tar.gz|*.tgz) tar -xzf "$SRC" -C "$COMMON_DIR" ;;
            *) die "不认识的发行物格式：$SRC" ;;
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
    info "通用程序文件：$SRC"
fi

PKG="$PRODUCT_ID-installer-$VERSION-$HOST"
STAGE="$WORK/$PKG"
mkdir -p "$STAGE/installer" "$STAGE/payload"

if [ -n "$HOOK" ]; then
    HOOK_PATH="$(abs "$HOOK")"
    [ -f "$HOOK_PATH" ] || die "找不到 hook：$HOOK_PATH"
    info "执行产品校验 $HOOK"
    HOST="$HOST" TARGETS="${TARGET_LIST[*]}" RESOURCE_DIR="$RES" COMMON_DIR="$COMMON_DIR" STAGE="$STAGE" \
        bash "$HOOK_PATH" || die "产品校验未通过（${HOOK}）"
fi

# ---------------------------------------------------------------- payload
export COPYFILE_DISABLE=1   # macOS tar 不要打入 ._ 文件
if [ -n "$COMMON_DIR" ]; then
    # 不打入 "./" 条目：解压时它会改动安装目录本身的权限
    (cd "$COMMON_DIR" && ls -A | tr '\n' '\0' | xargs -0 tar -czf "$STAGE/payload/common.tar.gz")
    info "payload/common.tar.gz"
fi
for t in "${TARGET_LIST[@]}"; do
    dirs="$(payload_dirs "$t")"
    # shellcheck disable=SC2086
    tar -czf "$STAGE/payload/$t.tar.gz" -C "$RES/$t" $dirs
    info "payload/${t}.tar.gz（${dirs}）"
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
        [ -x "$WIN_TAR" ] || die "打 Windows 包需要 zip 命令（或 Windows 自带的 tar.exe）"
        "$WIN_TAR" -a -c -f "$OUT/$PKG.zip" -C "$WORK" "$PKG"
    fi
    info "完成：$OUT/$PKG.zip"
else
    tar -czf "$OUT/$PKG.tar.gz" -C "$WORK" "$PKG"
    info "完成：$OUT/$PKG.tar.gz"
fi
