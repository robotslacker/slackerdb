# moraine probe

- direct endpoint: http://127.0.0.1:9000, proxy: http://127.0.0.1:19000, run prefix: s3://m0-probe/m0-moraine/883d3bf4

## timing-latency

经 Toxiproxy 每方向加 15 ms 延迟（往返约 30 ms，近似同区域 AWS S3）

| 指标 | 结果 |
| --- | --- |
| 新建 catalog（挂载 + 建表） | 900 ms |
| 挂载已有 catalog（10 次，每次新实例，含 fencing 上一写者） | p50=981 ms, p99=1101 ms, max=1101 ms |
| 挂载后第一次提交 | p50=43 ms, p99=45 ms, max=45 ms |
| 单行提交（200 次） | p50=39 ms, p99=41 ms, max=42 ms |
| 20 万行批量写入（Parquet 写到 S3） | 102 ms |

## outage-commit-refuse

提交前关闭代理（连接被拒绝）

| 观察点 | 结果 |
| --- | --- |
| 中断期间提交，等待 20 秒 | 仍未返回 |
| 调用 Statement.cancel() 后 5 秒 | 失败（20105 ms）：TransactionContext Error: Failed to commit: Interrupted!（取消后 98 ms 返回） |
| 恢复存储后 60 秒内 | 失败（20105 ms）：TransactionContext Error: Failed to commit: Interrupted!（自发起起 20116 ms） |
| 同一实例继续提交 | 成功（137 ms） |
| 新实例读到的数据 | 1,2,3 |

## outage-commit-blackhole

提交前把到存储的连接变成黑洞（不回应、不断开）

| 观察点 | 结果 |
| --- | --- |
| 中断期间提交，等待 20 秒 | 仍未返回 |
| 调用 Statement.cancel() 后 5 秒 | 失败（20103 ms）：TransactionContext Error: Failed to commit: Interrupted!（取消后 93 ms 返回） |
| 恢复存储后 60 秒内 | 失败（20103 ms）：TransactionContext Error: Failed to commit: Interrupted!（自发起起 20111 ms） |
| 同一实例继续提交 | 成功（107 ms） |
| 新实例读到的数据 | 1,2,3 |

## outage-attach-blackhole

挂载前把到存储的连接变成黑洞

| 观察点 | 结果 |
| --- | --- |
| 中断期间挂载，等待 20 秒 | 仍未返回 |
| 调用 cancel() 后 5 秒 | 仍未返回 |
| 恢复存储后 60 秒内 | 挂载成功（自发起起 25154 ms） |
| 挂载后读取 | 1 |

## stale-commit

旧主提交途中断网 → 新主接管并写入 → 旧主网络恢复

| 观察点 | 结果 |
| --- | --- |
| 旧主断网时的提交（3 秒） | 仍未返回 |
| 新主挂载耗时 | 17 ms |
| 旧主网络恢复后，那次提交的结果 | 失败（3152 ms）：TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| 旧主再次提交 | 失败（1 ms）：IO Error: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| 新主看到的数据 | 1:old,10:new,11:new |
| 第三个实例看到的数据 | 1:old,10:new,11:new |

