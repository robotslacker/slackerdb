#!/bin/sh
#
# dbcli 启动器（Linux / macOS）
#
# 布局约定：
#   发行包：<dist>/bin/dbcli.sh       -> 包根 <dist>/      jar 在 jlib/
#   开发树：dbcli/bin/dbcli.sh        -> 模块根 dbcli/     jar 在 target/
# 因此脚本先切到"包根"，再按 jlib/ -> target/ 的顺序找 jar。
#
# 本脚本只做一件事：把所有参数**原样透传**给 dbcli（与 dbserver.sh 的 UX 一致）。
# 后台/停止/状态是 dbcli 自己的子命令，因此这里不需要 pid/taskkill 那套 shell 逻辑：
#
#   bin/dbcli.sh start --execute soak.sql --daemon true --pidfile pid/dbcli.pid
#   bin/dbcli.sh status --pidfile pid/dbcli.pid
#   bin/dbcli.sh stop   --pidfile pid/dbcli.pid
#
# （也可以直接把 jar 当普通命令行工具用：dbcli --execute soak.sql …）
#
# 没有配置文件：dbcli 是纯命令行工具，不需要多驱动注册表之类的配置。
# 字符集/超时/输出格式走命令行参数与脚本内的 _SET。

SCRIPT_PATH=$(cd "$(dirname "$0")" && pwd)
cd "${SCRIPT_PATH}/.." || exit 1

# 选 java：SLACKERDB_JAVA_HOME -> JAVA_HOME -> PATH 上的 java
if [ -n "${SLACKERDB_JAVA_HOME}" ]; then
    _DBCLI_JAVA="${SLACKERDB_JAVA_HOME}/bin/java"
elif [ -n "${JAVA_HOME}" ]; then
    _DBCLI_JAVA="${JAVA_HOME}/bin/java"
else
    _DBCLI_JAVA=java
fi

# jar 名不要硬编版本号：用 glob 取第一个匹配
JAR_FILE=""
for f in jlib/slackerdb-dbcli-*.jar; do
    if [ -f "$f" ]; then
        JAR_FILE="$f"
        break
    fi
done
if [ -z "${JAR_FILE}" ]; then
    for f in target/slackerdb-dbcli-*-standalone.jar; do
        if [ -f "$f" ]; then
            JAR_FILE="$f"
            break
        fi
    done
fi
if [ -z "${JAR_FILE}" ]; then
    echo "[dbcli] jar not found. Expected jlib/slackerdb-dbcli-*.jar or target/slackerdb-dbcli-*-standalone.jar" 1>&2
    exit 1
fi

# shellcheck disable=SC2086
exec "${_DBCLI_JAVA}" ${DBCLI_JAVA_OPTS} -jar "${JAR_FILE}" "$@"

# 选 java：SLACKERDB_JAVA_HOME -> JAVA_HOME -> PATH 上的 java
if [ -n "${SLACKERDB_JAVA_HOME}" ]; then
    _DBCLI_JAVA="${SLACKERDB_JAVA_HOME}/bin/java"
elif [ -n "${JAVA_HOME}" ]; then
    _DBCLI_JAVA="${JAVA_HOME}/bin/java"
else
    _DBCLI_JAVA=java
fi

# jar 名不要硬编版本号：用 glob 取第一个匹配
JAR_FILE=""
for f in jlib/slackerdb-dbcli-*.jar; do
    if [ -f "$f" ]; then
        JAR_FILE="$f"
        break
    fi
done
if [ -z "${JAR_FILE}" ]; then
    for f in target/slackerdb-dbcli-*-standalone.jar; do
        if [ -f "$f" ]; then
            JAR_FILE="$f"
            break
        fi
    done
fi
if [ -z "${JAR_FILE}" ]; then
    echo "[dbcli] jar not found. Expected jlib/slackerdb-dbcli-*.jar or target/slackerdb-dbcli-*-standalone.jar" 1>&2
    exit 1
fi

# shellcheck disable=SC2086
exec "${_DBCLI_JAVA}" ${DBCLI_JAVA_OPTS} -jar "${JAR_FILE}" "$@"
