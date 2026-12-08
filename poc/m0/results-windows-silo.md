# M0 结果（Windows · SILO · 2026-12-08）

Windows 11 26H2（build 26300.9974），SILO RELEASE.2026-12-07T07-00-00Z 单节点、Toxiproxy 2.13.0、moraine 扩展来自 GitHub Actions artifact `moraine-v2.0.1-extension-windows_amd64`（run 48035083712）。
# moraine probe

- direct endpoint: http://127.0.0.1:9000, proxy: http://127.0.0.1:19000, run prefix: s3://m0-probe/m0-moraine/39d3de3c

## timing

直连存储

| 指标 | 结果 |
| --- | --- |
| 新建 catalog（挂载 + 建表） | 803 ms |
| 挂载已有 catalog（10 次，每次新实例，含 fencing 上一写者） | p50=121 ms, p99=146 ms, max=146 ms |
| 挂载后第一次提交 | p50=19 ms, p99=27 ms, max=27 ms |
| 单行提交（200 次） | p50=13 ms, p99=29 ms, max=50 ms |
| 20 万行批量写入（Parquet 写到 S3） | 99 ms |

## timing-latency

经 Toxiproxy 每方向加 15 ms 延迟（往返约 30 ms，近似同区域 AWS S3）

| 指标 | 结果 |
| --- | --- |
| 新建 catalog（挂载 + 建表） | 979 ms |
| 挂载已有 catalog（10 次，每次新实例，含 fencing 上一写者） | p50=1008 ms, p99=1130 ms, max=1130 ms |
| 挂载后第一次提交 | p50=60 ms, p99=72 ms, max=72 ms |
| 单行提交（200 次） | p50=41 ms, p99=59 ms, max=494 ms |
| 20 万行批量写入（Parquet 写到 S3） | 116 ms |

## fence

A 挂载并写入；B 挂载；A 再提交必须失败

| 步骤 | 结果 |
| --- | --- |
| A 被封后提交 | 失败（8 ms）：TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| A 再次提交 | 失败（1 ms）：IO Error: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| B 看到的数据 | 1,2,3（期望 1,2,3） |

## outage-commit-refuse

提交前关闭代理（连接被拒绝）

| 观察点 | 结果 |
| --- | --- |
| 中断期间提交，等待 20 秒 | 仍未返回 |
| 调用 Statement.cancel() 后 5 秒 | 失败（20018 ms）：TransactionContext Error: Failed to commit: DuckLake commit outcome unknown; files retained for reconciliation. moraine: commit outcome unknown; retain files and reconcile catalog state before resubmitting（取消后 18 ms 返回） |
| 恢复存储后 60 秒内 | 失败（20018 ms）：TransactionContext Error: Failed to commit: DuckLake commit outcome unknown; files retained for reconciliation. moraine: commit outcome unknown; retain files and reconcile catalog state before resubmitting（自发起起 20035 ms） |
| 同一实例继续提交 | 成功（53 ms） |
| 新实例读到的数据 | 1,2,3 |

## outage-commit-blackhole

提交前把到存储的连接变成黑洞（不回应、不断开）

| 观察点 | 结果 |
| --- | --- |
| 中断期间提交，等待 20 秒 | 仍未返回 |
| 调用 Statement.cancel() 后 5 秒 | 失败（20115 ms）：TransactionContext Error: Failed to commit: DuckLake commit outcome unknown; files retained for reconciliation. moraine: commit outcome unknown; retain files and reconcile catalog state before resubmitting（取消后 100 ms 返回） |
| 恢复存储后 60 秒内 | 失败（20115 ms）：TransactionContext Error: Failed to commit: DuckLake commit outcome unknown; files retained for reconciliation. moraine: commit outcome unknown; retain files and reconcile catalog state before resubmitting（自发起起 20121 ms） |
| 同一实例继续提交 | 成功（139 ms） |
| 新实例读到的数据 | 1,2,3 |

## outage-attach-blackhole

挂载前把到存储的连接变成黑洞

| 观察点 | 结果 |
| --- | --- |
| 中断期间挂载，等待 20 秒 | 仍未返回 |
| 调用 cancel() 后 5 秒 | 仍未返回 |
| 恢复存储后 60 秒内 | 挂载成功（自发起起 29585 ms） |
| 挂载后读取 | 1 |

## stale-commit

旧主提交途中断网 → 新主接管并写入 → 旧主网络恢复

| 观察点 | 结果 |
| --- | --- |
| 旧主断网时的提交（3 秒） | 仍未返回 |
| 新主挂载耗时 | 76 ms |
| 旧主网络恢复后，那次提交的结果 | 失败（3253 ms）：TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| 旧主再次提交 | 失败（0 ms）：IO Error: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| 新主看到的数据 | 1:old,10:new,11:new |
| 第三个实例看到的数据 | 1:old,10:new,11:new |

