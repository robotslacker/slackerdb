# E24：多机负载分担测试

PVE 测试环境（192.168.6.11–18）的逐步执行手册见 [RUNBOOK-PVE.md](RUNBOOK-PVE.md)。

验证 REST 模式的查询吞吐随节点数增长，并对照转发模式（所有查询都落在主节点）。这是 REST 模式替换转发模式前的最后一个条件，见 [RESTAPI-POC-PLAN.md](../../docs/RESTAPI-POC-PLAN.md) 第 6 节。

Mac 单机上已经验证过：REST 模式下查询确实分散到 3 个节点执行，但 3 个节点共用同一台机器的 CPU，总吞吐不变。要看到吞吐是否随节点数增长，必须每个节点独占一台机器。

## 1. 测什么

- **数据。** `facts` 表，默认 6 亿行，约 9.4 GB Parquet，按 id 和日期递增分批写入，每批 500 万行，每批一个文件。另有 `dim` 表，1000 行。
- **查询**（`MIX` 可调权重）：

  | 类型 | 查询 | 特点 |
  | --- | --- | --- |
  | `full` | 全表按组聚合 | CPU 密集，读全部文件 |
  | `range` | 一周的数据按类别聚合 | 按文件裁剪，只读一两个文件 |
  | `join` | 一个月的数据与 `dim` 连接后聚合 | 中等 |
  | `point` | 按 id 点查一行 | 主要是从主节点取快照、取文件列表的开销 |

- **规模。** 集群按最大规模（13 个节点）启动并预热一次，然后依次只向前 1、2、4、8、13 个节点施加负载，每个节点 `THREADS_PER_NODE` 个并发查询。每个规模先稳定 30 秒，再计时 300 秒。
- **采集。** 总 qps、各类查询的 qps 与 p50/p95/p99、各节点整机 CPU 利用率、网络接收量、dbserver 内存，以及主节点 REST 端口上的连接数峰值。
- **对照。** 转发模式下所有查询都由主节点执行，吞吐不随节点数增长。

**为什么数据要能放进内存。** DuckDB 会把读过的远端 Parquet 缓存在内存里（`enable_external_file_cache`，默认开启，Mac 上已确认）。数据集小于 `memory_limit` 时，预热后查询不再访问 S3，测到的是节点 CPU 的吞吐；数据集超过内存时，测到的是 S3 的带宽，节点再多也没用。

## 2. 机器要求

15 台 32 GB 内存的机器，建议这样分：

| 角色 | 台数 | 用途 | 要求 |
| --- | --- | --- | --- |
| `s3` | 1 | 单机 SILO | SSD（最好 NVMe），可用空间 ≥ 50 GB；网络见下 |
| `driver` | 1 | 运行 `e24.sh`、编译、压测客户端 | JDK 21+、Maven、git、python3、curl、bc；能免密 SSH 到所有节点 |
| `node` | 13 | dbserver，第一台启动时成为主节点 | JDK 21+、`ss`（iproute2）；同一架构、同样配置；测试期间不跑别的负载 |

还需要：

- **端口：**
  - `driver` → 各节点的 PG 端口（默认 5432）；
  - 节点之间互通 PG 端口和 REST 端口（默认 18432）；
  - 所有机器能访问 `s3` 的 9000 端口。
- **SSH：** `driver` 以同一个用户免密 SSH 到所有节点（`ssh -o BatchMode=yes <host> true` 能通），该用户在各节点上对 `REMOTE_DIR`（默认 `/opt/e24`）有写权限。
- **时钟：** 建议开 NTP。正确性不依赖时钟，但对照日志时方便。

### 需要你确认的几点

1. **CPU 核数。** 这个数决定两件事：
   - **节点要多少核。** 至少 8 核，16 核更合适：单个查询会用满一个节点的所有核，核数越多，单节点吞吐越高，扩展曲线越清楚。
   - **主节点的 REST 连接上限。** 上限是 4 × max(8, 主节点核数 − 1)（[duckdb/ducklake#2026](https://github.com/duckdb/ducklake/issues/2026)）。13 个节点 × 每节点 4 个并发 = 52 个连接，主节点要 ≥ 14 核才不超；8 核的主节点上限 32，`THREADS_PER_NODE` 只能设 2。超过上限会出现约 5 秒的停顿，污染结果。`e24.sh check` 会按实际核数给出建议。
2. **CPU 架构。** 现有的 CI 构建是 Linux AArch64 和 Windows x86-64。节点是 Linux x86-64 的话，需要在 fork 的 Actions 里手动触发「Fork Linux x86-64」，ref 选 `poc-restapi`。
3. **`s3` 机器的网络。**
   - 首轮预热时，13 个节点各从 SILO 读一遍数据，约 13 × 9.4 GB ≈ 122 GB：10 GbE 约 2 分钟，1 GbE 约 20 分钟。
   - 预热之后查询基本不再访问 S3，所以 1 GbE 也能测，只是 `WARM` 要相应调长（见第 4 节）。
   - 多出来的那台机器不必再加一个 SILO：单机 SILO 的瓶颈只在首轮。
4. **SILO 用单机即可。** 测的是查询吞吐，不是 S3 的可用性。

15 台够用。节点数从 1 到 13，足够画出扩展曲线；压测客户端只取回很小的结果集，一台 `driver` 足够。

### 在一台 PVE 宿主机上（64 核、512 GB）

所有虚拟机共用同一台宿主机的 CPU，因此测到的是「同一份 CPU 分给更多节点时，吞吐能否随之增长」，而不是真正的多机。规则只有一条：**最大规模时所有虚拟机的 vCPU 加起来，不能超过宿主机的物理核数**。一旦超分，节点越多，每个节点越慢，扩展曲线就失去意义。

先在 PVE 宿主机上执行 `lscpu`，看 `Thread(s) per core`：

| 宿主机 | 节点 | SILO | driver | 留给宿主机 | 规模 |
| --- | --- | --- | --- | --- | --- |
| 64 个物理核（`Thread(s) per core: 1`，或 128 个逻辑 CPU） | 6 台 × 8 vCPU、32 GB | 4 vCPU、16 GB、SSD 数据盘 ≥ 50 GB | 4 vCPU、8 GB | 8 核 | `run rest 1,2,3,4,6`、`run forward 1,3,6` |
| 32 核 × 2 超线程（64 个逻辑 CPU） | 4 台 × 8 vCPU、32 GB（占 32 个逻辑 CPU，约 16 个物理核） | 4 vCPU、16 GB | 4 vCPU、8 GB | 其余 | `run rest 1,2,3,4`、`run forward 1,4` |

- **为什么每个节点 8 vCPU，而不是更多、更小的节点。** 单个查询会用满节点的所有 vCPU。8 vCPU 的节点更接近生产上的节点，主节点的 REST 连接上限是 4 × max(8, 7) = 32，6 个节点 × 每节点 4 个并发 = 24，在上限之内。13 台 4 vCPU 的节点能把曲线画得更长，但每个节点太小，主节点的连接上限也只够每节点 2 个并发。
- **超线程时只用一半。** 同一物理核上的两个超线程合起来只比一个核快约 20–30%。把节点排满全部逻辑 CPU，后面几个规模的增长会被超线程吃掉，看起来像是软件扩展不好。
- **宿主机要留余量。** 宿主机自己、虚拟网桥和 SILO 的磁盘 I/O 都要 CPU。

PVE 里每台虚拟机的设置：

- **CPU 类型选 `host`。** DuckDB 会用到 AVX2 等指令集，默认的 `kvm64` 会让查询明显变慢。
- **关闭内存气球（Ballooning）。** 内存固定分配。宿主机 512 GB 足够：6 × 32 + 16 + 8 = 216 GB。
- **网卡用 VirtIO，接同一个网桥。** 打开 Multiqueue，队列数等于 vCPU 数。虚拟机之间的流量不经过物理网卡，带宽不是问题，`WARM` 用默认的 180 秒即可。
- **SILO 的数据盘放在 SSD 存储上。** 用 VirtIO SCSI；如果宿主机是 NUMA，SILO 与节点不必刻意分开。
- **CPU 绑定（可选，建议）。** 在 `CPU affinity` 里，给每台节点固定一组不重叠的物理核，并让同一台虚拟机的核落在同一个 NUMA 节点内。不绑定也能测，只是结果的波动会大一些。
- **测试期间宿主机不跑其他虚拟机的负载。**

架构是 Linux x86-64，需要 moraine 的 Linux x86-64 构建：在 fork 的 Actions 里触发「Fork Linux x86-64」，ref 选 `poc-restapi`。

#### 实际宿主机：2 × Xeon Silver 4216（2 路 × 16 核 × 2 超线程 = 64 逻辑 CPU）、512 GB

这台宿主机有 32 个物理核、2 个 NUMA 节点。偶数号 CPU 在 NUMA 0，奇数号在 NUMA 1；CPU k 与 k+32 是同一物理核的两个超线程（先在宿主机上用 `cat /sys/devices/system/cpu/cpu0/topology/thread_siblings_list` 核对，应输出 `0,32`）。

做法是**每台虚拟机拿整颗物理核（两个超线程都给它），虚拟机之间不共享物理核**。这样超线程只在虚拟机内部起作用，每个节点的算力相同，加一个节点就是加 4 颗独占的物理核，扩展曲线是干净的。6 个节点共占 24 个物理核：

| 虚拟机 | vCPU | 内存 | 物理核 | `affinity` | NUMA |
| --- | --- | --- | --- | --- | --- |
| n1（主节点） | 8 | 32 GB | 4 | `0,2,4,6,32,34,36,38` | 0 |
| n2 | 8 | 32 GB | 4 | `8,10,12,14,40,42,44,46` | 0 |
| n3 | 8 | 32 GB | 4 | `16,18,20,22,48,50,52,54` | 0 |
| n4 | 8 | 32 GB | 4 | `1,3,5,7,33,35,37,39` | 1 |
| n5 | 8 | 32 GB | 4 | `9,11,13,15,41,43,45,47` | 1 |
| n6 | 8 | 32 GB | 4 | `17,19,21,23,49,51,53,55` | 1 |
| s3（SILO） | 4 | 16 GB | 2 | `24,26,56,58` | 0 |
| driver | 4 | 8 GB | 2 | `28,30,60,62` | 0 |
| 留给宿主机 | | | 4 | `25,27,29,31,57,59,61,63` | 1 |

PVE 命令示例（`<vmid>` 换成实际编号）：

```bash
qm set <vmid> --cores 8 --sockets 1 --cpu host --memory 32768 --balloon 0 --numa 1 --affinity 0,2,4,6,32,34,36,38
```

- **频率。** 这颗 CPU 单核睿频 3.2 GHz，核用得越多，全核频率越低，规模越大，每个节点越慢一点，看起来像软件扩展变差。测试期间可以在宿主机上固定频率，让各个规模可比：`cpupower frequency-set -g performance`，并关闭睿频：`echo 1 > /sys/devices/system/cpu/intel_pstate/no_turbo`，测完改回 0。做不了也没关系，报告里注明即可。
- **规模。** `run rest 1,2,3,4,5,6`、`run forward 1,3,6`。规模 1–3 在同一颗 CPU 上，4–6 跨到第二颗：如果 3 → 4 的增长明显小于 2 → 3，就是跨 NUMA 的影响（REST 请求与 S3 读取要跨到另一颗 CPU）。
- **REST 连接上限。** 主节点 8 vCPU，上限 4 × max(8, 7) = 32；6 个节点 × 4 个并发 = 24，在上限之内。

按这样分配时，`hosts` 只写 6 行（或 4 行）`node`；`e24.env` 保持 `THREADS_PER_NODE=4`、`MEMORY_LIMIT=20GB`、`JOPTS=-Xmx4g`；数据量照旧用 6 亿行（约 9.4 GB）。

## 3. 准备

在 `driver` 上：

```bash
git clone -b poc-restapi https://gitee.com/RobotSlacker/slackerdb.git && cd slackerdb/poc/e24
cp hosts.example hosts            # 填写实际地址：1 行 s3、1 行 driver、13 行 node
cp e24.env.example e24.env        # 填写 bucket、目录、扩展路径等
export AWS_ACCESS_KEY_ID=... AWS_SECRET_ACCESS_KEY=...   # SILO 的账号，不写进文件
```

- 在 SILO 上先建好 bucket，名称与 `e24.env` 里的 `BUCKET` 一致。
- 把节点平台的 `moraine.duckdb_extension` 放到 `driver` 上，路径填进 `MORAINE_EXT`。

## 4. 执行

```bash
./e24.sh check                    # 检查机器与 S3 带宽，看最后的 verdict：有 FAIL 先解决，WARN 按提示调参数
./e24.sh deploy                   # 编译本分支，把运行包、扩展、凭据发到各节点
./e24.sh load 600000000           # 写入 6 亿行（几分钟到十几分钟），最后会打印数据量，确认远小于 MEMORY_LIMIT
nohup ./e24.sh run rest 1,2,4,8,13 > run-rest.log 2>&1 &      # PVE 上按 2 节的表：1,2,3,4,6
# 跑完后（约 40 分钟）再跑转发模式的对照
nohup ./e24.sh run forward 1,4,13 > run-forward.log 2>&1 &     # PVE 上：1,3,6
./e24.sh report                   # 汇总到 results/report.md
./e24.sh diag                     # 诊断：成员短查询的 REST 开销、全表聚合的线程数与基线（RUNBOOK-PVE.md 第 9 节）
```

- **`WARM`：** 按 `check` 测到的总带宽设置：WARM ≥ 1.5 × 13 × 数据 GB × 1024 / 总带宽 MB/s，且不少于 180 秒。例如 1 GbE（约 110 MB/s）时约 1600 秒。
- **耗时：** 每个模式需要启动约 1 分钟，加 `WARM`，再加每个规模约 5.5 分钟。REST 5 个规模 + 转发 3 个规模，10 GbE 下合计约 1 小时。
- **看进度：** `tail -f run-rest.log`；`./e24.sh status` 查看各节点是否在运行，以及各自的角色。
- **可选：带写入的场景。** 在 `e24.env` 里设 `WRITE_RATE=5`，然后把 `RESULTS` 换一个目录，再跑一次 `run rest 1,4,13`，看持续写入时，快照变化对查询的影响。

## 5. 判定与交回

`results/report.md` 每个规模一行。主要看：

- **REST 模式的「相对 1 节点」。** 应当随节点数上升。每节点效率越接近 100% 越好；低于 50% 时，看是哪种资源先到顶。
- **主节点 CPU。** REST 模式下，每个查询都要从主节点取快照和文件列表。`point`、`range` 这类轻查询占比高时，主节点可能先成为瓶颈。这正是要测出来的。
- **主节点 REST 连接数峰值。** 应当低于 4 × max(8, 核数 − 1)，否则会出现 #2026 的停顿（p99 会到 5 秒以上）。
- **转发模式。** 吞吐不随节点数增长，作为对照。
- **错误。** 应为 0。不为 0 时，`report.md` 末尾会列出最后一次的错误。

交回：`results/` 目录整个打包（含各规模的 `load.json`、`sample-*.txt`、`params.txt` 和各模式的节点日志），加上 `check.txt` 和 `run-*.log`。

## 6. 文件

| 文件 | 说明 |
| --- | --- |
| `e24.sh` | 控制脚本：`check`、`deploy`、`load`、`start`、`stop`、`run`、`report`、`status` |
| `E24Load.java` | 数据准备与压测客户端（JDBC，闭环并发） |
| `sampler.sh` | 发到各节点，每 5 秒采样 CPU、网络、内存、REST 连接数 |
| `report.py` | 汇总结果 |
| `hosts.example`、`e24.env.example` | 配置模板 |

整个流程（`check` → `deploy` → `load` → `run rest 1,2,3` → `report`）已在 Mac 上用 3 个本机节点跑通。单机上没有 `/proc`，CPU 和网络采样为空，计算部分已用 Linux 格式的样本核对过。
