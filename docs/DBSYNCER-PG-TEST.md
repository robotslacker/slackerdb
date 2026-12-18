# dbsyncer PostgreSQL 测试机步骤（PVE 测试环境）

状态：第 2 版（2026-12-18，按 dbflink 第 7、8 轮的结论关掉自动维护）。给执行测试的同事：本机（macOS、PG 18.7、本地 moraine catalog）已经做完全部开发期测试
（`docs/DBSYNCER-PG-PLAN.md`），这一轮在测试机上做最后一轮：Linux 上跑一遍全部用例，再在真实 S3 上的 3 节点 moraine 集群里，
对 PostgreSQL 18 源库做持续负载 + 故障注入，逐表核对。**每一步的判定不满足就停下来交回，不要往下做。**

需要负责人先定的几件事（下面按括号里的假设写的，不一样时告诉执行的同事）：

1. **PG 装在哪**（假设 n5 当主库、n6 当 C 组的备库；两台现在不用）；
2. **能不能上网装 PGDG 的包**（假设 n5、n6、driver 都能访问 `download.postgresql.org`；不能的话负责人提供 PG 18 的 RPM）；
3. **和 dbflink 测试的先后**（假设 dbflink 当前一轮（第 8 轮）做完、结果交回之后才开始。B 组要改 n1–n3 的 `node.conf`，
   共用 SILO；SILO 写满过、自动维护引起过换主风暴，两边同时跑会互相干扰，出了问题也分不清是谁的）；
4. **S3 的 bucket**（假设新建 bucket `pgsync`，与 `flink` 分开，用完整个删掉也不影响 dbflink 的数据）。

## 1. 要回答的问题

1. Linux 上 dbsyncer 的全部单元测试和 PG 集成测试是否通过（A 组）；
2. 3 节点 moraine 集群、真实 S3 上，PG 18 源库持续写入时，目标与源库是否逐行一致（B 组），在这些情况下：
   主节点 `kill -9`、主节点被冻住超过租约、源库快速重启和崩溃重启、作业停止期间源库改表结构、运行期加列、一次改 20 万行的大事务；
3. 源库主备切换（PG 物理备库提升）后作业是否不重新同步就续传（C 组，可选）；
4. 写入能不能跟上：每秒 100 个源事务时落后是否保持在几秒以内。

## 2. 机器

| IP | 名称 | 这次的角色 |
|---|---|---|
| 192.168.6.11–.13 | n1–n3 | SlackerDB 集群节点（B 组），部署方式同 dbflink 测试方案 3.4 节，加上 dbsyncer |
| 192.168.6.14 | n4 | 不用 |
| 192.168.6.15 | n5 | **PostgreSQL 18 主库**（源库） |
| 192.168.6.16 | n6 | PostgreSQL 18 物理备库（只有 C 组用） |
| 192.168.6.17 | silo | S3，bucket `pgsync` |
| 192.168.6.18 | driver | 编译、跑 A 组、跑负载（pgbench）、注入故障、核对 |

**下面每个命令块的开头都注明在哪台机器上执行**，都用 root。

本目录用到的脚本在 `tools/cluster-poc/dbsyncer-pg-test/`：

| 文件 | 用途 |
|---|---|
| `setup.sql` | 在源库建测试对象：有主键表 `ts.orders`（20 万行，每 10 行有一个超过 TOAST 阈值的 `note`）、无主键表 `ts.events`（有重复行）、分区表 `ts.metrics`（4 个分区）、只读同步账号 `sync_user`、publication `sync_pub` |
| `workload.sql` | pgbench 脚本：插入（含冲突更新）、更新、删除、改主键、范围更新、改 TOAST 大字段、多表事务、无主键表的增删改、分区表里跨分区移动行 |
| `pgts.sh` | `source` 之后用：`primary`、`job`、`start [resync]`、`stop`、`verify <标签>` |

`verify` 先等作业的检查点追上源库**当前**的 WAL 位置（最多 10 分钟），再对两边每张表算行数、合计、按主键排序拼接整行后的 md5，
并检查检查点只有一行、目标里没有重复主键。全部一致打印 `<标签> PASS`，结果追加到 `/root/pgsync-test/verify.log`。

## 3. 准备环境

### 3.1 前提

在 driver 上执行：

```bash
for ip in 11 12 13 15 16 17; do
  ssh -o BatchMode=yes root@192.168.6.$ip 'echo "$(hostname): $(java -version 2>&1 | head -1); $(pgrep -af "dbserver|postgres" | grep -v pgrep | head -3 | tr "\n" " ")"'
done
ssh root@192.168.6.17 'systemctl is-active silo; df -h /data/silo | tail -1'
for ip in 11 12 13; do
  ssh root@192.168.6.$ip 'sha256sum ~/.duckdb/extensions/v2.0.1/linux_amd64/moraine.duckdb_extension | cut -c1-16'
done
```

- 都能免密登录；n1–n3 和 driver 上 `java` 是 21；
- n5、n6 上没有在跑的 postgres（有的话先问负责人是谁的）；n1–n3 上没有 dbflink 的作业在跑；
- silo 是 `active`，`/data/silo` 剩余至少 **50 GB**（这一轮最多写约 10 GB）；
- 三台 moraine 扩展的 sha256 相同，应为 dbflink 第 8 轮用的新构建 `5c99c6d76a8ca0a9`；不是的话问负责人。

### 3.2 在 n5 上装 PostgreSQL 18

在 n5 上执行：

```bash
dnf install -y https://download.postgresql.org/pub/repos/yum/reporpms/EL-9-x86_64/pgdg-redhat-repo-latest.noarch.rpm
dnf -qy module disable postgresql
dnf install -y postgresql18-server postgresql18-contrib
/usr/pgsql-18/bin/postgresql-18-setup initdb
cat >> /var/lib/pgsql/18/data/postgresql.conf <<'EOF'

# dbsyncer 测试（docs/DBSYNCER-PG-TEST.md）
listen_addresses = '*'
max_connections = 200
shared_buffers = 2GB
wal_level = logical
max_replication_slots = 10
max_wal_senders = 10
max_slot_wal_keep_size = 50GB
EOF
cat >> /var/lib/pgsql/18/data/pg_hba.conf <<'EOF'
host    all             all             192.168.6.0/24          scram-sha-256
host    replication     all             192.168.6.0/24          scram-sha-256
EOF
systemctl enable --now postgresql-18
su - postgres -c "psql -c \"ALTER USER postgres PASSWORD '<PG密码>'\""
su - postgres -c "psql -c 'SELECT version()' -c 'SHOW wal_level'"
systemctl is-active firewalld && { firewall-cmd --permanent --add-port=5432/tcp; firewall-cmd --reload; }
```

- `<PG密码>` 由负责人定，下面用到它的地方都写 `<PG密码>`；不要有单引号；
- 版本必须是 18.x，`wal_level` 是 `logical`；
- 第二行 `replication` 只有 C 组（物理备库）用到；逻辑复制按库名匹配，用第一行。

**建测试库和测试对象**，在 driver 上执行（先做 3.3 装好 psql）：

```bash
cd /root/slackerdb/tools/cluster-poc/dbsyncer-pg-test
export PGPASSWORD='<PG密码>'
psql -h 192.168.6.15 -U postgres -c "CREATE DATABASE app"
psql -h 192.168.6.15 -U postgres -d app -v ON_ERROR_STOP=1 -f setup.sql
psql -h 192.168.6.15 -U postgres -d app -c "SELECT count(*) FROM ts.orders"
```

最后一条应为 `200000`。`setup.sql` 可以重复执行（会先删掉 `ts`），**但作业跑起来之后不要再执行**。
同步账号 `sync_user` 的密码写在 `setup.sql` 里（`sync_pass_123`），只用于测试库。

### 3.3 driver 上装 PG 18 的命令

A 组有两个用例（源库重启、源库主备切换）在 driver 上自己 `initdb` 临时实例，需要服务端的命令；负载用 `pgbench`。
只装包，**不要启动 driver 上的 postgresql 服务**。在 driver 上执行：

```bash
dnf install -y https://download.postgresql.org/pub/repos/yum/reporpms/EL-9-x86_64/pgdg-redhat-repo-latest.noarch.rpm
dnf -qy module disable postgresql
dnf install -y postgresql18-server postgresql18-contrib
ls /usr/pgsql-18/bin/{initdb,pg_ctl,pg_basebackup,psql,pgbench}
id postgres
echo 'export PATH=/usr/pgsql-18/bin:$PATH' >> ~/.bashrc; export PATH=/usr/pgsql-18/bin:$PATH
```

- 5 个命令都在；`postgres` 用户存在（包会建）。测试以 root 运行时用这个用户执行 `initdb`（initdb 不能以 root 运行）；
- 端口 5420–5422 在 driver 上要空着（A 组的临时实例用）。

### 3.4 编译

在 driver 上执行：

```bash
cd /root/slackerdb && git pull && git log -1 --oneline
mvn -q -pl dbserver -am package -DskipTests
ls -l dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar
```

- `git log` 里要能看到 `dbsyncer: batch PostgreSQL updates without their TOAST columns on DuckLake`。
  更早的构建在 B 组会越跑越落后（DuckLake 上这类 UPDATE 每条扫一遍整张表，见 PG 计划 20.1 第 4 条）；
- standalone jar 里已经包含 dbsyncer，不需要单独部署；
- 记下 `git log -1 --oneline` 的输出，交回结果时要用。

## 4. A 组：单元测试与集成测试

在 driver 上执行。A 组的两个用例会临时改 n5 的全局参数（`ALTER SYSTEM`，结束时恢复），有一个会让复制槽失效：
**A 组跑的时候不要有 B 组的作业在跑**（本机就遇到过：A 组让同一个源库上 B 组作业的槽失效了）。

```bash
cd /root/slackerdb
mkdir -p /root/pgsync-test
scp -q root@192.168.6.11:.duckdb/extensions/v2.0.1/linux_amd64/moraine.duckdb_extension /root/pgsync-test/
mvn -pl dbsyncer test > /root/pgsync-test/a-unit.log 2>&1; grep -E "Tests run:.*Fail" /root/pgsync-test/a-unit.log | tail -1
mvn -pl dbsyncer test -Ddbsyncer.it.excludedGroups=none '-Dtest=Postgres*IntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Ddbsyncer.it.pg.host=192.168.6.15:5432 \
  -Ddbsyncer.it.pg.url=jdbc:postgresql://192.168.6.15:5432/postgres \
  -Ddbsyncer.it.pg.password='<PG密码>' \
  -Ddbsyncer.it.pg.bin=/usr/pgsql-18/bin \
  > /root/pgsync-test/a-it.log 2>&1
grep -E "Tests run:|<<< (FAIL|ERR)" /root/pgsync-test/a-it.log | tail -20
mvn -pl dbsyncer test -Ddbsyncer.it.excludedGroups=none -Dtest=PostgresLakeIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Ddbsyncer.it.pg.host=192.168.6.15:5432 \
  -Ddbsyncer.it.pg.url=jdbc:postgresql://192.168.6.15:5432/postgres \
  -Ddbsyncer.it.pg.password='<PG密码>' \
  -Ddbsyncer.it.lake.moraineExt=/root/pgsync-test/moraine.duckdb_extension \
  > /root/pgsync-test/a-lake-moraine.log 2>&1
grep -E "Tests run:|<<< (FAIL|ERR)" /root/pgsync-test/a-lake-moraine.log | tail -5
```

判定：

| 项 | 期望 |
|---|---|
| 单元测试 | `Tests run: 107, Failures: 0, Errors: 0` |
| PG 集成测试 | 最后一行 `Tests run: 29, Failures: 0, Errors: 0, Skipped: 0`（`Skipped` 不为 0 说明 `dbsyncer.it.pg.bin` 没生效） |
| moraine catalog 上的 DuckLake 用例 | `Tests run: 3, Failures: 0, Errors: 0` |

日志里的 `state -> FAILED`、`ERROR ... job failed` 大多是用例**故意**制造的（槽失效、权限不够、表结构跟随不了），
只看 `Tests run` 那几行。失败时把整个 `/root/pgsync-test/` 交回，单独重跑失败的那个类一次（`-Dtest=类名`），两次的结果都交回。

**已知的偶发问题**：`PostgresRestartIntegrationTest` 在本机 11 次里失败过 1 次：`pg_ctl ... -m fast -w stop failed ... server does not shut down`。
源库快速关机要等作业确认收到了关机检查点，那一次等满了 60 秒；原因还没查清（PG 计划 20.3）。遇到时单独重跑这个类，
并把 `dbsyncer/target/pg-local-logs/` 整个目录交回（用例结束时留下的 PG 服务端日志，带 walsender 的记录）。
单独重跑时在 mvn 命令里加上 `-Ddbsyncer.it.pg.extraConf='log_min_messages = debug2'`，日志里会有客户端每次回报的位置；
卡住期间（`pg_ctl` 等待的那一分钟里）在 driver 上执行一次 `jstack $(pgrep -f surefire | head -1) > /root/pgsync-test/jstack.txt`。

PG 集成测试结束后在 n5 上确认没有留下复制槽（个别用例中断时会留下）：

```bash
psql -h 192.168.6.15 -U postgres -c "SELECT slot_name, active FROM pg_replication_slots"
```

应为 0 行；有残留时记下来，再 `SELECT pg_drop_replication_slot('<名字>')` 删掉。

## 5. 部署集群（B 组）

### 5.1 bucket 和节点配置

**先备份 dbflink 的配置**（B 组做完要还原）。在 driver 上执行（同一个终端里 export S3 凭据，见 dbflink 测试方案 3.3 节；
**凭据不要写进仓库里的任何文件**）：

```bash
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
curl -s -o /dev/null -w '%{http_code}\n' --aws-sigv4 "aws:amz:us-east-1:s3" \
  --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" -X PUT http://192.168.6.17:9000/pgsync
for ip in 11 12 13; do
  ssh root@192.168.6.$ip 'systemctl stop slackerdb; cp -n /opt/slackerdb/node.conf /opt/slackerdb/node.conf.dbflink;
    cp -n /opt/slackerdb/jlib/slackerdb-dbserver-0.2.3-standalone.jar /opt/slackerdb/jlib/standalone.jar.dbflink; ls /opt/slackerdb'
done
```

`PUT` 返回 `200`（已存在时 `409`）。`s3.env` 和 systemd 服务沿用 dbflink 的，不用改。

**写配置并部署**，在 driver 上执行：

```bash
cd /root/slackerdb
P=p1        # 数据在 bucket 里的前缀；要从头重来（新的 catalog）时换成 p2、p3…
cat > /root/pgsync-test/dbsyncer.yml <<'EOF'
version: 1
defaults:
  batch:
    flushIntervalMs: 1000
  reconnect:
    maxAttempts: 30          # 30 × 2 秒：源库重启、主备切换都在这个时间内
    intervalMs: 2000
connections:
  pg:
    type: postgres
    url: "jdbc:postgresql://192.168.6.15:5432/app"
    username: sync_user
    password: "sync_pass_123"
    replication:
      publication: sync_pub  # setup.sql 建好的（按分区根表发布）；复制槽按作业名派生：sdb_slot_pgts
targets:
  lake:
    schema: sync
jobs:
  - name: pgts
    source: pg
    target: lake
    mode: snapshot+cdc
    tables:
      include:
        - match: "ts.*"
EOF
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  scp -q dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar $h:/opt/slackerdb/jlib/
  scp -q /root/pgsync-test/dbsyncer.yml $h:/opt/slackerdb/dbsyncer.yml
  ssh $h 'rm -f /opt/slackerdb/logs/node.log; cat > /opt/slackerdb/node.conf' <<EOF
data=lake
data_dir=:ducklake:
ducklake_meta=moraine:s3://pgsync/$P/lake?rest_port=18432
ducklake_path=us-east-1:http://192.168.6.17:9000/pgsync/$P/data/
bind=192.168.6.$ip
port=5432
port_x=8080
threads=8
memory_limit=16GB
cluster.moraine_cache_memory=1GB
cluster.lease_renew_interval_ms=2000
cluster.lease_demote_after_ms=6000
cluster.lease_ttl_ms=10000
cluster.lease_request_timeout_ms=3000
log=CONSOLE,/opt/slackerdb/logs/node.log
log_level=INFO
lake.moraine.maintenance=false
plugin-dbsyncer.config=/opt/slackerdb/dbsyncer.yml
EOF
  ssh $h 'echo "$(hostname) deployed"'
done
```

与 dbflink 第 3 轮的配置相比多了三项：

- `port_x=8080`：管理端口，作业的 HTTP 接口和 `/cluster` 在这里；
- `plugin-dbsyncer.config`：三台必须是同一份 YAML；
- `lake.moraine.maintenance=false`：关掉自动维护。dbflink 第 7 轮查明换主风暴来自自动维护的整表合并（morainedb/moraine#686），
  B 组看的是同步的正确性，不要让维护引起的换主混进故障注入的结果。数据内联照常开着（这正是小事务的写法，不要关）。

租约参数沿用 2 / 6 / 10 / 3 秒。

### 5.2 启动

在 driver 上执行，先 n1，再 n2、n3（同 dbflink 测试方案 3.4 节）：

```bash
ssh root@192.168.6.11 'systemctl start slackerdb'
until ssh root@192.168.6.11 "grep -q 'is primary for term' /opt/slackerdb/logs/node.log"; do sleep 2; done; echo "n1 is primary"
for ip in 12 13; do ssh root@192.168.6.$ip 'systemctl start slackerdb'; done
for ip in 12 13; do until ssh root@192.168.6.$ip "grep -q 'serves as a member of term' /opt/slackerdb/logs/node.log"; do sleep 2; done; echo "192.168.6.$ip joined"; done
for ip in 11 12 13; do echo "$ip: $(curl -s http://192.168.6.$ip:8080/dbsyncer/status)"; done
```

主节点的 `/dbsyncer/status` 是 `enabled:true`，两台成员是 `enabled:false` 和 `cluster member; dbsyncer runs on the primary node`。

### 5.3 driver 上的命令

每开一个新终端都执行一次：

```bash
cd /root/slackerdb/tools/cluster-poc/dbsyncer-pg-test
export PATH=/usr/pgsql-18/bin:$PATH PGPASSWORD='<PG密码>' OUT=/root/pgsync-test
source pgts.sh
primary; job
```

`pgts.sh` 的默认值就是这套环境（源库 `192.168.6.15:5432`、节点 n1–n3、管理口 8080、作业 `pgts`），不用改。
另外两个常用的：

```bash
load() {   # 在源库上跑负载：load <秒数> <日志名>；每秒 100 个事务，8 个客户端
  pgbench -h 192.168.6.15 -U postgres -n -f workload.sql -c 8 -j 2 -R 100 --max-tries=10 -T "$1" app > "$OUT/$2" 2>&1
  grep -E "processed|failed" "$OUT/$2"
}
mainpid() { ssh root@$1 'systemctl show -p MainPID --value slackerdb'; }
```

## 6. B 组：集群上的持续负载与故障

### 6.1 每个用例的固定步骤

1. 确认作业是 `STREAMING`（`job`），三台节点都在（`for ip in 11 12 13; do curl -s -m 3 http://192.168.6.$ip:8080/cluster; echo; done`）；
2. 记下开始时间：`echo "<用例> $(date '+%F %T')" >> $OUT/cases.log`；
3. 后台起负载：`load <秒数> <用例>.pgbench &`，按用例的时间点注入故障，记下每次注入的时间（追加到 `cases.log`）；
4. `wait` 等负载结束（`failed transactions` 应为 0），再 `verify <用例>`，期望 `PASS`；
5. 记下 `job` 的输出（状态、检查点、`spilled`、错误）。

`verify` 打印 `FAIL` 或作业不是 `STREAMING` 时**先别动现场**（不要 resync、不要重启），按第 8 节第 4 条收集，交回后再往下做。

### 6.2 用例

| 用例 | 负载 | 做什么 | 期望 |
|---|---|---|---|
| **B1** 快照 + 增量 | 300 秒 | 负载开始前 `start resync`（全量快照 20 万行后接增量）；`job` 每 30 秒看一次落后 | PASS；负载期间落后（`lag.seconds`）不超过 10 秒，结束后几秒内追平 |
| **B2** 主节点 kill -9 | 360 秒 | 第 60、200 秒各一次：`ssh root@$(primary) 'kill -9 $(systemctl show -p MainPID --value slackerdb)'` | PASS；每次换主后 `primary` 换了一台，作业在新主节点上继续 `STREAMING`（换主到恢复写入约 10–20 秒）；被杀的节点自动重启、作为成员加入 |
| **B3** 主节点冻住 | 300 秒 | 第 60 秒：`p=$(primary); pid=$(mainpid $p); ssh root@$p "kill -STOP $pid; sleep 25; kill -CONT $pid"`（25 秒 > 租约 10 秒） | PASS；新主节点日志有 `was held by an earlier connection of this job ... terminated it`（接手了旧主节点还挂着的复制连接，不必等 60 秒）；旧主节点恢复后降级，不再抢槽 |
| **B4** 源库重启 | 300 秒 | 第 60 秒快速重启：`ssh root@192.168.6.15 'systemctl restart postgresql-18'`；第 180 秒崩溃重启：`ssh root@192.168.6.15 'systemctl kill -s SIGQUIT --kill-whom=main postgresql-18; sleep 3; systemctl reset-failed postgresql-18; systemctl start postgresql-18'` | PASS；作业一直是 `STREAMING`（日志里是 `replication disconnected ... reconnect n/30`，不是 `FAILED`）；pgbench 在重启期间会报连接错误，**这个用例不看 pgbench 的失败数**；记下 `systemctl restart` 用了多久（应在 10 秒内；卡到 60 秒左右时照样往下做，但记下来、交回 n5 的 PG 日志，见第 4 节"已知的偶发问题"） |
| **B5** 停机期间改表结构 | 120 秒 + 120 秒 | 负载 120 秒到第 60 秒时 `stop`；负载结束后在源库执行 `ALTER TABLE ts.orders ADD COLUMN memo TEXT DEFAULT 'm'; UPDATE ts.orders SET memo = 'x' || id WHERE id % 50 = 0;`；`start`（不带 resync），再跑 120 秒负载 | PASS（`verify` 会把新列一起比对）；节点日志里有作业发现结构变化、改目标表、回填的记录，没有暂停 |
| **B6** 运行期加列 | 180 秒 | 第 60 秒在源库执行 `ALTER TABLE ts.orders ADD COLUMN flag INT DEFAULT 7` | PASS；作业不暂停 |
| **B7** 大事务 | 无 | 源库执行 `UPDATE ts.orders SET customer = customer \|\| repeat('x', 400), n = n + 1`（约 20 万行、80 MB，超过 64 MB 的缓冲上限） | PASS；`job` 的 `spilled` 加 1；本机 15 秒写完 |
| **B8** 停得久一点 | 600 秒 | 负载开始后马上 `stop`，第 590 秒 `start` | PASS；`start` 后几分钟内追平（看 `job` 的落后变化，记下追平用了多久） |

B5、B6 的 `ALTER TABLE` 用 `src_sql "..."` 执行（`pgts.sh` 里的函数，以 postgres 连到 `app`）。

### 6.3 全部做完之后

```bash
verify final
psql -h 192.168.6.15 -U postgres -d app -c "SELECT slot_name, active, wal_status,
  pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained FROM pg_replication_slots"
```

只应有 `sdb_slot_pgts` 一个槽，`active = t`，`retained` 在几十 MB 以内。

## 7. C 组（可选）：源库主备切换

前提：A、B 组都通过。n6 当物理备库，切换后作业按检查点续传，不重新同步（手册第 21 章"源库主备切换"）。

**n6 上装 PG 18**：同 3.2 节的前三条命令（装包），**不要 initdb**。在 n5 上建物理槽、设 `synchronized_standby_slots`：

```bash
su - postgres -c "psql -c \"SELECT pg_create_physical_replication_slot('standby1')\" -c \"ALTER SYSTEM SET synchronized_standby_slots = 'standby1'\" -c 'SELECT pg_reload_conf()'"
```

在 n6 上执行：

```bash
su - postgres -c "PGPASSWORD='<PG密码>' /usr/pgsql-18/bin/pg_basebackup -h 192.168.6.15 -U postgres -D /var/lib/pgsql/18/data -R -S standby1 -X stream"
cat >> /var/lib/pgsql/18/data/postgresql.conf <<'EOF'
sync_replication_slots = on
hot_standby_feedback = on
EOF
# -R 写的 primary_conninfo 不带 dbname，槽同步需要它
sed -i "s/^primary_conninfo = '/primary_conninfo = 'dbname=postgres /" /var/lib/pgsql/18/data/postgresql.auto.conf
grep primary_ /var/lib/pgsql/18/data/postgresql.auto.conf
systemctl enable --now postgresql-18
systemctl is-active firewalld && { firewall-cmd --permanent --add-port=5432/tcp; firewall-cmd --reload; }
sleep 30; su - postgres -c "psql -c 'SELECT slot_name, synced, failover FROM pg_replication_slots'"
```

最后一条应有 `sdb_slot_pgts`，`synced = t`。没有时**不要切换**（切过去新主库上没有槽，作业会 `FAILED` 要求重新同步），
看 n6 的 `/var/lib/pgsql/18/data/log/` 交回。

**改作业的连接串为多主机**：在 driver 上把 `/root/pgsync-test/dbsyncer.yml` 的 `url` 改成
`"jdbc:postgresql://192.168.6.15:5432,192.168.6.16:5432/app?targetServerType=primary"`，分发到三台，
`stop`，在主节点上 `curl -s -X POST http://$(primary):8080/dbsyncer/reload; echo`，再 `start`：

```bash
for ip in 11 12 13; do scp -q /root/pgsync-test/dbsyncer.yml root@192.168.6.$ip:/opt/slackerdb/dbsyncer.yml; done
stop; curl -s -X POST http://$(primary):8080/dbsyncer/reload; echo; start; sleep 10; job
```

**C1 切换**：`load 300 c1.pgbench &`，第 60 秒在 n5 上 `systemctl stop postgresql-18`，紧接着在 n6 上
`su - postgres -c "/usr/pgsql-18/bin/pg_ctl -D /var/lib/pgsql/18/data promote"`。pgbench 连的是 n5，停掉后它会全部失败：
在 driver 上另开一个负载接着跑，连新主库：

```bash
pgbench -h 192.168.6.16 -U postgres -n -f workload.sql -c 8 -j 2 -R 100 --max-tries=10 -T 200 app > $OUT/c1b.pgbench 2>&1
```

C1 的核对要连新主库：`SRC=192.168.6.16:5432 verify c1`。期望 PASS，作业没有 `FAILED`、没有重新同步
（`job` 的检查点是接着切换前往后走的；节点日志里没有 `resync`）。

C 组做完后源库是 n6，n5 已经脱离复制，不要再拿 n5 当源库。

## 8. 交回的结果

在 driver 上打包：

```bash
cd /root/pgsync-test && for ip in 11 12 13; do
  scp -q root@192.168.6.$ip:/opt/slackerdb/logs/node.log node-$ip.log
  ssh root@192.168.6.$ip "journalctl -u slackerdb --since '<B 组开始时间>' --no-pager" > journal-$ip.log
done
scp -q root@192.168.6.15:'/var/lib/pgsql/18/data/log/*' . 2>/dev/null
tar -czf /root/pgsync-test-$(date +%Y%m%d).tgz -C /root pgsync-test
```

包里要有：

1. **版本**：3.4 节的 `git log -1 --oneline`、`select version()`、moraine 扩展的 sha256，以及任何改过的配置项；
2. **A 组**：三个日志（`a-unit.log`、`a-it.log`、`a-lake-moraine.log`）；
3. **结果总表**，每个用例一行：

   | 用例 | 源事务数（pgbench processed） | 故障注入时间 | 换主/恢复用时 (s) | 最大落后 (s) | spilled | verify |
   |---|---|---|---|---|---|---|
   | B1 | | — | — | | 0 | PASS |

4. **出问题时**：先别动现场，交回
   - `job` 的完整输出：`curl -s http://$(primary):8080/dbsyncer/jobs/pgts`；
   - 3 台节点的 `node.log` 和 `journalctl -u slackerdb`（上面的打包已含）；
   - n5 上 `SELECT * FROM pg_replication_slots` 和 `SELECT pid, application_name, client_addr, state, backend_start FROM pg_stat_activity WHERE backend_type = 'walsender'`；
   - `verify.log`（里面有两边每张表的摘要，能看出是哪张表不一致）。
   - A 组有用例失败时：`/root/slackerdb/dbsyncer/target/pg-local-logs/` 和 `dbsyncer/target/surefire-reports/`。
5. `verify.log`、`cases.log` 和每个用例的 pgbench 输出（`/root/pgsync-test/` 下，打包已含）。

## 9. 收尾

全部做完、结果交回之后：

```bash
# driver：停作业，停集群节点，还原 dbflink 的配置和 jar
stop
for ip in 11 12 13; do
  ssh root@192.168.6.$ip 'systemctl stop slackerdb; cp /opt/slackerdb/node.conf.dbflink /opt/slackerdb/node.conf;
    cp /opt/slackerdb/jlib/standalone.jar.dbflink /opt/slackerdb/jlib/slackerdb-dbserver-0.2.3-standalone.jar; rm -f /opt/slackerdb/dbsyncer.yml'
done
# 源库：删掉作业的复制槽（作业停着时它会一直保留 WAL）和测试库
psql -h 192.168.6.15 -U postgres -d app -c "SELECT pg_drop_replication_slot('sdb_slot_pgts')"
psql -h 192.168.6.15 -U postgres -c "DROP DATABASE app" -c "DROP ROLE sync_user"
```

- 做过 C 组时源库是 n6：上面两条 `psql` 换成 `-h 192.168.6.16`，n5、n6 都 `systemctl disable --now postgresql-18`；
- n1–n3 的 `slackerdb` 服务保持停止，是否启动由 dbflink 那边决定；
- bucket `pgsync` 里的数据先留着，要删时找负责人，**不要直接删 silo 上 `/data/silo` 里的目录**。
