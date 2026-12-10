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
- `diag/`：第 9 节诊断复测的原始输出（`summary.md`、`threads-default/`、`threads-8/`、本地 DuckDB 基线）。
- `diag-0017/`：第 10 节补丁 0017 复测的原始输出（`summary.md`、`threads-8/`）。
- 未提交 `bundle.tgz`（160 MB 构建产物）与 `driver.cp`（classpath 文本）。

## 补丁 0017 复测（第 10 节）

换上 moraine fork `poc-restapi` `8fb6dcc` 的扩展（zip `62ec7c28…`，`moraine.duckdb_extension` sha256
`a00c87ed6c8c78fe1daf7d0524592a233bbdc7d6007ce6a84a23a3ca2af02c63`，241,314,566 字节），
只重跑第 9 节 A 部分（`DIAG_THREADS=8 DIAG_CONC=1 DIAG_BASELINE=0`）。原始输出见
[diag-0017/summary.md](diag-0017/summary.md)，`summary.md` 开头记录了 n1 上实际运行的扩展 sha256。

| 查询 | 上次 req/query | 0017 req/query | 上次 n2 p50 (ms) | 0017 n2 p50 | 上次主节点服务端 ms | 0017 |
| --- | --- | --- | --- | --- | --- | --- |
| dim | 4 | **3** | 19.6 | 13.1 | 13.8 | 8.05 |
| point | 4 | **3** | 36.8 | 28.4 | 21.4 | 13.91 |
| point_txn | 1 | 1 | 25.6 | 25.2 | 12.3 | 12.12 |
| range | 4 | **3** | 46.8 | 37.6 | 22.7 | 14.44 |
| join | 6 | **4** | 126.3 | 110.4 | 35.0 | 21.64 |

- 每条查询少一次不带过滤的 `tables/*/scan`（join 少两次），与第 10 节的预期完全一致；
  `point_txn` 是显式事务，本来就只有一次，未变。
- n1 的 p50 没有变化（dim 6.5、point 19.5、point_txn 17.4、range 30.0、join 95.8 ms），补丁只去掉成员多发的请求，
  不影响主节点路径。
- 成员短查询开销明显下降：join +30.1 → **+14.6 ms**，point +17.2 → **+8.9 ms**，dim +13.1 → **+6.6 ms**，
  range +16.7 → **+7.6 ms**；点查 n2 p50 从 36.8 降到 28.4 ms（n1 19.5 ms）。
- B 部分 threads=8 单连接 5.83 s / 0.165 条/秒 / CPU 87%，与上一轮 5.82 s 一致，补丁不影响全表聚合。

结论：补丁 0017 去掉了成员每次查询多发的整表文件列表请求，成员固定开销约减半；剩余的 1 次带过滤 scan +
2 次 snapshot 请求是 REST 模式取元数据的最小开销。`RESTAPI-POC-PLAN.md` 中 E24 的结论不变。

## 诊断复测（第 9 节）

`./e24.sh diag`（`9fdf71aa`，只用 n1 主节点和 n2 成员，沿用第一次写入的 6 亿行数据，约 16 分钟）回答第一次结果留下的两个问题，
原始输出见 [diag/summary.md](diag/summary.md)。

**A：成员短查询多出的约 30 ms 是 REST 元数据开销，不是 dbserver 处理慢。** 在 n1 上抓 REST 端口，
n2 每条查询要向主节点发 1–6 个请求（`/v1/lake/snapshots/latest` 和 `/v1/lake/tables/<id>/scan`），
主节点服务端耗时合计：dim 13.8 ms、point 21.4 ms、point_txn 12.3 ms、range 22.7 ms、join 35.0 ms；
`select1` 不访问 lake，n1/n2 相同。这与 p50 差（dim +13、point +17、point_txn +8、range +17、join +30 ms）一一对应。

**B：全表聚合慢、CPU 低是 DuckDB 默认线程数造成的，dbserver/DuckLake 本身没有明显额外开销。**
32 GB 节点默认 `threads=2`（内存 80% 的 GB 数 ÷ 10）：单连接 p50 12.33 s、CPU 25%；
`threads=8` 时 5.82 s、CPU 87%。脱离 dbserver 直接用 DuckDB 读同一批 Parquet：disk 2 线程 12.4 s / 8 线程 6.0 s，
S3 2 线程 12.3 s / 8 线程 5.8 s，与经 dbserver 的 12.3 s / 5.8 s 基本一致。并发提高到 8 时吞吐都到 0.169 条/秒、
CPU 92–97%，说明单节点已被 CPU 打满，吞吐不再随并发增长。

结论：REST 的扩展性结论不变；成员上的固定开销适合后续做元数据缓存；全表聚合应显式设置 `threads`
（默认值对 32 GB 节点偏保守），dbserver/DuckLake 没有可测的额外开销。
