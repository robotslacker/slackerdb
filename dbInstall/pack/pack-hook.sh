#!/usr/bin/env bash
# SlackerDB 的打包校验（pack.sh 调用）：离线 DuckDB 扩展必须与 dbserver 打包的 DuckDB 版本一致，否则直接失败。
#
# pack.sh 提供的环境变量：HOST、TARGETS（空格分隔）、RESOURCE_DIR、COMMON_DIR（解开的 dist）、STAGE、PACK_LANG（zh/en）。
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

ext_use() {
    case "$1" in
        httpfs) t "访问 S3、读写加密库" "S3 access, encrypted databases" ;;
        ducklake) t "DuckLake（standalone-lake、cluster-lake）" "DuckLake (standalone-lake, cluster-lake)" ;;
        postgres_scanner) t "PostgreSQL 元数据库" "PostgreSQL metadata databases" ;;
        # dbDesk SQL 控制台的补全与格式化（sql_auto_complete / duckdb_format_sql，D7）
        autocomplete) t "dbDesk SQL 控制台的补全和格式化" "completion and formatting in the dbDesk SQL console" ;;
    esac
}

# 有问题的全部报告完再失败
problems=0
problem() { problems=$((problems + 1)); echo "pack-hook: $(t "$1" "$2")" >&2; }

for p in $TARGETS; do
    plat="$(duckdb_platform "$p")"
    dir="$RESOURCE_DIR/$p/extensions"
    want="$dir/v$version/$plat"
    before=$problems
    lacking=""
    for ext in httpfs ducklake postgres_scanner autocomplete; do
        file="$want/$ext.duckdb_extension"
        [ ! -f "$file" ] || continue
        if [ -f "$file.gz" ]; then
            problem "$file.gz 还没有解压：执行 gunzip \"$file.gz\"" "$file.gz is still compressed: run gunzip \"$file.gz\""
            continue
        fi
        problem "缺少 $file" "missing $file"
        t "     内容：DuckDB v$version 的 $ext 扩展（${plat}），用途：$(ext_use "$ext")" \
          "     What: extension $ext of DuckDB v$version ($plat), used for $(ext_use "$ext")" >&2
        lacking="$lacking $ext"
    done
    if [ -n "$lacking" ]; then
        {
            t "     准备：在能联网的机器上下载并解压到上面的位置，可以直接执行：" "     How:  download and decompress them to the paths above on a machine with internet access:"
            echo "       mkdir -p \"$want\""
            echo "       for e in$lacking; do curl -fsSL https://extensions.duckdb.org/v$version/$plat/\$e.duckdb_extension.gz | gunzip > \"$want/\$e.duckdb_extension\"; done"
        } >&2
    fi
    # 其他版本的目录里只有占位文件时不算（不会打进包里）
    for other in "$dir"/*; do
        [ -e "$other" ] && [ "$other" != "$dir/v$version" ] || continue
        case "$other" in *.placeholder) continue ;; esac
        [ -n "$(find "$other" ! -type d ! -name '*.placeholder' ! -name .DS_Store | head -n 1 || true)" ] || continue
        problem "$other 与 dbserver 的 DuckDB 版本不符，请删除（$dir 下只能有 v${version}）" \
            "$other does not match the DuckDB version of dbserver, delete it (only v$version may be in $dir)"
    done
    [ $problems -gt $before ] || echo "pack-hook: $(t "$p 扩展 OK" "$p extensions OK") ($(find "$want" ! -type d ! -name '*.placeholder' | wc -l | tr -d ' '))"
done
[ $problems -eq 0 ]
