# dbsharding P0：TPC-H 阶段 SQL 测试

验证 [DBSHARDING-DESIGN.md](../../../docs/DBSHARDING-DESIGN.md) §12.1 中"scatter-gather 有效""shuffle 有效""shuffle 的代价可接受"三项：把 TPC-H 查询手工拆成阶段 SQL，在集群的多个节点上执行，和同一条查询在一个节点上整条执行对比耗时与结果。没有调度器，拆分写死在 `ShardTpch.java` 里。

## 1. 怎么执行

* 集群用 E24 的 REST 模式集群（`tools/cluster-poc/e24`）：部署、启停、`e24.env`、`hosts` 都沿用。
* 第一个节点（n1）是协调者：规划扫描（`ducklake_plan_scan`），执行最后一步，并且同时是 worker 0。前 W 个节点是 worker。
* worker 用 `ducklake_scan_task` 读自己分到的那部分表（任务按字节数分给最空闲的 worker，一个 worker 的所有数据文件合成一个任务）。
* 阶段之间用 Parquet 文件交换数据，放在 `SHUFFLE` 前缀下：`COPY ... PARTITION_BY (__p)`，`__p = hash(键) % W`。下一阶段 worker k 只读 `__p=k` 的文件。
* 所有表都钉在同一个快照上（`AT (VERSION => ...)`）。
* 基线：同一条查询原样在 n1 上执行。
* 每次分布执行的结果与基线逐行比较，必须完全相同。
* 每个规模重复 `REPS` 次。第一次是冷的，后面几次节点可能已经缓存了数据（DuckDB 的 external file cache）。

| 查询 | 类型 | 阶段 |
|---|---|---|
| Q1、Q6 | 单表聚合 | ① 各 worker 扫自己的 lineitem 任务，做部分聚合；② 协调者合并 |
| Q5 | 广播 Join | ① 各 worker 扫 orders 任务，与 customer、nation、region Join，留下 1994 年亚洲客户的订单，写成广播文件；② 各 worker 扫 lineitem 任务，与全部广播文件、supplier、nation Join，做部分聚合；③ 合并 |
| Q3 | shuffle Join | ① orders（过滤并与 customer Join）和 lineitem（过滤）都按 `hash(orderkey) % W` 分区写出；② worker k 把两边的第 k 个分区 Join、聚合，取本地 Top 10；③ 协调者取全局 Top 10 |
| Q9 | 两次 shuffle | ① partsupp、lineitem（只留 green 零件）按 `hash(partkey, suppkey)`，orders 按 `hash(orderkey)` 分区；② 第 k 分区 lineitem ⋈ partsupp ⋈ supplier ⋈ nation，结果按 `hash(orderkey)` 再分区；③ 与 orders 的第 k 分区 Join，做部分聚合；④ 合并 |
| Q18 | shuffle 聚合 | ① lineitem 按 orderkey 部分聚合后分区，orders 分区；② 第 k 分区找出数量 > 300 的订单，与 orders Join；③ 协调者与 customer Join，取 Top 100 |
| QD | 高基数 `count(DISTINCT)` | `SELECT l_shipmode, count(DISTINCT l_orderkey) FROM lineitem GROUP BY 1`：① (shipmode, orderkey) 去重后按 orderkey 分区；② 每个分区各自计数；③ 相加。SF100 时这是单机内存可能放不下的用例 |

记录的数据：
* 每次执行的总耗时和各阶段耗时；
* shuffle 写出的文件数、行数和字节数（从 Parquet footer 读出，不计入耗时）；
* 扫描任务覆盖的数据量；
* 结果是否与基线相同。

## 2. 在 PVE 上执行

前提：[E24 执行手册](../../cluster-poc/e24/RUNBOOK-PVE.md) 第 0～5 节已经做过（免密 SSH、JDK、curl 8、Maven、bucket `e24`、`e24.env`、`hosts`）。下面的命令都在 driver（192.168.6.18）上执行。

### 2.1 换上带 0018 补丁的 moraine 扩展

| 项 | 值 |
|---|---|
| 下载 | [moraine-v2.0.1-extension-linux_amd64](https://github.com/robotslacker/moraine/actions/runs/49196972024/artifacts/16711254639)（fork `p0-scan-planning` 分支 `fd00a55`，run 49196972024，需登录 GitHub，保留到 2027-03-14） |
| zip 的 sha256 | `ecaa3573e76315510d7cf605dc8f345db12b38ca90ff9513817595dd0063779c` |
| 解压后 `moraine.duckdb_extension` 的 sha256 | `7e7ba92ecd01a2f0c46015adce5d46848eeebffdbc4af324df55d190b7ffd670`（242,264,766 字节） |

把 zip 传到 driver，覆盖 `e24.env` 里 `MORAINE_EXT` 指向的文件：

```bash
cd /root/e24
mv moraine.duckdb_extension moraine.duckdb_extension.before-p0      # 留着旧包，E24 的测试还要用时换回
unzip -o moraine-v2.0.1-extension-linux_amd64.zip moraine.duckdb_extension
sha256sum moraine.duckdb_extension      # 7e7ba92ecd01a2f0c46015adce5d46848eeebffdbc4af324df55d190b7ffd670
```

### 2.2 取代码、部署

脚本在 master 上（2026-12-14 起归档于此，原来在已删除的 `design/dbsharding` 分支）：

```bash
cd /root/slackerdb && git fetch origin && git checkout master && git pull
cd tools/cluster-poc/e24
export AWS_ACCESS_KEY_ID=<SILO 的 key> AWS_SECRET_ACCESS_KEY=<SILO 的 secret>
./e24.sh deploy
```

`deploy` 编译 slackerdb，并把运行包和新扩展发到 6 台节点，最后一行打印的扩展 sha256 前 16 位应为 `7e7ba92ecd01a2f0`。

### 2.3 冒烟：SF1，几分钟

换一个新的 `PREFIX`：数据湖、租约都在这个前缀下，和 E24 的数据互不影响。改 `PREFIX` 不用重新 `deploy`。

```bash
sed -i 's/^PREFIX=.*/PREFIX=tpch1/' /root/slackerdb/tools/cluster-poc/e24/e24.env
cd /root/slackerdb/tools/dbsharding/p0-tpch
./tpch.sh load 1
REPS=1 ./tpch.sh run
```

`load` 会在 n1 上安装 DuckDB 的 tpch 扩展（从 extensions.duckdb.org 下载，和 httpfs 一样；节点不能上外网时，先在 driver 上下载并解压 `https://extensions.duckdb.org/v2.0.1/linux_amd64/tpch.duckdb_extension.gz`，`export TPCH_EXT=<解压后的文件>`）。它会打印各表的行数，SF1 的 lineitem 应为 6,001,215 行。

`run` 最后打印一张表。每一行的 `correct` 列都应是 `N ok`，不能有 `WRONG` 或 `failed`。

### 2.4 正式测试：SF100

需要 SILO 的数据盘还有 **45 GB 以上**空闲：数据约 35 GB，shuffle 文件每次执行完就删除，单次最多约 4 GB。

```bash
sed -i 's/^PREFIX=.*/PREFIX=tpch100/' /root/slackerdb/tools/cluster-poc/e24/e24.env
cd /root/slackerdb/tools/dbsharding/p0-tpch
nohup ./tpch.sh load 100 > load100.out 2>&1 &      # 约 0.5～1 小时，分 200 批写入
tail -f load100.out                                 # 最后打印各表行数；lineitem 约 6 亿行
nohup ./tpch.sh run > run100.out 2>&1 &             # 约 1～3 小时
tail -f run100.out
```

* `load` 中断了（例如 SSH 断开）就直接重跑同一条命令：它从最后一批已提交的数据之后继续。
* `run` 默认跑 7 条查询，1、2、4、6 个 worker，每种重复 3 次，每种规模之前先跑 3 次基线。
* 可以用环境变量缩小范围，例如 `QUERIES=Q9,Q18 WORKERS=1,6 REPS=2 ./tpch.sh run`。

### 2.5 共享存储的并发上限（2026-12-14 新增）

给测试人员的逐步操作见 [RUNBOOK-CAP.md](RUNBOOK-CAP.md)（含撤掉临时补丁、部署检查、SILO 网卡和 CPU 记录、打包发回）。下面是原理和要点。

验证"sharding 对共享存储的并发上限"能否让集群在**默认租约时序**下扛住 sharding 负载（设计文档 §5.7、§15.7）。之前 6 个 worker 同时冷扫描时，SILO 的小对象请求卡到 15 秒，主节点续约超时、降级、断开所有连接；当时是临时把租约时序调大才跑完的。

先换掉上次的临时租约补丁，重新部署。master 已有 `cluster.lease_*` 配置项（`1f9c3004`），租约时序现在可以配置，不用再改代码：

```bash
cd /root/slackerdb
git status --short          # 上次临时改过的 ClusterNode.java、LeaseConfig.java、e24.sh 会列在这里
git checkout -- dbmoraine/src/main/java/org/slackerdb/dbmoraine/cluster/ClusterNode.java \
    dbmoraine/src/main/java/org/slackerdb/dbmoraine/lease/LeaseConfig.java tools/cluster-poc/e24/e24.sh
git pull
cd tools/cluster-poc/e24 && ./e24.sh deploy && cd -
```

这次**不要**设 `LEASE_*`（`e24.env` 里如果设了，先注释掉），用默认的 1 / 5 / 1 / 3 秒，再按并发上限从小到大各跑一轮：

```bash
cd /root/slackerdb/tools/dbsharding/p0-tpch
grep -n '^LEASE_' ../../cluster-poc/e24/e24.env    # 应当没有输出
for c in 2 3 4 6; do
    CONCURRENCY=$c QUERIES=Q1,Q18,QD WORKERS=6 REPS=2 ./tpch.sh run > cap$c.out 2>&1
done
./tpch.sh pack
```

* 每轮都会重启集群，所以每条查询的第 1 次是冷数据（最容易打满 SILO 的情况），第 2 次是热数据。
* `CONCURRENCY=6` 等于不限，预计会复现降级：如果主节点退出，这一轮后面的查询会全部失败。这是要拿到的"不限时"对照，所以放在最后。
* 每轮约 10～20 分钟。汇总表 `tpch-*.md` 最后多了一张"Storage latency"表：小对象请求的 p50 / p99 / 最大延迟。判定：最大延迟低于 1000 ms（租约单次请求的默认超时），且 `run-*.n1.warn.log` 里没有 `leaves term`、`renewal overdue`。
* 同时请记下各轮的耗时，用来算并发上限的代价：上限越小越安全，但 Q1 这类热数据查询会变慢。

### 2.6 发回结果

```bash
./tpch.sh pack       # 生成 results.tgz
```

把 `results.tgz` 发回来。里面有：
* `tpch-*.csv`：每次执行一行；
* `tpch-*.md`：汇总表；
* `tpch-*.env.txt`：快照、表大小、DuckDB 版本、线程数、内存上限；
* `run-*.log`：执行日志；
* `run-*.n?.warn.log`：各节点日志里的告警和错误；
* `tpch-*.probe.csv`：存储延迟探针的每一次请求（时间、查询、耗时），可以与节点日志按时间对照；
* `*.diff.txt`：只有结果不一致时才有。

## 3. 参数

都是环境变量，`tpch.sh` 读取。`e24.env` 里的 `BUCKET`、`PREFIX`、`MEMORY_LIMIT` 等照常生效。

| 变量 | 默认 | 说明 |
|---|---|---|
| `QUERIES` | `Q1,Q6,Q5,Q3,Q9,Q18,QD` | 要跑的查询 |
| `WORKERS` | `1,2,4,6` | worker 数（取前 W 个节点）；集群按其中最大的数启动 |
| `REPS` | `3` | 每种规模重复几次 |
| `BASELINE` | `true` | 是否跑单机基线 |
| `SHUFFLE` | `s3://$BUCKET/$PREFIX-shuffle` | shuffle 文件的前缀；要放到另一个 bucket 时先建好那个 bucket |
| `KEEP_SHUFFLE` | `false` | 为 `true` 时保留 shuffle 文件，之后用 `./tpch.sh clean` 删除 |
| `DB_THREADS` | `8` | 每个节点 DuckDB 的线程数（dbserver 的默认值按内存算，20 GB 只有 2 个）；基线和 worker 相同 |
| `TPCH_EXT` | 空 | 本地的 tpch 扩展文件，节点不能上外网时用 |
| `CONCURRENCY` | `0` | 一个阶段最多同时有几个 worker 在执行，`0` 表示全部。其余 worker 按顺序等空位。这是 sharding 对共享存储的并发上限（§2.5） |
| `PROBE_MS` | `500` | 存储延迟探针的间隔（毫秒），`0` 关闭。探针在控制机上用租约同款 S3 客户端，每隔这么久写一个小对象再读回，记录延迟。它不经过任何节点，所以节点上 DuckDB 忙不忙不影响它，测到的就是对象存储本身 |

## 4. 已知的局限

* 拆分是手写的，分区数固定等于 worker 数，没有调度器、重试和倾斜处理。目的只是看这条路线值不值得做。
* n1 同时是主节点（提供 REST 元数据服务）、协调者和 worker 0。
* 并发上限的单位是"worker 上的一个任务"。DuckDB 的 `threads` 只能全局设置（`SET SESSION threads` 报 `option "threads" cannot be set locally`），不能只给 sharding 的会话降低并行度，否则会影响同一节点上的其他会话。所以每个任务仍用满它所在节点的线程，上限控制的是同时有几个节点在访问共享存储。
* 探针在控制机上，它到 SILO 的网络路径和主节点的不完全相同；SILO 本身被打满时两者都会变慢。
* 分布执行时，所有 worker 的内存加起来可以缓存更多数据。热数据下的加速比因此可能比冷数据高。汇总表里括号中的数字是第一次（冷）执行的耗时。
* 通过 PG 端口执行 `COPY ... (RETURN_STATS)` 会出错：结果行之前没有发送 RowDescription，pgjdbc 报 `Received resultset tuples, but no field structure for them`。这是 dbserver 现有的问题，与 sharding 无关。因此 shuffle 量改为事后从 Parquet footer 读取。
