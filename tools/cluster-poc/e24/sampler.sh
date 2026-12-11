#!/usr/bin/env bash
# E24：每 5 秒（或第 4 个参数给的秒数）采样一次，直到被 kill。用法：sampler.sh <pid 文件> <REST 端口> <输出文件> [间隔秒]
# 每行：时间|/proc/stat 的 cpu 行|网卡收发字节（不含 lo）|dbserver RSS（KB）|REST 端口上已建立的连接数
pidfile=$1 port=$2 out=$3 every=${4:-5}
: > "$out"
while :; do
    t=$(date +%s)
    c=$(head -1 /proc/stat 2>/dev/null)
    n=$(awk 'NR > 2 && $1 !~ /^lo:/ { r += $2; s += $10 } END { print r + 0, s + 0 }' /proc/net/dev 2>/dev/null)
    p=$(cat "$pidfile" 2>/dev/null)
    rss=$(ps -o rss= -p "${p:-0}" 2>/dev/null | tr -d ' ')
    rc=$(ss -Htn state established "( sport = :$port )" 2>/dev/null | wc -l | tr -d ' ')
    echo "$t|$c|$n|${rss:-0}|${rc:-0}" >> "$out"
    sleep "$every"
done
