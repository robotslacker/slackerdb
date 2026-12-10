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
| SlackerDB | gitee `poc/cluster` 分支；REST 模式用 `poc-restapi` 分支 | 第五轮：`poc/cluster` 不早于 `545a0c14`，`poc-restapi` 不早于 `5d21ad3c`（见 7.11 节）。第四轮为 `6dd3ce0a` |
| moraine | fork <https://github.com/robotslacker/moraine> 的 `poc-slackerdb` 分支 | 第五轮：`fc54755`（上游 `main` `9296176`，已含 #612；加未合并的 #625、#628），下载地址见 7.11 节。第四轮为 `7a0560e` |
| DuckDB | moraine 子模块 | v2.0.1（`8d78114e`），JDBC `duckdb_jdbc 2.0.1.0` |

**2026-12-09 第五轮**：用 `fc54755` 的 CI 构建，见 7.11 节。**此前**：第四轮起用 fork `poc-slackerdb` 分支的 `7a0560e`，它在 `main` 上加了 #610 的修复（维护线程在降级后 join 自己，Windows 上表现为 `0xC0000409`、Linux 上为退出码 134），修复还在上游 PR #612 里。下面这段说的是 `main`。

2026-12-08 起，PoC 需要的修复**全部已被上游合并**，fork 的 `main`（`7297573`）= 上游 `main`（`e05c31f`）加 fork 专用的 CI workflow，代码与上游相同。**不要用 2026-12-08 以前的构建**，它们缺下面这些修复：

- #581：提交延迟不随快照数增长；
- #593：S3 对 LIST 返回 401/403 时 ATTACH 立即报错，密钥错误时不会一直卡住；
- #595：持续写入下快照过期能完成（#594）。没有它，开启维护后 `expire_snapshots` 每次都 `commit conflict`，快照永远不会被回收（Windows 第二轮、Linux 基线的 E 轮都是这样）；
- #596：新主挂载后把回放的内存表写成 L0，挂载耗时不随换主增长（Windows 第一轮 attach 超时的根因，见 7.6 节）。

更早的 #556（Windows MSVC 编译）、#557（Windows 本地 `DATA_PATH`）、#558、#559、#560（凭据被拒立即报错）、#583（提交与 ATTACH 不栈溢出）也都在上游。

**fork 的 `main` 在 2026-12-08 被重写过**（以前是上游加未合并的 PR，现在直接等于上游），旧克隆不能 `git pull`，要：

```bash
git fetch origin && git checkout main && git reset --hard origin/main
git log --oneline -1          # 7297573 或更新
```

**不想自己编译：直接下载 fork CI 的构建**（第三轮用的是下表这两个；第四轮起用 7.9 节的 `7a0560e` 构建）。fork 的 Actions 里手动触发的「Fork Windows x86-64」「Fork Linux AArch64」（以及 Linux x86-64、macOS arm64）会编译扩展，并用官方 DuckDB CLI 加载验证。`7297573` 的两个构建都已成功：

| 平台 | 下载（需登录 GitHub） | zip 里的文件 | `moraine.duckdb_extension` 的 sha256 |
| --- | --- | --- | --- |
| Windows x86-64 | [moraine-v2.0.1-extension-windows_amd64](https://github.com/robotslacker/moraine/actions/runs/48204535872/artifacts/16238523756)（run 48204535872） | `moraine.duckdb_extension`（92.7 MB）；`test-support/` 是 CI 自用的，不用管 | `f841a704070bb762389a905632b4a5823e029cd4ec934e6a93759cbafb36783a` |
| Linux AArch64 | [moraine-v2.0.1-extension-linux_arm64](https://github.com/robotslacker/moraine/actions/runs/48204540882/artifacts/16238951346)（run 48204540882） | `moraine.duckdb_extension`（228.6 MB） | `989facf9b34617c90bb9fd5eb4f85c6bca4142bd9c4c6f7c2e47a4d5d9fb340b` |

- artifact 保留到 2027-03-09。
- 解压后先核对 sha256：Windows 用 `Get-FileHash moraine.duckdb_extension`，Linux 用 `sha256sum moraine.duckdb_extension`。然后把 `MORAINE_EXT`（节点配置里的 `cluster.moraine_extension`）指向它，**换掉旧的 `b20c405` 扩展**。
- 用 artifact 就不需要第 4 节的编译。第 4 节检查里用到的同版本 DuckDB CLI 不在 zip 里，需要的话从 DuckDB 官方下载 v2.0.1 的 CLI。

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
git log --oneline -1          # 不早于 7297573
# 按 WINDOWS-BUILD.md 第 3 节打开构建终端后：
$env:RUSTFLAGS = '-C target-feature=+crt-static'
$env:EXT_RELEASE_FLAGS = '-DCMAKE_SHARED_LINKER_FLAGS=/NODEFAULTLIB:MSVCRT'
cargo xtask build-extension
```

已有旧克隆的话，按第 2 节 `reset --hard origin/main` 后重新执行最后一行，重编约 15–20 分钟。

### Linux

```bash
sudo apt-get update
sudo apt-get install -y build-essential gcc-14 g++-14 cmake ninja-build ccache git python3 pkg-config curl zip unzip tar
curl https://sh.rustup.rs -sSf | sh -s -- -y        # 版本由仓库的 rust-toolchain.toml 固定为 1.96.1，首次构建时自动安装
. "$HOME/.cargo/env"
git clone https://github.com/robotslacker/moraine ~/work/moraine
cd ~/work/moraine
git submodule update --init --depth 1 duckdb extension-ci-tools
git log --oneline -1          # 不早于 7297573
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
mvn -q -pl dbmoraine,dbserver,dbproxy -am install -DskipTests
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
mvn -q -pl dbmoraine,dbserver,dbproxy -am install -DskipTests
mvn -q -pl dbserver dependency:build-classpath "-Dmdep.outputFile=$env:TEMP\dbserver.cp"
mvn -q -pl dbproxy  dependency:build-classpath "-Dmdep.outputFile=$env:TEMP\dbproxy.cp"
$env:CP       = "$PWD\dbserver\target\classes;" + (Get-Content $env:TEMP\dbserver.cp -Raw).Trim()
$env:PROXY_CP = "$PWD\dbproxy\target\classes;"  + (Get-Content $env:TEMP\dbproxy.cp -Raw).Trim()
$env:MORAINE_EXT = 'C:\src\moraine\build\release\extension\moraine\moraine.duckdb_extension'
```

### 单元测试

两个平台都跑。

```bash
mvn -pl dbmoraine,dbserver test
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
LEASE_S3_ENDPOINT=http://127.0.0.1:9000 LEASE_S3_BUCKET=m0-probe mvn -pl dbmoraine test -Dtest=S3LeaseStoreIT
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

以下命令以 Linux（bash）为例。Windows 在 PowerShell 里先设 `$env:WORK=...` 等变量，再执行同样的 `java` 命令。

`--enable-preview --source 21` 不能省：ChaosRunner 在 Windows 上用 Java FFM 挂起进程（`bade968f`，不再需要 PsSuspend），FFM 在 JDK 21 里还是预览功能，不加这两个参数时三个平台都会编译失败（`Arena is a preview API`）。JDK 22 及以上可以省略。

| 轮次 | 命令 | 时长 | 说明 |
| --- | --- | --- | --- |
| A. 全部场景各 30 次 | `WORK=<目录A> java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios all 30` | 约 3–4 小时（Mac 2 小时 56 分钟） | 闸口 3 主体；维护关闭（默认）。附带看提交耗时：有 #581 后应不再随时间增长（Mac 修复前 3 小时内 p50 从 23 ms 升到 228 ms） |
| B. S3 整体中断 120 秒 | `WORK=<目录B> java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios s3-outage-120s 1` | 约 5 分钟 | 专项 |
| C. 随机混沌 | `WORK=<目录C> java --enable-preview --source 21 -cp "$CP" ChaosRunner.java chaos 120` | ≥ 2 小时 | 闸口 3 要求至少连续 2 小时 |
| D. 栈溢出检查 | `WORK=<目录D> THREADS=4 java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios crash,pause 10` | 约 20 分钟 | 附加项：线程数 4，客户端都是显式 `COMMIT` |
| E. 维护中换主 | `WORK=<目录E> LAKE_MAINTENANCE=true java --enable-preview --source 21 -cp "$CP" ChaosRunner.java chaos 120` | ≥ 2 小时 | 附加项：开启 dbserver 内置默认维护（每 10 分钟一次） |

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
WORK=<目录F> PROXY_CP="$PROXY_CP" java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios crash,pause,primary-s3-blackhole,crash-stay-down 10
WORK=<目录G> PROXY_CP="$PROXY_CP" java --enable-preview --source 21 -cp "$CP" ChaosRunner.java chaos 120
python3 proxy_errors.py <WORK>
```

- dbproxy 靠组播（默认 `239.255.66.77:46677`）发现后端。Linux 上如果 dbproxy 一直找不到后端，检查是否有组播路由：`ip route show | grep 224.0.0.0`，没有的话执行 `sudo ip route add 224.0.0.0/4 dev <网卡>`。另外检查防火墙是否放行 UDP 46677。
- Windows 需在防火墙中允许 java 的专用网络访问。

**预期**：对账零写错；`crash-stay-down` 经 dbproxy 的「恢复后仍失败」为 0；其余场景经 dbproxy 的失败数与直连相当（个位数的 `08006`）。Mac 结果：写入恢复 p50 约 6 秒，暂停场景经 dbproxy 约 9 秒（见设计文档「M5 结果」）。

### 7.6 Windows：attach 变慢的修复与复测（已完成）

**原因已经查清**（详见 [CLUSTER-POC-WINDOWS-RESULTS.md](CLUSTER-POC-WINDOWS-RESULTS.md) 4.3 节）：

- moraine 默认 `moraine_store_memory` 为 1GB，即内存表攒到 64 MiB 才写一次 L0 SST。
- 在那之前，主节点被杀后，新主挂载要把上次写 L0 以来的全部 WAL 回放一遍，每个 WAL 文件一次 HEAD 加一次 GET。
- 回放量随写入一直增长，直到下一次写 L0。Windows 上每次 S3 请求更慢，约 45 次换主后挂载超过 4 秒。

**修复**：`poc/cluster` 的 `471642cd` 起，集群模式在 ATTACH 之前执行 `SET GLOBAL moraine_store_memory = '8MB'`。

- 内存表每 4 MiB 写一次 L0，新主最多回放约 4 MiB 的 WAL。
- 可用节点配置 `cluster.moraine_store_memory` 调整，默认 `8MB`。
- Mac 上 25 次 crash：「挂载 lake」稳定在 47–186 ms，不再增长，零写错。之前同类轮次会涨到 200–600 ms。

**Windows 复测步骤**：

1. `git pull` 到 `poc/cluster` 不早于 `471642cd`，重新编译 SlackerDB（第 5 节）。moraine 扩展最好换成 fork `main` 不早于 `7297573` 的构建（含 #596）；旧构建加 8MB 设置也能绕开问题。
2. 先跑一轮冒烟确认设置生效：`WORK=<目录> java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios crash 25`。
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
**要在 Linux AARCH64 上关闭闸口 3，仍需按 7.8 节，用 `poc/cluster` ≥ `c08bb10d` + moraine `7297573` 重跑 C/E/G。**
Linux 的挂载起点比 Windows 高（约 1.9 秒 vs 1.7 秒），修复后离 4 秒的余量更小，重跑时要重点确认
`lake_mount` 不随任期增长。

### 7.8 第三轮：新扩展 + 租约续约修复（已完成，后续见 7.9）

Windows 第二轮（[CLUSTER-POC-WINDOWS-RETEST2.md](CLUSTER-POC-WINDOWS-RETEST2.md)）和 Linux 基线复核后，还剩三件事要在新版本上确认：

1. **快照回收**：两边用的扩展 `b20c405` 都早于 #595，E 轮 `expire_snapshots` 全部 `commit conflict`。
2. **租约续约 412**（`poc/cluster` `d264c76c` 已修）：新主确认挂载的同时恰好有一次续约在写 S3，续约结果被丢掉，下一次续约用旧 ETag 得到 `412`，新主约 1 秒后以 `lease taken: 412 PreconditionFailed` 退位，多一次换主（Windows 第二轮 C/E 共 3 次，其中一次 blackhole 写入恢复 16.6 秒）。
3. **静默崩溃**：Windows E 轮两次在 S3 恢复后几秒，刚降级的旧主以 `0xC0000409`（`-1073740791`）退出，`.out` 里没有任何输出、没有 `hs_err`。只在维护开启时出现，换主本身不受影响，但需要转储才能定位。

**版本**：`poc/cluster` 不早于 `c08bb10d`（2026-12-09 更新：挂载上限按需加倍，见下），重新编译 SlackerDB；moraine 用 fork `main` 不早于 `7297573` 的构建：**直接下载第 2 节表里的 artifact**（Windows：[windows_amd64](https://github.com/robotslacker/moraine/actions/runs/48204535872/artifacts/16238523756)，Linux AARCH64：[linux_arm64](https://github.com/robotslacker/moraine/actions/runs/48204540882/artifacts/16238951346)），核对 sha256 后替换旧扩展；也可以自己编译。

**Windows：先打开崩溃转储**（管理员 PowerShell，跑完可删）：

```powershell
$k = 'HKLM:\SOFTWARE\Microsoft\Windows\Windows Error Reporting\LocalDumps\java.exe'
New-Item -Path $k -Force | Out-Null
New-ItemProperty -Path $k -Name DumpFolder -Value 'C:\Work\dumps' -PropertyType ExpandString -Force | Out-Null
New-ItemProperty -Path $k -Name DumpType -Value 2 -PropertyType DWord -Force | Out-Null   # 完整转储
New-ItemProperty -Path $k -Name DumpCount -Value 5 -PropertyType DWord -Force | Out-Null
```

**轮次**（每轮交回 `attach-phases.csv`）：

| 平台 | 轮次 | 看什么 |
| --- | --- | --- |
| 两边 | 冒烟 `scenarios crash 25` | `lake_mount` 不随任期增长 |
| 两边 | E：维护中换主 120 分钟 | 跑完后的维护检查里 `expire_snapshots` 为 ran、快照数明显少于提交数；`events.log` 里有没有 `exited with -1073740791`（Windows）/ `134`、`139`（Linux） |
| 两边 | C：混沌 120 分钟 | 节点日志里不再有 `lease taken: 412`（`grep -h "lease taken" <WORK>/*.log`） |
| Linux AARCH64 | M5-G：经 dbproxy 混沌 120 分钟 | 关闭闸口 3 的 2 小时条件；挂载不越过 4 秒 |
| Windows | A：全部场景 ×30 | 可选：第二轮已通过，新版本上再确认一次 |

**出现问题时交回**：

- Windows 有 `0xC0000409`：`C:\Work\dumps\java.exe.*.dmp`（只交回一个），以及崩溃前后的 `<节点>.log` / `<节点>.out`。
- 再次出现「StandBy 活着但不服务」（经某个节点的探测一直 `08001`）：先别 kill，按顺序取下面几样，再 kill：
    1. `jstack <pid> > standby-zombie-1.jstack`，隔 5 秒再取一份 `-2`；
       **再取一份含虚拟线程的转储**：`jcmd <pid> Thread.dump_to_file -format=text $PWD/standby-zombie-vthreads.txt`。
       StandBy 处理每条客户端连接用的是虚拟线程，`jstack` 看不到它们（第三轮的 jstack 里「没有 PG 线程」就是这个原因）；
    2. `ss -ltnp | grep java`：哪个 pid 在监听哪个端口；
    3. `ps -ef | grep '[j]ava'`：同一节点是否有两个进程、被 kill 的旧进程是否还在；
    4. S3 上的租约对象：路径在节点日志 `Node starting` 一行的 `lease=` 里（例如 `s3://m0-probe/m4-1796798964/lease.json`）。
       隔 2 秒读两次，看 `holder`、`term`、`renew_count` 是否在变：

       ```bash
       # AK/SK 用本机 SILO 的凭据（不要写进任何提交的文件）
       curl -s --aws-sigv4 "aws:amz:us-east-1:s3" --user "$AK:$SK" \
         http://127.0.0.1:9000/m0-probe/m4-1796798964/lease.json; echo
       ```
    5. `events.log` 里出事前最后一个场景（名称、编号、注入的是哪个节点），以及当时三个节点和 dbproxy 的日志。

**2026-12-09 第三轮之后的变化**（Windows 结果见 [CLUSTER-POC-WINDOWS-RETEST3.md](CLUSTER-POC-WINDOWS-RETEST3.md) 第 7 节）：

- **挂载上限按需加倍**（`c08bb10d`）：上一任没能完成挂载时，本任期的上限是上一任的两倍（4 → 8 → 16 …，封顶 `cluster.attach_timeout_max_ms`，默认 60 秒），有一任完成后回到 4 秒。日志里会出现 `The previous term never finished attaching; term N may attach for up to M ms.`。机器整体变慢时不再陷入 halt 循环，但那一次换主会超过 10 秒，在结果里单独标出。
- **新的专项场景 `slow-machine`**（不在 `all`/`chaos` 里）：给所有节点的 S3 加 `SLOW_MACHINE_LATENCY_MS`（默认 250）延迟后杀掉主节点，延迟持续 60 秒，验证加倍生效：`java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios slow-machine 3`。期望每次都在延迟期间选出主（Mac：42–44 秒恢复）。延迟取多少要看机器：目标是让挂载超过 4 秒、但租约读写不超过 1 秒的请求超时。
- `ATTACH_TIMEOUT_MAX_MS=4000` 可关闭加倍（旧行为），用于对照；`PG_BASE` 可改节点 PG 端口基址（默认 15432）。
- **租约存储失败可见、可自愈**（`1eab3285`，针对 Linux 第三轮 M5-G 的 StandBy 僵尸）：节点读写租约失败时在 `<节点>.out`
  里记 `[LEASE] node X cannot reach the lease store: <异常链>`（之后每 30 秒最多一行 `still cannot reach ...`），恢复时记
  `reaches the lease store again after N ms`；连续失败 30 秒后重建 S3 客户端（`rebuilds its lease store client`），
  连续 `cluster.lease_unreachable_halt_ms`（默认 300 秒，0 关闭）没有任何应答就以退出码 3 结束进程。跑完后请
  `grep -h "rebuilds its lease store client\|lease store has not answered" <WORK>/*.out`：出现即说明碰到了僵尸那种情况，
  连同前后 1 分钟的 `.out` 与 `events.log` 一起交回。
- **Linux AARCH64 先跑僵尸专项，通过后再跑全量**（`poc/cluster` ≥ `1eab3285`，扩展不变）。第三轮里卡住的那次是
  「主节点 S3 黑洞 → 降级超时 halt → 黑洞撤掉前重启」，这种重启在三轮里约 45 次中出现 1 次卡住，所以只跑这一个场景：

  ```bash
  WORK=<目录Z> java --enable-preview --source 21 -cp "$CP" ChaosRunner.java scenarios primary-s3-blackhole 100
  ```

  约 30 分钟（每次约 16 秒）。按约 1/45 的概率，100 次里至少碰到一次的机会约九成；碰不到不算失败。判定：

  | 看什么 | 命令 | 通过 |
  | --- | --- | --- |
  | 零写错 | 退出码、`summary.md` | 对账通过 |
  | 没有卡住的 StandBy | `grep -h "not steady" <WORK>/events.log` | 没有 `cluster not steady after 120 s` |
  | 碰到了没有、救回来没有 | `grep -h "rebuilds its lease store client\|reaches the lease store again after\|has not answered" <WORK>/*.out` | 有 `rebuilds` 时，同一节点几秒内跟着 `reaches ... again`：重建客户端救回来了（记下次数） |
  | 原因 | `grep -h "cannot reach the lease store" <WORK>/*.out \| sort \| uniq -c` | 只记录，交回 |

  出现 `has not answered`（重建无效、靠结束进程恢复）或 `not steady` 时，先按上面的僵尸现场采集步骤取 jstack 等，再交回
  `<WORK>` 整个目录。通过后再按本节的轮次表跑冒烟、E、C、M5-F、M5-G。
- **模块重组**（`poc/cluster` 在 2026-12-09 之后）：原 `cluster` 模块与 dbserver 里所有 moraine 代码并入新模块
  `dbmoraine`，编译命令里的 `-pl cluster` 改为 `-pl dbmoraine`（旧命令会报找不到模块）；`ChaosRunner` 的导入随之改为
  `org.slackerdb.dbmoraine.lease`，用新代码时请用同一提交里的 `ChaosRunner.java`。日志、参数、行为都不变。另外，元数据不是
  moraine（PostgreSQL、quack 等）时，即使配了 `cluster.*` 也不再选主、不转发，每个节点直接可写（启动日志有一条警告），
  见设计文档「模块与元数据方式」。
- **C 轮请记录资源占用**：Windows 第三轮 C 轮里所有挂载阶段一起变慢、原因不明。跑 C 时另开一个 PowerShell：
  `typeperf "\Process(java*)\% Processor Time" "\Process(silo*)\% Processor Time" "\PhysicalDisk(_Total)\% Disk Time" -si 5 -o C:\Work\perf-C.csv`，跑完交回 `perf-C.csv`。
- `0xC0000409` 的原因已从转储定位（moraine 维护线程在降级后 join 自己，见 RETEST3 7.4 节），不影响换主与数据；之后再出现只需记录次数，不必再交转储。

### 7.9 第四轮全量：模块重组之后（已完成，第五轮见 7.11）

**这一轮要确认四件事：**

1. **重组后行为不变。** 2026-12-09 起，moraine 的全部代码（含原 `cluster` 模块）移到了新模块 `dbmoraine`，行为、参数、日志内容都没改。这一轮是重组后的第一次全量回归。
2. **Linux AARCH64 关闭闸口 3。** 用带 #610 修复的扩展和带 `1eab3285` 的 SlackerDB，跑完 C、E、M5-G。上一轮 Linux 只跑了僵尸专项。
3. **Windows 补上 `1eab3285`。** 第四轮 Windows（[CLUSTER-POC-WINDOWS-RETEST4.md](CLUSTER-POC-WINDOWS-RETEST4.md)）用的是 `cd2bb393`，没有租约存储自愈这个修复。
4. **新增：非 moraine 元数据直接运行。** 元数据不是 moraine 时（PostgreSQL、quack、本地文件等），即使配了 `cluster.*` 也不选主、不转发，每个节点直接可写，启动日志记一条警告（以前是拒绝启动）。见设计文档「模块与元数据方式」。

#### 版本

| 组件 | 版本 |
| --- | --- |
| SlackerDB | `poc/cluster` 不早于 `6dd3ce0a`，**重新编译** |
| moraine（Windows x86-64） | fork `poc-slackerdb` `7a0560e`，[run 48257145461 的 windows_amd64](https://github.com/robotslacker/moraine/actions/runs/48257145461/artifacts/16262458159)，`moraine.duckdb_extension` sha256 `d73b79135a70a3139bcaab12cbddc84dbd9a84fae219086d3bb3823f9b9f4ecf`（第四轮 Windows 已用过，不用换） |
| moraine（Linux AARCH64） | fork `poc-slackerdb` `7a0560e`，[run 48283268820 的 linux_arm64](https://github.com/robotslacker/moraine/actions/runs/48283268820/artifacts/16273707825)，zip 的 sha256 `31f583ae7601c00a50002c1ce9ebcb9bd735d8e9fb5a4e52967fd4fcd7dfb5bf`。解压后对 `moraine.duckdb_extension` 本身再算一次 sha256，写进报告 |

三个节点用同一个扩展文件。

#### 编译命令的变化

`-pl cluster` 改成 `-pl dbmoraine`。旧命令会报 `Could not find the selected project in the reactor: cluster`。第 5 节的命令已经改好：

```bash
mvn -q -pl dbmoraine,dbserver,dbproxy -am install -DskipTests
mvn -pl dbmoraine,dbserver test        # Mac：dbmoraine 47 个、dbserver 723 个通过，3 个跳过
```

另外三处变化：

- **ChaosRunner**：要用同一提交里的 `poc/m4/ChaosRunner.java`，它的导入已改为 `org.slackerdb.dbmoraine.lease`。拿旧的 ChaosRunner 配新 classpath 会编译失败。
- **类名前缀**：节点 `.out` 里的类名前缀从 `o.s.cluster.lease.LeaseManager` 变成 `o.s.dbmoraine.lease.LeaseManager`。本节的 grep 都按 `[LEASE]`、`[CLUSTER]` 后面的文字匹配，不受影响。
- **C 轮资源记录**：磁盘计数器换掉。上一轮 `% Disk Time` 全是 0，没取到值：

  ```powershell
  typeperf "\Process(java*)\% Processor Time" "\Process(silo*)\% Processor Time" "\PhysicalDisk(_Total)\Disk Bytes/sec" "\PhysicalDisk(_Total)\% Idle Time" -si 5 -o C:\Work\perf-C.csv
  ```

#### 轮次

命令见 7.4、7.5 节。每轮用新的 `WORK` 目录，每轮都交回 `attach-phases.csv`。

| 平台 | 轮次 | 时长 | 说明 |
| --- | --- | --- | --- |
| 两边 | 单元测试 `mvn -pl dbmoraine,dbserver test` | 约 10 分钟 | 记下通过数与失败项 |
| 两边 | 直接运行检查（见下） | 约 5 分钟 | 新增 |
| 两边 | 冒烟 `scenarios crash 25` | 约 5 分钟 | 重组后先确认换主正常，再开长轮次 |
| 两边 | C：混沌 120 分钟 | ≥ 2 小时 | Windows 同时用上面的 `typeperf` 记录资源占用 |
| 两边 | E：维护中换主 120 分钟（`LAKE_MAINTENANCE=true`） | ≥ 2 小时 | 跑完做 7.4 节的维护检查 |
| Linux AARCH64 | M5-F：经 dbproxy 各场景 ×10 | 约 30 分钟 | |
| Linux AARCH64 | M5-G：经 dbproxy 混沌 120 分钟 | ≥ 2 小时 | 闸口 3 的 2 小时条件 |
| 两边（可选） | `scenarios slow-machine 3` | 约 5 分钟 | 时间富余时跑，确认挂载上限加倍 |

建议顺序：单元测试 → 直接运行检查 → 冒烟 → C → E → M5-F → M5-G。冒烟不过就停下，交回结果，不要接着跑长轮次。

#### 判定

| 看什么 | 怎么看 | 通过 |
| --- | --- | --- |
| 零写错 | 退出码、`reconcile.txt` | 每轮 `lost=0 phantom=0 torn=0 duplicate=0 stray=0`，快照递增无空洞 |
| 进程崩溃 | `grep -h "exited with" <WORK>/events.log \| sort \| uniq -c` | 没有 `-1073740791`（Windows）、`134`、`139`（Linux）。注入的 kill 和 `3`（挂载或降级超时 halt）不算 |
| 续约 412 | `grep -h "lease taken" <WORK>/*.log <WORK>/*.out` | 0 次 |
| StandBy 僵尸 | `grep -h "cluster not steady after" <WORK>/events.log` | 0 次。`steady after N ms; not steady because ...` 表示超过 10 秒才稳定、但已恢复，只记录 |
| StandBy 转发不了 | `grep -h "Standby cannot forward\|Standby forwards again" <WORK>/*.log` | 只记录（≥ `poc/cluster` 中 7.10 节的提交）。换主、断网期间出现属正常；同一节点长时间只有 `cannot forward`、没有 `forwards again`，就是僵尸，见 7.10 |
| 租约存储失败 | `grep -hE "rebuilds its lease store client\|reaches the lease store again\|has not answered" <WORK>/*.out` | 只记录次数。出现 `has not answered`，或出现 `rebuilds` 后没有跟着 `reaches ... again` 时，把前后 1 分钟的 `.out` 和 `events.log` 一起交回 |
| 单一故障换主 | `summary.md` | 各场景写入恢复的 p50 ≤ 10 秒。`s3-outage-30s`（S3 本身断 30 秒）和 `attach-crash`（两次连续故障）不算 |
| 超过 10 秒的单次换主 | `grep -E "writes back after (1[0-9]{4}\|[2-9][0-9]{4})" <WORK>/events.log` | 逐条列出（除去上面两个场景），按下面的方法分类。偶尔超过不算失败 |
| 快照回收（#609） | E 的维护检查 | 只记录 `expire_snapshots` 的 ran/failed 次数和快照数。上游没修，失败符合预期 |

**超过 10 秒的换主怎么分类**：看 `events.log` 里这次换主的任期号。

- **任期号跳了**（如 `t56 -> t58`）：说明中间有一任没能完成挂载，这一任的挂载上限被加倍了。这是设计上接受的情况。
- **任期号连续**（如 `t58 -> t59`）：属于正常换主，只是慢。在 `attach-phases.csv` 里找到这个任期，把各阶段耗时一起列出。

Windows 第四轮的 #72（10.84 秒）就是任期号连续这一类，原因是这个节点进程内第一次当主节点，冷启动多花了约 1.8 秒。这种偶发情况接受，不需要处理。

#### 直接运行检查（新增）

这项检查证明：元数据不是 moraine 时，配了 `cluster.*` 的节点照常启动、可写，并且不选主、不转发。

在一个新的空目录里放下面两个文件，`<DIR>` 换成这个目录的绝对路径（Windows 路径写 `/`）。端口用 26444，不要和 M4 的端口冲突。

`n.conf`：

```properties
data=lake
data_dir=:ducklake:
ducklake_meta=<DIR>/data/meta.ducklake
ducklake_path=<DIR>/data/files/
port=26444
bind=127.0.0.1
cluster.name=c1
cluster.address=127.0.0.1:26444
cluster.lease=s3://m0-probe/direct/lease.json
```

`Q.java`：

```java
import java.sql.*;
public class Q { public static void main(String[] a) throws Exception {
  try (Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:26444/lake", "x", "x");
       Statement s = c.createStatement()) {
    s.execute("create table t(i int)");
    s.execute("insert into t values (1),(2)");
    try (ResultSet r = s.executeQuery("select count(*) from t")) { r.next(); System.out.println("rows=" + r.getInt(1)); }
  } } }
```

Linux（bash）：

```bash
cd <DIR> && mkdir -p data
java -cp "$CP" org.slackerdb.dbserver.Main --conf n.conf start > n.out 2>&1 &
sleep 10
java -cp "$CP" Q.java                         # 期望 rows=2
grep -c "cluster.* is ignored" n.out          # 期望 1
grep -c "LEASE\|CLUSTER\|Standby" n.out       # 期望 0
kill %1
```

Windows（PowerShell）：

```powershell
cd <DIR>; New-Item -ItemType Directory -Force data | Out-Null
$p = Start-Process java -ArgumentList '-cp', "`"$env:CP`"", 'org.slackerdb.dbserver.Main', '--conf', 'n.conf', 'start' -RedirectStandardOutput n.out -RedirectStandardError n.err -PassThru -NoNewWindow
Start-Sleep 10
java -cp "$env:CP" Q.java                                          # 期望 rows=2
(Select-String -Path n.out -SimpleMatch 'cluster.* is ignored').Count   # 期望 1
(Select-String -Path n.out -Pattern 'LEASE|CLUSTER|Standby').Count       # 期望 0
Stop-Process -Id $p.Id
```

通过的标准：

- 能写入（输出 `rows=2`）；
- 有一条 `cluster.* is ignored ...` 警告；
- 没有任何租约或 StandBy 日志。

这里不需要 S3 凭据，也不会访问 S3。

**可选：多节点共享 PostgreSQL 元数据。** 手头有 PostgreSQL 时，可以起两个节点（端口 26444、26445），`ducklake_meta` 都写 `postgres:dbname=<库> host=<主机> user=<用户> password=<密码>`，`ducklake_path` 指向同一个目录或 S3 前缀。分别连两个节点建不同的表、写入，再交叉读取。期望两边都可写、都能读到对方写的数据，日志里没有转发。密码不要写进任何提交的文件。这一项 Mac 上没测（本机没有 PostgreSQL），结果对我们很有用，但不强求。

#### 交回

- 按第 8 节打包每一轮的结果。
- 附一段文字，写明：
  - SlackerDB 的提交（应 ≥ `6dd3ce0a`）；
  - 扩展文件的 sha256；
  - 单元测试结果；
  - 直接运行检查的三项输出；
  - 上面判定表的每一项结果，以及超过 10 秒的换主逐条分类。
- Windows 另交 `perf-C.csv`。

### 7.10 补跑 C：StandBy 僵尸的诊断（Linux AARCH64；已并入 7.11）

第四轮 C 轮的僵尸（[poc/m4/results/linux-aarch64-round4/C/](../poc/m4/results/linux-aarch64-round4/C/README.md)）：
节点 b 在 `slow-attach #42` 里被 kill、重启后还能服务，到 `primary-partition #43`（断开到主节点 c 的转发链路 15 秒）
之后就再也转发不了，经 b 的探测一直 `08001`，持续到轮次结束。b 的租约线程在正常读租约（没有任何读失败日志，
300 秒无应答退出也没触发），处理连接的线程空闲。剩下的可能是：b 眼中没有主节点、以为主节点是自己、或主节点地址
连不上。这三种情况 StandBy 都会在等满 `forward_wait`（10 秒）后回 `57P03` 并写明原因，但原因只发给客户端，
探测 3 秒就超时了，所以现场没有任何线索。

本节对应的提交补上了两点：

- **StandBy 记录转发不了的原因。** 拒绝客户端时在 `<节点>.log` 记 WARN，最多每 30 秒一条，带上次以来拒绝的次数、原因
  和本节点眼中的主节点（任期、持有者、地址、多久前续过约）：

  ```
  [CLUSTER] Standby cannot forward, refusing clients with 57P03 (35 since the last report): <原因>; lease view: term 39, holder c at 127.0.0.1:25434, renewed 412 ms ago
  ```

  恢复时记一条 INFO：`[CLUSTER] Standby forwards again, to c at 127.0.0.1:25434 (term 39), after refusing N connection(s).`
- **ChaosRunner 的探测等得比 `forward_wait` 久。** 探测的登录与读超时从 3 秒改为 12 秒，转发不了时能收到 `57P03` 和原因；
  `events.log` 的 `not steady ... because {...}` 里会是 `probe via b: 57P03 ... cannot forward: <原因>`（数字归并成 `#`），
  后面的 `last:` 是最后一次的原文。代价是经故障节点的一次探测最长 10 秒，稳定检查的 120 秒内探测次数变少，不影响判定。

**怎么跑**：用含本节提交的 `poc/cluster` 重新编译，扩展不变，按 7.9 节只跑 C（混沌 120 分钟），新的 `WORK` 目录。
第四轮的僵尸在约 40 分钟出现，2 小时内有较大概率再碰到。

**碰到时交回**（先别 kill）：

1. 该节点 `<节点>.log` 里全部 `Standby cannot forward` / `forwards again` 行，以及 `events.log` 里对应的 `not steady` 行；
2. 7.8 节的现场采集，**包括 `jcmd ... Thread.dump_to_file` 的虚拟线程转储**；
3. 采集完再 `kill -9`，确认服务管理器拉起后集群恢复。

没碰到僵尸时，照常交回 C 的结果，并附上 `grep -c "Standby cannot forward" <WORK>/*.log` 的次数。

### 7.11 第五轮：两个分支各跑一套（当前优先，Windows x86-64 与 Linux AARCH64）

**这一轮要确认三件事：**

1. **`poc/cluster`（转发模式，准备合入 master）。** 第四轮之后加的修改不影响换主和零写错。这些修改是：
   - StandBy 转发不了时记录原因（`8ebd1070`）；
   - 读不到租约时，`57P03` 写明原因（`cc13ada9`）；
   - 过期快照报 `72000`（`d8600d63`）；
   - 新参数 `cluster.moraine_cache_memory`（`bcbb4632`）。

   7.10 节的 C 补跑并入本轮。Linux 上碰到僵尸时，`run5.sh` 会自动取现场，不需要人守着。
2. **moraine 新构建。** 新构建加入了 [#625](https://github.com/morainedb/moraine/pull/625)（持续写入下快照过期能完成，即 #609）和 [#628](https://github.com/morainedb/moraine/pull/628)（DuckLake 补丁 0016）。E 轮的 `expire_snapshots` 现在**应当成功**；第四轮按 #609 把失败记为预期，这一轮不再是。
3. **`poc-restapi`（REST 模式，`CLUSTER_MODE=rest`）。** Mac 上通过的混沌测试，在两个平台上复现。方案与 Mac 结果见 [RESTAPI-POC-PLAN.md](RESTAPI-POC-PLAN.md)。

#### 版本

| 组件 | 版本 |
| --- | --- |
| SlackerDB，转发模式 | `poc/cluster` 不早于 `545a0c14` |
| SlackerDB，REST 模式 | `poc-restapi` 不早于 `5d21ad3c` |
| moraine | fork `poc-slackerdb` `fc54755`，即上游 `main` `9296176` 加 #625、#628。fork 的 `poc-restapi` 分支是同一个提交 |

下表是这次 CI 的构建。artifact 需要登录 GitHub 才能下载。

| 平台 | 用于 | 下载 | zip 的 sha256 | 解压后 `moraine.duckdb_extension` 的 sha256 |
| --- | --- | --- | --- | --- |
| Windows x86-64 | `poc/cluster` | [run 48465938646](https://github.com/robotslacker/moraine/actions/runs/48465938646/artifacts/16365113729) | `05608fd9…f35b9` | `dae04cfed2a3fb52555dabde75875f0e9fcd7e339052eb018a422375ae80cdb2` |
| Windows x86-64 | `poc-restapi` | [run 48465918265](https://github.com/robotslacker/moraine/actions/runs/48465918265/artifacts/16365305376) | `db4b4fff…8393f` | `4dacc672f657266acf48a43b4a4eea499c309bc231c5d9c01ac38749647facc8` |
| Linux AArch64 | `poc/cluster` | [run 48465876350](https://github.com/robotslacker/moraine/actions/runs/48465876350/artifacts/16365040377) | `36d051cb…d6ed2eb` | `3b39f641af87e401c5f94fc70c9ad2529e55431d18290d58c564e51eeb60d911` |
| Linux AArch64 | `poc-restapi` | [run 48465893566](https://github.com/robotslacker/moraine/actions/runs/48465893566/artifacts/16365596000) | `fbf7ee34…f41446` | 同上，`3b39f641…0d911` |

- 两个 Linux 构建逐字节相同。两个 Windows 构建源码相同，但 MSVC 的输出不可重现，所以文件不同。两份都能用。
- **一轮里三个节点必须用同一个文件。** REST 模式会比较扩展文件的 sha256：用了另一份文件的节点不会加入，会留在转发模式（日志 `Not joining primary ... it runs build ...`）。
- 解压后核对 sha256：Windows 用 `Get-FileHash moraine.duckdb_extension`，Linux 用 `sha256sum moraine.duckdb_extension`。

#### 两个分支在同一台机器上

- **各用一个目录。** 两个分支分别 clone 到两个目录，不要在同一个目录里切换分支。
- **不要 `mvn install`。** 两个分支的模块版本号相同（0.2.3），install 到 `~/.m2` 时后装的会覆盖先装的；classpath 取自 `~/.m2` 的话，会用到另一个分支的 `dbmoraine` / `dbserver`。下面的做法只 `package`，classpath 取本目录编译出的类。第 5 节的 `install` 写法只适用于机器上只有一个分支的情况。
- **两个分支不能同时跑。** 端口相同，要依次执行。
- **用本目录的工具。** 每个分支都用自己目录里 `poc/m4` 下的 `ChaosRunner.java` 和 `run5.sh`。

#### 轮次

| 分支 | 轮次 | 时长 | 平台 |
| --- | --- | --- | --- |
| `poc/cluster` | `unit`：`mvn -pl dbmoraine,dbserver test` | 约 10 分钟 | 两边 |
| `poc/cluster` | `smoke`：`scenarios crash 25` | 约 5 分钟 | 两边 |
| `poc/cluster` | `C`：`chaos 120` | ≥ 2 小时 | 两边。Windows 同时用 7.9 节的 `typeperf` 记录资源 |
| `poc/cluster` | `E`：`chaos 120`，`LAKE_MAINTENANCE=true` | ≥ 2 小时 | 两边 |
| `poc/cluster` | `G`：经 dbproxy，`chaos 120` | ≥ 2 小时 | Linux |
| `poc-restapi` | `unit` | 约 10 分钟 | 两边 |
| `poc-restapi` | `smoke`（REST 模式） | 约 5 分钟 | 两边 |
| `poc-restapi` | `all3`：`scenarios all 3`（REST 模式） | 约 45 分钟 | 两边 |
| `poc-restapi` | `C`（REST 模式） | ≥ 2 小时 | 两边 |
| `poc-restapi` | `E`（REST 模式，维护开启） | ≥ 2 小时 | 两边 |

- Linux 全部约 11.5 小时，Windows 约 9 小时。
- 冒烟不过就停下，交回结果，不要接着跑长轮次。`run5.sh` 不会自动停：冒烟失败时请手动停掉后台任务（见下）。

#### Linux：放到后台执行

`poc/m4/run5.sh` 按顺序跑给定的轮次。它负责：

- 每轮使用新的 `WORK` 目录；
- 跑完做分析：`analyze.py`、`attach-phases.csv`，经 dbproxy 的轮次还有 `proxy_errors.py`；
- 把下面判定表要看的 grep 结果写进 `<轮次>/checks.txt`；
- 把每轮的结果打包成 `<轮次>.tar.gz`；
- 出现 `cluster not steady after` 时，趁节点还在，自动取现场到 `<轮次>/capture-N/`（最多 3 次），包括 jstack、含虚拟线程的转储、端口、进程和租约对象；
- E 轮在第 65、115 分钟各查一次维护状态，写到 `maintenance-<分钟>min.txt`。

**1. 准备**（前台执行，几分钟；先确认两边都能编译）：

```bash
mkdir -p ~/run5 && cd ~/run5
git clone -b poc/cluster https://gitee.com/RobotSlacker/slackerdb.git cluster
git clone -b poc-restapi https://gitee.com/RobotSlacker/slackerdb.git restapi
# 把两个 artifact 分别解压到 ~/run5/ext-cluster/ 和 ~/run5/ext-restapi/，核对 sha256（见上表）

# SILO 与 Toxiproxy 也放到后台（第 6 节的命令，加 nohup）
nohup env MINIO_ROOT_USER=m0admin MINIO_ROOT_PASSWORD=m0secret123 \
  ./silo server <数据目录> --address 127.0.0.1:9000 --console-address 127.0.0.1:9001 > ~/run5/silo.log 2>&1 &
nohup ./toxiproxy-server-linux-arm64 -host 127.0.0.1 -port 8474 > ~/run5/toxiproxy.log 2>&1 &

export AWS_ACCESS_KEY_ID=m0admin AWS_SECRET_ACCESS_KEY=m0secret123
MORAINE_EXT=$HOME/run5/ext-cluster/moraine.duckdb_extension cluster/poc/m4/run5.sh out-cluster build
CLUSTER_MODE=rest MORAINE_EXT=$HOME/run5/ext-restapi/moraine.duckdb_extension restapi/poc/m4/run5.sh out-restapi build
cat out-cluster/env.txt out-restapi/env.txt      # 核对：分支、提交、扩展 sha256、模式
```

`java` 要是 JDK 21 或更高，`python3` 要在 PATH 里。

**2. 放到后台**（同一个窗口，凭据已经 export）：

```bash
cd ~/run5
nohup setsid bash -c '
  MORAINE_EXT=$HOME/run5/ext-cluster/moraine.duckdb_extension cluster/poc/m4/run5.sh out-cluster unit smoke C E G
  CLUSTER_MODE=rest MORAINE_EXT=$HOME/run5/ext-restapi/moraine.duckdb_extension restapi/poc/m4/run5.sh out-restapi unit smoke all3 C E
' > run5.log 2>&1 < /dev/null &
```

之后可以断开 SSH。

**3. 看进度：**

```bash
cat ~/run5/out-cluster/status.txt ~/run5/out-restapi/status.txt
```

每轮开始、结束各一行，结束行带退出码和对账结论。

**4. 中途停止：**

```bash
pkill -f poc/m4/run5.sh; pkill -f ChaosRunner.java; pkill -f org.slackerdb.dbserver.Main
```

最后一条会停掉这台机器上所有 dbserver。

#### Windows：手工依次执行

Windows 在 PowerShell 里逐轮执行，命令与 7.4 节相同，差别只在编译和 classpath。

两个分支各 clone 到一个目录，例如 `C:\run5\cluster`、`C:\run5\restapi`。在**每个目录里**执行：

```powershell
mvn -q -pl dbmoraine,dbserver,dbproxy -am package -DskipTests
function Get-RunCp($mod) {
  mvn -q -pl $mod -am dependency:build-classpath "-Dmdep.outputFile=$PWD\$mod.deps" | Out-Null
  $cp = @("$PWD\$mod\target\classes")
  foreach ($e in (Get-Content "$PWD\$mod.deps" -Raw).Trim() -split ';') {
    if ((Split-Path $e -Leaf) -match '^slackerdb-(.+)-[0-9][0-9.]*(-SNAPSHOT)?\.jar$' -and (Test-Path "$PWD\$($Matches[1])\target\classes")) {
      $cp += "$PWD\$($Matches[1])\target\classes" } else { $cp += $e }
  }
  $cp -join ';'
}
$env:CP = Get-RunCp dbserver
$env:MORAINE_EXT = 'C:\run5\ext-cluster\moraine.duckdb_extension'    # restapi 目录里换成 ext-restapi
($env:CP -split ';')[0..3]      # 前几项应是本目录的 target\classes
```

切换分支时，必须在新目录里重新设置 `CP` 和 `MORAINE_EXT`。REST 模式的轮次设 `$env:CLUSTER_MODE='rest'`；回到 `poc/cluster` 时设 `$env:CLUSTER_MODE=$null`。

每轮的命令都在本目录的 `poc\m4` 下执行，`WORK` 每轮用新目录：

```powershell
cd poc\m4
$env:WORK='C:\run5\w-cluster-C'; java --enable-preview --source 21 -cp "$env:CP" ChaosRunner.java chaos 120
python analyze.py $env:WORK
```

- **E 轮的维护检查：** 第 65 分钟和第 115 分钟左右，在另一个窗口（同样设好 `CP`）的 `poc\m4` 下执行 `java -cp "$env:CP" MaintCheck.java > $env:WORK\maintenance-65min.txt`（第二次写到 `maintenance-115min.txt`）。
- **出现 `cluster not steady after` 时：** 按 7.8 节取现场。`jcmd <pid> Thread.dump_to_file -format=text <路径>` 在 Windows 上同样可用。

#### 判定

7.9 节的判定表照旧，以下几项有变化或是新增：

| 看什么 | 怎么看 | 通过 |
| --- | --- | --- |
| 快照回收（#625） | E 的 `maintenance-115min.txt` | `expire_snapshots` 有 `ran`，且最近一次的 `detail` 是 `expired N snapshots`、N > 0；`min_id` 大于 0。不应再出现 `commit conflict: a concurrent commit moved the head on every attempt`。**这一项现在算失败**，不再只是记录 |
| StandBy 僵尸 | `checks.txt` 的 `cluster not steady` | 0 次。出现时一并交回 `capture-N/` |
| StandBy 转发不了 | `checks.txt` 的 `standby refusals per node` | 只记录。某个节点只有 `cannot forward` 而没有 `forwards again`、并且对应 `not steady`，就是僵尸 |
| REST：构建不一致 | `checks.txt` 的 `build mismatch` | 0。不为 0 说明三个节点用的扩展文件不同 |
| REST：成员加入 | `checks.txt` 的 `joined` / `join failures` | 只记录。换主后成员应当重新加入；`join failures` 少量出现（换主期间）属正常 |
| REST：服务重启 | `checks.txt` 的 `rest restarts` | 只记录。不为 0 时，把相关节点日志前后 1 分钟交回 |
| 单元测试 | `unit/summary.txt` | 失败项逐条列出。与集群无关的失败也记下，但不阻塞 |

#### 交回

- **Linux：** 交回 `~/run5/out-cluster/` 与 `~/run5/out-restapi/` 下的 `status.txt`、`env.txt`、`unit/summary.txt` 和各轮的 `*.tar.gz`，每轮约 0.1–1 MB。可以像第四轮一样提交到 `poc/cluster` 的 `poc/m4/results/linux-aarch64-run5/`。
- **Windows：** 按第 8 节打包每一轮，另交 `perf-C.csv`。
- **附一段文字，写明：**
  - 两个分支的提交；
  - 扩展文件的 sha256；
  - 机器配置；
  - 判定表每一项的结果；
  - 超过 10 秒的换主逐条分类（方法见 7.9 节）。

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
| 编译报 `Could not find the selected project in the reactor: cluster` | 模块已改名，用 `-pl dbmoraine`（7.9 节） |
| ChaosRunner 编译报 `package org.slackerdb.cluster.lease does not exist` | ChaosRunner 和 SlackerDB 不是同一提交，用 `poc/m4` 里同一提交的 `ChaosRunner.java` |
| 启动日志有 `cluster.* is ignored: the metadata catalog is not moraine` | `ducklake_meta` 不是 `moraine:` 开头。M4 的节点出现这条说明配置错了；直接运行检查里出现这条是期望的结果 |
| 端口被占用 | M4 用 15432–15434、25432–25434、19100–19102、15440；关闭上一轮残留的 java 进程 |
| Linux 上 `kill -STOP` 后节点仍在续约 | 检查被暂停的是不是 java 进程本身，而不是包了一层 shell 的进程（M4 直接启动 java，不会有这个问题） |
