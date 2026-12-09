#!/usr/bin/env bash
# SlackerDB 的打包校验（pack.sh 调用）：离线 DuckDB 扩展必须与 dbserver 打包的 DuckDB 版本一致，否则直接失败。
#
# pack.sh 提供的环境变量：HOST、TARGETS（空格分隔）、RESOURCE_DIR、COMMON_DIR（解开的 dist）、STAGE。
# 无法从 jar 中识别 DuckDB 版本时，可以用 DUCKDB_VERSION=2.0.1 指定。
set -euo pipefail

fail() { echo "pack-hook: $*" >&2; exit 1; }

duckdb_platform() {
    case "$1" in
        linux-x64) echo linux_amd64 ;;
        linux-aarch64) echo linux_arm64 ;;
        windows-x64) echo windows_amd64 ;;
        *) fail "未知平台 $1" ;;
    esac
}

version="${DUCKDB_VERSION:-}"
if [ -z "$version" ]; then
    [ -n "${COMMON_DIR:-}" ] || fail "没有通用程序文件（COMMON_DIR），无法确定 DuckDB 版本；请设置 DUCKDB_VERSION"
    jar="$(ls "$COMMON_DIR"/jlib/slackerdb-dbserver-*-standalone.jar 2>/dev/null | head -1 || true)"
    [ -n "$jar" ] || fail "dist 中没有 jlib/slackerdb-dbserver-*-standalone.jar"
    # Spring Boot 可执行 jar：BOOT-INF/lib/duckdb_jdbc-<x.y.z.n>.jar；shade 的 jar：pom.properties
    v="$(unzip -l "$jar" 2>/dev/null | grep -oE 'duckdb_jdbc-[0-9]+(\.[0-9]+)+\.jar' | head -1 | sed -E 's/duckdb_jdbc-(.*)\.jar/\1/' || true)"
    if [ -z "$v" ]; then
        v="$(unzip -p "$jar" META-INF/maven/org.duckdb/duckdb_jdbc/pom.properties 2>/dev/null | sed -n 's/^version=//p' | tr -d '\r' || true)"
    fi
    [ -n "$v" ] || fail "无法从 $jar 识别 DuckDB 版本；请设置 DUCKDB_VERSION"
    # JDBC 驱动版本 = DuckDB 版本 + 一位修订号（2.0.1.0 → 2.0.1）
    version="$(echo "$v" | cut -d. -f1-3)"
fi
echo "pack-hook: dbserver 使用 DuckDB v$version"

for t in $TARGETS; do
    plat="$(duckdb_platform "$t")"
    dir="$RESOURCE_DIR/$t/extensions"
    [ -d "$dir" ] || fail "$t：缺少 $dir"
    want="$dir/v$version/$plat"
    if [ ! -d "$want" ] || [ -z "$(ls -A "$want" 2>/dev/null)" ]; then
        found="$(ls "$dir" 2>/dev/null | tr '\n' ' ')"
        fail "$t：扩展目录应为 extensions/v$version/$plat/（DuckDB 版本 v$version），实际为：${found:-空}"
    fi
    # autocomplete：dbDesk SQL 控制台的补全与格式化（sql_auto_complete / duckdb_format_sql，D7）
    for ext in httpfs ducklake postgres_scanner autocomplete; do
        ls "$want"/$ext.duckdb_extension* >/dev/null 2>&1 || fail "$t：缺少扩展 $ext（$want）"
    done
    extra="$(ls "$dir" | grep -v "^v$version\$" || true)"
    [ -z "$extra" ] || fail "$t：extensions/ 下有其他版本的目录：$extra（只能有 v$version）"
    echo "pack-hook: $t 扩展 OK（$(ls "$want" | wc -l | tr -d ' ') 个）"
done
