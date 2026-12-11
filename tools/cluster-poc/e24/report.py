#!/usr/bin/env python3
"""汇总 e24.sh run 的结果：python3 report.py <results 目录>，写 <results>/report.md 并打印。"""
import json
import os
import re
import sys


def cpu_util(lines):
    """整机 CPU 利用率（%），取采样首尾两行 /proc/stat 的差。"""
    def parse(line):
        parts = line.split("|")
        if len(parts) < 2 or not parts[1].startswith("cpu "):
            return None
        v = [int(x) for x in parts[1].split()[1:]]
        idle = v[3] + (v[4] if len(v) > 4 else 0)
        return sum(v), idle
    rows = [p for p in (parse(l) for l in lines) if p]
    if len(rows) < 2:
        return None
    total = rows[-1][0] - rows[0][0]
    idle = rows[-1][1] - rows[0][1]
    return 100.0 * (total - idle) / total if total > 0 else None


def net_mb_s(lines):
    rows = []
    for l in lines:
        parts = l.split("|")
        if len(parts) >= 3 and parts[2].strip():
            rx, tx = (int(x) for x in parts[2].split())
            rows.append((int(parts[0]), rx, tx))
    if len(rows) < 2 or rows[-1][0] == rows[0][0]:
        return None, None
    dt = rows[-1][0] - rows[0][0]
    return (rows[-1][1] - rows[0][1]) / dt / 1048576, (rows[-1][2] - rows[0][2]) / dt / 1048576


def column(lines, i):
    out = []
    for l in lines:
        parts = l.split("|")
        if len(parts) > i and parts[i].strip().isdigit():
            out.append(int(parts[i]))
    return out


def main(results):
    runs = []
    for name in sorted(os.listdir(results)):
        m = re.fullmatch(r"(forward|rest)-n(\d+)", name)
        path = os.path.join(results, name, "load.json")
        if not m or not os.path.exists(path):
            continue
        with open(path) as f:
            load = json.load(f)
        samples = {}
        for fn in os.listdir(os.path.join(results, name)):
            if fn.startswith("sample-"):
                with open(os.path.join(results, name, fn)) as f:
                    samples[fn[7:-4]] = [l.strip() for l in f if l.strip()]
        node_ids = sorted(samples)
        active = int(m.group(2))
        utils, rx, rss, conns = [], [], [], []
        for nid in node_ids[:active] if node_ids else []:
            lines = samples[nid]
            utils.append(cpu_util(lines))
            rx.append(net_mb_s(lines)[0])
            rss.append(max(column(lines, 3) or [0]) / 1048576)
            conns.append(max(column(lines, 4) or [0]))
        runs.append(dict(mode=m.group(1), n=active, load=load, utils=utils, rx=rx, rss=rss, conns=conns))
    runs.sort(key=lambda r: (r["mode"], r["n"]))

    def fmt(v, spec="{:.0f}"):
        return "-" if v is None else spec.format(v)

    out = ["# E24 结果", ""]
    out.append("| 模式 | 节点数 | 总 qps | 相对 1 节点 | 每节点效率 | 错误 | 各类 qps（p50 / p99 毫秒） | 节点 CPU %（各节点） | 节点收 MB/s | 最大 RSS GB | 主节点 REST 连接数峰值 |")
    out.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
    base = {}
    for r in runs:
        if r["n"] == 1:
            base[r["mode"]] = r["load"]["qps"]
    for r in runs:
        load = r["load"]
        qps = load["qps"]
        rel = qps / base[r["mode"]] if r["mode"] in base and base[r["mode"]] else None
        eff = rel / r["n"] if rel else None
        errors = sum(v["errors"] for v in load["nodes"].values())
        kinds = "; ".join(f"{k} {v['qps']:.1f} ({v['p50_ms']} / {v['p99_ms']})" for k, v in load["kinds"].items())
        utils = " ".join(fmt(u) for u in r["utils"])
        rx = sum(x for x in r["rx"] if x is not None) if any(x is not None for x in r["rx"]) else None
        out.append(f"| {r['mode']} | {r['n']} | {qps:.1f} | {fmt(rel, '{:.2f}x')} | {fmt(eff and eff * 100, '{:.0f}%')} | {errors} | {kinds} | {utils} | {fmt(rx)} | {fmt(max(r['rss']) if r['rss'] else None, '{:.1f}')} | {r['conns'][0] if r['conns'] else '-'} |")
    out.append("")
    out.append("- 相对 1 节点：同一模式下总 qps 与 1 个节点时之比；每节点效率 = 相对值 / 节点数，100% 为线性扩展。")
    out.append("- 节点 CPU 为整机利用率（含 dbserver 以外的进程）；节点收 MB/s 为所有活动节点网卡接收之和（S3、REST、客户端）。")
    for r in runs:
        bad = {n: v for n, v in r["load"]["nodes"].items() if v["errors"]}
        if bad:
            out.append(f"- {r['mode']} n={r['n']} 的错误：" + "; ".join(f"{n}: {v['errors']} 次，最后一次 {v['last_error']}" for n, v in bad.items()))
    text = "\n".join(out) + "\n"
    with open(os.path.join(results, "report.md"), "w") as f:
        f.write(text)
    print(text)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "results")
