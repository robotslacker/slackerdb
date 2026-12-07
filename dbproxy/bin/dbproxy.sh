#!/bin/bash

# checking java home ...
# 查找顺序：SLACKERDB_JAVA_HOME -> 包内的 jdk/（安装器安装的目录里一定有）-> JAVA_HOME -> PATH 上的 java
_SLACKERDB_APP_HOME="$(cd "$(dirname "$0")/.." && pwd)"
if [ -n "$SLACKERDB_JAVA_HOME" ]; then
    _SLACKERDB_JAVA="$SLACKERDB_JAVA_HOME/bin/java"
elif [ -x "$_SLACKERDB_APP_HOME/jdk/bin/java" ]; then
    _SLACKERDB_JAVA="$_SLACKERDB_APP_HOME/jdk/bin/java"
elif [ -n "$JAVA_HOME" ]; then
    _SLACKERDB_JAVA="$JAVA_HOME/bin/java"
else
    _SLACKERDB_JAVA="java"
fi

# jar 名不写死版本号：在切到包根之后按 glob 解析（见文件末尾 resolve_app_name）。
# 改造前这里写死 0.2.3，而发行装配的资源过滤并不会替换它，每次发版都要手工改脚本。
APP_NAME=jlib/slackerdb-dbproxy-standalone.jar
PID_FILE=pid/slackerdb-dbproxy.pid

# JVM options for the proxy itself. Managed database instances inherit these by default;
# override them with instance_jvm_options in the config file or per instance with
# `create --javavm_options`. Example:
#   export DBPROXY_JAVA_OPTS="-Xms256m -Xmx1g -XX:+UseG1GC"

usage(){
  echo ""
  echo "*********************************************************"
  echo "please use command: sh dbproxy.sh [start|stop|status]"
  echo "*********************************************************"
  echo ""
  exit 1
}

# ---------------------------------------------------------------------------
# 带超时执行 + 优雅升级（Linux / macOS 通用）
#
# macOS 自带系统没有 timeout(1)（只有 brew 安装 GNU coreutils 后才有 gtimeout）。
# 原先 stop() 直接调用 `timeout 30 ...`，在 macOS 上会得到 "command not found"，
# 优雅停止被跳过、紧接着就 kill -9。这里不再依赖任何外部 timeout 实现：
#   - 命令放后台执行；
#   - 看门狗等满指定秒数后先 SIGTERM，宽限 5 秒再 SIGKILL；
#   - 命令若提前退出，立即收掉看门狗，不会白等。
# 这样同一段脚本在 Linux 与 macOS 上语义完全一致。
# ---------------------------------------------------------------------------
db_run_with_timeout() {
    db_rwt_seconds=$1
    shift

    "$@" &
    db_rwt_child=$!

    (
        db_rwt_waited=0
        while [ "${db_rwt_waited}" -lt "${db_rwt_seconds}" ]; do
            if ! kill -0 "${db_rwt_child}" 2>/dev/null; then
                exit 0
            fi
            sleep 1
            db_rwt_waited=$((db_rwt_waited + 1))
        done

        # 到时：先请求优雅退出，宽限 5 秒，仍未退出才强杀。
        kill -TERM "${db_rwt_child}" 2>/dev/null || exit 0
        db_rwt_waited=0
        while [ "${db_rwt_waited}" -lt 5 ]; do
            if ! kill -0 "${db_rwt_child}" 2>/dev/null; then
                exit 0
            fi
            sleep 1
            db_rwt_waited=$((db_rwt_waited + 1))
        done
        kill -KILL "${db_rwt_child}" 2>/dev/null
    ) &
    db_rwt_watchdog=$!

    wait "${db_rwt_child}"
    db_rwt_status=$?

    # 命令正常退出时看门狗通常还在 sleep；主动收掉，避免留下后台进程。
    kill "${db_rwt_watchdog}" 2>/dev/null
    wait "${db_rwt_watchdog}" 2>/dev/null

    return "${db_rwt_status}"
}

getPid(){
    local pid_file="${PID_FILE}"

    # 检查 PID 文件是否存在
    if [ ! -f "$pid_file" ]; then
        echo 0
        return
    fi

    # 读取 PID 并验证是否为数字
    local pid
    pid=$(tr -d ' ' < "$pid_file" 2>/dev/null) # 去除空格
    if ! [[ "$pid" =~ ^[0-9]+$ ]]; then
        echo 0
        return
    fi

    if kill -0 "$pid" >/dev/null 2>&1; then
        # 进程存在
        echo ${pid}
        return
    else
        # 进程不存在
        echo 0
        return
    fi
}

start(){
    pid=$(getPid)
    if [ ${pid} -ne 0 ]; then
        echo ""
        echo "*********************************************"
        echo "${APP_NAME} is already running, Pid is ${pid} ."
        echo "*********************************************"
        echo ""
    else
        mkdir -p pid
        mkdir -p logs
        ${_SLACKERDB_JAVA} ${DBPROXY_JAVA_OPTS} -jar "$APP_NAME" \
            --daemon true \
            --conf conf/dbproxy.conf \
            --pid  ${PID_FILE} \
            start > /dev/null
        # 等待3秒的进程启动时间
        sleep 3
        pid=$(getPid)
        if [ ${pid} -ne 0 ]; then
            echo ""
            echo "*********************************************"
            echo "${APP_NAME} is running, Pid is ${pid}."
            echo "*********************************************"
            echo ""
        else
            echo ""
            echo "*********************************************"
            echo "${APP_NAME} is not running."
            echo "*********************************************"
            echo ""
        fi
    fi
}

stop(){
    pid=$(getPid)
    if [ "${pid}" -eq 0 ]; then
        echo ""
        echo "*********************************************"
        echo "${APP_NAME} is not running."
        echo "*********************************************"
        echo ""
        return
    fi

    # 先走服务自带的优雅停止；最多等 30 秒，不依赖 timeout/gtimeout。
    # shellcheck disable=SC2086
    db_run_with_timeout 30 \
        "${_SLACKERDB_JAVA}" ${DBPROXY_JAVA_OPTS} -jar "${APP_NAME}" \
        --conf conf/dbproxy.conf \
        stop > /dev/null
    _stop_client_status=$?

    pid=$(getPid)
    if [ "${pid}" -ne 0 ]; then
        # 优雅停止没有生效（超时、或客户端连不上/报错）：先 SIGTERM，给 10 秒收尾，仍不退才 SIGKILL。
        echo "${APP_NAME} is still running after the graceful stop request (client exit ${_stop_client_status}). Sending SIGTERM to Pid ${pid}."
        kill -TERM "${pid}" 2>/dev/null
        db_rwt_waited=0
        while [ "${db_rwt_waited}" -lt 10 ] && kill -0 "${pid}" 2>/dev/null; do
            sleep 1
            db_rwt_waited=$((db_rwt_waited + 1))
        done
        if kill -0 "${pid}" 2>/dev/null; then
            echo "${APP_NAME} ignored SIGTERM. Sending SIGKILL to Pid ${pid}."
            kill -KILL "${pid}" 2>/dev/null
            # 强杀后给它一点时间消失，避免状态行误报"还在跑"。
            db_rwt_waited=0
            while [ "${db_rwt_waited}" -lt 5 ] && kill -0 "${pid}" 2>/dev/null; do
                sleep 1
                db_rwt_waited=$((db_rwt_waited + 1))
            done
        fi
    fi

    pid=$(getPid)
    if [ "${pid}" -ne 0 ]; then
        echo ""
        echo "*********************************************"
        echo "${APP_NAME} could not be stopped, Pid is ${pid}."
        echo "*********************************************"
        echo ""
    else
        echo ""
        echo "*********************************************"
        echo "${APP_NAME} stopped."
        echo "*********************************************"
        echo ""
    fi
}


status(){
    pid=$(getPid)
    if [ ${pid} -ne 0 ]; then
        ${_SLACKERDB_JAVA} ${DBPROXY_JAVA_OPTS} -jar "$APP_NAME" \
            --conf conf/dbproxy.conf \
            status
        echo ""
        echo "*********************************************"
        echo "${APP_NAME} is running, Pid is ${pid}."
        echo "*********************************************"
        echo ""
    else
        echo ""
        echo "*********************************************"
        echo "${APP_NAME} is not running."
        echo "*********************************************"
        echo ""
    fi
}

resolve_app_name(){
    for _jar in jlib/slackerdb-dbproxy-*-standalone.jar; do
        if [ -f "$_jar" ]; then
            APP_NAME="$_jar"
            return 0
        fi
    done
    echo "[dbproxy] jar not found: expected jlib/slackerdb-dbproxy-<version>-standalone.jar" 1>&2
    exit 255
}

SCRIPT_PATH="$(cd "$(dirname "$0")" && pwd)"
# 必须加引号：安装路径里有空格（macOS 上很常见）时，不加引号的 cd 会失败
cd "${SCRIPT_PATH}/.." || exit 255
resolve_app_name
case "$1" in
    "start")
     start
     ;;
    "stop")
     stop
     ;;
    "status")
     status
     ;;
    *)
    usage
    ;;
esac
