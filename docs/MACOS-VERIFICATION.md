# macOS 验证计划（SlackerDB 0.2.3）

本文是"在 macOS 上验证 SlackerDB 是否能正常工作"的执行计划与验收标准。
当前仓库的构建机是 Windows，因此本次先完成**静态审计 + 可在非 macOS 上执行的
回归测试**；真机/CI 上的动态验证按下面的阶段执行。

---

## 0. 结论摘要（先看这里）

### 0.1 目标平台

| 硬件 | 结论 | 原因 |
| --- | --- | --- |
| Apple Silicon（arm64, M1/M2/M3/M4） | **必须通过**，作为 macOS 主目标 | 内置 DuckDB JDBC 2.0.1.0 只带 `libduckdb_java.so_macos_arm64` |
| Intel Mac（x86_64） | **当前不可用（阻塞）** | 同一个 jar 内没有 `libduckdb_java.so_macos_x86_64`；dbserver/dbcli 一旦加载 DuckDB 就失败 |
| macOS 12/13 | 不承诺 | 只验证 macOS 14/15 + JDK 21 |

> 若要支持 Intel Mac，需要换用带 `macos_x86_64` 原生库的 DuckDB JDBC 版本，
> 或在发布说明中明确 "Apple Silicon only"。这是产品决策，不在本次脚本/工具类修复范围内。

### 0.2 已知功能缺口（验证时必须记录，不能当作通过）

* **UDS（Unix Domain Socket）在 macOS 上不生效。** `PostgresServer` 的 UDS 分支
  依赖 Netty epoll（`Epoll.isAvailable()`），macOS 上会打印
  `UDS is not supported on this platform (epoll not available)` 并忽略 `--socket`。
  但主手册的 UDS 章节（`docs/en/04-jdbc.adoc` / `docs/zh_cn/04-jdbc.adoc`）
  写的是 "Linux and macOS"。
  在发布前需要二选一：
  1. 用 Netty NIO 的 `NioServerDomainSocketChannel` 实现 macOS UDS；或
  2. 把文档改成 "Linux only；macOS 忽略并告警"。

  另外 `UdsTest` 目前只按 `!isWindows()` 跳过，所以在 macOS 上会运行并失败
  （服务端 UDS 被忽略）。在实现 NIO UDS 或改文档之前，不要把它计入 macOS 的
  通过项；修完后应把它纳入阶段 D 的回归。
* **dbproxy 自带服务可以在 Intel Mac 运行**（它不加载 DuckDB），但它托管的
  dbserver 实例仍受 0.1 的限制。
* **Vaadin/dbdesk 的构建**需要 Node/npm（Vaadin Maven 插件会下载前端工具链）；
  离线构建时只构建服务端模块，或提前准备 `offline/` 仓库。

### 0.3 本次已修复并需要回归的点

| 问题 | 修复 | 验证位置 |
| --- | --- | --- |
| `dbcli.sh` 全文 CRLF，macOS 报 `bad interpreter: /bin/sh^M` | 文件归一化为 LF；新增 `.gitattributes`（`*.sh text eol=lf`） | 阶段 A1 |
| `stop()` 依赖 `timeout 30`，macOS 没有该命令 | 两个脚本内置可移植的 `db_run_with_timeout`：后台执行 + 看门狗 TERM（5 秒宽限）→ KILL；不再依赖 timeout/gtimeout | 阶段 E |
| `OSUtil.isWindows()` 用 `contains("win")`，`os.name=Darwin` 会被误判为 Windows | 改为只匹配 `windows`，新增 `isMac()` / `isLinux()` | 阶段 A3、阶段 D |
| `ProcessUtil` 在 macOS 用错 `ps` 语义（`-e` 不是 all processes） | 统一 `ps -A -ww -o pid=,comm=` / `pid=,args=`；按 basename 匹配；解析逻辑有单测 | 阶段 A3 |
| 发行包里没有第三方许可文件 | 新增 `NOTICE`、`THIRD-PARTY-NOTICES.md`、`LICENSES/EPL-2.0.txt`，并纳入 dist 装配 | 阶段 A4 |
| git 里 `.sh` 是 100644 | 改为 100755（zip 内本来就是 0755） | 阶段 A2 |

---

## 1. 验证环境

### 1.1 硬件/系统

* Apple Silicon Mac（arm64），macOS 14.x 或 15.x。
* 至少 16 GB 内存（默认 `-Xms8g -Xmx8g`；8 GB 机器请用环境变量覆盖 JVM 参数）。
* 磁盘 ≥ 20 GB 可用空间（构建 + dbserver 数据 + dbdesk 前端）。

### 1.2 工具链

```bash
# 必须是 arm64 的 JDK 21
/usr/libexec/java_home -V
java -version
echo "arch=$(uname -m)"          # 期望 arm64

mvn -v                           # 期望 Maven 3.9.x + Java 21
xcode-select -p                  # 可选：仅 dbdesk/Vaadin 前端构建可能需要
```

> 用 Rosetta 的 x86_64 JDK 会被误认为 Intel 平台；`uname -m` 与
> `java -XshowSettings:properties -version 2>&1 | grep os.arch` 都应是 `aarch64`/`arm64`。

### 1.3 被测物

```bash
# 方式一：用 Windows 构建好的发行包（注意：本次修复后需要重新打包含 NOTICE 的包）
unzip -q slackerdb-dist_0.2.3.zip -d "$HOME/sdb-mac"
cd "$HOME/sdb-mac"

# 方式二：在 Mac 上从源码构建（推荐，能同时验证构建链）
#   cd <repo>
#   mvn -DskipTests package
#   unzip -q dist/slackerdb-dist_0.2.3.zip -d "$HOME/sdb-mac"
```

---

## 2. 阶段 A：构建前静态检查（任何平台可做）

### A1. 行尾与 `.gitattributes`

```bash
cd <repo>

git check-attr text eol -- dbcli/bin/dbcli.sh
# 期望：text: set / eol: lf

git ls-files --eol '*.sh'
# 期望每个 .sh 都是 i/lf w/lf attr/text eol:lf

# 发行包里也必须是 LF（重点检查 dbcli.sh）
cd "$HOME/sdb-mac"
file bin/*.sh
LC_ALL=C grep -n $'\r' bin/*.sh && echo "FAIL: CRLF found" || echo "OK: no CR"
head -c 2 bin/dbcli.sh | od -An -tx1
# 期望：23 21（"#!"），不是 23 21 0d
```

通过标准：`bin/dbcli.sh` 第 1 行是 `#!/bin/sh` 且**没有** `\r`；
`./bin/dbcli.sh --version` 不再出现 `bad interpreter`。

### A2. 脚本语法与可执行位

```bash
cd "$HOME/sdb-mac"
for f in bin/*.sh; do bash -n "$f" || echo "SYNTAX FAIL: $f"; done
ls -l bin/*.sh
test -x bin/dbcli.sh && test -x bin/dbserver.sh && test -x bin/dbproxy.sh
```

通过标准：`bash -n` 全部 0；四个 `.sh` 都有执行位。
（macOS 自带 `/bin/bash` 3.2 也能通过；脚本没有使用 bash 4+ 语法。）

### A3. Java 平台判断与进程解析的单元测试

```bash
cd <repo>
mvn -o -pl common -am test -Dtest=OSUtilTest,ProcessUtilTest
```

通过标准：`OSUtilTest`（5 个）与 `ProcessUtilTest`（4 个）全绿。
关键断言：

* `OSUtil.isWindows("Darwin") == false`；
* `OSUtil.isMac("Mac OS X") == true`；
* POSIX daemon shell 优先 `/bin/sh`，`$SHELL=/bin/zsh` 不影响；
* macOS 形态的 `ps` 输出（`comm` 为完整路径）能按 basename 找到 java；
* 命令行参数里的空格不会被 `ps` 解析拆掉。

### A4. 发行物许可文件与原生库

```bash
cd "$HOME/sdb-mac"
ls -l LICENSE NOTICE THIRD-PARTY-NOTICES.md LICENSES/EPL-2.0.txt
grep -n "EclipseStore" NOTICE THIRD-PARTY-NOTICES.md

# 确认 DuckDB 只有 macos_arm64
unzip -l jlib/slackerdb-dbserver-*-standalone.jar | grep -i duckdb
# 进一步：解开 BOOT-INF/lib/duckdb_jdbc-*.jar 检查 libduckdb_java.so_macos_*
```

通过标准：四个许可文件存在；`THIRD-PARTY-NOTICES.md` 有 EclipseStore /
EPL-2.0 章节；DuckDB 原生库清单与 0.1 的结论一致。

---

## 3. 阶段 B：在 macOS 上构建

```bash
cd <repo>
mvn -v
mvn -DskipTests package
```

如果 dbdesk 的 Vaadin/npm 步骤因网络失败，先构建服务端最小集合：

```bash
mvn -o -DskipTests -pl dbserver,dbproxy,dbcli,dbdriver,plugin -am package
```

通过标准：

* 构建成功，`dist/slackerdb-dist_0.2.3.zip` 生成；
* 日志中没有 "Unsupported platform" / "cannot load native library"；
* 构建后的 `dist/*.zip` 中 `bin/dbcli.sh` 仍是 LF（重复 A1 的 zip 检查）。

可选：跑真实 Mac 上的单测：

```bash
mvn -o -pl common -am test
mvn -o -pl dbserver -Dtest=DatabaseStabilityTest test   # 需要端口/临时目录权限
```

---

## 4. 阶段 C：启动器与 dbcli 基础

```bash
cd "$HOME/sdb-mac"
./bin/dbcli.sh --version
./bin/dbcli.sh --help | head
```

通过标准：正常打印版本/帮助，退出码 0；无 `^M`、无 `bad interpreter`、
无 `Permission denied`。

再验证带空格/中文路径（macOS 用户目录常见）：

```bash
mkdir -p "$HOME/Library/Application Support/sdb 测试"
cp -R "$HOME/sdb-mac" "$HOME/Library/Application Support/sdb 测试/"
cd "$HOME/Library/Application Support/sdb 测试/sdb-mac"
./bin/dbcli.sh --version
```

---

## 5. 阶段 D：dbserver 功能冒烟（前台）

```bash
cd "$HOME/sdb-mac"
TMP="$(mktemp -d /tmp/sdb-mac.XXXXXX)"
mkdir -p "$TMP/data"
JAR="$(ls jlib/slackerdb-dbserver-*-standalone.jar | head -n1)"

java -jar "$JAR" \
  --data_dir "$TMP/data" \
  --bind 127.0.0.1 \
  --port 15432 \
  --log "$TMP/dbserver.log" \
  start >"$TMP/server.out" 2>&1 &
SERVER_PID=$!

cat >"$TMP/ping.sql" <<'SQL'
_connect 127.0.0.1:15432/postgres
select 1 as mac_ok;
SQL

for i in $(seq 1 30); do
  if ./bin/dbcli.sh --execute "$TMP/ping.sql" >"$TMP/ping.out" 2>&1; then
    break
  fi
  sleep 1
done
cat "$TMP/ping.out"
```

通过标准：`mac_ok = 1`；`$TMP/dbserver.log` 中有 TCP listener 启动记录；
进程没有因原生库/权限问题退出。

### 5.1 CRUD 与重启持久化

```bash
cat >"$TMP/crud.sql" <<'SQL'
_connect 127.0.0.1:15432/postgres
drop table if exists mac_smoke;
create table mac_smoke(id integer, note varchar);
insert into mac_smoke values (1, 'arm64'), (2, 'macOS');
select * from mac_smoke order by id;
SQL
./bin/dbcli.sh --execute "$TMP/crud.sql"

# 优雅停止前台实例
java -jar "$JAR" --bind 127.0.0.1 --port 15432 stop
wait "$SERVER_PID"

# 重启并确认数据还在
java -jar "$JAR" --data_dir "$TMP/data" --bind 127.0.0.1 --port 15432 \
  --log "$TMP/dbserver-2.log" start >"$TMP/server-2.out" 2>&1 &
SERVER_PID=$!
cat >"$TMP/count.sql" <<'SQL'
_connect 127.0.0.1:15432/postgres
select count(*) as rows_after_restart from mac_smoke;
SQL
for i in $(seq 1 30); do
  ./bin/dbcli.sh --execute "$TMP/count.sql" >"$TMP/count.out" 2>&1 && break
  sleep 1
done
cat "$TMP/count.out"
```

通过标准：`rows_after_restart = 2`。

### 5.2 PostgreSQL 协议兼容（可选）

```bash
brew install libpq
PATH="$(brew --prefix libpq)/bin:$PATH" \
  psql "host=127.0.0.1 port=15432 dbname=postgres" -c "select version();"
```

通过标准：psql 能连接并执行查询。

---

## 6. 阶段 E：daemon 模式 + 可移植 stop（本次重点）

用发行包自带的 `dbserver.sh`，先在**临时副本**里改配置（避免污染原包）：

```bash
cd "$HOME/sdb-mac"
cp -R . "$HOME/sdb-mac-script-test"
cd "$HOME/sdb-mac-script-test"

# macOS 的 sed 需要 -i ''
sed -i '' \
  -e 's/^port=.*/port=15433/' \
  -e 's|^data_dir=.*|data_dir=./data|' \
  -e 's|^pid=.*|pid=pid/slackerdb-dbserver.pid|' \
  conf/dbserver.conf

mkdir -p data pid

./bin/dbserver.sh start
./bin/dbserver.sh status
```

通过标准：`start` 后 `status` 能连上并打印版本/PID；`pid/slackerdb-dbserver.pid`
存在且是存活进程。

### 6.1 模拟 macOS 没有 timeout/gtimeout

```bash
# macOS 的 /usr/bin:/bin 下没有 timeout，也没有 gtimeout
time env PATH=/usr/bin:/bin:/usr/sbin:/sbin ./bin/dbserver.sh stop
```

通过标准：

* 不出现 `timeout: command not found`；
* `stop` 在 30 秒内返回（正常应为数秒）；
* 输出 `... stopped.`，不是 `could not be stopped`；
* pid 文件对应进程已退出；
* dbserver 日志中有正常的停止记录，**没有**被 SIGKILL 的痕迹
  （正常情况下不应打印 "still running after the graceful stop request" / "SIGKILL"）。

### 6.2 超时降级路径

可选（破坏性演练）：用一个假的 java 包装器让 `stop` 命令挂起，验证
`db_run_with_timeout` 在 30 秒后 TERM、5 秒后 KILL，且 `stop()` 随后还会对
dbserver 主进程执行 TERM → 10 秒 → KILL。此步骤只建议在一次性测试机上做，
并记录总耗时与日志。

### 6.3 重复 stop

```bash
./bin/dbserver.sh stop   # 已经停止
./bin/dbserver.sh stop   # 再执行一次
```

通过标准：第二次打印 `is not running.`，退出码 0，不抛异常。

---

## 7. 阶段 F：dbproxy

```bash
cd "$HOME/sdb-mac-script-test"   # 或另一个干净解压目录
# 配置管理端口/数据目录（按 conf/dbproxy.conf 的实际键名调整）
./bin/dbproxy.sh start
./bin/dbproxy.sh status
./bin/dbproxy.sh stop
```

通过标准：proxy 启停正常；stop 同样不依赖 timeout；日志无原生库错误。
若验证"托管实例"，按主手册的 dbproxy HTTP API 章节（`docs/zh_cn/03-dbproxy.adoc`）：
创建 → 启动 → 连接 → 停止 → 销毁，并确认在 Apple Silicon 上实例能加载 DuckDB。

---

## 8. 阶段 G：dbcli 交互与批处理

```bash
cd "$HOME/sdb-mac"

# 前台交互（手工输入）：
./bin/dbcli.sh
#   _connect 127.0.0.1:15432/postgres
#   select 1;
#   exit

# 后台执行脚本并拿 pid：
cat > /tmp/sleepy.sql <<'SQL'
_connect 127.0.0.1:15432/postgres
select 1;
SQL
./bin/dbcli.sh --execute /tmp/sleepy.sql --daemon true --pidfile /tmp/dbcli.pid
cat /tmp/dbcli.pid
kill "$(cat /tmp/dbcli.pid)"
```

通过标准：交互模式方向键/历史/Ctrl-C 正常（JLine 在 macOS 终端上）；
daemon 副本写出 pid；kill 后进程退出。

---

## 9. 阶段 H：dbdesk 与 JDBC 驱动

```bash
cd "$HOME/sdb-mac"
./bin/dbdesk.sh
# 浏览器打开 http://127.0.0.1:8080/（端口可用 DBDESK_PORT 覆盖）
```

通过标准：首页可打开；能配置并连接 `127.0.0.1:15432` 的 dbserver；
执行查询返回结果。

JDBC 驱动可复用 dbcli 已验证的连接（dbcli 使用同一个驱动包）；
如需独立验证，用 `jshell --class-path jlib/slackerdb-dbdriver-0.2.3.jar:<依赖>`
或写一个最小 Maven 工程，执行 `select 1` 并确认 DriverManager 能发现
`org.slackerdb.jdbc.Driver`。

---

## 10. 阶段 I：平台边界与负向测试

| 用例 | 操作 | 期望 |
| --- | --- | --- |
| `--socket` on macOS | `dbserver --socket /tmp/sdb.sock ... start` | 记录警告并回退 TCP（当前实现）；与主手册 UDS 章节的差异写入发布说明/待办 |
| Intel Mac 加载 DuckDB | 在 x86_64 Mac 启动 dbserver | 明确报"找不到 macos x86_64 原生库"；**不要**当作通过 |
| 没有 `timeout` | `PATH=/usr/bin:/bin` 下 stop | 正常优雅停止（阶段 6.1） |
| 路径含空格/中文 | `data_dir`、`--log` 指向带空格路径 | 服务能启动、日志能写、dbcli 能连 |
| CRLF 回归 | 在 Windows 重新打 dist 包 | zip 内 `bin/dbcli.sh` 仍是 LF（`.gitattributes` 生效） |
| 断连/取消 | dbcli 执行长查询后 Ctrl-C | 服务端会话回滚、连接池归还，无挂死 |

---

## 11. 证据与自动化

每次验证至少记录：

```bash
sw_vers
uname -m
java -version
mvn -v
./bin/dbcli.sh --version
# 各阶段命令的完整输出、dbserver 日志、进程表（ps -A -o pid,args | grep ...）
```

建议把阶段 A/C/E 做成 GitHub Actions `macos-14`（arm64）工作流：

```yaml
# 示意，不直接提交前请按仓库 CI 规范调整
runs-on: macos-14
steps:
  - uses: actions/checkout@v4
  - uses: actions/setup-java@v4
    with: { distribution: temurin, java-version: '21', architecture: aarch64 }
  - run: mvn -o -pl common -am test -Dtest=OSUtilTest,ProcessUtilTest
  - run: mvn -o -DskipTests -pl dbserver,dbproxy,dbcli,dbdriver,plugin -am package
  # 下一行待补：把阶段 C/D/E 的命令固化成一个可重复的 scripts/macos-smoke.sh
  # - run: bash scripts/macos-smoke.sh
```

---

## 12. 退出标准（Definition of Done）

以下全部满足才算 "macOS 可用"：

1. 阶段 A 全部通过（LF、执行位、许可文件、单测）。
2. 在 Apple Silicon + JDK 21 上 `mvn -DskipTests package` 成功。
3. 阶段 C/D/E 通过：dbcli 能连、CRUD 正确、重启持久化、脚本 start/status/stop 正常。
4. 阶段 6.1（无 timeout 环境）通过，且停止过程没有被 SIGKILL。
5. 阶段 G/H 至少各完成一条端到端路径。
6. UDS 与 Intel Mac 的结论已写入发布说明（支持/不支持，不能含糊）。
7. 所有证据（版本、日志、命令输出）附在发布记录/PR 中。
