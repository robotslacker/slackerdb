#!/usr/bin/env python3
"""M4 结果的事后分析：按节点日志里「Node X is primary for term N」的时刻，算出每次注入后新主节点确认的时间。

用法：python3 analyze.py <WORK 目录>
输出：每类场景的「新主确认」p50 / p99 / max，与 results.csv 里的写入恢复、客户端最大间隔并列。
新主确认 = 节点日志中任期 term_after 的「is primary for term」时刻 − 注入时刻；不换主的场景记为 -。
"""
import csv, datetime, math, re, sys
from pathlib import Path

work = Path(sys.argv[1])
pattern = re.compile(r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) .*Node (\S+) is primary for term (\d+) \(attach (\d+) ms\)")
confirmed = {}
for log in sorted(work.glob("?.log")):
    for line in log.read_text(errors="replace").splitlines():
        m = pattern.match(line)
        if m:
            ts = datetime.datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S.%f").timestamp() * 1000
            confirmed[int(m.group(3))] = (ts, m.group(2), int(m.group(4)))

def pct(values, p):
    values = sorted(values)
    return values[min(len(values) - 1, math.ceil(len(values) * p / 100) - 1)]

rows = {}
for r in csv.DictReader(open(work / "results.csv")):
    rows.setdefault(r["scenario"], []).append(r)

print("| 场景 | 次数 | 换主 | 新主确认 p50 / p99 / max (ms) | 写入恢复 p50 / p99 / max (ms) | 客户端最大间隔 p50 / max (ms) | 备注 |")
print("| --- | --- | --- | --- | --- | --- | --- |")
for name, its in rows.items():
    ran = [r for r in its if r["note"] != "not steady"]
    failovers = [r for r in ran if int(r["term_after"]) > int(r["term_before"])]
    promote = []
    for r in failovers:
        c = confirmed.get(int(r["term_after"]))
        if c:
            promote.append(c[0] - int(r["t0"]))
    rec = [int(r["recovery_ms"]) for r in ran if int(r["recovery_ms"]) >= 0]
    gap = [int(r["client_max_ms"]) for r in ran if int(r["client_max_ms"]) >= 0]
    notes = {}
    for r in its:
        if r["note"]:
            notes[r["note"]] = notes.get(r["note"], 0) + 1
    fmt = lambda v: "-" if not v else f"{pct(v,50):.0f} / {pct(v,99):.0f} / {max(v):.0f}"
    print(f"| {name} | {len(ran)} | {len(failovers)} | {fmt(promote)} | {fmt(rec)} | "
          f"{'-' if not gap else f'{pct(gap,50)} / {max(gap)}'} | {', '.join(f'{k} ×{v}' for k, v in notes.items())} |")

attach = [v[2] for v in confirmed.values()]
if attach:
    print(f"\n挂载耗时：p50 {pct(attach,50)} ms，p99 {pct(attach,99)} ms，max {max(attach)} ms（{len(attach)} 次）")
