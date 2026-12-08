# M4 结果（Windows · SILO · 2026-12-08）

Windows 11 26H2（build 26300.9974），SILO RELEASE.2026-12-07T07-00-00Z 单节点、Toxiproxy 2.13.0、
三个 dbserver 节点都在本机。moraine 扩展用 GitHub Actions artifact
`moraine-v2.0.1-extension-windows_amd64`（run 48035083712）。完整报告见
`docs/CLUSTER-POC-WINDOWS-RESULTS.md`。

## 结论

- **零写错**：所有跑完的对账轮次（冒烟 ×2、B、D、E 冒烟、A 的三个半轮）lost / phantom / torn /
  duplicate / stray 全 0，快照号严格递增无空洞。
- **闸口 3 的 10 秒目标不成立**：节点 attach 时间随换主次数线性增长（约 +45 ms/次），从 1.7 秒涨到
  接近 `cluster.attach_timeout_ms` 的 4 秒；约 45–50 次换主后 attach 随机超时，看门狗 halt 节点，
  重启后再次超时，形成重启循环。30 次矩阵三轮都在 44–56 次注入处中止。
- **栈溢出检查通过**：`THREADS=4`、显式 `COMMIT` 的 20 次 crash/pause 注入没有栈溢出。

## 关键数字

| 轮次 | 结果 |
| --- | --- |
| 冒烟（全部场景 ×1，带 dbproxy，默认线程） | 零写错；crash 6.95 s、pause 0.106 s*（客户端间隔 9.18 s）、blackhole 9.45 s、attach-crash 12.3 s |
| 冒烟（全部场景 ×1，`THREADS=4`） | 零写错；crash 7.8 s、pause 9.25 s、attach-crash 13.3 s；attach 0.8–2.9 s |
| B：`s3-outage-120s` ×1 | 零写错；写入恢复 127.6 s（macOS 122.2 s） |
| D：`THREADS=4`，`crash,pause` ×10 | 零写错；crash p50 6.96 s / max 7.83 s；pause p50 9.13 s / max 9.19 s；无栈溢出；0 次 halt |
| A-1：直连 + dbproxy，默认线程，56 次注入后中止 | crash 30/30 p50 7.4 s / p99 9.59 s；crash-stay-down 24 次 p50 8.0 s / p99 18.4 s；attach p50 2.51 s / max 3.995 s；48 次 halt |
| A-2：直连 + dbproxy，`THREADS=4`，43 条后中止 | attach 3.1–3.9 s；59 次 halt |
| A-3：**直连**，默认线程，44 条后中止 | crash 30/30 p50 7.87 s / p99 27.2 s；crash-stay-down 14/14 p50 8.7 s / p99 9.53 s；attach p50 2.76 s / max 3.972 s；2 次 halt |
| E 冒烟：维护开启，12 分钟混沌 | 零写错（ok=35196）；7 个 `META_MAINTENANCE_*` 选项被接受；无 maintenance 失败 |

\* `NtSuspendProcess` 逐个挂起线程，个别 pause 轮次注入瞬间有探针提交成功，写回时间失真；
客户端最大间隔仍是 ~9 秒。

## attach 增长的证据（A-3，直连）

| 任期 | 1 | 5 | 10 | 15 | 20 | 25 | 35 | 45 | 48 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| attach (ms) | 1657 | 2225 | 2759 | 2673 | 2760 | 2811 | 3181 | 3387 | 3799 |

第 45–48 任期贴着 4 秒上限后出现：

```
ERROR lake - [CLUSTER] Halting the process: attaching term 30 took longer than 4000 ms
```

## 未完成

- A 的 30 次完整矩阵（见上）。
- C（混沌 120 分钟）、E（维护中换主 120 分钟）、M5 专项轮次：受同一个 attach 超时限制未跑满；
  dbproxy 路径在 B、D、冒烟、A-1/A-2 中已覆盖，对账零写错。

## 原始数据

`C:\Work\slackerdb\poc-runs\`：`m4-smoke3`、`m4-smoke4`、`m4-B`、`m4-D`、`m4-E-short`、
`m4-A-default-threads-aborted`、`m4-A-proxymode-t4-aborted`、`m4-A-direct`，
每个目录含 `summary.md`、`results.csv`、`reconcile.txt`、`events.log`、节点日志；
`m4-*-analysis.md` 是 `analyze.py` 输出，`m4-A-direct-attach.csv` 是 attach 序列。
