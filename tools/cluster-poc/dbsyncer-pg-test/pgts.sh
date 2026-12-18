#!/bin/bash
# dbsyncer PostgreSQL 测试机用例的辅助命令（docs/DBSYNCER-PG-TEST.md）。在 driver 上：
#   source pgts.sh
#   primary            # 当前集群主节点的 IP
#   job                # 作业状态（状态、检查点、落后、错误）
#   start [resync]     # 启动作业；带 resync 时重建目标
#   stop               # 停止作业
#   verify [标签]      # 等作业追上源库当前位置，逐表比对源库与目标，打印 PASS/FAIL，结果追加到 $OUT/verify.log
# 环境变量（都有默认值）：SRC（源库主库 host:port）、NODES、PG_PORT、MGMT_PORT、JOB、PSQL、OUT、PGPASSWORD（源库 postgres 的密码）

SRC=${SRC:-192.168.6.15:5432}
NODES=${NODES:-"192.168.6.11 192.168.6.12 192.168.6.13"}
PG_PORT=${PG_PORT:-5432}
MGMT_PORT=${MGMT_PORT:-8080}
JOB=${JOB:-pgts}
PSQL=${PSQL:-/usr/pgsql-18/bin/psql}
OUT=${OUT:-/root/pgsync-test}
mkdir -p "$OUT"

src_sql() {   # 在源库 app 上执行，输出无表头
  PGPASSWORD=${PGPASSWORD:-} "$PSQL" -X -qAt -h "${SRC%:*}" -p "${SRC#*:}" -U postgres -d app -c "$1"
}

target_sql() {   # 在集群主节点的实例库上执行
  "$PSQL" -X -qAt -h "$(primary)" -p "$PG_PORT" -U main -d lake -c "$1"
}

primary() {
  local ip
  for ip in $NODES; do
    if curl -s -m 3 "http://$ip:$MGMT_PORT/cluster" | grep -q '"role":"PRIMARY"'; then
      echo "$ip"; return 0
    fi
  done
  echo "no primary" >&2; return 1
}

job() {
  curl -s -m 10 "http://$(primary):$MGMT_PORT/dbsyncer/jobs/$JOB" | python3 -c '
import json, sys
d = json.load(sys.stdin).get("data") or {}
m = d.get("metrics") or {}
print("state=%s checkpoint=%s lag=%s applied=%s spilled=%s error=%s" % (d.get("state"),
      (d.get("checkpoint") or {}).get("value"), d.get("lag"), m.get("eventsApplied"),
      m.get("spilledTransactions"), d.get("lastError")))'
}

start() {
  local resync=false
  [ "$1" = resync ] && resync=true
  curl -s -m 10 -X POST -H 'Content-Type: application/json' -d "{\"resync\": $resync}" \
    "http://$(primary):$MGMT_PORT/dbsyncer/jobs/$JOB/start"; echo
}

stop() {
  curl -s -m 60 -X POST -H 'Content-Type: application/json' -d '{"wait": true}' \
    "http://$(primary):$MGMT_PORT/dbsyncer/jobs/$JOB/stop"; echo
}

checkpoint_lsn() {
  curl -s -m 10 "http://$(primary):$MGMT_PORT/dbsyncer/jobs/$JOB" | python3 -c '
import json, sys
d = json.load(sys.stdin).get("data") or {}
print((d.get("checkpoint") or {}).get("value") or "", d.get("state") or "")'
}

# 每张表一行摘要：行数、合计、按确定顺序拼接整表后的 md5（排序用 md5，避免两边排序规则不同）
digest_sql() {
  local extra="" c
  for c in $(src_sql "SELECT column_name FROM information_schema.columns WHERE table_schema = 'ts'
      AND table_name = 'orders' AND column_name NOT IN ('id','customer','amount','n','note') ORDER BY column_name"); do
    extra="$extra || '|' || coalesce(CAST($c AS TEXT), '-')"
  done
  local s=$1
  echo "SELECT 'orders', count(*), sum(id), sum(n), md5(string_agg(id || '|' || customer || '|' || amount || '|' || n
          || '|' || coalesce(md5(note), '-') $extra, ',' ORDER BY id)) FROM $s.orders
        UNION ALL SELECT 'events', count(*), sum(k), 0, md5(string_agg(k || '|' || v, ',' ORDER BY k, md5(v))) FROM $s.events
        UNION ALL SELECT 'metrics', count(*), sum(id), sum(v), md5(string_agg(id || '|' || part || '|' || v, ','
          ORDER BY id, part)) FROM $s.metrics ORDER BY 1"
}

verify() {
  local label=${1:-check} until lsn state waited=0
  until=$(src_sql "SELECT pg_current_wal_lsn()")
  while true; do
    read -r lsn state <<<"$(checkpoint_lsn)"
    if [ "$state" = STREAMING ] && [ -n "$lsn" ] \
       && [ "$(src_sql "SELECT pg_wal_lsn_diff('$lsn', '$until') >= 0")" = t ]; then
      break
    fi
    if [ $waited -ge 600 ]; then
      echo "$(date '+%F %T') $label FAIL: job did not reach $until in 600 s ($(job))" | tee -a "$OUT/verify.log"
      return 1
    fi
    sleep 5; waited=$((waited + 5))
  done
  local source target checks expected="checkpoint rows=1, duplicate keys=0"
  source=$(src_sql "$(digest_sql ts)")
  target=$(target_sql "$(digest_sql sync)")
  # 检查点只能有一行（多于一行说明有第二个写者）；有主键表在目标里没有重复主键
  checks=$(target_sql "SELECT 'checkpoint rows=' || (SELECT count(*) FROM sysaux.\"v\$dbsync_checkpoint\" WHERE job_name = '$JOB')
      || ', duplicate keys=' || ((SELECT count(*) - count(DISTINCT id) FROM sync.orders)
                               + (SELECT count(*) - count(DISTINCT (id, part)) FROM sync.metrics))")
  {
    echo "$(date '+%F %T') $label: caught up with $until after ${waited}s"
    echo "source:"; echo "$source"
    echo "target:"; echo "$target"
    echo "$checks"
    if [ "$source" = "$target" ] && [ "$checks" = "$expected" ]; then echo "$label PASS"; else echo "$label FAIL"; fi
  } | tee -a "$OUT/verify.log"
  [ "$source" = "$target" ] && [ "$checks" = "$expected" ]
}
