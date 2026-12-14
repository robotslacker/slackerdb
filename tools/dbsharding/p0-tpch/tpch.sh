#!/usr/bin/env bash
# dbsharding P0：TPC-H 阶段 SQL 测试的控制脚本，在控制机（driver）上运行。说明见同目录 README.md。
#
#   tpch.sh load <sf>    启动单节点集群，生成 TPC-H 并写入数据湖（可中断后重跑，从断点继续），然后停止
#   tpch.sh run          按 WORKERS 里最大的数启动集群，依次跑单机基线与 sharding 阶段 SQL，然后停止
#   tpch.sh clean        删除 SHUFFLE 前缀下的全部临时文件
#   tpch.sh pack         把 results/ 打包成 results.tgz，发回分析
#
# 部署、启停节点沿用 tools/cluster-poc/e24：同一份 e24.env、hosts，先用 e24.sh deploy 发布。
set -u

HERE=$(cd "$(dirname "$0")" && pwd)
E24=$(cd "$HERE/../../cluster-poc/e24" && pwd)
[ -f "$E24/e24.env" ] || { echo "missing $E24/e24.env (see README.md)"; exit 2; }
# shellcheck disable=SC1091
. "$E24/e24.env"
HOSTS_FILE=${HOSTS_FILE:-$E24/hosts}
E24_RESULTS=${RESULTS:-$E24/results}
RESULTS=$HERE/results
JAVA=${JAVA:-java}
BUCKET=${BUCKET:?BUCKET}
PREFIX=${PREFIX:?PREFIX}
SHUFFLE=${SHUFFLE:-s3://$BUCKET/$PREFIX-shuffle}
QUERIES=${QUERIES:-Q1,Q6,Q5,Q3,Q9,Q18,QD}
WORKERS=${WORKERS:-1,2,4,6}
REPS=${REPS:-3}
BASELINE=${BASELINE:-true}
# 一个阶段最多同时有几个 worker 在执行（访问共享存储），0 = 全部。这是 sharding 对共享存储的并发上限，见设计文档 §5.7
CONCURRENCY=${CONCURRENCY:-0}
# 存储延迟探针：每隔多少毫秒对 SILO 做一次小对象写和读（与租约同样的请求），0 = 关闭
PROBE_MS=${PROBE_MS:-500}
# 每次执行结束、量完写出的字节数后删除它在 SHUFFLE 下的目录；KEEP_SHUFFLE=true 时保留（之后用 tpch.sh clean 删）
# dbserver 默认的 DuckDB 线程数是 memory_limit 的 GB 数 ÷ 10（20 GB 只有 2 个线程）。本测试统一用 8 个（PVE 节点是 8 vCPU），
# 基线和每个 worker 相同；e24.sh start 把它写进节点配置的 threads=。要改就在运行前 export DB_THREADS=...
export DB_THREADS=${DB_THREADS:-8}
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=5 -o ServerAliveInterval=30}
S3_HOSTPORT=$(awk '$1=="s3"{print $2}' "$HOSTS_FILE")
S3_ENDPOINT=http://$S3_HOSTPORT

NODES=()
while read -r role _id host pg _rest; do
    [ "$role" = node ] && NODES+=("$host:${pg:-5432}")
done < <(grep -v '^\s*#' "$HOSTS_FILE")
[ ${#NODES[@]} -gt 0 ] || { echo "no node lines in $HOSTS_FILE"; exit 2; }

log() { echo "$(date '+%F %T') $*"; }
is_local() { case "$1" in localhost|127.0.0.1) return 0 ;; *) return 1 ;; esac; }
on() {
    local host=$1; shift
    if is_local "$host"; then bash -c "$*"; else ssh $SSH_OPTS "$host" "bash -c $(printf '%q' "$*")"; fi
}
driver_cp() {
    [ -f "$E24_RESULTS/driver.cp" ] || { log "run $E24/e24.sh deploy first"; exit 1; }
    cat "$E24_RESULTS/driver.cp"
}

# dbgen 在 tpch 扩展里。节点不自动安装扩展，第一个节点（写入数据的主节点）上没有就装上：
# 给了 TPCH_EXT（与节点平台一致、解压后的 tpch.duckdb_extension）就复制过去，否则从 extensions.duckdb.org 下载。
install_tpch() {
    local host=${NODES[0]%:*} ver plat dir
    ver=v$(sed -n '/<artifactId>duckdb_jdbc</{n;s/.*<version>\([0-9]*\.[0-9]*\.[0-9]*\).*/\1/p;}' "$HERE/../../../dbserver/pom.xml")
    plat=$(on "$host" 'case $(uname -s)-$(uname -m) in Linux-x86_64) echo linux_amd64;; Linux-aarch64) echo linux_arm64;; Darwin-arm64) echo osx_arm64;; *) echo unknown;; esac')
    dir="\$HOME/.duckdb/extensions/$ver/$plat"
    if on "$host" "[ -s $dir/tpch.duckdb_extension ]"; then return 0; fi
    if [ -n "${TPCH_EXT:-}" ]; then
        on "$host" "mkdir -p $dir"
        if is_local "$host"; then cp "$TPCH_EXT" "/tmp/tpch.duckdb_extension.p0"; else scp -q $SSH_OPTS "$TPCH_EXT" "$host:/tmp/tpch.duckdb_extension.p0"; fi
        on "$host" "mv /tmp/tpch.duckdb_extension.p0 $dir/tpch.duckdb_extension"
    else
        on "$host" "mkdir -p $dir && curl -fsS -m 300 https://extensions.duckdb.org/$ver/$plat/tpch.duckdb_extension.gz | gunzip > $dir/tpch.duckdb_extension.part && mv $dir/tpch.duckdb_extension.part $dir/tpch.duckdb_extension" \
            || { log "$host: cannot download tpch $ver/$plat; set TPCH_EXT to a copy of https://extensions.duckdb.org/$ver/$plat/tpch.duckdb_extension.gz (gunzipped)"; return 1; }
    fi
    log "$host: tpch $ver/$plat installed"
}

do_load() {
    local sf=$1 cp ts
    cp=$(driver_cp)
    mkdir -p "$RESULTS"
    ts=$(date +%Y%m%d-%H%M%S)
    install_tpch || exit 1
    "$E24/e24.sh" start rest 1 || exit 1
    $JAVA -cp "$cp" "$HERE/ShardTpch.java" load "${NODES[0]}" "$sf" 2>&1 | tee "$RESULTS/load-$ts.log"
    local rc=${PIPESTATUS[0]}
    "$E24/e24.sh" stop
    return "$rc"
}

do_run() {
    local cp n=0 w ts nodes
    cp=$(driver_cp)
    mkdir -p "$RESULTS"
    for w in ${WORKERS//,/ }; do [ "$w" -gt "$n" ] && n=$w; done
    [ "$n" -le ${#NODES[@]} ] || { log "WORKERS needs $n nodes, hosts has ${#NODES[@]}"; exit 1; }
    nodes=$(IFS=,; echo "${NODES[*]:0:$n}")
    ts=$(date +%Y%m%d-%H%M%S)
    "$E24/e24.sh" start rest "$n" || exit 1
    : "${AWS_ACCESS_KEY_ID:?}" "${AWS_SECRET_ACCESS_KEY:?}"
    $JAVA -cp "$cp" -Dqueries="$QUERIES" -Dworkers="$WORKERS" -Dreps="$REPS" -Dbaseline="$BASELINE" \
        -Dcleaner="$HERE/tpch.sh" -Dkeep="${KEEP_SHUFFLE:-false}" \
        -Dconcurrency="$CONCURRENCY" -Dprobe="$PROBE_MS" -Ds3.endpoint="$S3_ENDPOINT" \
        "$HERE/ShardTpch.java" run "$RESULTS" "$SHUFFLE" "$nodes" 2>&1 | tee "$RESULTS/run-$ts.log"
    local rc=${PIPESTATUS[0]}
    # 各节点日志里与本次有关的告警和错误，一并带回
    local i=0 line role id host
    while read -r role id host _; do
        [ "$role" = node ] || continue
        [ $i -lt "$n" ] || break
        on "$host" "grep -E 'WARN|ERROR' ${REMOTE_DIR:-/opt/e24}/nodes/$id/node.log | tail -200" > "$RESULTS/run-$ts.$id.warn.log" 2>/dev/null
        i=$((i + 1))
    done < <(grep -v '^\s*#' "$HOSTS_FILE")
    "$E24/e24.sh" stop
    return "$rc"
}

# S3 上没有目录：列出前缀下的对象（每次最多 1000 个）逐个删除，直到列表为空。需要 python3（编码对象名）
do_clean() {
    : "${AWS_ACCESS_KEY_ID:?}" "${AWS_SECRET_ACCESS_KEY:?}"
    local rest=${SHUFFLE#s3://} bucket prefix keys total=0 n
    bucket=${rest%%/*}; prefix=${rest#*/}
    [ -n "$prefix" ] && [ "$prefix" != "$rest" ] || { log "refusing to clean a whole bucket: $SHUFFLE"; exit 1; }
    while :; do
        keys=$(curl -fsS -G --aws-sigv4 "aws:amz:us-east-1:s3" --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
            --data-urlencode "list-type=2" --data-urlencode "prefix=$prefix/" "$S3_ENDPOINT/$bucket" \
            | grep -o '<Key>[^<]*</Key>' | sed 's/<Key>\(.*\)<\/Key>/\1/') || { log "list failed"; exit 1; }
        [ -z "$keys" ] && break
        n=$(printf '%s\n' "$keys" | wc -l | tr -d ' ')
        # SigV4 要求路径里除 / 和不保留字符外都按百分号编码（分区目录名里有 =），curl 不替我们做
        printf '%s\n' "$keys" | python3 -c 'import sys, urllib.parse; [print(urllib.parse.quote(k.rstrip("\n"), safe="/-_.~")) for k in sys.stdin]' \
            | xargs -P 8 -I{} curl -fsS -X DELETE --aws-sigv4 "aws:amz:us-east-1:s3" \
            --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" "$S3_ENDPOINT/$bucket/{}" || { log "delete failed"; exit 1; }
        total=$((total + n))
    done
    log "deleted $total objects under $SHUFFLE/"
}

case "${1:-}" in
    load)  do_load "${2:?sf}" ;;
    run)   do_run ;;
    clean) do_clean ;;
    pack)  tar -czf "$HERE/results.tgz" -C "$HERE" results && log "$HERE/results.tgz $(du -h "$HERE/results.tgz" | cut -f1)" ;;
    *)     sed -n '2,9p' "$0"; exit 2 ;;
esac
