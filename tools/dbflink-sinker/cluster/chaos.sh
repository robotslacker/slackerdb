#!/usr/bin/env bash
# Kills a SlackerDB cluster node over ssh at random times, for the dbflink-sinker cluster test
# (docs/DBFLINK-SINKER-CLUSTER-TEST.md, case B5). The service manager must restart the node.
#
#   NODES="n1 n2 n3" ROUNDS=10 MIN=30 MAX=90 ./chaos.sh | tee chaos.log
#
# NODES     ssh targets (user@host), picked at random each round; give only the primary to target it
# ROUNDS    how many kills (default 10)
# MIN/MAX   seconds between kills (default 30..90); keep MIN above the failover time (~10 s)
# KILL_CMD  what runs on the node (default: kill -9 every SlackerDB server process)
set -euo pipefail
read -r -a nodes <<< "${NODES:?set NODES, e.g. NODES=\"n1 n2 n3\"}"
rounds=${ROUNDS:-10}
min=${MIN:-30}
max=${MAX:-90}
kill_cmd=${KILL_CMD:-"pkill -9 -f 'slackerdb-dbserve[r]'"}   # [r]: does not match the remote shell running it

for ((i = 1; i <= rounds; i++)); do
  wait_s=$((min + RANDOM % (max - min + 1)))
  sleep "$wait_s"
  node=${nodes[$((RANDOM % ${#nodes[@]}))]}
  echo "$(date '+%F %T') round $i/$rounds: kill on $node ($kill_cmd)"
  ssh -o ConnectTimeout=5 "$node" "$kill_cmd" || echo "$(date '+%F %T') ssh to $node failed: $?"
done
echo "$(date '+%F %T') done"
