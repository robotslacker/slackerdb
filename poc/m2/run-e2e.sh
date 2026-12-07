#!/usr/bin/env bash
# M2 端到端测试：两个 dbserver 节点 + S3 兼容存储（SILO）+ moraine catalog。
# 需要：AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY；S3_ENDPOINT（默认 http://127.0.0.1:9000）；
#       S3_BUCKET（默认 m0-probe）；MORAINE_EXT（moraine.duckdb_extension 路径）；CP（dbserver 运行 classpath）。
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
: "${AWS_ACCESS_KEY_ID:?}" "${AWS_SECRET_ACCESS_KEY:?}" "${MORAINE_EXT:?}" "${CP:?}"
S3_ENDPOINT=${S3_ENDPOINT:-http://127.0.0.1:9000}
S3_BUCKET=${S3_BUCKET:-m0-probe}
PREFIX=m2-$(date +%s)
WORK=${WORK:-$HERE/target/$PREFIX}
mkdir -p "$WORK"
URL="jdbc:postgresql://127.0.0.1:15432,127.0.0.1:15433/lake?connectTimeout=2&socketTimeout=20&loginTimeout=3"
CLIENT="java -cp $CP $HERE/ClusterWriter.java"

conf() { sed -e "s#@BUCKET@#$S3_BUCKET#g" -e "s#@PREFIX@#$PREFIX#g" -e "s#@PORT@#$2#g" -e "s#@NODE@#$1#g" \
             -e "s#@LOG@#$WORK/$1.log#g" -e "s#@ENDPOINT@#$S3_ENDPOINT#g" -e "s#@MORAINE_EXT@#$MORAINE_EXT#g" \
             "$HERE/node.conf.template" > "$WORK/$1.conf"; }
start() { java -cp "$CP" org.slackerdb.dbserver.Main start --conf "$WORK/$1.conf" > "$WORK/$1.out" 2>&1 & echo $! > "$WORK/$1.pid"; }
pid() { cat "$WORK/$1.pid"; }
wait_log() { # node pattern timeout_s
  for _ in $(seq 1 $(( $3 * 10 ))); do grep -q "$2" "$WORK/$1.log" "$WORK/$1.out" 2>/dev/null && return 0; sleep 0.1; done
  echo "TIMEOUT waiting for '$2' in $1"; return 1; }
say() { echo "[$(date +%T)] $*"; }

conf a 15432; conf b 15433
say "prefix $PREFIX, work $WORK"
start a; wait_log a "is primary for term" 30 && say "a is primary"
start b; wait_log b "Standby listener opened" 30 && say "b is standby"
$CLIENT setup "$URL"
say "direct to b: $($CLIENT probe 'jdbc:postgresql://127.0.0.1:15433/lake?connectTimeout=2')"

$CLIENT write "$URL" 1 60 > "$WORK/writer.log" 2>&1 & WRITER=$!
sleep 8
say "kill -9 a (primary crash)"; kill -9 "$(pid a)"
wait_log b "is primary for term" 20 && say "b is primary"
sleep 4
say "restart a"; : > "$WORK/a.log"; start a; wait_log a "Standby listener opened" 30 && say "a is standby"
sleep 4
say "SIGSTOP b for 9 s (primary pauses)"; kill -STOP "$(pid b)"
sleep 9
say "SIGCONT b"; kill -CONT "$(pid b)"
wait_log a "is primary for term" 20 && say "a is primary"
wait_log b "leaves term" 10 && say "b demoted"
wait "$WRITER"
say "writer done"
$CLIENT verify "$URL" "$WORK/writer.log"; RC=$?
grep -h "\[CLUSTER\]\|\[LEASE\]" "$WORK"/a.log "$WORK"/b.log | grep -v "Standby handshake" | sort > "$WORK/cluster-events.log"
kill "$(pid a)" "$(pid b)" 2>/dev/null; sleep 2
say "outcomes: $(awk '{print $2}' "$WORK/writer.log" | sort | uniq -c | tr '\n' ' ')"
exit $RC
