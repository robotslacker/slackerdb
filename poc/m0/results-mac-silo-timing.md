# moraine probe

- direct endpoint: http://127.0.0.1:9000, proxy: http://127.0.0.1:19000, run prefix: s3://m0-probe/m0-moraine/9d209523

## timing

直连存储

| 指标 | 结果 |
| --- | --- |
| 新建 catalog（挂载 + 建表） | 37 ms |
| 挂载已有 catalog（10 次，每次新实例，含 fencing 上一写者） | p50=19 ms, p99=21 ms, max=21 ms |
| 挂载后第一次提交 | p50=3 ms, p99=3 ms, max=3 ms |
| 单行提交（200 次） | p50=12 ms, p99=13 ms, max=14 ms |
| 20 万行批量写入（Parquet 写到 S3） | 26 ms |

## fence

A 挂载并写入；B 挂载；A 再提交必须失败

| 步骤 | 结果 |
| --- | --- |
| A 被封后提交 | 失败（1 ms）：TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| A 再次提交 | 失败（0 ms）：IO Error: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write |
| B 看到的数据 | 1,2,3（期望 1,2,3） |

