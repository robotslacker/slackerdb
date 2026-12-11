#!/usr/bin/env bash
# 按顺序跑一组轮次（Linux），适合放到后台无人值守。轮次的定义见 docs/CLUSTER-POC-DESIGN.md「测试方法」。
# 编译和运行的是 SLACKERDB_SRC 指向的 SlackerDB 源码（含 dbmoraine 模块的分支，如 poc-restapi；master 上没有集群代码）。
#
# 用法（在本仓库根目录或任意目录）：
#   SLACKERDB_SRC=<源码目录> tools/cluster-poc/chaos/run-rounds.sh <OUT> <轮次>...
# 轮次：build unit smoke all3 C E F G（按给出的顺序执行；build 之外的轮次要求先跑过 build）
#   build  编译本仓库（mvn package，不 install），生成 classpath，记录环境（提交、扩展 sha256、机器）
#   unit   mvn -pl dbmoraine,dbserver test
#   smoke  scenarios crash 25
#   all3   scenarios all 3
#   C      chaos 120
#   E      chaos 120，LAKE_MAINTENANCE=true，第 65、115 分钟各做一次维护检查
#   F      经 dbproxy：scenarios crash,pause,primary-s3-blackhole,crash-stay-down 10
#   G      经 dbproxy：chaos 120
# 需要的环境变量：MORAINE_EXT、AWS_ACCESS_KEY_ID、AWS_SECRET_ACCESS_KEY；可选 CLUSTER_MODE（forward/rest）、
# CHAOS_MIN（默认 120）、SMOKE_N（默认 25）、MAINT_AT（E 轮维护检查的分钟，默认 "65 <CHAOS_MIN-5>"）。SILO 与 Toxiproxy 要已经在运行（见 tools/cluster-poc/README.md）。
#
# 进度写在 <OUT>/status.txt；每轮的结果在 <OUT>/<轮次>/，判定用的 grep 结果在 <OUT>/<轮次>/checks.txt，
# 打包好的结果是 <OUT>/<轮次>.tar.gz。某一轮失败不会中断后面的轮次（build 失败除外）。
set -u

M4=$(cd "$(dirname "$0")" && pwd)
[ $# -ge 2 ] || { sed -n 2,21p "$0"; exit 2; }
[ -n "${SLACKERDB_SRC:-}" ] || { echo "SLACKERDB_SRC must name a SlackerDB checkout with the dbmoraine module" >&2; exit 2; }
ROOT=$(cd "$SLACKERDB_SRC" && pwd)
mkdir -p "$1" && OUT=$(cd "$1" && pwd) && shift
STATUS=$OUT/status.txt
JFLAGS=(--enable-preview --source 21)
CHAOS_MIN=${CHAOS_MIN:-120}
MODE=${CLUSTER_MODE:-forward}

log() { echo "$(date '+%F %T') [$MODE] $*" | tee -a "$STATUS"; }

# 某个模块的运行 classpath：本仓库各模块的 target/classes 在前，替换掉 ~/.m2 里的 slackerdb jar。
# 同一台机器上有两个分支时，两边都 install 到 ~/.m2 的同一版本，只用 ~/.m2 会拿到另一个分支的代码；
# 所以这里只 package、不 install，classpath 全部取本仓库编译出的类。
classpath() {
    local mod=$1 file=$OUT/$1.deps cp e m
    # 同一次调用里先 package：全新的 ~/.m2 里没有本仓库其他模块的构件，单独 build-classpath 解析不到（不能 install，见上）
    (cd "$ROOT" && mvn -q ${MVN_FLAGS:-} -pl "$mod" -am package -DskipTests dependency:build-classpath -Dmdep.outputFile="$file") >/dev/null 2>&1 \
        || return 1
    cp=$ROOT/$mod/target/classes
    IFS=: read -r -a parts < "$file"
    for e in "${parts[@]}"; do
        m=$(basename "$e" | sed -n 's/^slackerdb-\(.*\)-[0-9][0-9.]*\(-SNAPSHOT\)\{0,1\}\.jar$/\1/p')
        if [ -n "$m" ] && [ -d "$ROOT/$m/target/classes" ]; then cp=$cp:$ROOT/$m/target/classes; else cp=$cp:$e; fi
    done
    echo "$cp"
}

sha() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -c1-64; else shasum -a 256 "$1" | cut -c1-64; fi; }

do_build() {
    log "build: start"
    (cd "$ROOT" && mvn -q ${MVN_FLAGS:-} -pl dbmoraine,dbserver,dbproxy -am "${BUILD_GOAL:-package}" -DskipTests) > "$OUT/build.log" 2>&1 \
        || { log "build: FAILED, see $OUT/build.log"; exit 1; }
    local cp pcp
    cp=$(classpath dbserver) && pcp=$(classpath dbproxy) || { log "build: classpath FAILED"; exit 1; }
    printf 'CP=%q\nPROXY_CP=%q\n' "$cp" "$pcp" > "$OUT/cp.env"
    {
        echo "branch:   $(git -C "$ROOT" rev-parse --abbrev-ref HEAD) $(git -C "$ROOT" log --oneline -1)"
        echo "mode:     $MODE"
        echo "ext:      ${MORAINE_EXT:-<unset>}"
        [ -f "${MORAINE_EXT:-}" ] && echo "ext sha:  $(sha "$MORAINE_EXT")"
        echo "java:     $(java -version 2>&1 | head -1)"
        echo "os:       $(uname -a)"
        echo "cpus:     $(getconf _NPROCESSORS_ONLN)"
        command -v free >/dev/null && free -g | sed -n 2p | awk '{print "memory:   " $2 " GB"}'
        df -h "$OUT" | tail -1 | awk '{print "disk:     " $4 " free on " $6}'
    } > "$OUT/env.txt"
    cat "$OUT/env.txt" >> "$STATUS"
    log "build: done"
}

load_cp() {
    [ -f "$OUT/cp.env" ] || { log "no $OUT/cp.env: run the build round first"; exit 1; }
    # shellcheck disable=SC1090
    . "$OUT/cp.env"
}

do_unit() {
    local dir=$OUT/unit
    mkdir -p "$dir"
    log "unit: start"
    (cd "$ROOT" && mvn -pl dbmoraine,dbserver test) > "$dir/unit.log" 2>&1
    local rc=$?
    { grep -E "Tests run:.*Fail" "$dir/unit.log" | grep -v " in " ; grep -E "FAIL|Tests in error|<<< (FAILURE|ERROR)" "$dir/unit.log"; } > "$dir/summary.txt"
    log "unit: exit $rc; $(grep -E '^\[(INFO|WARNING|ERROR)\] Tests run:' "$dir/unit.log" | grep -v ' in ' | tr '\n' ' ')"
}

# 出现 "cluster not steady after" 时，趁节点还在，取现场（最多 3 次）：线程转储（含虚拟线程）、端口、进程、租约对象
watch_zombie() {
    local work=$1 seen=0 n id pid dir lease url
    while [ -f "$work/.running" ]; do
        n=$(grep -c "cluster not steady after" "$work/events.log" 2>/dev/null)
        n=${n:-0}
        if [ "$n" -gt "$seen" ] && [ "$seen" -lt 3 ]; then
            seen=$n
            dir=$work/capture-$n
            mkdir -p "$dir"
            log "$(basename "$work"): 'cluster not steady' #$n, capturing into $dir"
            for id in a b c; do
                pid=$(pgrep -f -- "--conf $work/$id.conf" | head -1)
                [ -n "$pid" ] || continue
                echo "$id $pid" >> "$dir/pids.txt"
                jstack "$pid" > "$dir/$id-1.jstack" 2>&1
                jcmd "$pid" Thread.dump_to_file -format=text "$dir/$id-vthreads.txt" > /dev/null 2>&1
            done
            sleep 5
            while read -r id pid; do jstack "$pid" > "$dir/$id-2.jstack" 2>&1; done < "$dir/pids.txt"
            if command -v ss >/dev/null; then ss -ltnp 2>/dev/null | grep java > "$dir/ports.txt"; else lsof -nP -iTCP -sTCP:LISTEN 2>/dev/null | grep java > "$dir/ports.txt"; fi
            ps -ef | grep '[j]ava' > "$dir/ps.txt"
            lease=$(grep -ho "lease=s3://[^,]*" "$work/a.log" 2>/dev/null | head -1 | sed 's|lease=s3://||')
            if [ -n "$lease" ]; then
                url=http://127.0.0.1:9000/$lease
                for k in 1 2; do
                    curl -s --aws-sigv4 "aws:amz:us-east-1:s3" --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" "$url" >> "$dir/lease.json"
                    echo >> "$dir/lease.json"; sleep 2
                done
            fi
            grep "not steady" "$work/events.log" > "$dir/not-steady.txt"
            grep -h "Standby cannot forward\|Standby forwards again" "$work"/*.log > "$dir/standby-refusals.txt" 2>/dev/null
        fi
        sleep 5
    done
}

maint_check_at() {
    local work=$1 minute=$2
    sleep $((minute * 60))
    [ -f "$work/.running" ] || return 0
    java -cp "$CP" "$M4/MaintCheck.java" > "$work/maintenance-${minute}min.txt" 2>&1
    log "$(basename "$work"): maintenance check at $minute min written"
}

checks() {
    local work=$1
    {
        echo "== reconcile";              cat "$work/reconcile.txt" 2>/dev/null
        echo "== exits (injected kills and 3 are expected)"
        grep -ho "exited with -\{0,1\}[0-9]*" "$work/events.log" | sort | uniq -c
        echo "== lease taken (expect 0)"; grep -h "lease taken" "$work"/*.log "$work"/*.out 2>/dev/null | wc -l
        echo "== cluster not steady (expect 0)"; grep -h "cluster not steady after" "$work/events.log"
        echo "== steady after > 10 s (record)"; grep -h "steady after" "$work/events.log" | grep -v "not steady after" | head -20
        echo "== standby refusals per node"
        for f in "$work"/[abc].log; do
            echo "$(basename "$f"): cannot forward $(grep -c 'Standby cannot forward' "$f"), forwards again $(grep -c 'Standby forwards again' "$f")"
        done
        echo "== lease store"
        grep -hoE "rebuilds its lease store client|reaches the lease store again|has not answered" "$work"/*.out 2>/dev/null | sort | uniq -c
        echo "== failovers over 10 s (classify by term)"
        grep -E "writes back after (1[0-9]{4}|[2-9][0-9]{4}|[0-9]{6,})" "$work/events.log"
        if [ "$MODE" = rest ]; then
            echo "== rest: joins / refused joins (build) / REST restarts / failed joins"
            for f in "$work"/[abc].log; do
                echo "$(basename "$f"): joined $(grep -c 'serves as a member' "$f"), build mismatch $(grep -c 'Not joining primary' "$f"), rest restarts $(grep -c 'REST service at .* is not reachable' "$f"), join failures $(grep -c 'over REST failed' "$f")"
            done
        fi
    } > "$work/checks.txt" 2>&1
}

run_chaos() {
    local name=$1; shift
    local work=$OUT/$name rc
    if [ -e "$work" ]; then work=$work-$(date +%H%M%S); fi
    mkdir -p "$work"
    log "$name: start, WORK=$work, $*"
    touch "$work/.running"
    watch_zombie "$work" &
    local watcher=$!
    local extra=()
    if [ "$name" = E ]; then
        for minute in ${MAINT_AT:-65 $((CHAOS_MIN - 5))}; do
            maint_check_at "$work" "$minute" &
            extra+=($!)
        done
    fi
    (cd "$M4" && env WORK="$work" CP="$CP" CLUSTER_MODE="$MODE" ${ENVS[@]+"${ENVS[@]}"} \
        java "${JFLAGS[@]}" -cp "$CP" ChaosRunner.java "$@") > "$work/runner.out" 2>&1
    rc=$?
    rm -f "$work/.running"
    wait "$watcher" 2>/dev/null
    for p in ${extra[@]+"${extra[@]}"}; do kill "$p" 2>/dev/null; done
    (cd "$M4" && python3 analyze.py "$work") > "$work/analysis.txt" 2>&1
    for f in a.log b.log c.log; do [ -f "$work/$f" ] && awk -f "$M4/attach-phases.awk" "$work/$f"; done \
        | sort -t, -k2 -n > "$work/attach-phases.csv"
    if [[ "${ENVS[*]-}" == *PROXY_CP* ]]; then
        (cd "$M4" && python3 proxy_errors.py "$work") > "$work/proxy-errors.txt" 2>&1
    fi
    checks "$work"
    tar -czf "$OUT/$name.tar.gz" -C "$OUT" "$(basename "$work")" 2>/dev/null
    log "$name: exit $rc ($( [ $rc -eq 0 ] && echo 'reconcile passed' || echo 'see reconcile.txt / runner.out')); $(head -c 300 "$work/reconcile.txt" 2>/dev/null | tr '\n' ' ')"
}

log "run5 start: $*"
for round in "$@"; do
    ENVS=()
    case "$round" in
        build) do_build ;;
        unit)  load_cp; do_unit ;;
        smoke) load_cp; run_chaos smoke scenarios crash "${SMOKE_N:-25}" ;;
        all3)  load_cp; run_chaos all3 scenarios all 3 ;;
        C)     load_cp; run_chaos C chaos "$CHAOS_MIN" ;;
        E)     load_cp; ENVS=(LAKE_MAINTENANCE=true); run_chaos E chaos "$CHAOS_MIN" ;;
        F)     load_cp; ENVS=(PROXY_CP="$PROXY_CP"); run_chaos F scenarios crash,pause,primary-s3-blackhole,crash-stay-down 10 ;;
        G)     load_cp; ENVS=(PROXY_CP="$PROXY_CP"); run_chaos G chaos "$CHAOS_MIN" ;;
        *)     log "unknown round $round, skipped" ;;
    esac
done
log "run5 done"
