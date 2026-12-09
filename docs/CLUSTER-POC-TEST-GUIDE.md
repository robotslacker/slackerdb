# 集群 PoC 测试说明（Windows x64 / Linux x64）

本文写给在 Windows 或 Linux 上复跑集群 PoC 测试的人。设计、Mac 上的结果和各项决定见
[CLUSTER-POC-DESIGN.md](CLUSTER-POC-DESIGN.md)。两个平台的步骤相同，差别单独标出。
Windows 的实测结果和发现的限制见 [CLUSTER-POC-WINDOWS-RESULTS.md](CLUSTER-POC-WINDOWS-RESULTS.md)。

## 1. 要证明什么

**闸口 3**：只依赖 S3 兼容存储，1 主 2 StandBy 的集群在**单一故障**后 10 秒内恢复写服务；所有故障注入下**零写错**：

- 确认成功的事务整批存在；
- 确定失败的事务整批不存在；
- 结果未知的事务整批存在或整批不存在；
- 没有重复行，也没有不属于任何事务的行。

直连节点和经 dbproxy 接入两种方式都要满足。连续两次故障（新主在挂载中又崩溃）单独记录，不计入 10 秒（决定第 7 项）。

另有两项附加检查，不计入闸口 3，但这次一并跑：

| 附加项 | 为什么 |
| --- | --- |
| **显式 `COMMIT` 不栈溢出**（moraine [#579](https://github.com/morainedb/moraine/issues/579) / [#583](https://github.com/morainedb/moraine/pull/583)） | DuckDB 线程数 ≥ 2 时，显式提交可能在 DuckDB 工作线程上执行。修复前在 macOS 上必崩。Windows 线程默认栈 1 MB，Linux 通常 8 MB，余量比 macOS 大，但没有实测过 |
| **自动维护中换主**（设计文档「自动维护」的验证项 1–3） | 工程化阶段默认开启维护，需要确认维护与业务写入不冲突、换主后新主接着维护、对账仍然零写错 |

## 2. 用哪个版本

| 组件 | 来源 | 版本 |
| --- | --- | --- |
| SlackerDB | gitee `poc/cluster` 分支 | 不早于 `015ed022`（含 `lake.moraine.*` 自动维护、M4 的 `LAKE_MAINTENANCE` / `THREADS`） |
| moraine | fork <https://github.com/robotslacker/moraine> 的 `main` 分支 | 不早于 `0b36664` |
| DuckDB | moraine 子模块 | v2.0.1（`8d78114e`），JDBC `duckdb_jdbc 2.0.1.0` |

moraine fork 的 `main` 是上游 `main` 加上以下还没被上游合并的修复。**不要用上游 moraine 或旧的构建**：

- #581：提交延迟不随快照数增长；
- #593（`fix/s3-list-auth-refusal`）：S3 对 LIST 返回 401/403 时 ATTACH 立即报错。上游重写 #560 后漏了这种情况，密钥错误时挂载会一直卡住。
- #595（`fix/expiry-rebase`）：持续写入下快照过期能完成（#594）。没有它，开启维护后快照永远不会被回收。
- #596（`fix/flush-replayed-wal`）：新主挂载后把回放的内存表写成 L0，挂载耗时不随换主增长（Windows A 轮 attach 超时的根因，见 7.6 节）。

#556（Windows MSVC 编译）、#557（Windows 本地 `DATA_PATH`）、#558、#559、#560（凭据被拒立即报错）和 #583（提交与 ATTACH 不栈溢出）都已经在上游合并。

## 3. 环境准备

| 组件 | Windows x64 | Linux x64（以 Ubuntu 24.04 为例） |
| --- | --- | --- |
| JDK / Maven | 21 / 3.9 | 21 / 3.9（`apt install openjdk-21-jdk maven`） |
| Python 3 | 3.12+（`analyze.py`、`proxy_errors.py`） | 系统自带 |
| Git | Git for Windows（含 Git Bash，跑 M2/M3 脚本用） | `apt install git` |
| 本地 S3 | SILO `silo_*_windows_amd64.zip` | SILO `silo_*_linux_amd64.tar.gz` |
| 故障注入 | Toxiproxy 2.13.0 `toxiproxy-server-windows-amd64.exe` | Toxiproxy 2.13.0 `toxiproxy-server-linux-amd64` |
| 进程暂停 | Sysinternals PsSuspend（`PSSUSPEND` 指向 `pssuspend.exe`，首次运行需接受许可） | 系统自带 `kill -STOP` / `kill -CONT` |
| moraine 编译 | 见第 4 节 | 见第 4 节 |

- **下载来源**：SILO 从 <https://github.com/pgsty/silo/releases> 下载，并核对 `checksums.txt`；Toxiproxy 从 <https://github.com/Shopify/toxiproxy/releases> 下载。
- **机器**：建议内存 ≥ 16 GB，可用磁盘 ≥ 40 GB（Mac 上 moraine 的 `target` 与 `build` 目录合计约 25 GB）。
- **Windows 防火墙**：M5 的节点监听全部地址，第一次启动 java 时会弹出防火墙提示，需要允许专用网络。

## 4. 编译 moraine 扩展

### Windows

按 [moraine/WINDOWS-BUILD.md](moraine/WINDOWS-BUILD.md) 的第 1–4 节准备 MSVC、Rust、CMake、Ninja、GNU Make 并编译。源码换成 fork：

```powershell
git clone https://github.com/robotslacker/moraine C:\src\moraine
cd C:\src\moraine
git submodule update --init --depth 1 duckdb extension-ci-tools
git log --oneline -1          # 不早于 0b36664
# 按 WINDOWS-BUILD.md 第 3 节打开构建终端后：
$env:RUSTFLAGS = '-C target-feature=+crt-static'
$env:EXT_RELEASE_FLAGS = '-DCMAKE_SHARED_LINKER_FLAGS=/NODEFAULTLIB:MSVCRT'
cargo xtask build-extension
```

已有旧克隆的话，`git pull` 后重新执行最后一行即可，重编约 15–20 分钟。

### Linux

```bash
sudo apt-get update
sudo apt-get install -y build-essential gcc-14 g++-14 cmake ninja-build ccache git python3 pkg-config curl zip unzip tar
curl https://sh.rustup.rs -sSf | sh -s -- -y        # 版本由仓库的 rust-toolchain.toml 固定为 1.96.1，首次构建时自动安装
. "$HOME/.cargo/env"
git clone https://github.com/robotslacker/moraine ~/work/moraine
cd ~/work/moraine
git submodule update --init --depth 1 duckdb extension-ci-tools
git log --oneline -1          # 不早于 0b36664
export CC=gcc-14 CXX=g++-14   # 与上游 Linux CI 一致
cargo xtask build-extension
```

首次编译会构建 vcpkg 依赖与整个 DuckDB，8 核机器上约 30–60 分钟。

### 两个平台都要做的检查

产物：

- `build/release/extension/moraine/moraine.duckdb_extension`：后面的 `MORAINE_EXT` 指向它；
- `build/release/duckdb`（Windows 上是 `duckdb.exe`）：同版本的 DuckDB CLI。

```bash
# 1) 安装 httpfs（集群模式启动时会 LOAD httpfs）
build/release/duckdb -c "INSTALL httpfs; SELECT version();"      # 应为 v2.0.1

# 2) 栈溢出修复的回归测试：512 KiB 栈的线程上提交一个 128 KiB 状态的 future，修复前栈溢出
cargo test -p moraine-duckdb --lib runtime::tests::a_large_commit_future_completes_on_a_worker_sized_stack

# 3) 延迟修复的单测
cargo test -p moraine --lib schema_versions
```

第 2、3 条都应为 `ok`。有条件的话再跑一次 `cargo test -p moraine-duckdb --lib`，记下通过数。

更完整的做法是运行 fork 里的 `slackerdb/check.sh`：它包含上面的检查，还会用 SlackerDB 同版本的 `duckdb_jdbc` 跑契约测试，覆盖写者 fencing、`commit outcome unknown`、栈溢出、自动维护和 S3。用法见 moraine 克隆里的 `slackerdb/README.md`；Windows 上在 Git Bash 里用 `SKIP_BUILD=1` 运行，S3 部分要指向 SILO。

## 5. 编译 SlackerDB

在 SlackerDB 仓库根目录执行。

### Linux（bash）

```bash
git clone -b poc/cluster https://gitee.com/RobotSlacker/slackerdb.git && cd slackerdb
git log --oneline -1          # 不早于 015ed022
mvn -q -pl cluster,dbserver,dbproxy -am install -DskipTests
mvn -q -pl dbserver dependency:build-classpath -Dmdep.outputFile=/tmp/dbserver.cp
mvn -q -pl dbproxy  dependency:build-classpath -Dmdep.outputFile=/tmp/dbproxy.cp
export CP="$PWD/dbserver/target/classes:$(cat /tmp/dbserver.cp)"
export PROXY_CP="$PWD/dbproxy/target/classes:$(cat /tmp/dbproxy.cp)"
export MORAINE_EXT=$HOME/work/moraine/build/release/extension/moraine/moraine.duckdb_extension
```

### Windows（PowerShell）

classpath 分隔符是 `;`，不是 `:`：

```powershell
git clone -b poc/cluster https://gitee.com/RobotSlacker/slackerdb.git C:\src\slackerdb; cd C:\src\slackerdb
git log --oneline -1          # 不早于 015ed022
mvn -q -pl cluster,dbserver,dbproxy -am install -DskipTests
mvn -q -pl dbserver dependency:build-classpath "-Dmdep.outputFile=$env:TEMP\dbserver.cp"
mvn -q -pl dbproxy  dependency:build-classpath "-Dmdep.outputFile=$env:TEMP\dbproxy.cp"
$env:CP       = "$PWD\dbserver\target\classes;" + (Get-Content $env:TEMP\dbserver.cp -Raw).Trim()
$env:PROXY_CP = "$PWD\dbproxy\target\classes;"  + (Get-Content $env:TEMP\dbproxy.cp -Raw).Trim()
$env:MORAINE_EXT = 'C:\src\moraine\build\release\extension\moraine\moraine.duckdb_extension'
```

### 单元测试

两个平台都跑。

```bash
mvn -pl cluster,dbserver test
```

Mac 上的结果为 dbserver 735 个通过、0 失败、3 个跳过。记下失败的测试名；与集群无关的失败也要记下，但不阻塞后续步骤。

## 6. 启动 S3 与 Toxiproxy

两个窗口分别执行，测试期间一直开着。下面的账号密码只用于本机测试存储。

```bash
# Linux
MINIO_ROOT_USER=m0admin MINIO_ROOT_PASSWORD=m0secret123 \
  ./silo server <数据目录> --address 127.0.0.1:9000 --console-address 127.0.0.1:9001
./toxiproxy-server-linux-amd64 -host 127.0.0.1 -port 8474
```

```powershell
# Windows
$env:MINIO_ROOT_USER='m0admin'; $env:MINIO_ROOT_PASSWORD='m0secret123'
.\silo.exe server D:\silo-data --address 127.0.0.1:9000 --console-address 127.0.0.1:9001
.\toxiproxy-server-windows-amd64.exe -host 127.0.0.1 -port 8474
```

之后所有窗口都设置测试用的凭据：

- Linux：`export AWS_ACCESS_KEY_ID=m0admin AWS_SECRET_ACCESS_KEY=m0secret123`
- Windows：`$env:AWS_ACCESS_KEY_ID='m0admin'; $env:AWS_SECRET_ACCESS_KEY='m0secret123'`

## 7. 测试步骤

按顺序执行。每步把输出目录（`WORK`，或屏幕输出）留下，第 8 节说明要交回什么。

### 7.1 M0：S3 一致性与 moraine 探针（约 10 分钟）

S3 一致性探针**同时负责建 bucket `m0-probe`**，后面所有步骤都用它，必须先跑。命令见
[poc/m0/README.md](../poc/m0/README.md)。Windows 上把 `VAR=... java` 改为先 `$env:VAR=...` 再执行 `java`。

```bash
cd poc/m0/s3-conformance && mvn -q package
S3_ENDPOINT=http://127.0.0.1:9000 S3_BUCKET=m0-probe S3_CREATE_BUCKET=true java -jar target/s3-conformance-0.1.0.jar
cd ../moraine-probe && mvn -q package
S3_ENDPOINT=http://127.0.0.1:9000 S3_BUCKET=m0-probe java -jar target/moraine-probe-0.1.0.jar
```

**预期**：一致性探针全部通过；moraine 探针中旧写者被 fence（`writer fenced`），S3 中断场景下提交和挂载按超时返回，不会一直卡住。

### 7.2 M1：租约组件（约 1 分钟）

```bash
LEASE_S3_ENDPOINT=http://127.0.0.1:9000 LEASE_S3_BUCKET=m0-probe mvn -pl cluster test -Dtest=S3LeaseStoreIT
```

**预期**：条件写冲突语义通过；三次真实切换计时约 4.1 秒（Mac：4108 / 4106 / 4117 ms）。

### 7.3 M2 / M3：端到端脚本（各约 2 分钟）

- **Linux**：直接运行，`kill -STOP` 可用。

  ```bash
  poc/m2/run-e2e.sh
  poc/m3/run-e2e.sh
  ```

- **Windows**：在 Git Bash 里运行。这两个脚本在 Windows 上**没有实测过**，有以下注意事项：
  - 路径写成 `C:/...` 形式：`MORAINE_EXT` 和输出目录 `WORK` 都会写进节点配置文件，Java 不认识 `/c/...`。
  - `CP` 用 PowerShell 里得到的那串（以 `;` 分隔），在 Git Bash 里用 `export CP='...'` 原样设置。
  - `kill -STOP` 在 Git Bash 里对 Windows 进程无效，暂停那一步的结果不算；暂停场景以 M4（PsSuspend）为准。

  ```bash
  export WORK=C:/temp/m2-run MORAINE_EXT=C:/src/moraine/build/release/extension/moraine/moraine.duckdb_extension
  poc/m2/run-e2e.sh
  WORK=C:/temp/m3-run poc/m3/run-e2e.sh
  ```

  脚本卡住或路径报错就跳过 M2/M3，在结果里注明。M4 覆盖了它们的全部场景。

**预期**：最后对账通过（退出码 0），输出中 `a is primary` / `b is primary` 依次出现。

### 7.4 M4：故障注入与对账（闸口 3 主体）

从 `poc/m4` 目录运行，各场景说明见 [poc/m4/README.md](../poc/m4/README.md)。每一轮都设置**新的** `WORK` 目录。

以下命令以 Linux（bash）为例。Windows 在 PowerShell 里先设 `$env:WORK=...` 等变量，再执行同样的 `java` 命令，另加 `$env:PSSUSPEND='C:\tools\pssuspend.exe'`。

| 轮次 | 命令 | 时长 | 说明 |
| --- | --- | --- | --- |
| A. 全部场景各 30 次 | `WORK=<目录A> java -cp "$CP" ChaosRunner.java scenarios all 30` | 约 3–4 小时（Mac 2 小时 56 分钟） | 闸口 3 主体；维护关闭（默认）。附带看提交耗时：有 #581 后应不再随时间增长（Mac 修复前 3 小时内 p50 从 23 ms 升到 228 ms） |
| B. S3 整体中断 120 秒 | `WORK=<目录B> java -cp "$CP" ChaosRunner.java scenarios s3-outage-120s 1` | 约 5 分钟 | 专项 |
| C. 随机混沌 | `WORK=<目录C> java -cp "$CP" ChaosRunner.java chaos 120` | ≥ 2 小时 | 闸口 3 要求至少连续 2 小时 |
| D. 栈溢出检查 | `WORK=<目录D> THREADS=4 java -cp "$CP" ChaosRunner.java scenarios crash,pause 10` | 约 20 分钟 | 附加项：线程数 4，客户端都是显式 `COMMIT` |
| E. 维护中换主 | `WORK=<目录E> LAKE_MAINTENANCE=true java -cp "$CP" ChaosRunner.java chaos 120` | ≥ 2 小时 | 附加项：开启 dbserver 内置默认维护（每 10 分钟一次） |

- **时间不够时**：先跑 C，再跑 A 的子集（`scenarios crash,pause,primary-s3-blackhole,attach-crash 30`）。B、D 用时短，都跑。
- **轮次 D 的判据**：各节点日志（`a.log`、`a.out` 等）和 `events.log` 里不能出现 `has overflowed its stack`、`STATUS_STACK_OVERFLOW`、`0xC00000FD`，也不能出现非注入造成的进程退出。崩溃时进程退出码在 Windows 上通常是 `-1073741571`（`0xC00000FD`），在 Linux 上是 SIGSEGV 或 SIGABRT（139 / 134）。
- **轮次 E 的额外判据**：
    - 节点日志启动时应打印 `moraine attach options: [...]`。
    - 维护的执行记录在湖里，不在节点日志中（moraine 的日志进 DuckDB 的 `duckdb_logs`）。运行期间或结束后，经任一节点（多主机串）执行：`SELECT started_at, step, status, left(detail, 200) FROM moraine_maintenance_status('lake') WHERE status NOT IN ('ran','skipped')`。
    - 对账要求与 A–C 相同。
    - **快照必须被回收**（需要 #595）：运行满 1 小时后，`expire_snapshots` 应当成功（`status = 'ran'`，`detail` 里 `processed N selected snapshots`，N > 0），快照数应稳定在约 1 小时的提交量，不再持续增长。查快照数：`SELECT count(*), min(snapshot_id) FROM ducklake_snapshots('lake')`。
    - 如果仍反复出现 `commit conflict: a concurrent commit moved the head on every attempt`，说明用的构建不含 #595（检查 fork 版本），或者修复在这个平台上不够用，记录并反馈。其他步骤失败也要记录并反馈。

**每轮结束后**：

```bash
python3 analyze.py <WORK>          # 生成分析
```

查看 `summary.md`（按场景汇总的恢复时间）和 `reconcile.txt`（对账结论）。对账失败时程序退出码为 1。

**预期**（与 Mac 对照，见设计文档「M4 结果」）：

- 三轮全部零写错。
- 单一故障的换主都在 10 秒内（Mac：新主确认 p99 最差 7.7 秒）。
- `attach-crash`（新主在挂载中崩溃）单独记录（Mac：p50 11.3 秒、max 11.8 秒）。

### 7.5 M5：经 dbproxy 接入

在 7.4 的基础上再设置 `PROXY_CP` 运行：

```bash
WORK=<目录F> PROXY_CP="$PROXY_CP" java -cp "$CP" ChaosRunner.java scenarios crash,pause,primary-s3-blackhole,crash-stay-down 10
WORK=<目录G> PROXY_CP="$PROXY_CP" java -cp "$CP" ChaosRunner.java chaos 120
python3 proxy_errors.py <WORK>
```

- dbproxy 靠组播（默认 `239.255.66.77:46677`）发现后端。Linux 上如果 dbproxy 一直找不到后端，检查是否有组播路由：`ip route show | grep 224.0.0.0`，没有的话执行 `sudo ip route add 224.0.0.0/4 dev <网卡>`。另外检查防火墙是否放行 UDP 46677。
- Windows 需在防火墙中允许 java 的专用网络访问。

**预期**：对账零写错；`crash-stay-down` 经 dbproxy 的「恢复后仍失败」为 0；其余场景经 dbproxy 的失败数与直连相当（个位数的 `08006`）。Mac 结果：写入恢复 p50 约 6 秒，暂停场景经 dbproxy 约 9 秒（见设计文档「M5 结果」）。

### 7.6 Windows：attach 变慢的修复与复测（当前优先）

**原因已经查清**（详见 [CLUSTER-POC-WINDOWS-RESULTS.md](CLUSTER-POC-WINDOWS-RESULTS.md) 4.3 节）：

- moraine 默认 `moraine_store_memory` 为 1GB，即内存表攒到 64 MiB 才写一次 L0 SST。
- 在那之前，主节点被杀后，新主挂载要把上次写 L0 以来的全部 WAL 回放一遍，每个 WAL 文件一次 HEAD 加一次 GET。
- 回放量随写入一直增长，直到下一次写 L0。Windows 上每次 S3 请求更慢，约 45 次换主后挂载超过 4 秒。

**修复**：`poc/cluster` 的 `471642cd` 起，集群模式在 ATTACH 之前执行 `SET GLOBAL moraine_store_memory = '8MB'`。

- 内存表每 4 MiB 写一次 L0，新主最多回放约 4 MiB 的 WAL。
- 可用节点配置 `cluster.moraine_store_memory` 调整，默认 `8MB`。
- Mac 上 25 次 crash：「挂载 lake」稳定在 47–186 ms，不再增长，零写错。之前同类轮次会涨到 200–600 ms。

**Windows 复测步骤**：

1. `git pull` 到 `poc/cluster` 不早于 `471642cd`，重新编译 SlackerDB（第 5 节）。moraine 扩展最好换成 fork `main` 不早于 `0b36664` 的构建（含 #596）；旧构建加 8MB 设置也能绕开问题。
2. 先跑一轮冒烟确认设置生效：`WORK=<目录> java -cp "$CP" ChaosRunner.java scenarios crash 25`。
    - 按下面第 1 步拆分 attach，`lake_mount` 应当不随任期增长（Windows 上预计稳定在 1 秒以内）。
    - 对留下的 lake 跑下面第 2 步，`l0_ssts` 应当大于 0（修复前是 0）。
3. 通过后按 7.4 节重跑 A（30 次矩阵）、C、E，再跑 7.5 节 M5。每轮都交回 `attach-phases.csv`。
4. 如果 `lake_mount` 仍然增长，交回第 2 步的诊断输出。

下面是诊断工具的用法。所需文件都在 `poc/cluster` 的 `poc/m4` 下（`attach-phases.awk`、`attach-diagnose.sql`）。

**第 1 步：拆分 attach**（对任意一轮的 `WORK` 目录，用 Git Bash）：

```bash
for f in a.log b.log c.log; do awk -f poc/m4/attach-phases.awk <WORK>/$f; done | sort -t, -k2 -n > <WORK>/attach-phases.csv
```

输出列是 `file,term,attach,duckdb_start,lake_mount,sys_mount,rest`（毫秒）：

| 列 | 含义 | Mac D 轮 | Windows 第一次复测 |
| --- | --- | --- | --- |
| `duckdb_start` | 新建 DuckDB 实例、加载扩展 | 约 550–600（同一进程再次成为主时约 20） | 约 900 |
| `lake_mount` | ATTACH moraine catalog（含预热） | 46 起步，涨到约 200 后回落 | 461 起步，+41 ms/次，最高 2454 |
| `sys_mount` | 挂载 `sys` 库 | 约 10 | 约 100 |
| `rest` | 启动监听端口等 | 约 70 | 约 450 |

**第 2 步：单独挂载一次留下的 lake**。

1. 选一个已经出现 attach 变慢的轮次，从它的 `a.conf` 里取 `ducklake_meta`，例如 `m4-A-direct` 是 `moraine:s3://m0-probe/m4-1796731046/lake`。
2. **先停掉这一轮的所有节点**（ChaosRunner 结束后节点会被停掉；如果中途中止，确认没有残留的 java 进程）。否则这次 ATTACH 会把主节点 fence 掉。
3. 在 PowerShell 里执行，`<key>`/`<secret>` 用 SILO 的凭据，扩展路径换成本机的：

```powershell
$env:MORAINE_LOG='debug'
$ext = 'C:/Work/slackerdb/.tools/moraine-ext/moraine.duckdb_extension'
$lake = 'ducklake:moraine:s3://m0-probe/m4-1796731046/lake'
foreach ($ep in @('127.0.0.1:9000', '127.0.0.1:19100')) {   # 先直连 SILO，再经 Toxiproxy
  duckdb.exe -unsigned -cmd "LOAD httpfs; LOAD '$ext';" `
    -cmd "CREATE SECRET s (TYPE s3, KEY_ID '<key>', SECRET '<secret>', ENDPOINT '$ep', URL_STYLE 'path', USE_SSL false, REGION 'us-east-1');" `
    -cmd "SET VARIABLE lake_url = '$lake';" `
    -f poc/m4/attach-diagnose.sql > "attach-diagnose-$($ep.Split(':')[1]).out"
}
```

用 Toxiproxy 端口时要保证 Toxiproxy 在运行且没有残留的 toxic。每个端口各跑两次，第二次的结果更能代表稳定状态。

输出有四部分：

- ATTACH 的 `Run Time`；
- 挂载期间的 S3 请求数，按对象种类（`compacted`、`wal`、`manifest` 等）分组；
- moraine 的 info 日志：其中 `opened catalog read-write (... elapsed_ms=N)` 是 moraine 自己测的挂载耗时，`warmed every written segment (warmed=N)` 是预热的数据段数；
- 每个子空间的 `l0_ssts`、`sorted_runs`、`sorted_run_ssts`。

**Mac 对照**（跑过 2 小时 E 轮、36 万个快照的 lake，直连 SILO）：

- 挂载 `elapsed_ms` 约 120；
- 预热 7 个数据段；
- 挂载期间约 180 次 `compacted` GET；
- 各子空间 L0 不超过 4 个，sorted run 1–4 个。

**怎么判断**：

| 现象 | 结论 | 后续 |
| --- | --- | --- |
| L0 或 sorted run 明显多于 Mac，请求数也多 | 压缩积压 | 向 moraine 提 issue：预热不阻塞挂载，或限制 L0 积累 |
| 数量与 Mac 相近，但 `elapsed_ms` 远大于 120 | Windows 上 S3 读取慢 | 对比 9000 与 19100 两次的差，判断是 SILO 还是 Toxiproxy；评估同时放大 `attach_timeout_ms` 和租约 TTL |
| 单独挂载很快，但集群里很慢 | 与持续写入或压缩同时进行有关 | 在一轮 A 跑到约 30 次换主时暂停 ChaosRunner、停节点，再做第 2 步 |

**交回**：

- 各轮的 `attach-phases.csv`；
- `attach-diagnose-9000.out`、`attach-diagnose-19100.out`；
- SILO 的日志里是否还有 `.metacache/.../xl.meta: Access is denied`。

### 7.7 Linux AARCH64：8MB 修复前基线（2026-12-09）

一次完整的 Linux AARCH64 复测已经跑过，用的是 `c407fe58`（早于 `471642cd`）+ moraine
`b20c405` 的 linux_arm64 artifact（artifact 16158822321），即**7.6 修复前的基线**：

- M0–M3、A/B/D、M5-F 零写错；单一故障换主 ≤ 10 秒；`THREADS=4` 显式 `COMMIT` 无栈溢出。
- C/E/G 在 60–70 分钟后复现与 Windows 第一轮相同的 attach 增长，越过 4 秒后 halt/重启循环；
  数据仍然零写错。修复 `471642cd` 在这些轮次里还没生效。
- E 的 `expire_snapshots` 在 1 小时后全部 `commit conflict`（`b20c405` 早于 #595）；M5-G 还观察到
  一次「StandBy 活着但不服务、也不退出」的僵尸进程，人工 `kill -9` 后恢复。

结论和原始数据见 [poc/m4/results-linux-aarch64-silo.md](../poc/m4/results-linux-aarch64-silo.md)。
**要在 Linux AARCH64 上关闭闸口 3，仍需按本节上面的步骤，用 `471642cd` + `0b36664` 重跑 C/E/G。**
Linux 的挂载起点比 Windows 高（约 1.9 秒 vs 1.7 秒），修复后离 4 秒的余量更小，重跑时要重点确认
`lake_mount` 不随任期增长。

## 8. 交回什么

每一轮把 `WORK` 目录里的以下文件打包，文件名标明平台和轮次（如 `windows-A.zip`、`linux-C.zip`）：

- `summary.md`、`results.csv`、`reconcile.txt`、`events.log`；
- `analyze.py` 的输出；
- 节点日志（`a.log`、`b.log`、`c.log` 与 `*.out`）；
- `attach-phases.csv`（7.6 节第 1 步）。

另外附上一段文字，说明：

- 机器的 CPU、内存、磁盘和操作系统版本；
- moraine 和 SlackerDB 的 commit（`git log --oneline -1`）；
- 第 4、5 节单元测试的通过数与失败项；
- 跳过了哪些步骤，原因是什么。

拿到后，结果整理进设计文档，各平台的原始输出放到 `poc/m4/results-<平台>-silo.md`。

## 9. 常见问题

| 现象 | 处理 |
| --- | --- |
| 节点启动报 `cluster mode needs AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY` | 当前窗口没设凭据（第 6 节） |
| 启动报 `Extension ... not found` 或版本不符 | `MORAINE_EXT` 路径不对；或 httpfs 没装：用同一个 `build/release/duckdb` 执行 `INSTALL httpfs` |
| 启动报 `lake.moraine...` 相关错误 | 配置里的 `lake.moraine.*` 写法不对，见设计文档「自动维护」；M4 不需要手写这组参数 |
| 挂载很久不返回 | 检查 SILO 是否在运行、bucket `m0-probe` 是否存在（7.1）；凭据错误会在 2 秒内报错（#560） |
| Windows 上 `pause` 场景报找不到 pssuspend | 设置 `PSSUSPEND` 为 `pssuspend.exe` 的完整路径，先手工运行一次接受许可 |
| 端口被占用 | M4 用 15432–15434、25432–25434、19100–19102、15440；关闭上一轮残留的 java 进程 |
| Linux 上 `kill -STOP` 后节点仍在续约 | 检查被暂停的是不是 java 进程本身，而不是包了一层 shell 的进程（M4 直接启动 java，不会有这个问题） |
