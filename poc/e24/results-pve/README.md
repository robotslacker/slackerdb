# E24：多机负载分担（PVE · 2026-12-10）

按 [RUNBOOK-PVE.md](../RUNBOOK-PVE.md) 在 8 台 PVE 虚拟机上执行：6 个 dbserver 节点（n1–n6，各 8 vCPU / 32 GB）、
SILO（192.168.6.17）、driver（192.168.6.18），Rocky Linux 9.9。数据为 6 亿行 facts（Parquet 8.80 GB / 120 文件），
每节点 4 个并发线程（`THREADS_PER_NODE=4`），`MEMORY_LIMIT=20GB`，`CACHE_MEM=1GB`。

版本：SlackerDB `poc-restapi` `a1585b49`；moraine fork `poc-slackerdb` `fc54755` 的 Linux x86-64 扩展
（zip sha256 `2781905c…d2f3`，`moraine.duckdb_extension` sha256 `57eb7f58…7556`，241,314,566 字节）。
REST 模式三个节点都用同一份扩展文件。

流程：`check`（[check.txt](check.txt)）→ `deploy` → `load 600000000` → `run rest 1,2,3,4,5,6` →
`run forward 1,3,6` → `report`（[report.md](report.md)）。日志见 [run-steps.log](run-steps.log)。

## 结果

| 模式 | 节点 | 总 qps | 相对 1 节点 | 每节点效率 | 错误 | 节点 CPU % |
| --- | --- | --- | --- | --- | --- | --- |
| forward | 1 | 1.3 | 1.00x | 100% | 0 | 66 |
| forward | 3 | 1.3 | 0.99x | 33% | 0 | 98 / 0 / 0 |
| forward | 6 | 1.5 | 1.14x | 19% | 0 | 98 / 0×5 |
| rest | 1 | 1.6 | 1.00x | 100% | 0 | 64 |
| rest | 2 | 3.1 | 1.96x | 98% | 0 | 65 / 63 |
| rest | 3 | 3.7 | 2.35x | 78% | 0 | 65 / 64 / 64 |
| rest | 4 | 5.6 | 3.54x | 89% | 0 | 66 / 62 / 62 / 64 |
| rest | 5 | 7.4 | 4.66x | 93% | 0 | 67 / 63 / 62 / 61 / 63 |
| rest | 6 | **8.4** | **5.33x** | **89%** | 0 | 67 / 64 / 62 / 63 / 62 / 62 |

REST n=6 的分类 qps（p50 / p99）：full 0.8（25.5 s / 36.6 s）、range 2.7（149 / 196 ms）、
join 1.6（628 / 726 ms）、point 3.4（66 / 106 ms）。主节点 REST 连接峰值 24（6 × 4），低于上限 32；
单节点 RSS 峰值 8.9 GB，低于 `memory_limit` 20 GB。

## 结论

- **REST 模式把查询负载真正分到 6 个节点**：总吞吐是单节点的 **5.33 倍**，每节点效率 89%；2 节点时 98%，
  接近线性。节点 CPU 从 1 节点的 64% 摊到 6 节点各 62–67%，没有出现主节点独占。
- **forward 模式仍是单主**：6 节点只有 1.14 倍（19% 效率），主节点 98%、其余 0%，符合转发模式的预期。
- 全程 **0 错误**。E24 是只读压测，facts 已预加载，没有写入路径。
- n=3 的 78% 是总 qps 的统计噪声，不是 CPU 绑定的问题：n1–n3 都在 NUMA 0、各占独立物理核，和 n=2 的布局一样。
  总 qps 按完成的查询条数算，而全表聚合一条约 25 秒：某个线程连续抽到几次全表聚合，这段时间里便宜的查询就少完成很多（n=3 时
  三个节点完成 343 / 490 / 364 条）。更稳的指标是全表聚合的吞吐：1→6 节点为 0.142、0.274、0.393、0.527、0.662、0.789 条/秒，
  即 1.93、2.77、3.71、4.66、**5.56 倍**，每一级都在 92% 以上。
- **成员上的短查询比主节点慢约 30 ms**：点查 p50 在 n=1（只有主节点）为 30 ms，n≥3 为 62–66 ms，范围查询、join 同样多出几十毫秒。
  成员每条查询要经 REST 向主节点取元数据，这是 REST 模式的固定开销；对全表聚合（25 s）可以忽略，对毫秒级点查是翻倍。
  需要的话后续按节点拆分延迟确认。
- 绝对性能偏低（全表聚合 25 s、节点 CPU 只有 64%），与扩展性结论无关，另行分析。


## 环境适配（都在测试机上，未改仓库代码）

1. **curl SigV4**：Rocky 自带的 curl 7.76 在 `--aws-sigv4` 下不带 `x-amz-content-sha256`，SILO 报
   `headers present ... not signed`；driver 与 6 节点改用 static curl 8.24（`/usr/local/bin/curl`），
   bucket 创建用 boto3 完成。
2. **Java**：`java-21-openjdk` 的 `java_sdk_21` 链接在这批 VM 上不完整，`/usr/bin/java` 解析不到；
   alternatives 直接指向真实 JDK 路径（`/usr/lib/jvm/java-21-openjdk-21.0.13.0.9-1.2.el9.x86_64`）。
3. **httpfs**：节点缺 DuckDB v2.0.1 的 `httpfs.duckdb_extension`，attach 一直失败；已装到
   `/root/.duckdb/extensions/v2.0.1/linux_amd64/`（26,161,078 字节）。
4. **e24.sh classpath()**：`dependency:build-classpath` 单独执行解析不到同仓库的 `dbmoraine`；
   改为同一次 Maven 调用里先 `package` 并加 `-DskipTests`（测试机副本）。

## 文件

- `report.md`：`e24.sh report` 生成的原始汇总。
- `check.txt`：`e24.sh check` 的机器与带宽检查（全部通过，6 节点合计 2281 MB/s）。
- `rest-n{1..6}/`、`forward-n{1,3,6}/`：每个规模的 `load.json`、`settle.json`、`params.txt`、`sample-*.txt`。
- `rest-cluster/`、`forward-cluster/`：启动日志、各节点 `node.log`。
- `run-steps.log`、`build.log`：执行日志与部署编译日志。
- 未提交 `bundle.tgz`（160 MB 构建产物）与 `driver.cp`（classpath 文本）。
