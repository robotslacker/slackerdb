#!/usr/bin/env bash
# M3 端到端测试：三个 dbserver 节点 + S3 兼容存储（SILO）+ moraine catalog，客户端经 StandBy 转发。
# 需要：AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY；S3_ENDPOINT（默认 http://127.0.0.1:9000）；
#       S3_BUCKET（默认 m0-probe）；MORAINE_EXT（moraine.duckdb_extension 路径）；CP（dbserver 运行 classpath）。
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
: "${AWS_ACCESS_KEY_ID:?}" "${AWS_SECRET_ACCESS_KEY:?}" "${MORAINE_EXT:?}" "${CP:?}"
S3_ENDPOINT=${S3_ENDPOINT:-http://127.0.0.1:9000}
S3_BUCKET=${S3_BUCKET:-m0-probe}
PREFIX=m3-$(date +%s)
WORK=${WORK:-$HERE/target/$PREFIX}
mkdir -p "$WORK"
OPTS="connectTimeout=2&socketTimeout=20&loginTimeout=15"
ALL="jdbc:postgresql://127.0.0.1:15432,127.0.0.1:15433,127.0.0.1:15434/lake?$OPTS"
node_url() { echo "jdbc:postgresql://127.0.0.1:$1/lake?$OPTS"; }
CLIENT="java -cp $CP $HERE/ClusterWriter.java"
port() { case $1 in a) echo 15432;; b) echo 15433;; c) echo 15434;; esac; }

conf() { sed -e "s#@BUCKET@#$S3_BUCKET#g" -e "s#@PREFIX@#$PREFIX#g" -e "s#@PORT@#$(port $1)#g" -e "s#@NODE@#$1#g" \
             -e "s#@LOG@#$WORK/$1.log#g" -e "s#@ENDPOINT@#$S3_ENDPOINT#g" -e "s#@MORAINE_EXT@#$MORAINE_EXT#g" \
             "$HERE/node.conf.template" > "$WORK/$1.conf"; }
start() { java -cp "$CP" org.slackerdb.dbserver.Main start --conf "$WORK/$1.conf" > "$WORK/$1.out" 2>&1 & echo $! > "$WORK/$1.pid"; }
pid() { cat "$WORK/$1.pid"; }
wait_log() { # node pattern timeout_s
  for _ in $(seq 1 $(( $3 * 10 ))); do grep -q "$2" "$WORK/$1.log" "$WORK/$1.out" 2>/dev/null && return 0; sleep 0.1; done
  echo "TIMEOUT waiting for '$2' in $1"; return 1; }
wait_primary() { # timeout_s candidates...  -> prints the node that became primary
  local t=$1; shift
  for _ in $(seq 1 $(( t * 10 ))); do
    for n in "$@"; do grep -q "is primary for term" "$WORK/$n.log" 2>/dev/null && { echo "$n"; return 0; }; done
    sleep 0.1
  done
  echo none; return 1; }
say() { echo "[$(date +%T)] $*"; }

for n in a b c; do conf $n; done
say "prefix $PREFIX, work $WORK"
start a; wait_log a "is primary for term" 30 && say "a is primary"
start b; start c
wait_log b "Standby listener opened" 30 && wait_log c "Standby listener opened" 30 && say "b, c are standby"
$CLIENT setup "$ALL"

say "latency direct to a:  $($CLIENT latency "$(node_url 15432)" 2000)"
say "latency via b -> a:   $($CLIENT latency "$(node_url 15433)" 2000)"

# 固定连 a、c 的写者：所连节点是 StandBy 时全部经转发（a 被杀期间连不上，记 FAIL）；
# 暂停主节点时 a、c 中落选的一个仍是 StandBy，会因任期变化断开连向旧主的连接。
# 多主机串的写者按 JDBC 顺序找可用节点。
$CLIENT write "$(node_url 15432)" 2000000 60 > "$WORK/writer-a.log" 2>&1 & WP=$!
$CLIENT write "$(node_url 15434)" 1 60 > "$WORK/writer-c.log" 2>&1 & WC=$!
$CLIENT write "$ALL" 1000000 60 > "$WORK/writer-all.log" 2>&1 & WA=$!
sleep 8
say "kill -9 a (primary crash)"; kill -9 "$(pid a)"
P=$(wait_primary 20 b c); say "$P is primary"
sleep 4
say "restart a"; : > "$WORK/a.log"; start a; wait_log a "Standby listener opened" 30 && say "a is standby"
sleep 4
say "SIGSTOP $P for 9 s (primary pauses)"
kill -STOP "$(pid $P)"
sleep 9
say "SIGCONT $P"; kill -CONT "$(pid $P)"
wait_log "$P" "leaves term" 10 && say "$P demoted"
wait "$WP" "$WC" "$WA"
say "writers done"
RC=0
for w in a c all; do
  OUT=$($CLIENT verify "$ALL" "$WORK/writer-$w.log") || RC=1
  say "writer $w: $OUT"
done
grep -h "\[CLUSTER\]\|\[LEASE\]" "$WORK"/a.log "$WORK"/b.log "$WORK"/c.log | sort > "$WORK/cluster-events.log"
kill "$(pid a)" "$(pid b)" "$(pid c)" 2>/dev/null; sleep 2
for w in a c all; do say "outcomes ($w): $(awk '{print $2}' "$WORK/writer-$w.log" | sort | uniq -c | tr '\n' ' ')"; done
exit $RC
