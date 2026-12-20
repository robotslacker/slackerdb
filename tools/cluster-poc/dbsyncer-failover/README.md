# dbsyncer 集群换主验证

`DbsyncerFailover.java`：在本机起两个 dbserver 节点组成 moraine 集群（本地 catalog、本地租约文件、本地数据目录，
不需要 S3），dbsyncer 作业把 MySQL 的一张表（`SOURCE=postgres` 时是 PostgreSQL 的两张表）同步到集群实例库（DuckLake，数据内联照常开启）。源库一直有小事务
（INSERT/UPDATE/DELETE、改主键、多行 UPDATE）写入，期间主节点轮流：

- 奇数轮 `kill -9`：主节点崩溃，作业在湖里仍是运行态；
- 偶数轮 `SIGSTOP` 9 秒：主节点租约过期后被另一个节点接替，恢复后自己降级（`DbSyncerModule.stopForDemotion`，
  不写状态，写入被 fence）。

每轮等新主节点把作业从检查点续传到 `STREAMING`，再把旧节点作为成员拉起来。结束时在主节点上逐行比对目标表与
源表、检查目标没有重复主键、检查点只有一行，打印 `RESULT PASS` 或 `RESULT FAIL`。

## 运行

前提：本地 MySQL 8.4（`docs/DBSYNCER-MYSQL-PLAN.md` 第 6 节，3406，root/123456，库 `jtls_sdc`），
或 `SOURCE=postgres` 时本地 PostgreSQL 18（`docs/DBSYNCER-PG-PLAN.md` 第 6 节，5418，postgres/123456；`PG_URL` 可改）。
PG 的源表是一个新建 schema 下的有主键表 `t`（含超过 TOAST 阈值的 `big` 列）与无主键表 `n`，结束后删掉 schema、复制槽与 publication；
moraine 扩展已编译（默认 `~/work/moraine/build/release/extension/moraine/moraine.duckdb_extension`，
可用 `MORAINE_EXT` 指定）。扩展复制到工作目录下的 `extensions/`，不改动 `~/.duckdb`。

```bash
cd ~/work/slackerdb
mvn -q -o -pl dbserver -am package -DskipTests dependency:build-classpath -Dmdep.outputFile=/tmp/dbserver.deps
# classpath：本仓库模块用 target/classes（与 tools/cluster-poc/chaos/run-rounds.sh 的 classpath() 相同）
CP=$(bash -c 'cp=$PWD/dbserver/target/classes; IFS=: read -r -a parts < /tmp/dbserver.deps
  for e in "${parts[@]}"; do m=$(basename "$e" | sed -n "s/^slackerdb-\(.*\)-[0-9][0-9.]*\(-SNAPSHOT\)\{0,1\}\.jar\$/\1/p")
  if [ -n "$m" ] && [ -d "$PWD/$m/target/classes" ]; then cp=$cp:$PWD/$m/target/classes; else cp=$cp:$e; fi; done; echo "$cp"')
cd tools/cluster-poc/dbsyncer-failover
CP=$CP java -cp "$CP" DbsyncerFailover.java $(mktemp -d) 4
SOURCE=postgres CP=$CP java -cp "$CP" DbsyncerFailover.java $(mktemp -d) 6
APPEND_ONLY=true CP=$CP java -cp "$CP" DbsyncerFailover.java $(mktemp -d) 6
SOURCE=postgres APPEND_ONLY=true CP=$CP java -cp "$CP" DbsyncerFailover.java $(mktemp -d) 6
```

`APPEND_ONLY=true`：作业设 `appendOnly: true`。MySQL 的源表是自增主键加 `DECIMAL(12,2)`、`DATETIME(6)` 列；
PG 的 `t` 是 identity 主键加 `NUMERIC(12,2)`、`TIMESTAMP(6)`、`TIMESTAMPTZ(6)` 和偶尔超过 TOAST 阈值的 `big`，`n` 无主键。
源库只有 INSERT（单行、5 行、一个事务里两条）。没有主键核对后，换主时重放会直接变成重复行，所以结束时除了逐行比对、
没有重复主键，还在源库发一条 UPDATE，要求作业暂停（错误说明 appendOnly）、目标不变。
2026-12-20 在 MySQL 8.4.13 上 6 轮通过：12660 条语句、38310 行，0 重复。
同日在 PostgreSQL 18.7 上 6 轮通过：11791 条语句，`t` 26838 行（3818 行带 TOAST 的 big）、`n` 6063 行，0 重复。

节点日志在工作目录的 `a.log`/`b.log`（`[CLUSTER]`、`[DBSYNCER]` 行），进程输出在 `a.out`/`b.out`。
端口：PG 15431/15432，管理 15481/15482，moraine REST 18471/18472。

## moraine 缺陷复现（2026-12-16 发现）

两个纯 SQL 脚本，在 moraine 本地 catalog 上复现，DuckLake 自带的 DuckDB catalog（同一个 moraine 扩展里的
DuckLake，或 DuckLake v2.0.1/main）不复现。moraine `metadata_manager_commit.cpp` 与 upstream/main 相同，与 #668/#669 无关。

```bash
E=~/work/moraine/build/release/extension/moraine/moraine.duckdb_extension
D=$(mktemp -d)
~/work/moraine/build/release/duckdb -unsigned -c "LOAD '$E'; ATTACH 'ducklake:moraine:$D/lake' AS l (DATA_PATH '$D/d/');" \
  -f moraine-inline-rowid.sql
```

- `moraine-inline-rowid.sql`：一个事务里插入几行（内联）、删掉其中一行、再插入一批（数据文件）。剩下的内联行以事务内
  rowid（`1000000000000000001` 起）提交，表的 `next_row_id` 变成 `1000000000000000003`；DuckLake 自己的 catalog 是
  343/344 与 345。之后新行的 rowid 都从这里往后排，不同提交的行 rowid 重叠（10^18 起），按 rowid 定位的删除会删错行（静默丢行；
  dbsyncer 集群测试里丢的 id=270、id=257 就是这样）。
  原因：DuckLake 在事务删除自己的内联行时为内联数据生成 rowid（`MergeRowIds`，未分配的是事务内 rowid），
  提交时 `FormatInlinedDataInsert` 把事务内 rowid 换成表的新 rowid；moraine 的 `metadata_manager_commit.cpp`
  把 `inlined.row_ids` 原样作为保留的 rowid 传给 `moraine_commit_request_inline_insert`，没有换。
- `moraine-two-deletes-empty-file.sql`：一个事务里两条 DELETE 合起来删空一个已提交的数据文件，提交失败
  `not found: data file 1 of table 1`（一条 DELETE 删空则正常）。

上游：缺陷 1 是 morainedb/moraine#670（修复 PR #672），缺陷 2 是 #671（修复 PR #673）。

dbsyncer 的规避见 `docs/DBSYNCER-MYSQL-PLAN.md` 第 8.8 节：DuckLake 上按主键归并一批的净变化，每张表一条 DELETE
加最终行的 INSERT，不删本批插入的行。
