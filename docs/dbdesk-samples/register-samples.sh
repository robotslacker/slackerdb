#!/usr/bin/env sh
# 把 services/*.json 注册到 dbserver 的数据服务（D2 样例仪表板用）。
# 用法：./register-samples.sh http://127.0.0.1:8080   （dbserver 管理端口，缺省 http://127.0.0.1:8080）
set -e
BASE="${1:-http://127.0.0.1:8080}"
DIR="$(cd "$(dirname "$0")" && pwd)"
for f in "$DIR"/services/*.json; do
  name=$(basename "$f" .json)
  # 已存在先注销（忽略失败），便于重复执行
  curl -s -o /dev/null -X POST "$BASE/api/unRegisterService" -H 'Content-Type: application/json' \
    --data "{\"serviceName\":\"$name\",\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\"}" || true
  printf '%s: ' "$name"
  curl -s -X POST "$BASE/api/registerService" -H 'Content-Type: application/json' --data-binary "@$f"
  echo
done
