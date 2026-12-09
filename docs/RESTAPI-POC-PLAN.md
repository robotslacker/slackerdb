# REST API 集群 PoC：方案与验证清单

分支：`poc-restapi`，从 `poc/cluster`（c6f44d55）拉出。当前的主备转发模式照常合入 master，在生产中磨合；本分支验证通过后，再用它整体替换主备转发模式。

## 1. 目标

主备转发模式只解决了高可用：客户端连到 StandBy 时，整条连接被转发到主节点，计算和数据读写都落在主节点。

本 PoC 的目标是让每个节点都在本机执行 SQL、直接读写 S3 上的 Parquet，只把元数据请求交给一个元数据服务：

```
            S3：SlateDB（catalog）  +  Parquet 数据文件
                 ▲                         ▲   ▲
                 │ 元数据（唯一写入者）      │   │ 数据读写（各节点直连）
         ┌───────┴─────────┐               │   │
         │ 节点 1（主）      │───────────────┘   │
         │ moraine 读写挂载  │                    │
         │ + REST 服务       │◀── 元数据请求 ──┐   │
         └─────────────────┘                 │   │
                                     ┌───────┴───┴──────┐
                                     │ 节点 2..N          │
                                     │ ducklake:rest 挂载 │
                                     │ SQL 在本机执行      │
                                     └──────────────────┘
```

- 主节点：以读写方式挂载 `ducklake:moraine:s3://...`，同时用 DuckLake 自带的 `ducklake_rest_serve` 对外提供这个 catalog。主节点自己的会话直接走 moraine，不经过 REST。
- 其他节点：`ATTACH 'ducklake:rest:http://<主节点>/<catalog>'`。SQL 规划、执行和 Parquet 读写都在本机；事务开始时取快照、查询时取表结构和文件列表、提交时交给主节点。
- 元数据服务只能有一个实例在工作（SlateDB 只允许一个写入者），继续用现有的租约选主决定由谁提供服务。
- 所有节点都可写，不再需要 StandBy 转发，也不需要 `57P03`。

## 2. 已确认的前提

2026-12-09 在本机 SILO 上确认：

- moraine 构建时会把打过补丁的 DuckLake 一起编进 moraine 扩展。所用 DuckLake 由 `patches/ducklake/source-pins` 锁定（DuckDB v2.0.1 对应 DuckLake `32721f5`，即合入 REST API 的那次提交），`LOAD moraine` 时一并注册。不需要另外 fork 或编译 DuckLake，只需跟踪 moraine。
- `ducklake_rest_serve` 不自己存数据，只调用所挂载 catalog 的 metadata manager。挂的是 moraine，就由 `MoraineMetadataManager` 写进 S3 上的 SlateDB。
- 验证方法：服务进程以纯内存 DuckDB 运行，启动目录为空。两个客户端经 REST 并发各插入 100 万行。停掉服务后，另起新进程以 moraine 只读方式直接挂载 S3，读到两边各 1,000,000 行，S3 上有 2 个 Parquet 文件，本地目录为空。
- `ducklake_rest_serve` 是 DuckLake 的参考实现，基于 httplib，单进程运行，生产可用性需要本 PoC 验证（见第 3 节 F）。

## 3. 验证清单

### A. 功能覆盖（经 REST 挂载的节点）

1. DDL：建删 schema、表、视图、macro，各类 `ALTER`。
2. DML：`INSERT`、`UPDATE`、`DELETE`、`MERGE`、`COPY FROM/TO`、`INSERT ... SELECT`。
3. 小批量写入走内联数据（`insert_rows`），大批量写入由本节点上传 Parquet（`insert_files`），两条路径都要验证。
4. 时间旅行（`AT (VERSION => ...)`）、`snapshots()`、`table_changes`、`ducklake_*` 系列函数、`set_option`。
5. dbserver 自己的元数据视图（`information_schema`、`pg_catalog`）、预处理语句、临时表、游标。
6. 服务端没有实现的接口（不在 `/v1/config` 的 `endpoints` 列表里）报错是否清楚，SQLSTATE 是否合理。
7. 数据路径映射（`DATA_PATH`），以及各节点自己的 S3 凭据。

### B. 并发与一致性

8. 多节点并发写不同的表，以及并发写同一张表。
9. 多节点并发 `UPDATE`/`DELETE` 同一张表：服务端检测到冲突后是自动重试还是返回 409，客户端最终拿到的 SQLSTATE（应为 40001）。
10. 一个节点做 DDL 的同时，另一个节点在查询这张表：catalog 缓存（`cached_metadata_version`）能否正确失效。
11. 跨节点可见性：节点 A 提交后，节点 B 立刻开始的新事务能否读到。预期是能读到，因为每个事务开始时都会取最新快照。

### C. 长事务

12. 在非主节点上跑超过 15 分钟、超过 1 小时的查询，确认没有只读挂载那种 15 分钟限制。
13. 扫描分页过期（`select` 返回 404 后客户端重新规划）的行为。
14. 快照过期（`MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN`）和旧文件清理（`MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN`）与长查询的关系。

### D. 换主（重点）

15. 非主节点如何切换到新主的 REST 地址。备选做法：
    - (a) 每个节点在本机起一个小的 HTTP 转发，固定挂载 `ducklake:rest:http://127.0.0.1:<端口>`，由转发按租约里的地址发往当前的主。挂载地址不变，不用重新挂载。
    - (b) 换主后在节点上 `DETACH` 再 `ATTACH` 新地址，需要处理正在使用这个库的会话。

    选定其一，并确认已有会话是否需要断开。
16. 换主时正在提交的事务：结果未知，按 `40003` 返回，不自动重试。
17. 换主时正在执行的查询：报错后客户端重试能否成功。
18. 隔离（fencing）：旧主被暂停（SIGSTOP）后恢复，它的 REST 服务必须拒绝提交（moraine 隔离，`25006`），并立即停止服务。
19. 网络分区：非主节点连不上主节点，而主节点本身还活着。
20. 复用 `poc/m4` 的混沌测试（kill、SIGSTOP、网络黑洞、S3 延迟），判定标准：已确认的提交一条不丢，不出现错写。
21. 换主耗时：和主备转发模式对比。

### E. 性能

22. 每个事务多出的 HTTP 往返：小查询延迟，和直连 moraine 对比。
23. 文件很多的表：扫描规划的耗时（`files_per_page`）。
24. 查询吞吐随节点数的变化：1、2、3 个节点，和主备转发模式对比。这是本 PoC 的核心指标，要能看到负载确实分到了各节点。
25. 提交吞吐：所有提交都经过一个 REST 服务，测上限和主节点 CPU 占用。

### F. 参考实现的健壮性

26. 并发请求处理（httplib 线程池）、超时、大响应。
27. 长时间运行：内存、句柄、连接数是否稳定增长。
28. 服务异常退出后，dbserver 能否发现并处理（重启服务，或放弃主角色）。
29. 结论：能否直接用于生产；不能的话，评估基于 moraine 的 Rust 库自己写服务端（存储仍是 SlateDB，REST 协议不变）。

### G. 维护

30. 数据维护（`MAINTENANCE_*`、compaction）只在主节点执行。
31. 非主节点已上传、但还没提交的 Parquet，不能被当成孤儿文件删掉。moraine 的补丁 0013 在删除前做授权，需要实测并发场景。

### H. 运维与安全

32. REST 服务的监听地址、端口、token 鉴权；token 怎么下发到各节点。
33. 取消请求：查询在本机执行，取消请求应在本机直接生效。
34. dbproxy：各节点都可读写，直接轮询即可，不再依赖 `57P03` 判断主备。
35. 各节点 DuckDB JDBC 和 moraine 扩展的版本必须一致：版本不一致时能否发现并拒绝挂载。
36. 平台：Mac、Windows x64、Linux AArch64。

### I. 迁移

37. 主备转发模式下写入的 catalog，换成本模式后直接可用，回退也直接可用。两种模式用的是同一份 SlateDB 数据。

## 4. 已知限制

- **DuckLake 分支（branching）功能暂不支持。** 它在 DuckLake 主干上，晚于 moraine 锁定的 `32721f5`，中间相差 737 个提交。截至 2026-12-09，moraine 上游仍锁定 `32721f5`，也没有分支相关的开发。分支功能还改了元数据结构和 REST 协议，所以 moraine 不能只更新锁定的版本，还要在自己的 catalog 里实现分支语义。在 moraine 支持之前，本模式和主备转发模式都用不了分支。
- REST 协议在 DuckLake 正式发布前还可能变动。所有节点用同一个扩展文件，只影响升级，升级时所有节点要一起升。

## 5. 实现与进展

### 5.1 实现（第一版）

- 配置：`cluster.mode=rest` 开启本模式，默认仍是 `forward`。`cluster.rest_address`（host:port）是本节点当主节点时 REST 服务的地址，每个节点各自配置，主节点把它写进租约（`rest_address` 字段），其他节点从租约读取。最初打算所有节点共用一个端口，但同一台机器上起多个节点时端口会冲突，所以改为各节点自己配。token 只从环境变量 `SLACKERDB_CLUSTER_REST_TOKEN` 读取，可不设。
- 主节点：挂载 moraine 后，在同一端口上用 `ducklake_rest_serve` 提供实例库和系统库（前缀即 catalog 名）。停机或降级时先 `ducklake_rest_stop`。
- 其他节点：每个节点在本机 `127.0.0.1` 起一个 TCP 中转（`RestRelay`），把连接原样转到租约里主节点的 REST 地址；看到新任期就断开连向旧主的连接。实例库和系统库固定挂载为 `ducklake:rest:http://127.0.0.1:<中转端口>/<catalog>`。即第 3 节第 15 项选了做法 (a)。
- 加入流程：非主节点启动后先照旧开 StandBy 转发监听；每秒检查一次，看到续约正常的主节点、且它的 REST 端口连得上，才关闭转发监听、启动本机实例（`MemberInstanceFactory`）。启动失败就回到转发监听，下一秒再试。赢得任期时先关闭本机实例，再按原流程以读写方式挂载 moraine。
- 租约格式：新增可选字段 `rest_address`；forward 模式不写它，旧格式照常读取。

### 5.2 已验证（2026-12-09，Mac，本地 SILO，3 个节点）

| 项 | 结果 |
|---|---|
| 换服务进程后客户端是否要重新挂载 | 不需要。DuckDB CLI 实测：REST 服务进程被杀、在同一地址起新进程后，原挂载继续可读可写 |
| 启动 | 主节点挂载并提供 REST 约 0.8 秒；另两个节点经 REST 挂载约 0.7 秒 |
| A 基本读写 | 三个节点都能建表、插入（小批量内联、10 万行写 Parquet）、查询，互相立即可见 |
| B8 并发插入 | 三个节点各 100 次插入同一张表，无错误，行数与去重数都正确 |
| B9 并发 UPDATE 冲突 | 冲突返回的是 `25000`，已改为 `40001`（`poc/cluster` 7d3a29f2，转发模式同样受益） |
| D 强杀主节点 | 约 4.9 秒后另一节点接任，挂载 103 毫秒（进程里 DuckDB 已经加载）。第三个节点不重新挂载，换主后立即可读可写。被杀的节点重启后自动以成员身份加入新主 |
| A1–A5 功能（成员节点上执行，其他节点核对） | schema、表、视图、macro、改名、CTAS、`COPY TO`/`read_csv`、事务回滚、`information_schema`、`ducklake_snapshots()` 正常。内联行之后加列、带默认值加列、改类型、结构体加字段，随后 `UPDATE`/`DELETE`，修复 moraine#616 后正常（见 5.3） |
| D16–D20 混沌（`poc/m4` ChaosRunner，`CLUSTER_MODE=rest`） | 10 类场景各 2 次，另 4 类各 3 次，共 32 次：零写错。已确认的提交 9007 次无丢失、无幻影、无撕裂；计数器客户端在三个节点上并发 `UPDATE c SET v = v + 1`，最终值落在 [成功次数, 成功 + 未知] 内（2396 ≤ 2404 ≤ 2445）。`primary-partition` 同时切断成员到主节点的 REST，不换主，写入在 0.2 秒内恢复 |
| D21 换主耗时 | 写入恢复 p50：crash 5.5 秒、主节点 S3 黑洞 6.0 秒、SIGSTOP 9.0 秒（最长 15 秒）、S3 中断 30 秒时 31 秒。与转发模式同一量级：换主由租约决定，与 REST 无关 |
| C12 长事务 | 成员上一个只读事务保持 17 分钟（超过 moraine 15 分钟的 `READ_WINDOW`），主节点每 2 分钟一次维护，另一节点期间提交 1984 次：事务内始终看到同一快照，提交后再读看到新数据。1 小时与缩短快照保留期的组合尚未测 |
| E22 小查询延迟 | 成员上 `select 1` 与转发模式相同；读一张小表 p50 618 µs，转发模式经 StandBy 320 µs（多一次 REST 往返取快照）；单行自动提交插入两者都约 12 毫秒 |
| G30 维护只在主节点 | 成员上 `ducklake_delete_orphaned_files`、`ducklake_expire_snapshots` 被 DuckLake 的 REST 客户端拒绝（`0A000`，提示到服务端执行）；`ducklake_merge_adjacent_files`、`ducklake_flush_inlined_data` 是普通提交，成员上可执行。成员不启动定时维护 |
| G31 孤儿文件 | 两个成员 180 秒内上传 18618 批 Parquet（每批 2 万行），同时主节点每 0.3 秒一轮：删孤儿文件（`cleanup_all`，不留时间余量）、清旧文件、合并、过期快照，共 116 轮、涉及 37170 个文件。没有一批失败，两个成员全表扫描一致，没有文件被误删 |
| H32 token | 主节点不带 token 访问 REST 返回 401。token 不对的节点加入失败、留在转发模式，日志写明 "Missing or invalid token"，重试间隔 1、2、4 … 秒、最长 60 秒（47cd387b）；改对后重启即加入 |
| H33 取消 | 成员上的长查询 2 秒后取消立即生效（在本机执行），连接仍可用。SQLSTATE 是 `XX000`，PG 应为 `57014`：master 上已有修复提交，待确认后推送 |
| I37 迁移 | 同一个 catalog：REST 模式写入 → 改成转发模式启动，读写正常 → 再改回 REST 模式，读写正常 |
| F28 REST 服务停了 | 在主节点上执行一句 `ducklake_rest_stop`，所有成员取不到元数据，主节点照常续约，集群只剩主节点可用，且不会自行恢复。已修复（1de83948）：主节点每秒探测自己的 REST 监听端口，连不上就地重启服务（实测 0.4 秒恢复），重启失败或连续 3 次连不上就让出任期。探测本机监听端口而不是租约地址，`primary-partition` 混沌场景下不会误判 |
| E24 负载分担 | 3 个节点同时跑 60 秒聚合查询（2000 万行）。REST 模式三个节点 CPU 各 134/129/129 秒；转发模式 388/0/0 秒，全部落在主节点。总吞吐两者都约 30.7 qps，因为三个节点在同一台 Mac 上，CPU 总量不变；吞吐随节点数增长需在多台机器上测 |

### 5.3 发现的问题

- **moraine 并发 UPDATE 丢更新（严重，与本模式无关）。** 同一进程两个连接并发执行 `UPDATE t SET v = v + 1`，成功提交 71 次、生成 71 个快照，最终值却是 47。
  - 不经过 dbserver、直接用 DuckDB JDBC 加 moraine 也能复现，所以主备转发模式同样有这个问题。
  - 只在内联数据上出现：关闭内联（`DATA_INLINING_ROW_LIMIT 0`）后结果正确；DuckLake 原生的本地文件 catalog 也正确。
  - 两个事务交错提交（A、B 都先 UPDATE 再先后 COMMIT）能正确报冲突；两个连接串行交替更新也正确。只在真正并发提交时出现，疑似同一进程里并发提交合并写入时，漏掉了彼此之间的冲突检查。
  - 根因：同一批合并提交里，后面的请求只和已落地的提交做冲突检查，没有和同批次前面的请求检查。已报上游 morainedb/moraine#614，修复 PR #615；fork 的 `poc-slackerdb` 已带上（327a177）。
- **REST 成员读不了「内联行 + 之后改过表结构」的表（只影响本模式）。** DuckLake 的 REST 服务把旧结构版本的内联行在投影里演进（`CAST(NULL AS T)`、默认值、嵌套 CAST、`struct_extract`、lambda），moraine 只认列和 CAST(列)，报 `invalid inline column`。改类型后整张表都读不了。把内联数据刷成 Parquet 后恢复。修复：PR morainedb/moraine#616，读出基础列后在独立连接上对这些行求值表达式；`poc-slackerdb` 已带上（bcabd0a）。
- **成员连不上主节点 REST 时的 SQLSTATE。** 起初新连接报 `3D000`（库不存在），多主机客户端不会换节点。已改为：取快照等读请求失败回 `57P03`，提交请求发出后连接断开回 `40003`（2f4ea783）。
- **`CALL` 返回行时 pgjdbc 报错（与本模式无关，master 就有）。** `DescribeHandler.NON_ROW_STATEMENTS` 把 `CALL` 当成不返回结果集，`CALL pragma_version()` 这类语句经扩展协议执行时，pgjdbc 报 "Received resultset tuples, but no field structure"。已在 master 修复（b31c0611），本分支已带上。
- **集群因存储过载换主后，节点间恢复时间不一。** 孤儿文件测试第一次运行时，本机同时在跑整套 mvn 测试，SILO 响应变慢，租约请求超时 1 秒，主节点让出任期，约 2 秒后另一节点接任。换主本身符合设计；之后一个成员持续报错到测试结束（约 20 秒），没能确认是不是恢复慢，待复现。
- **扩展版本不一致（H35）未测。** 本机只有一份扩展。建议主节点把扩展的版本和提交号写进租约，成员版本不一致时拒绝加入，而不是在 REST 协议层面出错。

## 6. 完成标准

第 3 节全部通过，且第 24 项能看到查询吞吐随节点数增长，就用本模式替换主备转发模式：同时更新手册第 17 章和测试说明，删除 StandBy 转发代码。
