#!/usr/bin/env python3
"""M5：每次注入后 30 秒内，探针（5 直连多主机串、7 经 dbproxy）的失败情况。

用法：python3 proxy_errors.py <WORK 目录>
「恢复后仍失败」= 第一次成功之后又失败的事务数：经 dbproxy 时说明它仍把新连接转给连不上的后端。
"""
import csv, collections, pathlib, sys

work = pathlib.Path(sys.argv[1])
txns = collections.defaultdict(list)
for line in open(work / "txns.log"):
    f = line.split(" ", 9)
    txns[int(f[0])].append((int(f[3]), int(f[4]), f[6], f[8]))
print("| 场景 | # | 探针 | 尝试 | 失败 | 第一次成功 (ms) | 恢复后仍失败 | 最后一次失败 (ms) | 失败的 SQLSTATE |")
print("| --- | --- | --- | --- | --- | --- | --- | --- | --- |")
rows = list(csv.DictReader(open(work / "results.csv")))
summary = collections.defaultdict(lambda: collections.Counter())
lasts = collections.defaultdict(list)
for i, r in enumerate(rows):
    t0 = int(r["t0"])
    # 窗口：注入后 30 秒，且不越过下一次注入
    t1 = min(t0 + 30_000, int(rows[i + 1]["t0"]) if i + 1 < len(rows) else t0 + 30_000)
    for probe, name in ((5, "直连"), (7, "dbproxy")):
        window = [t for t in txns[probe] if t0 <= t[0] < t1]
        fails = [t for t in window if t[2] != "OK"]
        oks = [t for t in window if t[2] == "OK"]
        first_ok = min((t[1] for t in oks), default=None)
        after = [t for t in fails if first_ok is not None and t[0] > first_ok]
        last_fail = max((t[1] for t in fails), default=None)
        states = collections.Counter(t[3] or "-" for t in fails)
        print(f"| {r['scenario']} | {r['iteration']} | {name} | {len(window)} | {len(fails)} | "
              f"{first_ok - t0 if first_ok else '-'} | {len(after)} | {last_fail - t0 if last_fail else '-'} | "
              f"{dict(states) if states else ''} |")
        key = (r["scenario"], name)
        summary[key]["attempts"] += len(window)
        summary[key]["fails"] += len(fails)
        summary[key]["after"] += len(after)
        summary[key].update({"state " + k: v for k, v in states.items()})
        if last_fail:
            lasts[key].append(last_fail - t0)
print()
print("| 场景 | 探针 | 尝试 | 失败 | 恢复后仍失败 | 最后一次失败 max (ms) | 失败的 SQLSTATE |")
print("| --- | --- | --- | --- | --- | --- | --- |")
for (scenario, name), c in summary.items():
    states = {k[6:]: v for k, v in c.items() if k.startswith("state ")}
    print(f"| {scenario} | {name} | {c['attempts']} | {c['fails']} | {c['after']} | "
          f"{max(lasts[(scenario, name)], default='-')} | {states} |")
