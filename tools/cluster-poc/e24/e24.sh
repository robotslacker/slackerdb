#!/usr/bin/env bash
# E24 多机负载分担测试的控制脚本，在控制机（driver）上运行。说明见 tools/cluster-poc/e24/README.md。
#
#   e24.sh check                 检查各机器（CPU、内存、架构、Java、磁盘、到 S3 的连通与带宽），判断是否满足要求
#   e24.sh deploy                编译本仓库，把运行包、moraine 扩展、节点配置、S3 凭据发到各节点
#   e24.sh load <rows> [batch]   经第一个节点写入测试数据（facts rows 行、dim 1000 行；每批默认 500 万行）
#   e24.sh start rest <n>        启动前 n 个节点（第一个节点先启动、成为主节点）
#   e24.sh stop                  停止所有节点
#   e24.sh run rest <n,n,...>    按最大的 n 启动集群、预热一次；对每个 n 只压前 n 个节点并采集资源
#   e24.sh report                汇总 results/ 下的全部结果到 results/report.md
#   e24.sh status                各节点进程与角色
#   e24.sh diag                  诊断：成员上短查询多出的延迟（抓 REST 包）、全表聚合的 CPU 利用（线程数对比、脱离 dbserver 的基线）
#
# 配置：同目录的 e24.env（从 e24.env.example 复制）与 hosts（从 hosts.example 复制）；
# S3 凭据只从环境变量 AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY 读取，deploy 时写到各节点 600 权限的 s3.env。
set -u

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
[ -f "$HERE/e24.env" ] || { echo "missing $HERE/e24.env (copy e24.env.example)"; exit 2; }
# shellcheck disable=SC1091
. "$HERE/e24.env"
HOSTS_FILE=${HOSTS_FILE:-$HERE/hosts}
RESULTS=${RESULTS:-$HERE/results}
REMOTE_DIR=${REMOTE_DIR:-/opt/e24}
REMOTE_JAVA=${REMOTE_JAVA:-java}
JAVA=${JAVA:-java}
BUCKET=${BUCKET:?BUCKET}
PREFIX=${PREFIX:-e24}
S3_HOSTPORT=$(awk '$1=="s3"{print $2}' "$HOSTS_FILE")
S3_ENDPOINT=http://$S3_HOSTPORT
THREADS_PER_NODE=${THREADS_PER_NODE:-4}
SECS=${SECS:-300}
WARM=${WARM:-180}
MIX=${MIX:-full:1,range:3,join:2,point:4}
JOPTS=${JOPTS:--Xmx4g}
MEMORY_LIMIT=${MEMORY_LIMIT:-20GB}
CACHE_MEM=${CACHE_MEM:-1GB}
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=5 -o ServerAliveInterval=30}

# hosts 文件：
#   s3     <host:port>
#   driver <host>
#   node   <id> <host> [pg_port] [rest_port]
NODE_IDS=(); NODE_HOSTS=(); NODE_PG=(); NODE_REST=()
while read -r role a b c d; do
    case "$role" in
        node) NODE_IDS+=("$a"); NODE_HOSTS+=("$b"); NODE_PG+=("${c:-5432}"); NODE_REST+=("${d:-18432}") ;;
    esac
done < <(grep -v '^\s*#' "$HOSTS_FILE")
N_NODES=${#NODE_IDS[@]}
[ "$N_NODES" -gt 0 ] || { echo "no node lines in $HOSTS_FILE"; exit 2; }

log() { echo "$(date '+%F %T') $*"; }
is_local() { case "$1" in localhost|127.0.0.1) return 0 ;; *) return 1 ;; esac; }
# 在某台机器上执行一段 bash；本机（localhost）不经 ssh
on() {
    local host=$1; shift
    if is_local "$host"; then bash -c "$*"; else ssh $SSH_OPTS "$host" "bash -c $(printf '%q' "$*")"; fi
}
copy_to() {
    local host=$1 src=$2 dst=$3
    if is_local "$host"; then cp "$src" "$dst"; else scp -q $SSH_OPTS "$src" "$host:$dst"; fi
}
unique_hosts() { printf '%s\n' "${NODE_HOSTS[@]}" | awk '!seen[$0]++'; }
node_dir() { echo "$REMOTE_DIR/nodes/$1"; }

sha() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -c1-64; else shasum -a 256 "$1" | cut -c1-64; fi; }

# ---------------------------------------------------------------- check
do_check() {
    mkdir -p "$RESULTS"
    local out=$RESULTS/check.txt s3host=${S3_HOSTPORT%:*} s3port=${S3_HOSTPORT#*:}
    {
        echo "== machines"
        printf '%-10s %-16s %-8s %5s %7s %-22s %10s %8s %s\n' id host arch cpus mem_gb java disk_free rtt_ms ntp
        for ((i = 0; i < N_NODES; i++)); do
            local host=${NODE_HOSTS[$i]} line
            line=$(on "$host" "
                arch=\$(uname -m); cpus=\$(getconf _NPROCESSORS_ONLN)
                mem=\$( (free -g 2>/dev/null | awk '/^Mem:/{print \$2}') || true); [ -n \"\$mem\" ] || mem=\$(( \$(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1073741824 ))
                java=\$($REMOTE_JAVA -version 2>&1 | head -1 | sed 's/.*version \"\\([^\"]*\\)\".*/\\1/')
                mkdir -p $REMOTE_DIR 2>/dev/null; disk=\$(df -h $REMOTE_DIR 2>/dev/null | tail -1 | awk '{print \$4}')
                rtt=\$(ping -c 3 -q $s3host 2>/dev/null | awk -F/ '/avg/{print \$5}')
                ntp=\$(timedatectl show -p NTPSynchronized --value 2>/dev/null || echo n/a)
                echo \"\$arch \$cpus \$mem \${java:-none} \${disk:-?} \${rtt:-?} \$ntp\"" 2>&1)
            printf '%-10s %-16s %s\n' "${NODE_IDS[$i]}" "$host" "$line"
        done
        echo
        echo "== S3 reachable from the driver"
        if curl -s -m 5 -o /dev/null -w '%{http_code}\n' "$S3_ENDPOINT/minio/health/live"; then :; else echo "cannot reach $S3_ENDPOINT"; fi
        if [ "${CHECK_BW:-1}" = 1 ]; then
            echo
            echo "== S3 download bandwidth: every node fetches the same ${BW_MB:-1024} MB object at once"
            local obj=$PREFIX-bwtest/blob code
            dd if=/dev/urandom of="$RESULTS/bw.blob" bs=1048576 count="${BW_MB:-1024}" 2>/dev/null
            code=$(curl -s -m 600 --aws-sigv4 "aws:amz:us-east-1:s3" --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
                -T "$RESULTS/bw.blob" "$S3_ENDPOINT/$BUCKET/$obj" -o "$RESULTS/bw.put" -w '%{http_code}')
            [ "$code" = 200 ] || echo "upload failed: HTTP $code $(head -c 300 "$RESULTS/bw.put" 2>/dev/null); curl $(curl -V | head -1 | cut -d' ' -f2) — if SILO says a header is not signed, this curl is too old for --aws-sigv4: use curl 8.x (RUNBOOK-PVE.md section 2)"
            rm -f "$RESULTS/bw.put"
            rm -f "$RESULTS/bw.blob"
            local pids=() tmp=$RESULTS/.bw
            rm -rf "$tmp"; mkdir -p "$tmp"
            for host in $(unique_hosts); do
                on "$host" "curl -s -m 900 --aws-sigv4 'aws:amz:us-east-1:s3' --user '$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY' \
                    -o /dev/null -w '%{speed_download}' '$S3_ENDPOINT/$BUCKET/$obj'" > "$tmp/$host" 2>&1 &
                pids+=($!)
            done
            wait "${pids[@]}"
            local sum=0
            for host in $(unique_hosts); do
                local bps; bps=$(cat "$tmp/$host"); bps=${bps%%.*}
                printf '%-16s %8.0f MB/s\n' "$host" "$(echo "${bps:-0} / 1048576" | bc -l)"
                sum=$((sum + ${bps:-0}))
            done
            printf 'all nodes together: %.0f MB/s\n' "$(echo "$sum / 1048576" | bc -l)"
            curl -s -m 60 --aws-sigv4 "aws:amz:us-east-1:s3" --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" \
                -X DELETE "$S3_ENDPOINT/$BUCKET/$obj" -o /dev/null
            rm -rf "$tmp"
        fi
    } | tee "$out"
    echo
    judge "$out" | tee -a "$out"
}

# 按 README 第 2 节的要求给出结论
judge() {
    local out=$1
    echo "== verdict"
    awk -v n="$N_NODES" -v tpn="$THREADS_PER_NODE" '
        /^== machines/ {m=1; next} /^$/ {m=0}
        m && $1 != "id" {
            k++; arch[$3]++; cpus=$4; mem=$5; java=$6
            if (k == 1) pc = cpus
            if (min == "" || cpus < min) min = cpus; if (cpus > max) max = cpus
            if (mem < 28) printf "FAIL %s: %s GB memory, need 32 GB\n", $1, mem
            if (cpus < 8) printf "FAIL %s: %s CPUs, need at least 8\n", $1, cpus
            split(java, v, "."); if (v[1] + 0 < 21) printf "FAIL %s: Java %s, need 21 or newer\n", $1, java
            if ($8 == "?") printf "WARN %s: cannot ping the S3 host\n", $1
            if ($9 == "no") printf "WARN %s: clock not NTP-synchronized (logs harder to correlate)\n", $1
        }
        /all nodes together:/ { bw = $4 }
        END {
            na = 0; for (a in arch) na++
            if (na > 1) print "FAIL: nodes have different CPU architectures; one moraine build per architecture would be needed"
            if (min != max) printf "WARN: CPU counts differ (%s..%s); the scaling curve is only clean on identical machines\n", min, max
            cap = 4 * (pc - 1 > 8 ? pc - 1 : 8)
            need = n * tpn
            if (need > cap) printf "WARN: primary %s has %d CPUs, its REST service allows %d connections; %d nodes x %d threads = %d exceed it (duckdb/ducklake#2026: ~5 s stalls). Lower THREADS_PER_NODE to %d or use a primary with more CPUs\n", "first node", pc, cap, n, tpn, need, int(cap / n)
            else printf "OK: REST connection limit of the primary (%d) covers %d nodes x %d threads\n", cap, n, tpn
            if (bw != "" && bw + 0 < 500) printf "WARN: S3 delivers %s MB/s to all nodes together; the first (cold) pass over the data will be slow, plan a longer WARM\n", bw
            if (bw != "") printf "INFO: S3 bandwidth to all nodes together %s MB/s\n", bw
        }' "$out"
}

# ---------------------------------------------------------------- deploy
classpath() {
    local mod=$1 file=$RESULTS/.$1.deps cp e m
    # package 与 build-classpath 放在同一次调用里：本地仓库（~/.m2）里没有 slackerdb 的 jar 时，同仓库模块只在本次构建中可解析
    (cd "$ROOT" && mvn -q ${MVN_FLAGS:-} -pl "$mod" -am package -DskipTests dependency:build-classpath -Dmdep.outputFile="$file") >/dev/null 2>&1 || return 1
    cp=$ROOT/$mod/target/classes
    IFS=: read -r -a parts < "$file"
    for e in "${parts[@]}"; do
        m=$(basename "$e" | sed -n 's/^slackerdb-\(.*\)-[0-9][0-9.]*\(-SNAPSHOT\)\{0,1\}\.jar$/\1/p')
        if [ -n "$m" ] && [ -d "$ROOT/$m/target/classes" ]; then cp=$cp:$ROOT/$m/target/classes; else cp=$cp:$e; fi
    done
    echo "$cp"
}

do_deploy() {
    : "${MORAINE_EXT:?MORAINE_EXT must point to the moraine.duckdb_extension for the platform of the nodes}"
    : "${AWS_ACCESS_KEY_ID:?}" "${AWS_SECRET_ACCESS_KEY:?}"
    mkdir -p "$RESULTS"
    log "building $(git -C "$ROOT" log --oneline -1)"
    (cd "$ROOT" && mvn -q ${MVN_FLAGS:-} -pl dbmoraine,dbserver -am package -DskipTests) > "$RESULTS/build.log" 2>&1 \
        || { log "build failed, see $RESULTS/build.log"; exit 1; }
    local cp bundle=$RESULTS/.bundle
    cp=$(classpath dbserver) || { log "classpath failed"; exit 1; }
    rm -rf "$bundle"; mkdir -p "$bundle/bundle/lib" "$bundle/bundle/classes"
    local rel=() e
    IFS=: read -r -a parts <<< "$cp"
    for e in "${parts[@]}"; do
        if [ -d "$e" ]; then
            local mod; mod=$(basename "$(dirname "$(dirname "$e")")")
            cp -R "$e" "$bundle/bundle/classes/$mod"; rel+=("classes/$mod")
        elif [ -f "$e" ]; then
            cp "$e" "$bundle/bundle/lib/"; rel+=("lib/$(basename "$e")")
        fi
    done
    (IFS=:; echo "${rel[*]}") > "$bundle/bundle/cp.txt"
    cp "$HERE/E24Load.java" "$HERE/sampler.sh" "$bundle/bundle/"
    git -C "$ROOT" log --oneline -1 > "$bundle/bundle/VERSION"
    tar -czf "$RESULTS/bundle.tgz" -C "$bundle" bundle
    rm -rf "$bundle"
    log "bundle $(du -h "$RESULTS/bundle.tgz" | cut -f1); extension sha256 $(sha "$MORAINE_EXT")"
    local host
    for host in $(unique_hosts); do
        (
            on "$host" "mkdir -p $REMOTE_DIR/nodes && rm -rf $REMOTE_DIR/bundle"
            copy_to "$host" "$RESULTS/bundle.tgz" "$REMOTE_DIR/bundle.tgz"
            on "$host" "cd $REMOTE_DIR && tar -xzf bundle.tgz && rm bundle.tgz"
            install_httpfs "$host"
            install_moraine "$host"
            on "$host" "umask 077; printf 'export AWS_ACCESS_KEY_ID=%q AWS_SECRET_ACCESS_KEY=%q\n' '$AWS_ACCESS_KEY_ID' '$AWS_SECRET_ACCESS_KEY' > $REMOTE_DIR/s3.env"
            log "deployed to $host: $(on "$host" "cat $REMOTE_DIR/bundle/VERSION; f=\$(ls \$HOME/.duckdb/extensions/*/*/moraine.duckdb_extension | head -1); sha256sum \$f 2>/dev/null | cut -c1-16 || shasum -a 256 \$f | cut -c1-16")"
        ) &
    done
    wait
    # 本地（控制机）也需要 classpath 来运行 E24Load
    echo "$cp" > "$RESULTS/driver.cp"
}

# DuckDB 扩展目录：$HOME/.duckdb/extensions/<版本>/<平台>（节点不配 extension_dir，用 DuckDB 的默认目录）
ext_dir() {
    local host=$1 ver plat
    ver=v$(sed -n '/<artifactId>duckdb_jdbc</{n;s/.*<version>\([0-9]*\.[0-9]*\.[0-9]*\).*/\1/p;}' "$ROOT/dbserver/pom.xml")
    plat=$(on "$host" 'case $(uname -s)-$(uname -m) in Linux-x86_64) echo linux_amd64;; Linux-aarch64) echo linux_arm64;; Darwin-arm64) echo osx_arm64;; *) echo unknown;; esac')
    echo "\$HOME/.duckdb/extensions/$ver/$plat"
}

# 集群模式只加载扩展目录里已有的 moraine，不安装：复制过去
install_moraine() {
    local host=$1 dir
    dir=$(ext_dir "$host")
    on "$host" "mkdir -p $dir"
    copy_to "$host" "$MORAINE_EXT" "/tmp/moraine.duckdb_extension.e24"
    on "$host" "mv /tmp/moraine.duckdb_extension.e24 $dir/moraine.duckdb_extension"
}

# 集群启动时执行 LOAD httpfs，只认本机扩展目录里已安装的 httpfs。没有就装上：
# 给了 HTTPFS_EXT（与节点平台一致的 httpfs.duckdb_extension）就复制过去，否则在节点上从 extensions.duckdb.org 下载。
install_httpfs() {
    local host=$1 ver plat dir
    dir=$(ext_dir "$host")
    ver=$(basename "$(dirname "$dir")"); plat=$(basename "$dir")
    if on "$host" "[ -s $dir/httpfs.duckdb_extension ]"; then return 0; fi
    if [ -n "${HTTPFS_EXT:-}" ]; then
        on "$host" "mkdir -p $dir"
        copy_to "$host" "$HTTPFS_EXT" "/tmp/httpfs.duckdb_extension.e24"
        on "$host" "mv /tmp/httpfs.duckdb_extension.e24 $dir/httpfs.duckdb_extension"
    else
        on "$host" "mkdir -p $dir && curl -fsS -m 300 https://extensions.duckdb.org/$ver/$plat/httpfs.duckdb_extension.gz | gunzip > $dir/httpfs.duckdb_extension.part && mv $dir/httpfs.duckdb_extension.part $dir/httpfs.duckdb_extension" \
            || { log "$host: cannot download httpfs $ver/$plat; set HTTPFS_EXT to a copy of https://extensions.duckdb.org/$ver/$plat/httpfs.duckdb_extension.gz (gunzipped)"; return 1; }
    fi
    log "$host: httpfs $ver/$plat installed"
}

# ---------------------------------------------------------------- nodes
write_conf() {
    local i=$1 mode=$2 id=${NODE_IDS[$1]} host=${NODE_HOSTS[$1]} dir
    # 节点地址取自 bind（具体地址），REST 端口取自 ducklake_meta 的 rest_port；forward 方式已移除
    [ "$mode" = rest ] || { log "mode $mode is not supported any more: the cluster always runs in REST mode"; return 1; }
    dir=$(node_dir "$id")
    on "$host" "mkdir -p $dir/home && cat > $dir/dbserver.conf <<EOF
data=lake
data_dir=:ducklake:
ducklake_meta=moraine:s3://$BUCKET/$PREFIX/lake?rest_port=${NODE_REST[$i]}
ducklake_path=us-east-1:$S3_ENDPOINT/$BUCKET/$PREFIX/data/
bind=$host
port=${NODE_PG[$i]}
log=$dir/node.log
log_level=${LOG_LEVEL:-INFO}
memory_limit=$MEMORY_LIMIT
$( [ -n "${DB_THREADS:-}" ] && echo "threads=$DB_THREADS")
cluster.lease=s3://$BUCKET/$PREFIX/lease.json
cluster.moraine_cache_memory=$CACHE_MEM
$( [ -n "${LEASE_REQUEST_TIMEOUT_MS:-}" ] && echo "cluster.lease_request_timeout_ms=$LEASE_REQUEST_TIMEOUT_MS")
$( [ -n "${LEASE_TTL_MS:-}" ] && echo "cluster.lease_ttl_ms=$LEASE_TTL_MS")
$( [ -n "${LEASE_RENEW_INTERVAL_MS:-}" ] && echo "cluster.lease_renew_interval_ms=$LEASE_RENEW_INTERVAL_MS")
$( [ -n "${LEASE_DEMOTE_AFTER_MS:-}" ] && echo "cluster.lease_demote_after_ms=$LEASE_DEMOTE_AFTER_MS")
lake.moraine.maintenance=false
EOF"
}

start_node() {
    local i=$1 id=${NODE_IDS[$1]} host=${NODE_HOSTS[$1]} dir
    dir=$(node_dir "$id")
    # 子 shell 里 exec java：记下的 pid 就是 java 本身，输出全部进 node.out，不占着控制机的管道
    on "$host" "(cd $dir/home && . $REMOTE_DIR/s3.env && exec nohup $REMOTE_JAVA $JOPTS -cp \"\$(sed 's|[^:]*|$REMOTE_DIR/bundle/&|g' $REMOTE_DIR/bundle/cp.txt)\" \
        org.slackerdb.dbserver.Main start --conf $dir/dbserver.conf) >> $dir/node.out 2>&1 < /dev/null & echo \$! > $dir/pid"
}

wait_log() { # host file pattern timeout_s
    local t=0
    until on "$1" "grep -q '$3' $2 2>/dev/null"; do
        sleep 2; t=$((t + 2)); [ $t -ge "$4" ] && return 1
    done
    return 0
}

do_stop() {
    local i
    for ((i = 0; i < N_NODES; i++)); do
        on "${NODE_HOSTS[$i]}" "p=\$(cat $(node_dir "${NODE_IDS[$i]}")/pid 2>/dev/null); [ -n \"\$p\" ] && kill \$p 2>/dev/null; rm -f $(node_dir "${NODE_IDS[$i]}")/pid" &
    done
    wait
    sleep 8
    for ((i = 0; i < N_NODES; i++)); do
        on "${NODE_HOSTS[$i]}" "pkill -9 -f -- '--conf $(node_dir "${NODE_IDS[$i]}")/dbserver.conf' 2>/dev/null; true" &
    done
    wait
}

do_start() {
    local mode=$1 n=$2 i
    [ "$n" -le "$N_NODES" ] || { log "only $N_NODES nodes in $HOSTS_FILE"; exit 1; }
    do_stop
    for ((i = 0; i < N_NODES; i++)); do
        on "${NODE_HOSTS[$i]}" "mkdir -p $(node_dir "${NODE_IDS[$i]}") && : > $(node_dir "${NODE_IDS[$i]}")/node.log"
    done
    for ((i = 0; i < n; i++)); do write_conf "$i" "$mode"; done
    start_node 0
    wait_log "${NODE_HOSTS[0]}" "$(node_dir "${NODE_IDS[0]}")/node.log" "is primary for term" 120 \
        || { log "${NODE_IDS[0]} did not become primary in 120 s"; return 1; }
    for ((i = 1; i < n; i++)); do start_node "$i" & done
    wait
    local want="Standby listener opened"
    [ "$mode" = rest ] && want="serves as a member"
    for ((i = 1; i < n; i++)); do
        wait_log "${NODE_HOSTS[$i]}" "$(node_dir "${NODE_IDS[$i]}")/node.log" "$want" 120 \
            || { log "${NODE_IDS[$i]}: no '$want' in 120 s"; return 1; }
    done
    log "$mode cluster of $n node(s) up; primary ${NODE_IDS[0]}"
}

nodes_arg() { local i out=(); for ((i = 0; i < $1; i++)); do out+=("${NODE_HOSTS[$i]}:${NODE_PG[$i]}"); done; echo "${out[@]}"; }

do_load() {
    local rows=$1 batch=${2:-5000000}
    [ -f "$RESULTS/driver.cp" ] || { log "run deploy first"; exit 1; }
    do_start rest 1 || exit 1
    $JAVA -cp "$(cat "$RESULTS/driver.cp")" "$HERE/E24Load.java" load "${NODE_HOSTS[0]}:${NODE_PG[0]}" "$rows" "$batch"
    do_stop
}

# ---------------------------------------------------------------- resources
# 在每台节点机器上每 5 秒采样一次：整机 CPU（/proc/stat）、网卡收发字节、dbserver 进程 RSS、主节点 REST 端口上的连接数
sample_start() {
    local tag=$1 every=${2:-5} i dir
    for ((i = 0; i < N_NODES; i++)); do
        dir=$(node_dir "${NODE_IDS[$i]}")
        on "${NODE_HOSTS[$i]}" "(exec nohup bash $REMOTE_DIR/bundle/sampler.sh $dir/pid ${NODE_REST[$i]} $dir/sample-$tag.txt $every) > /dev/null 2>&1 < /dev/null & echo \$! > $dir/sampler.pid" &
    done
    wait
}

sample_stop() {
    local tag=$1 dest=$2 i host
    for ((i = 0; i < N_NODES; i++)); do
        host=${NODE_HOSTS[$i]}
        on "$host" "kill \$(cat $(node_dir "${NODE_IDS[$i]}")/sampler.pid 2>/dev/null) 2>/dev/null; true"
        on "$host" "cat $(node_dir "${NODE_IDS[$i]}")/sample-$tag.txt 2>/dev/null" > "$dest/sample-${NODE_IDS[$i]}.txt"
    done
}

# 集群按列表里最大的节点数启动一次、整体预热一次；每个规模只把负载发给前 n 个节点，其余节点空闲。
# 这样各节点的数据缓存只冷启动一次（S3 带宽有限时，每次重启集群都要重新从 S3 拉一遍数据）。
do_run() {
    local mode=$1 list=$2 n max=0
    [ -f "$RESULTS/driver.cp" ] || { log "run deploy first"; exit 1; }
    for n in ${list//,/ }; do [ "$n" -gt "$max" ] && max=$n; done
    local cpd; cpd=$(cat "$RESULTS/driver.cp")
    local top=$RESULTS/$mode-cluster
    rm -rf "$top"; mkdir -p "$top"
    log "== $mode: starting $max node(s)"
    if ! do_start "$mode" "$max" > "$top/start.txt" 2>&1; then
        log "start failed, see $top/start.txt"; cat "$top/start.txt"; do_stop; return 1
    fi
    log "warm-up ${WARM} s on all $max node(s)"
    # shellcheck disable=SC2086
    $JAVA -cp "$cpd" "$HERE/E24Load.java" run "$WARM" "$THREADS_PER_NODE" "$MIX" "$top/warmup.json" 0 $(nodes_arg "$max") > "$top/warmup.out" 2>&1
    for n in ${list//,/ }; do
        local dest=$RESULTS/$mode-n$n tag=$mode-n$n nodes
        rm -rf "$dest"; mkdir -p "$dest"
        nodes=$(nodes_arg "$n")
        log "$mode n=$n: settle ${SETTLE:-30} s, then measure ${SECS} s on $nodes"
        # shellcheck disable=SC2086
        $JAVA -cp "$cpd" "$HERE/E24Load.java" run "${SETTLE:-30}" "$THREADS_PER_NODE" "$MIX" "$dest/settle.json" 0 $nodes > "$dest/settle.out" 2>&1
        sample_start "$tag"
        # shellcheck disable=SC2086
        $JAVA -cp "$cpd" "$HERE/E24Load.java" run "$SECS" "$THREADS_PER_NODE" "$MIX" "$dest/load.json" 0 $nodes > "$dest/load.out" 2>&1
        sample_stop "$tag" "$dest"
        {
            echo "mode=$mode nodes=$n cluster_nodes=$max threads_per_node=$THREADS_PER_NODE secs=$SECS warm=$WARM mix=$MIX"
            echo "version=$(git -C "$ROOT" log --oneline -1)"
            echo "memory_limit=$MEMORY_LIMIT cache=$CACHE_MEM jopts=$JOPTS write_rate=${WRITE_RATE:-0}"
        } > "$dest/params.txt"
        log "$mode n=$n: $(grep -o '"qps": [0-9.]*' "$dest/load.json" | tail -1), errors $(grep -o '"errors": [0-9]*' "$dest/load.json" | awk '{s+=$2} END {print s+0}')"
    done
    local i
    for ((i = 0; i < max; i++)); do
        on "${NODE_HOSTS[$i]}" "cat $(node_dir "${NODE_IDS[$i]}")/node.log" > "$top/${NODE_IDS[$i]}.log" 2>/dev/null
    done
    do_stop
}

# ---------------------------------------------------------------- diag
# 两个问题：
#   A 成员上的短查询比主节点慢约 30 ms：两边各单线程跑一组短查询（probe），同时在主节点抓 REST 端口的包，
#     得出成员每条查询发了哪些 REST 请求、主节点各处理多久、回了多少字节。
#   B 全表聚合 25 s 而 CPU 只有 64%：dbserver 默认 threads = 系统内存 80% 的 GB 数 / 10（32 GB 的机器是 2）。
#     对每个线程数设置（DIAG_THREADS，默认 "default 8"）各起一次集群，测 1/2/4/8 并发的全表聚合并每秒采 CPU；
#     再停掉集群，在 n1 上直接用 DuckDB 读同一批 Parquet（从 S3、从本地盘）做基线。
#   可调：DIAG_THREADS、DIAG_CONC（默认 "1 2 4 8"）、DIAG_ITERS（默认 200）、DIAG_LOCAL_THREADS（默认 "2 8"）、
#     DIAG_DISK=0 不做本地盘基线、DIAG_BASELINE=0 整个基线都不做。
# 只用前两个节点（n1 主、n2 成员），REST 模式。结果在 results/diag/，汇总是 results/diag/summary.md。
do_diag() {
    [ -f "$RESULTS/driver.cp" ] || { log "run deploy first"; exit 1; }
    [ "$N_NODES" -ge 2 ] || { log "diag needs 2 nodes"; exit 1; }
    local cpd; cpd=$(cat "$RESULTS/driver.cp")
    local D=$RESULTS/diag p1=${NODE_HOSTS[0]}:${NODE_PG[0]} p2=${NODE_HOSTS[1]}:${NODE_PG[1]}
    local h1=${NODE_HOSTS[0]} rest1=${NODE_REST[0]} dir1; dir1=$(node_dir "${NODE_IDS[0]}")
    local E="$JAVA -cp $cpd $HERE/E24Load.java"
    rm -rf "$D"; mkdir -p "$D"
    local have_tcpdump=1
    on "$h1" "command -v tcpdump >/dev/null" || { have_tcpdump=0; log "tcpdump missing on $h1 (dnf install -y tcpdump): A runs without the REST capture"; }
    local th
    for th in ${DIAG_THREADS:-default 8}; do
        local out=$D/threads-$th
        mkdir -p "$out"
        if [ "$th" = default ]; then DB_THREADS=; else DB_THREADS=$th; fi
        log "== diag threads=$th: starting n1 (primary) and n2 (member)"
        if ! DB_THREADS=$DB_THREADS do_start rest 2 > "$out/start.txt" 2>&1; then
            log "start failed, see $out/start.txt"; cat "$out/start.txt"; do_stop; return 1
        fi
        $E sql "$p1" "$out/settings-n1.txt" \
            "SELECT name, value FROM duckdb_settings() WHERE name IN ('threads', 'external_threads', 'memory_limit', 'max_memory', 'enable_external_file_cache', 'enable_object_cache', 'enable_http_metadata_cache', 'preserve_insertion_order', 'worker_threads') ORDER BY 1" \
            "SELECT version()" > /dev/null 2>&1
        [ -f "$D/files.txt" ] || $E files "$p1" "$D/files.txt" > /dev/null 2>&1
        log "threads=$th: warm-up, two full scans on each node"
        $E full "$p1" 1 2 "$out/warm-n1.json" > /dev/null 2>&1 &
        $E full "$p2" 1 2 "$out/warm-n2.json" > /dev/null 2>&1 &
        wait
        # A：短查询，先主节点、再成员（成员那段在主节点抓 REST 包）
        log "threads=$th: A, short queries on n1 then n2 (capturing REST on n1)"
        $E probe "$p1" "${DIAG_ITERS:-200}" "$out/probe-n1.json" > "$out/probe-n1.out" 2>&1
        if [ $have_tcpdump = 1 ]; then
            on "$h1" "(exec nohup tcpdump -i any -s 256 -U -w $dir1/rest.pcap 'tcp port $rest1') > $dir1/tcpdump.out 2>&1 < /dev/null & echo \$! > $dir1/tcpdump.pid"
            sleep 2
        fi
        $E probe "$p2" "${DIAG_ITERS:-200}" "$out/probe-n2.json" > "$out/probe-n2.out" 2>&1
        if [ $have_tcpdump = 1 ]; then
            sleep 1
            on "$h1" "kill \$(cat $dir1/tcpdump.pid) 2>/dev/null; sleep 1"
            if is_local "$h1"; then cp "$dir1/rest.pcap" "$out/rest.pcap"; else scp -q $SSH_OPTS "$h1:$dir1/rest.pcap" "$out/rest.pcap"; fi
            if [ -s "$out/rest.pcap" ]; then
                python3 "$HERE/pcap_rest.py" "$out/rest.pcap" "$rest1" "$out/probe-n2.json" > "$out/rest.txt" 2>&1
            else
                echo "no capture: $(on "$h1" "cat $dir1/tcpdump.out" 2>&1 | tail -3)" > "$out/rest.txt"
            fi
        fi
        $E sql "$p1" "$out/explain-n1.txt" explain-point explain-full > /dev/null 2>&1
        $E sql "$p2" "$out/explain-n2.txt" explain-point explain-full > /dev/null 2>&1
        # B：全表聚合并发 1/2/4/8，主节点上；每秒采样 CPU，并在每档中途截一次线程级 top
        local c
        for c in ${DIAG_CONC:-1 2 4 8}; do
            local rounds=3; [ "$c" -ge 4 ] && rounds=2
            log "threads=$th: B, $c concurrent full scan(s) x $rounds on n1"
            sample_start "diag-$th-c$c" 1
            ( sleep 8; on "$h1" "top -H -b -n 1 -w 200 -p \$(cat $dir1/pid) | head -30" > "$out/top-c$c.txt" 2>&1 ) &
            $E full "$p1" "$c" "$rounds" "$out/full-n1-c$c.json" > /dev/null 2>&1
            wait
            on "$h1" "kill \$(cat $dir1/sampler.pid) 2>/dev/null; cat $dir1/sample-diag-$th-c$c.txt" > "$out/cpu-n1-c$c.txt"
            local i; for ((i = 1; i < N_NODES; i++)); do on "${NODE_HOSTS[$i]}" "kill \$(cat $(node_dir "${NODE_IDS[$i]}")/sampler.pid) 2>/dev/null; true"; done
        done
        log "threads=$th: B, one full scan alone on the member n2"
        $E full "$p2" 1 3 "$out/full-n2-c1.json" > /dev/null 2>&1
        on "$h1" "cat $dir1/node.log" > "$out/n1.log" 2>/dev/null
        on "${NODE_HOSTS[1]}" "cat $(node_dir "${NODE_IDS[1]}")/node.log" > "$out/n2.log" 2>/dev/null
        do_stop
    done
    DB_THREADS=
    # B 基线：集群已停，在 n1 上直接用 DuckDB 读同一批文件
    if [ "${DIAG_BASELINE:-1}" = 1 ] && [ -s "$D/files.txt" ]; then
        local ldir=$REMOTE_DIR/diag-local
        copy_to "$h1" "$D/files.txt" "$REMOTE_DIR/diag-files.txt"
        local LE="cd $REMOTE_DIR && . ./s3.env && S3_ENDPOINT=$S3_ENDPOINT $REMOTE_JAVA $JOPTS -cp \"\$(sed 's|[^:]*|$REMOTE_DIR/bundle/&|g' $REMOTE_DIR/bundle/cp.txt)\" $REMOTE_DIR/bundle/E24Load.java local $REMOTE_DIR/diag-files.txt"
        for th in ${DIAG_LOCAL_THREADS:-2 8}; do
            log "baseline: DuckDB on n1 reads the Parquet from S3 directly, threads=$th"
            on "$h1" "$LE $th $MEMORY_LIMIT 3 $REMOTE_DIR/diag-local-s3-$th.json" > "$D/local-s3-$th.out" 2>&1
            on "$h1" "cat $REMOTE_DIR/diag-local-s3-$th.json" > "$D/local-s3-$th.json" 2>/dev/null
        done
        if [ "${DIAG_DISK:-1}" = 1 ]; then
            log "baseline: copying $(wc -l < "$D/files.txt" | tr -d ' ') files to the local disk of n1"
            on "$h1" "mkdir -p $ldir && cd $ldir && . $REMOTE_DIR/s3.env && sed 's|^s3://|$S3_ENDPOINT/|' $REMOTE_DIR/diag-files.txt | xargs -P 4 -n 1 sh -c 'curl -fsS --aws-sigv4 aws:amz:us-east-1:s3 --user \"\$AWS_ACCESS_KEY_ID:\$AWS_SECRET_ACCESS_KEY\" -o \"\$(basename \"\$0\")\" \"\$0\"' && du -sh $ldir" > "$D/local-copy.out" 2>&1
            for th in ${DIAG_LOCAL_THREADS:-2 8}; do
                log "baseline: DuckDB on n1 reads the local copy, threads=$th"
                on "$h1" "$LE $th $MEMORY_LIMIT 3 $REMOTE_DIR/diag-local-disk-$th.json $ldir" > "$D/local-disk-$th.out" 2>&1
                on "$h1" "cat $REMOTE_DIR/diag-local-disk-$th.json" > "$D/local-disk-$th.json" 2>/dev/null
            done
            on "$h1" "rm -rf $ldir"
        fi
    fi
    on "$h1" "nproc; lscpu | grep -E 'Model name|^CPU\(s\)|Thread'; free -g | head -2" > "$D/n1-machine.txt" 2>&1
    { git -C "$ROOT" log --oneline -1
      echo "moraine extension on $h1: $(on "$h1" "sha256sum $(ext_dir "$h1")/moraine.duckdb_extension" 2>/dev/null | cut -c1-64)"; } > "$D/version.txt"
    python3 "$HERE/diag_report.py" "$D" > "$D/summary.md" 2>&1
    log "diag done: $D/summary.md"
    cat "$D/summary.md"
}

do_status() {
    local i
    for ((i = 0; i < N_NODES; i++)); do
        echo "${NODE_IDS[$i]} ${NODE_HOSTS[$i]}: $(on "${NODE_HOSTS[$i]}" "p=\$(cat $(node_dir "${NODE_IDS[$i]}")/pid 2>/dev/null); if [ -n \"\$p\" ] && kill -0 \$p 2>/dev/null; then echo \"running pid \$p; \$(grep -hoE 'is primary for term [0-9]+|serves as a member of term [0-9]+|Standby listener opened' $(node_dir "${NODE_IDS[$i]}")/node.log | tail -1)\"; else echo stopped; fi")"
    done
}

case "${1:-}" in
    check)  do_check ;;
    deploy) do_deploy ;;
    load)   do_load "${2:?rows}" "${3:-}" ;;
    start)  do_start "${2:?mode}" "${3:?n}" ;;
    stop)   do_stop ;;
    run)    do_run "${2:?mode}" "${3:?n list}" ;;
    report) python3 "$HERE/report.py" "$RESULTS" ;;
    status) do_status ;;
    diag)   do_diag ;;
    *) sed -n 2,14p "$0"; exit 2 ;;
esac
