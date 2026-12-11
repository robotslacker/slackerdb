#!/usr/bin/env bash
# 在 PVE 宿主机上执行，修正 E24 测试虚拟机的配置（虚拟机需处于停止状态）。改完再跑一次 pve-check.sh 核对。
#   bash pve-fix.sh           只做必须的两处修正
#   bash pve-fix.sh all       另外做建议项：关闭网卡防火墙、内存绑定到对应 NUMA 节点、SILO 与 driver 的 CPU 类型改为 host
set -e
run() { echo "+ $*"; "$@"; }

# 必须：n4 只有 1 个 vCPU；n5 的 affinity 里 41 写成了 31（31 是留给宿主机的核）
run qm set 111 --cores 8
run qm set 112 --affinity 9,11,13,15,41,43,45,47

[ "${1:-}" = all ] || { echo "done (required fixes only)"; exit 0; }

# 建议：测试虚拟机网卡上的 PVE 防火墙关掉，省去网桥上的过滤开销，也免得挡住 5432/18432/9000 端口
for id in 100 108 109 111 112 113 114 115; do
    net=$(qm config "$id" | sed -n 's/^net0: //p')
    [ -n "$net" ] && run qm set "$id" --net0 "${net/firewall=1/firewall=0}"
done

# 建议：内存固定在与 CPU 相同的 NUMA 节点上（n1–n3、silo、driver 在 NUMA 0，n4–n6 在 NUMA 1）
for spec in 100:0:32768:8 108:0:32768:8 109:0:32768:8 111:1:32768:8 112:1:32768:8 113:1:32768:8 114:0:16384:4 115:0:8192:4; do
    IFS=: read -r id node mem cpus <<< "$spec"
    run qm set "$id" --numa 1 --numa0 "cpus=0-$((cpus - 1)),hostnodes=$node,memory=$mem,policy=bind"
done

# 建议：SILO 与 driver 也用 host CPU 类型
run qm set 114 --cpu host
run qm set 115 --cpu host
echo "done (required and recommended)"
