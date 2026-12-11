#!/usr/bin/env bash
# 在 PVE 宿主机上执行：列出虚拟机配置与宿主机的 CPU、NUMA、调频、存储，写到 pve-check.txt（交回用）。
# 用法：bash pve-check.sh [vmid ...]    不给 vmid 时列出全部虚拟机
out=${OUT:-$PWD/pve-check.txt}
ids=("$@")
[ ${#ids[@]} -gt 0 ] || mapfile -t ids < <(qm list | awk 'NR > 1 {print $1}')
{
    echo "== qm list"
    qm list
    for id in "${ids[@]}"; do
        echo
        echo "== vm $id"
        qm config "$id" | grep -E '^(name|cores|sockets|cpu|memory|balloon|numa|affinity|net[0-9]|scsi[0-9]|virtio[0-9]|sata[0-9]|ide[0-9]|onboot|hugepages)'
    done
    echo
    echo "== host cpu"
    lscpu | grep -E 'Model name|Thread|Core\(s\)|Socket|NUMA node[01]'
    echo "siblings of cpu0: $(cat /sys/devices/system/cpu/cpu0/topology/thread_siblings_list)"
    echo "governor: $(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2>/dev/null || echo n/a)"
    echo "no_turbo: $(cat /sys/devices/system/cpu/intel_pstate/no_turbo 2>/dev/null || echo n/a)"
    echo
    echo "== host numa memory"
    numactl -H 2>/dev/null | grep -E 'size|free' || grep -h MemTotal /sys/devices/system/node/node*/meminfo
    echo
    echo "== storage"
    pvesm status
} > "$out" 2>&1
echo "written to $out ($(wc -l < "$out") lines)"
