#!/bin/bash

# switch to the distribution root (bin/..)
cd "$(dirname "$0")/.." || exit 1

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

# DbDesk is an independent management UI; it does not start or manage dbserver.
exec "$_SLACKERDB_JAVA" -jar "jlib/slackerdb-dbdesk-0.2.3-standalone.jar" "$@"
