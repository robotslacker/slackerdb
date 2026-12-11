#!/usr/bin/env python3
"""E24 诊断汇总：读 results/diag/，输出 Markdown（e24.sh diag 调用，写到 summary.md）。"""
import glob
import json
import os
import sys


def load(path):
    try:
        with open(path) as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def cpu(path):
    """采样文件首尾两行之间的整机 CPU：忙（user+nice+system+irq+softirq）、iowait、steal，单位 %。"""
    rows = []
    try:
        for line in open(path):
            p = line.strip().split('|')
            if len(p) >= 2 and p[1].startswith('cpu '):
                rows.append([int(x) for x in p[1].split()[1:9]])
    except OSError:
        return None
    if len(rows) < 2:
        return None
    d = [b - a for a, b in zip(rows[0], rows[-1])]
    total = sum(d) or 1
    user, nice, system, idle, iowait, irq, softirq, steal = d
    return (100 * (user + nice + system + irq + softirq) / total, 100 * iowait / total, 100 * steal / total)


def main():
    D = sys.argv[1]
    out = ['# E24 诊断汇总', '']
    for name in ('version.txt', 'n1-machine.txt'):
        p = os.path.join(D, name)
        if os.path.exists(p):
            out += ['```', open(p).read().strip(), '```', '']
    dirs = sorted(glob.glob(os.path.join(D, 'threads-*')))

    out += ['## A：短查询，主节点 n1 与成员 n2（单线程，毫秒）', '']
    for d in dirs:
        th = os.path.basename(d)
        a, b = load(os.path.join(d, 'probe-n1.json')), load(os.path.join(d, 'probe-n2.json'))
        if not a or not b:
            out += [f'{th}: probe 结果缺失', '']
            continue
        out += [f'### {th}', '', '| 查询 | n1 p50 | n2 p50 | 差 | n1 均值 | n2 均值 | 差 |', '| --- | --- | --- | --- | --- | --- | --- |']
        for k, v in a['cases'].items():
            w = b['cases'].get(k, {})
            def f(x):
                return '-' if x is None else f'{x:.1f}'
            p1, p2, m1, m2 = v.get('p50_ms'), w.get('p50_ms'), v.get('mean_ms'), w.get('mean_ms')
            dp = None if p1 is None or p2 is None else p2 - p1
            dm = None if m1 is None or m2 is None else m2 - m1
            out.append(f'| {k} | {f(p1)} | {f(p2)} | {f(dp)} | {f(m1)} | {f(m2)} | {f(dm)} |')
        out.append('')
        rest = os.path.join(d, 'rest.txt')
        if os.path.exists(rest):
            out += ['成员 n2 跑各类查询时，主节点 REST 端口上的请求（服务端耗时不含网络往返）：', '', '```', open(rest).read().strip(), '```', '']

    out += ['## B：全表聚合', '', '主节点 n1 上 c 个连接同时跑；CPU 为 n1 整机，测量期间每秒采样。', '',
            '| 线程设置 | 并发 | 每条 p50 秒 | 吞吐 条/秒 | CPU 忙 % | iowait % | steal % |', '| --- | --- | --- | --- | --- | --- | --- |']
    for d in dirs:
        th = os.path.basename(d).replace('threads-', '')
        for f in sorted(glob.glob(os.path.join(d, 'full-n1-c*.json')), key=lambda p: int(p.rsplit('-c', 1)[1][:-5])):
            j = load(f)
            if not j:
                continue
            c = j['concurrency']
            u = cpu(os.path.join(d, f'cpu-n1-c{c}.txt'))
            us = '-' if u is None else f'{u[0]:.0f} | {u[1]:.0f} | {u[2]:.0f}'
            if u is None:
                us = '- | - | -'
            p50 = j.get('p50_ms')
            out.append(f'| {th} | {c} | {"-" if p50 in (None, "null") else f"{float(p50) / 1000:.2f}"} | {j["queries_per_s"]:.3f} | {us} |')
        m = load(os.path.join(d, 'full-n2-c1.json'))
        if m and m.get('p50_ms') not in (None, 'null'):
            out.append(f'| {th} | 1（成员 n2） | {float(m["p50_ms"]) / 1000:.2f} | {m["queries_per_s"]:.3f} | - | - | - |')
    out.append('')
    for d in dirs:
        s = os.path.join(d, 'settings-n1.txt')
        if os.path.exists(s):
            out += [f'{os.path.basename(d)} 时 n1 的 DuckDB 设置：', '', '```', open(s).read().strip(), '```', '']

    base = []
    for f in sorted(glob.glob(os.path.join(D, 'local-*.json'))):
        j = load(f)
        if j:
            base.append(f'| {j["source"]} | {j["threads"]} | {j["files"]} | {", ".join(f"{x / 1000:.2f}" for x in j["runs_ms"])} |')
    out += ['## B 基线：不经 dbserver / DuckLake，n1 上直接用 DuckDB 读同一批 Parquet', '']
    if base:
        out += ['| 来源 | threads | 文件数 | 三次耗时（秒） |', '| --- | --- | --- | --- |'] + base
    else:
        out.append('（无结果，见 local-*.out）')
    out += ['', '执行计划（EXPLAIN ANALYZE）见各 threads-*/explain-n1.txt、explain-n2.txt；线程级 top 见 threads-*/top-c*.txt。']
    print('\n'.join(out))


if __name__ == '__main__':
    main()
