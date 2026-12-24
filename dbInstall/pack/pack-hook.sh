#!/usr/bin/env bash
# SlackerDB 的打包校验（pack.sh 调用）：离线 DuckDB 扩展必须齐全，且与 dbserver 打包的 DuckDB 版本、目标平台一致，否则直接失败。
# 版本和平台从扩展文件末尾的元数据读取，发布者不用按版本建目录：
#   <RESOURCE_DIR>/<linux_amd64|linux_arm64|windows_amd64>/extensions/*.duckdb_extension
# 打进包里时整理成 DuckDB 的 extension_directory 结构：extensions/v<版本>/<平台>/*.duckdb_extension
#
# pack.sh 提供的环境变量：HOST、TARGETS（空格分隔）、RESOURCE_DIR、COMMON_DIR（解开的 dist）、STAGE、
# PAYLOAD_DIR（即将打进平台 payload 的副本）、PACK_LANG（zh/en）。
# 无法从 jar 中识别 DuckDB 版本时，可以用 DUCKDB_VERSION=2.0.1 指定。
set -euo pipefail

t() { if [ "${PACK_LANG:-en}" = zh ]; then printf '%s\n' "$1"; else printf '%s\n' "$2"; fi; }
fail() { echo "pack-hook: $(t "$1" "$2")" >&2; exit 1; }

duckdb_platform() {
    case "$1" in
        linux-x64) echo linux_amd64 ;;
        linux-aarch64) echo linux_arm64 ;;
        windows-x64) echo windows_amd64 ;;
        *) fail "未知平台 $1" "unknown platform $1" ;;
    esac
}

version="${DUCKDB_VERSION:-}"
if [ -z "$version" ]; then
    [ -n "${COMMON_DIR:-}" ] || fail "没有通用程序文件（COMMON_DIR），无法确定 DuckDB 版本；请设置 DUCKDB_VERSION" "no program files (COMMON_DIR), cannot tell the DuckDB version; set DUCKDB_VERSION"
    jar="$(ls "$COMMON_DIR"/jlib/slackerdb-dbserver-*-standalone.jar 2>/dev/null | head -1 || true)"
    [ -n "$jar" ] || fail "dist 中没有 jlib/slackerdb-dbserver-*-standalone.jar" "the dist has no jlib/slackerdb-dbserver-*-standalone.jar"
    # Spring Boot 可执行 jar：BOOT-INF/lib/duckdb_jdbc-<x.y.z.n>.jar；shade 的 jar：pom.properties
    v="$(unzip -l "$jar" 2>/dev/null | grep -oE 'duckdb_jdbc-[0-9]+(\.[0-9]+)+\.jar' | head -1 | sed -E 's/duckdb_jdbc-(.*)\.jar/\1/' || true)"
    if [ -z "$v" ]; then
        v="$(unzip -p "$jar" META-INF/maven/org.duckdb/duckdb_jdbc/pom.properties 2>/dev/null | sed -n 's/^version=//p' | tr -d '\r' || true)"
    fi
    [ -n "$v" ] || fail "无法从 $jar 识别 DuckDB 版本；请设置 DUCKDB_VERSION" "cannot tell the DuckDB version from $jar; set DUCKDB_VERSION"
    # JDBC 驱动版本 = DuckDB 版本 + 一位修订号（2.0.1.0 → 2.0.1）
    version="$(echo "$v" | cut -d. -f1-3)"
fi
echo "pack-hook: $(t "dbserver 使用 DuckDB v$version" "dbserver uses DuckDB v$version")"

version="${version#v}"

REQUIRED="httpfs ducklake postgres_scanner sqlite_scanner quack autocomplete"

ext_use() {
    case "$1" in
        httpfs) t "访问 S3、读写加密库" "S3 access, encrypted databases" ;;
        ducklake) t "DuckLake（standalone-lake、cluster-lake）" "DuckLake (standalone-lake, cluster-lake)" ;;
        postgres_scanner) t "PostgreSQL 元数据库" "PostgreSQL metadata databases" ;;
        sqlite_scanner) t "SQLite 元数据库" "SQLite metadata databases" ;;
        quack) t "Quack 元数据库" "Quack metadata databases" ;;
        moraine) t "moraine 元数据库（安装时的默认类型）" "moraine metadata databases (the default when installing)" ;;
        # dbDesk SQL 控制台的补全与格式化（sql_auto_complete / duckdb_format_sql，D7）
        autocomplete) t "dbDesk SQL 控制台的补全和格式化" "completion and formatting in the dbDesk SQL console" ;;
    esac
}

# 扩展文件末尾的元数据：从文件尾往前第 $2 字节起的 32 字节，不足的部分是 \0
#   288 = 标志（固定为 4），320 = 平台，352 = DuckDB 版本，416 = ABI（C_STRUCT 的扩展不绑定 DuckDB 版本）
footer() { tail -c "$2" "$1" | head -c 32 | LC_ALL=C tr -cd '[:print:]'; }

# 有问题的全部报告完再失败
problems=0
problem() { problems=$((problems + 1)); echo "pack-hook: $(t "$1" "$2")" >&2; }

check_extension() {   # <文件> <平台>
    local file="$1" plat="$2" v
    if [ "$(footer "$file" 288)" != 4 ]; then
        problem "$file 不是 DuckDB 扩展（下载不完整，或没有解压）" "$file is not a DuckDB extension (incomplete download, or still compressed)"
        return
    fi
    v="$(footer "$file" 320)"
    [ "$v" = "$plat" ] || problem "$file 是 $v 平台的扩展，这个目录要放 $plat 平台的" "$file is built for $v, this directory is for $plat"
    v="$(footer "$file" 352)"
    [ "$(footer "$file" 416)" = C_STRUCT ] || [ "$v" = "v$version" ] ||
        problem "$file 是 DuckDB $v 的扩展，dbserver 使用 v${version}，请换成同版本的文件" "$file is built for DuckDB $v but dbserver uses v$version, replace it with one of that version"
}

# silo（可选）：有的话必须是这个平台的可执行文件。从文件头读出处理器类型
check_silo() {   # <平台> <资源平台>
    local dir="$RESOURCE_DIR/$2/silo" old="$RESOURCE_DIR/silo/$2" name=silo want kind machine
    [ "$1" != windows-x64 ] || name=silo.exe
    if [ ! -f "$dir/$name" ]; then
        if [ -n "$(find "$dir" -type f ! -name '*.placeholder' ! -name .DS_Store 2>/dev/null | head -n 1)" ]; then
            problem "$dir 里有文件，但没有 ${name}：把 silo 的发行包解压到这个目录，不要多套一层目录、不要改名" \
                    "$dir has files but no ${name}: unpack the silo release into this directory, without another directory level and without renaming"
        elif [ -f "$old/$name" ]; then
            problem "缺少 $dir/$name" "missing $dir/$name"
            t "     准备：文件还在旧的目录里，移过来：mkdir -p \"$dir\" && cp -a \"$old/.\" \"$dir/\" && rm -r \"$old\"" \
              "     How:  the files are still in the old directory, move them: mkdir -p \"$dir\" && cp -a \"$old/.\" \"$dir/\" && rm -r \"$old\"" >&2
        else
            echo "pack-hook: $(t "提示：没有 ${dir}/${name}，$1 节点不能部署 silo（只能使用已有的 S3）" "note: no ${dir}/${name}, silo cannot be deployed on $1 nodes (only existing S3 storage)")"
        fi
        return 0
    fi
    hex() { od -An -tx1 -j "$1" -N "$2" "$dir/$name" | tr -d ' \n'; }
    case "$1" in linux-x64) want=3e00 ;; linux-aarch64) want=b700 ;; *) want=6486 ;; esac
    machine=""
    if [ "$1" = windows-x64 ]; then
        if [ "$(hex 0 2)" = 4d5a ]; then
            kind="$(hex 60 4)"   # PE 头的位置，小端
            machine="$(hex $((16#${kind:6:2}${kind:4:2}${kind:2:2}${kind:0:2} + 4)) 2)"
        fi
    elif [ "$(hex 0 4)" = 7f454c46 ]; then
        machine="$(hex 18 2)"
    fi
    if [ "$machine" = "$want" ]; then
        echo "pack-hook: $1 silo OK"
    else
        problem "$dir/$name 不是 $1 平台的可执行文件，请换成 $2 的 silo" "$dir/$name is not an executable for $1, replace it with silo for $2"
    fi
}

for p in $TARGETS; do
    check_silo "$p" "$(duckdb_platform "$p")"
    plat="$(duckdb_platform "$p")"
    dir="$RESOURCE_DIR/$plat/extensions"
    before=$problems
    lacking=""
    # 以前用过的资源目录里还有文件：提示移动命令，不重复给出下载方法
    old="$RESOURCE_DIR/extensions/$plat"
    [ -n "$(compgen -G "$old/*.duckdb_extension" || true)" ] || old="$RESOURCE_DIR/$p/extensions/v$version/$plat"
    in_old=0
    # Windows 上没有 moraine 也能用其他类型的元数据库，只提示
    for ext in $REQUIRED moraine; do
        file="$dir/$ext.duckdb_extension"
        [ ! -f "$file" ] || continue
        if [ -f "$file.gz" ]; then
            problem "$file.gz 还没有解压：执行 gunzip \"$file.gz\"" "$file.gz is still compressed: run gunzip \"$file.gz\""
            continue
        fi
        if [ -f "$old/$ext.duckdb_extension" ]; then
            problem "缺少 $file" "missing $file"
            in_old=1
            continue
        fi
        if [ "$ext" = moraine ] && [ "$p" = windows-x64 ]; then
            echo "pack-hook: $(t "提示：没有 ${file}，Windows 节点不能使用 moraine 元数据库" "note: no $file, Windows nodes cannot use moraine metadata")"
            continue
        fi
        problem "缺少 $file" "missing $file"
        t "     内容：DuckDB v$version 的 $ext 扩展（${plat}），用途：$(ext_use "$ext")" \
          "     What: extension $ext of DuckDB v$version ($plat), used for $(ext_use "$ext")" >&2
        if [ "$ext" = moraine ]; then
            t "     准备：使用 SlackerDB 的 moraine 分支构建的文件，见 $file.placeholder" \
              "     How:  use the file built from SlackerDB's moraine branch, see $file.placeholder" >&2
        else
            lacking="$lacking $ext"
        fi
    done
    if [ $in_old -eq 1 ]; then
        t "     准备：扩展还在旧的目录里，移过来：mkdir -p \"$dir\" && mv \"$old\"/*.duckdb_extension \"$dir/\"" \
          "     How:  extensions are still in the old directory, move them: mkdir -p \"$dir\" && mv \"$old\"/*.duckdb_extension \"$dir/\"" >&2
    fi
    if [ -n "$lacking" ]; then
        {
            t "     准备${lacking}：在能联网的机器上下载并解压，可以直接执行：" "     How to get$lacking: download and decompress them on a machine with internet access:"
            echo "       mkdir -p \"$dir\""
            echo "       for e in$lacking; do curl -fsSL https://extensions.duckdb.org/v$version/$plat/\$e.duckdb_extension.gz | gunzip > \"$dir/\$e.duckdb_extension\"; done"
        } >&2
    fi
    for file in "$dir"/*.duckdb_extension; do
        [ ! -f "$file" ] || check_extension "$file" "$plat"
    done
    [ $problems -eq $before ] || continue
    # 整理成 extension_directory 的结构（只动包里的副本）
    work="$PAYLOAD_DIR/$p/extensions"
    rm -rf "$work"
    mkdir -p "$work/v$version/$plat"
    cp "$dir"/*.duckdb_extension "$work/v$version/$plat/"
    echo "pack-hook: $(t "$p 扩展 OK" "$p extensions OK") ($(ls "$work/v$version/$plat" | wc -l | tr -d ' '))"
done
[ $problems -eq 0 ]
