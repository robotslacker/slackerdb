# SlackerDB dbserver / dbdriver 性能改进报告（剩余问题）

分析对象：`dbserver`（DuckDB over PostgreSQL wire protocol 服务端）与 `dbdriver`（SlackerDB 版 PostgreSQL JDBC 驱动）。
本文所有结论均给出代码位置（`文件:行号`）作为依据与可落地的改造方案。

> **阅读说明**
> 本文是**持续更新的剩余问题清单**。已完成并验证的项（H1、H2、H8 以及 2 项协议正确性缺陷）已从正文移除，只在**附录 A** 保留一行结论与实测数据。
> 编号沿用首轮分析的 `H*/M*/L*/D*` 体系，便于与历史讨论、代码注释和 git 记录对照；**编号不连续即表示该项已完成**。

---

## 0. 剩余问题总览

按优先级排序（同等影响下，改动成本低的优先）。

| 编号 | 问题 | 位置 | 影响 | 成本 |
| --- | --- | --- | --- | --- |
| H10 | COPY 逐单元格 JNI `Appender.append`（1 亿次 JNI 量级）+ BINARY 每格 `byte[]` 分配 | `CopyDoneRequest.java:185-378`、`PostgresSQLUtil.java:254-304` | 高 | 高 |
| H6 | COPY 全量缓冲到内存，结束时再整体解析 CSV / 二进制 | `CopyDataRequest.java:40`、`CopyDoneRequest.java:137-143,256` | 高（内存 + 吞吐） | 高 |
| H3 | 响应编码存在 3~4 次整块内存拷贝 | `PostgresMessage.java:61-76,98-114`、`PostgresServer.java:410-415` | 高 | 中 |
| H7 | SQL 历史落库：逐条 `execute()` + 固定 1 秒轮询 + 与用户写事务共用同一 DuckDB 实例（**阻塞入队与线程存活性已在 H8 修复**） | `DBInstance.java:284,298,301,313`、`DBInstanceX.java:140,155,158,170` | 中高 | 低 |
| M2 | `getCurrentSessionId(ctx)` 在单次 Execute 中调用 28 次，每次都走 AttributeKey + CHM 查找 | `PostgresRequest.java:55-67`、`ExecuteRequest.java` 全文 | 中 | 低 |
| M9 | **每条简单查询都跑一遍 ANTLR** 判断是否 COPY，`SELECT 1` 也要付完整词法/语法/Visitor + 一次异常构造 | `QueryRequest.java:85`、`CopyVisitor.java:90-121`、`ParserErrorListener.java:15` | 中 | 低 |
| M3 | 每次 Bind 都调用 `getParameterMetaData()` | `BindRequest.java:186-188` | 中 | 低 |
| M1 | 每次编码都 `new byte[]`（`Utils.int32ToBytes` 等），DataRow 每行 O(列数) 个小数组 | `common/Utils.java:157,196,230`、`RowEncoder.java:156-205`、`DataRow.java:54-62` | 中 | 低 |
| M4 | 数据服务 API 每次请求都执行 `set search_path`、`Pattern.compile`、`new SimpleDateFormat` | `APIService.java:126,138,188,227,404` | 中 | 低 |
| M11 | API 历史的 before 过滤器把整个请求体（含上传文件）读进内存并写库 | `DBInstanceX.java:366,372` | 中 | 低 |
| M12 | `/viewLog` 逐字节 `seek+read` + 逐字节反转；`/logfile` 全量读日志 | `FileHandlerHelper.java:373-403`、`DBInstanceX.java:585` | 中 | 低 |
| M5 | `/status` 每次调用执行 `pragma_database_size()` 并重新加载 `version.properties` | `DBInstanceX.java:628,634,646,658` | 中 | 低 |
| M6 | MCP 每次 LLM 调用都 `HttpClient.newHttpClient()` | `McpServer.java:1897,1953,2018,2224` | 中 | 低 |
| M8 | 连接池容量与 `minimumIdle`/`max_connections` 语义不匹配，session 独占连接 | `StartupRequest.java:92`、`ServerConfiguration.java:80,87-88` | 中 | 中 |
| M13 | MCP：无意义 JSON 往返、`supplyAsync` 后立即 `get()` 无超时、每条消息重建 system prompt | `McpServer.java:218,1857` | 中低 | 低 |
| M7 | Netty `ALLOCATOR` 用 `option()` 而非 `childOption()`，声明的“禁用池化”从未生效（注释与行为不一致） | `PostgresServer.java:450` | 低 | 低 |
| L1 | 解码器每条消息分配 `byte[5]` + `ByteBuffer.wrap` + `byte[len]` | `PostgresServer.java:244-268` | 低 | 低 |
| L2 | `DBSession.parsedStatements` 无容量上限/无过期淘汰；`clearParsedStatement` 不关闭 `resultSet` | `DBSession.java:34,154-164` | 低（长连接会涨） | 低 |
| L3 | `Field.getFieldSize()` 每次 `name.getBytes(UTF_8)` | `Field.java:14-18`、`RowDescription.java:76` | 低 | 低 |
| L4 | `CopyDoneRequest` 重复 `writeAndFlush(ReadyForQuery)`，第二次发空包 | `CopyDoneRequest.java:426,429` | 低 | 低 |
| L5 | `QueryRequest`/`ExecuteRequest` 反复 `getSession(getCurrentSessionId(ctx))` 5~28 次/请求 | `QueryRequest.java`、`ExecuteRequest.java`（同 M2） | 低 | 低 |
| L6 | `LRUCache` 以整条 SQL 为 key，长 SQL 场景常驻 MB 级字符串 | `common/LRUCache.java:25` | 低 | 低 |
| L7 | COPY 选项只读 `FORMAT`，`DELIMITER/HEADER/NULL/QUOTE` 已解析但未透传 | `QueryRequest.java:135-142`、`CopyVisitor.java:82-88` | 低中（也是功能缺口） | 低 |
| L8 | `CopyDoneRequest` 错误分支提前 `return` 未关闭 `copyTableAppender` | `CopyDoneRequest.java:163-184` | 低 | 低 |
| L9 | `CopyInResponse` 每次分配小数组并把同一个 `(short)0` 写 N 次 | `CopyInResponse.java:37-41` | 低 | 低 |
| D1 | `dbdriver` 默认 `prepareThreshold=5` / `maxSendBufferSize=8192`，与服务端行为不匹配 | `PGProperty.java:418,504`、`PGStream.java:295` | 中 | 低 |
| D2 | `receiveTupleV3` 每个列值一次 `byte[]` 分配，整个结果集堆在 `List<Tuple>` | `PGStream.java:604-633`、`QueryExecutorImpl.java:2398-2403` | 中（高风险改动） | 高 |
| D3 | DuckDB 元数据方法每次调用都全量枚举 catalog（`duckdb_columns()` 等）且无缓存 | `PgDatabaseMetaData.java:1169-1217,1324-1348` | 中（BI/IDE 工具反复调） | 低 |

**尚未修复的正确性风险**（会干扰压测结论）见第 6 节。

---

## 1. 背景与关键事实

- `dbserver` 用 Netty 实现 PG v3 协议（`PostgresServer` + `PostgresServerHandler`），把 SQL 转成 JDBC 调用打到 `org.duckdb.DuckDBConnection`。
- 每个客户端连接在 `StartupRequest` 时从 `DBDataSourcePool` **取走一个物理连接并一直持有到会话结束**（`StartupRequest.java:92`、`DBSession.dbConnection`）。
- `dbserver` 的 `pom.xml:28` 依赖 `slackerdb-dbdriver`，但 Java 代码里没有引用它；`dbdriver` 是**分发出去的客户端驱动**（`dbserver/src/main/resources/web/README.html:897`）。两者需要分别按“服务端热路径”和“客户端热路径”优化。
- `dbdriver` 默认 `preferQueryMode=extended`（`PGProperty.java:474-480`）→ 客户端默认走 Parse/Bind/Describe/Execute/Sync。
- `max_workers` 默认 = CPU 核数（`ServerConfiguration.java:65`）同时用作 Netty worker 线程数（`DBInstance.java:971`）。
- **已完成改造后的现状**（影响后续判断）：
  - 结果集按 64KB 阈值批量刷出（H1），单行编码已改为列级预解析（H2）；20 万行取数从 3339ms/5378ms 降到 728ms。
  - 历史队列入队非阻塞、消费线程异常后可重连恢复、并在 `/status` 暴露 `droppedSqlHistory` / `droppedApiHistory` / `sqlHistoryThreadAlive` / `apiHistoryThreadAlive`（H8）。
  - SQL 改写规则改为编译后的不可变快照 + 字面量廉价预筛（H9），未命中路径从 107.8 µs 降到 14.7 µs/语句。注意这条路径只在**字面量各不相同的 SQL**（应用侧 DML、BI 工具的元数据查询）上才会走到；重复 SQL 命中 LRU 后成本可忽略。
  - 改写缓存换成 Caffeine（H4）：并发下不再突破容量上限（原实现在 8 线程下会从 1000 涨到 4768 条）。
  - 业务处理已迁到独立业务线程组（H5，新配置 `business_threads`），I/O 线程不再被 JDBC 占用；慢查询对其它连接的影响从"同 event loop 全灭"降到 0（见附录 A 的实测）。
  - **尚未对 728ms 的剩余耗时做过采样**，因此下面各高影响项的优先级是基于代码结构推断的，不是基于热点剖析。建议在动手前先用第 7 节的基准 + async-profiler 采样一次，确认剩余热点（预期候选为 COPY 路径 H6/H10 与响应编码拷贝 H3）。

---

## 2. 剩余高影响问题

### H10. COPY 逐单元格 JNI 调用是导入的主要 CPU 成本

**位置**：`CopyDoneRequest.java:185-253`（CSV）、`:263-378`（BINARY）；`sql/PostgresSQLUtil.java:254-304`（BINARY 先整体物化成 `List<Object[]>`）

每行 `duckDBAppender.beginRow()` / `endRow()`，每列一次 `append(...)` —— 每个单元格一次 JNI 跨界调用 + 类型转换。1000 万行 × 10 列 = **1 亿次 JNI**，这是当前 COPY 吞吐的绝对瓶颈。BINARY 分支还额外为每格 `new byte[colLength]`（`PostgresSQLUtil.java:295-297`）物化一遍。

**改进方案**：与 H6 的方案合并——把 COPY 数据分片落盘到 `temp_dir`（`DBInstance.java:845-847` 已配置给 DuckDB），结束时执行 `COPY <table> [(cols)] FROM '<tmpfile>' (FORMAT CSV|BINARY, ...)`，把解析与写入整体交给 DuckDB 原生的多线程向量化 reader，彻底绕开逐格 JNI。

若必须保留 Appender 路径，至少：
- BINARY 分支复用 CSV 分支已有的"列类型预解析为 `int[]`"做法（`CopyDoneRequest.java:150-161` 已做，但 `:278` 仍在最内层做字符串比较链）；
- `PostgresSQLUtil` 提供回调式解码（`decode(buf, cellConsumer)`），避免 `List<Object[]>` + 每格 `byte[]`；
- 顺带把 L7（只识别 `FORMAT`）一起修掉，落盘改造需要 `DELIMITER/HEADER/NULL/QUOTE` 这些选项。

**预期收益**：导入吞吐通常提升数倍，且随列数放大。**风险**：中高。DuckDB 原生 CSV 的引号/转义/NULL 语义与 commons-csv 有差异，必须用现有 COPY 测试回归；需要设计临时文件生命周期（会话 `abortSession`/连接断开时清理）。

---

### H6. COPY 全量缓冲 + 结束时整体解析

**位置**：`CopyDataRequest.java:34-45`（**只做 `copyLastRemained.write(copyData)`，不解析**）、`CopyDoneRequest.java:137-143`（CSV：`copyLastRemained.toString()` 后交给 commons-csv 全量解析）、`:256`（BINARY：`convertPGByteToRow(...)` 一次性物化全部 `List<Object[]>`）

**代价**：
- 内存：整个 COPY 载荷驻留堆内，CSV 路径还要再产生一份同样大小的 `String`；BINARY 路径再产生 `List<Object[]>` + 每单元格 `byte[]`。1GB 的导入会带来数 GB 堆压力与 GC。
- CPU：`CSVFormat.DEFAULT.parse(new StringReader(...))` 为每行生成 `CSVRecord`（含 `Map` 与解析器状态），`csvRecord.get(n)` 再逐格取 `String` 并 `parseShort/parseInt/...`。相对 DuckDB 原生 CSV reader（向量化、零拷贝）慢一个数量级。
- 尾部延迟：所有工作集中在最后一个 `CopyDone` 消息里完成，期间该会话完全没有响应，也更容易触发 `client_timeout`（默认 600 秒，`ServerConfiguration.java:67`）。

**改进方案**（按性价比排序）：
1. **流式追加**：`CopyDataRequest` 里维护"上次未完整的尾部"（已有 `copyLastRemained`），每次收到 `d` 消息就按行切分并把**完整行**立即 `Appender` 追加，只把最后一个不完整行留在缓冲里。缓冲量从"整个载荷"降到"一行"。
2. **CSV 用轻量解析**：不要 `toString()` + commons-csv 对象模型；直接对 `byte[]` 做 `,`/`\n`/`"` 扫描，或复用 commons-csv 的流式 `Lexer` 传 `InputStreamReader`。
3. **交给 DuckDB**：落盘后 `COPY tbl FROM 'file.csv' (FORMAT CSV, ...)`，把解析交给原生向量化 reader——这也是 README 宣称"COPY 性能与原生导入相当"的正解。BINARY 格式保留 Appender 路径。
4. **定期 `appender.flush()`**：目前只在 `CopyDoneRequest.java:405` 的 `close()` 里落地，配合方案 1 后应每 N 行 flush 一次，控制内存峰值。

**预期收益**：大批量导入内存从 O(载荷) 降到 O(一行)；吞吐显著提升；尾部延迟消除。**风险**：中高。需处理"一行被 TCP 分片切断""CSV 带换行的引号字段""BINARY 定长头/尾标记跨包"等边界，改造后必须回归 COPY 相关测试。

---

### H3. 响应编码的多重复制

**位置**：`PostgresMessage.java:61-76`（`writeAndFlush`）、`:98-114`（`write`）、`PostgresServer.java:410-415`（`RawMessageEncoder`）、`sql/RowEncoder.java:295-298`（值已是新分配 `byte[]`）

一条 DataRow 从内存到 socket 要经历：

1. `RowEncoder` 为每个单元格分配 `byte[]`（`RowEncoder.java:156-205`）；
2. 写进 `ByteArrayOutputStream out`（默认 32 字节，大结果集时会经历多次 2 倍扩容 + 整块拷贝）；
3. `out.toByteArray()` —— **第 1 次整块拷贝**（`PostgresMessage.java:66,103`）；
4. `ByteBuffer.wrap(data)`（无拷贝）；
5. `RawMessageEncoder.encode` → `out.writeBytes(msg)` —— **第 2 次整块拷贝**到 Netty `ByteBuf`。

**改进方案**（两条可选，建议组合）：
- **立即可做**：`ctx.write(Unpooled.wrappedBuffer(data))` 并把 `RawMessageEncoder` 从 pipeline 移除（`ByteBuf` 由 Netty 直接写出，无需编码器）。省掉第 5 步，且不再额外分配出站 `ByteBuf`。
- **中期**：让 `PostgresMessage` 暴露 `void encode(ByteBuf buf)` 重载，响应直接编码进 Netty 的 `ByteBuf`（`buf.writeByte('D'); buf.writeInt(len); ...`），彻底去掉 BAOS 与 `Utils.int32ToBytes` 的小数组分配（与 M1 合并）。`RowEncoder` 增加"写入 `ByteBuf`"的重载即可跳过 `Column.columnValue` 中转。

**预期收益**：每字节减少 1~2 次内存拷贝，GC 压力明显下降；与 M1 一起做可把每行的临时对象降到接近 0。**风险**：低。注意 `ByteBuf` 由 Netty 负责 `release`。

---

---

### H7（剩余部分）. SQL 历史落库的批量与实例隔离

> `offer` 阻塞、消费线程异常退出、线程 daemon 化与优雅停止、可观测性**已在 H8 修复**。以下是该项剩余的部分。

**位置**：`DBInstance.java:284,298`（逐条 `historyInsertStmt.execute()` / `historyUpdateStmt.execute()`）、`:301`（每 1000 行 commit）、`:313`（固定 1 秒 `sleep`）；`DBInstanceX.java:140,155,158,170`（API 历史同样结构）

**剩余代价**：
1. drain 循环对每条被审计语句执行 **2 次独立 `execute()`**（INSERT 一次 + UPDATE 一次），而不是 `addBatch()/executeBatch()`；小事务场景下数据库侧写入量接近翻倍。
2. 消费端固定 `sleep(1s)`：历史落库延迟 ≥1s，且每秒一次空唤醒（H8 已保证这不影响业务线程，但仍不理想）。
3. 历史写入与用户写入落在**同一个 DuckDB 实例**（`memory` catalog）上，DuckDB 写事务串行化，审计开启时与用户事务存在争用/冲突风险（需实测冲突率）。

**改进方案**：
- `addBatch()/executeBatch()` 按 500~1000 条刷；把 INSERT+UPDATE 合并为单条 upsert，或对只读语句不做 UPDATE 回写。
- 消费端改为 `BlockingQueue.poll(timeout)` / `take()`，去掉固定 sleep。
- 历史库建议放到独立的 DuckDB 文件实例，避免与用户写事务竞争。

**预期收益**：开启审计时数据库侧写入量约减半，延迟从秒级降到毫秒级。**风险**：中。改成 upsert 会改变 `SQL_HISTORY` 的行数语义（当前 INSERT+UPDATE 两阶段依赖后端 ID），需同步改查询方。

---

## 3. 中等影响问题

### M2. `getCurrentSessionId(ctx)` 高频调用

`PostgresRequest.java:55-67` 每次都要 `AttributeKey.valueOf("SessionId")` + `hasAttr` + `attr().get()`，随后 `DBInstance.getSession(sessionId)` 再走一次 `ConcurrentHashMap`。**`ExecuteRequest` 单次请求出现 28 处**（`:66-69,108,109,119,143-144,152,155,172-173,192,202,258-259,277,293,346,370-378,450-452`），`QueryRequest`/`BindRequest`/`CopyDataRequest` 同样模式。

**改进**：在 `PostgresServerHandler.channelRegistered` 时把 `DBSession` 对象本身存进 channel attribute（`AttributeKey<DBSession>`），业务代码直接取对象；或把已解析的 `DBSession` 作为参数在调用链中传递。改动机械但覆盖面广，适合做一次批量化重构。

### M9. 每条简单查询都跑一遍 ANTLR（只为判断是不是 COPY）

**位置**：`QueryRequest.java:85` → `sql/antlr/CopyVisitor.java:90-121`、`sql/antlr/ParserErrorListener.java:15`

`QueryRequest.process` **无条件**调用 `CopyVisitor.parseCopyStatement(sql)`。每次都会新建 `CharStreams.fromString` + `CopyStatementLexer` + `CommonTokenStream` + `CopyStatementParser` + `ParserErrorListener` + `CopyVisitor` + `JSONObject`。非 COPY 语句在第一个 token 处触发错误监听器**抛 RuntimeException**（`ParserErrorListener.java:15`），再被 catch 成 `errorCode=-1`。也就是说，一条 `SELECT 1` 的固定成本里包含一次异常构造（填充栈回溯）+ 一整套 ANTLR 对象；且结果无任何缓存。

**改进**：先用廉价前缀判定（复用 `SqlCommentStripper` 的扫描逻辑跳过前导注释/空白后判断首 token 是否为 `COPY`），非 COPY 直接返回，完全绕开 ANTLR；COPY 语句本身再用 LRU 按 SQL 文本缓存解析结果。

```java
// before
JSONObject parseObject = CopyVisitor.parseCopyStatement(sql);   // QueryRequest.java:85
// after
JSONObject parseObject = looksLikeCopy(sql)
        ? CopyParseCache.parse(sql)                             // 带 LRU 的 ANTLR 解析
        : CopyVisitor.NOT_COPY;
```

**预期收益**：简单查询（探活、心跳、大量 ad-hoc 小查询）的固定开销明显下降。**风险**：低（注意保留"前导注释 + COPY"的兼容）。

### M3. 每次 Bind 都取参数元数据

`BindRequest.java:186-188`：`preparedStatement.getParameterMetaData().getParameterCount() != 0` 在**每次 Bind** 都会执行。对反复执行的同一条预编译语句（例如 1 万次 INSERT），这是 1 万次元数据调用。

**改进**：在 `ParseRequest` 把参数个数（以及 `parameterDataTypeIds`）算好存进 `ParsedStatement`，Bind 时直接读字段。`ParsedStatement.java:11` 已预留 `parameterDataTypeIds`，再加一个 `parameterCount` 即可。

### M1. 小数组分配 — `Utils.int32ToBytes` 系列

`common/.../Utils.java:157`（`int32ToBytes`）、`:196`（`int16ToBytes`）、`:230`（`int64ToBytes`，内部还有循环）每调用一次分配一个 `byte[]`。改造后这些分配集中在 `RowEncoder.java:156-205`（每行每列至少 1 次）与 `DataRow.java:54-62`（每行每列 1 次长度头）。

**改进**：与 H3 的"直接写 `ByteBuf`"合并解决——`buf.writeInt(...)`/`buf.writeShort(...)` 零分配。过渡期可增加 `int32ToBytes(int value, byte[] dst, int off)` 重载。

### M4. 数据服务 API 的每请求固定开销

`APIService.java`：
- `Pattern.compile("\\$\\{([^}]+)}")`（`:138`）应在类里预编译为 `static final Pattern`（`:307` 已有类似写法可参考）。
- `new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")`（`:126`、`:227`）每次响应新建；改用共享 `DateTimeFormatter`（同 H2 的做法）。
- 每次请求都执行 `set search_path = ...`（`:186-190`）：每个 API 调用多一次语句执行。建议在连接池创建连接时设置（或在 `releaseConnection` 时重置），或按连接记录当前 search_path 以避免重复设置。
- 结果集用 `rs.getObject()` 逐格物化（`:204-210`）后再整体 `ctx.json(...)` 序列化，大结果集是双重内存。建议流式写出（Javalin 支持 `ctx.result(InputStream)`）或设置返回行数上限。
- `weigher` 用 `estimateSize(value)`（`:404`）在每次缓存写入时做全量估算，建议改为按行列数估算。

### M11. API 历史的 before 过滤器把整个请求体读进内存

**位置**：`DBInstanceX.java:366`（`ctx.body()`）、`:372`（入队）

开启 `data_service_history` 后，**每个**管理端口请求（包括 `/upload` 文件上传）都会把完整 body 物化成 String 写进 `API_HISTORY`。大文件上传时内存放大，并把等量内容写进 DuckDB。

**改进**：只记录 method/path/header 与 body 长度或哈希；`multipart/*` 或 `Content-Length > N`（如 64KB）的请求跳过 body 记录；`RequestBody` 截断到固定上限（如 4KB）。顺带确认过滤器读取 body 不影响 `/upload` 路由取 multipart 流（存在功能风险，需实测）。

### M12. 管理端文件服务的单字节 I/O

**位置**：`FileHandlerHelper.java:373-403`（`readLastNLines`：`raf.seek(pointer); raf.read()` **逐字节**倒读（`:387`），再逐字节反转）、`DBInstanceX.java:585`（`/logfile` 用 `Files.readString` 全量读日志）

`lines=10000` 且行较长时是数十万到数百万次单字节 `read` 调用，完全受系统调用支配；`/logfile` 是 O(文件大小) 堆占用。

**改进**：按 64KB 块倒读、块内扫描 `\n`（保留现有 `\r`/UTF-8 处理）；反转改为块级处理；`/logfile` 改用 `ctx.result(InputStream)` 流式输出或设大小上限。

### M5. `/status` 管理端点

**位置**：`DBInstanceX.java:628`（`getStatusJson`）、`:634`（`backendSysConnection.duplicate()`）、`:646`（`pragma_database_size()`）、`:658`（从 classpath 读 `version.properties`）

每次请求都重复上述三项。`pragma_database_size()` 会统计数据库/内存/WAL 大小，不是廉价查询；Web 控制台轮询该端点时开销明显。

**改进**：`version.properties` 启动时读一次缓存；`pragma_database_size()` 结果按 1~5 秒 TTL 缓存（Caffeine 已在依赖里）；与数据库无关的部分无需每次查库。**注意**：H8 新增的 `droppedSqlHistory` 等字段是内存计数，不增加开销。

### M6. MCP 每次调用新建 `HttpClient`

`McpServer.java:1897,1953,2018,2224`：`HttpClient.newHttpClient()`。JDK `HttpClient` 每次创建都会启动 selector 线程与连接池，是重量级对象。

**改进**：改为 `static final HttpClient`（`HttpClient` 是线程安全的），或按 baseUrl 复用；并补上 `connectTimeout`/请求超时。

### M8. 连接池与会话生命周期

- 每个客户端会话独占一个物理连接直到断开（`StartupRequest.java:92` + `DBSession.closeSession/abortSession`），因此**并发上限 = `max_connections`（默认 256）**，而不是连接池意义上的"用后即还"。长连接客户端（连接池化的应用）会把物理连接占满，此时新会话只能在 `getConnection()` 里阻塞等待（`DBDataSourcePool.java:398-418`，默认 30s 超时）。这个语义需要在文档里写清楚，或改为"按语句借还"。
- `minimumIdle` 默认 3、`maximumIdle` 默认 10（`ServerConfiguration.java:87-88`），而 `maximumPoolSize` = 256。监控线程每 30 秒把空闲连接裁到 10（`DBDataSourcePool.java:72-89`）。在"大量短连接"场景下，连接创建被限制在 10 个空闲 + 逐个新建，可能成为建连抖动来源。建议把 `maximumIdle` 上调到与预期并发峰值同量级。
- `releaseConnection` 每次都会 `isReusable()` → `conn.isClosed()`（`DBDataSourcePool.java:504,219-229`），并对 `connectionMetaDataMap`/两个 `LinkedHashSet` 做 3 次哈希操作；路径正确，可考虑用 `Connection` 包装对象内联元数据减少一次 map 查找。

### M13. MCP 层的其余固定开销

**位置**：`McpServer.java:218`（`JSON.parseObject(argumentsNode.toJSONString(), new TypeReference<>(){})` —— 对一个本来就是 Map 的对象先序列化再反序列化）、`:1857`（**每条聊天消息**都全量 `JSON.toJSONString(generateServiceDefinitionsJsonArray(), PrettyFormat)` 重建 system prompt）

**改进**：直接取 `params.getJSONObject("arguments")` 或 `toJavaObject(Map.class)`；system prompt 缓存并在服务增删时失效。注：当前注册的 MCP tool 都是 dummy handler（`McpServer.java:384,555`），不访问数据库，因此这不是数据库热路径。

### M7. Netty `ALLOCATOR` 配置写在 `option()` 上

`PostgresServer.java:450`：

```java
.option(ChannelOption.ALLOCATOR, UnpooledByteBufAllocator.DEFAULT)   // 只作用于监听 socket
.childOption(ChannelOption.SO_RCVBUF, 262144)
```

`ServerBootstrap.option()` 设置的是**父（监听）channel** 的选项，accept 出来的连接由 `childOption` 决定。所以注释里"禁用堆外内存的池化以求获得更高的内存使用率"**从未生效**：本项目使用 Netty 4.1.132（`pom.xml:49`），子连接实际仍在用默认的 `PooledByteBufAllocator`。

**改进**：想生效就写 `.childOption(ChannelOption.ALLOCATOR, ...)`；但更建议**保持池化并显式声明**。无论选哪种，都应把注释与代码对齐，避免后来者误以为池化已关闭。

---

## 4. 低影响问题（可顺手清理）

- **L1** `PostgresServer.java:244-268`：解码每条消息都 `new byte[5]`、`ByteBuffer.wrap`、`new byte[messageLen-4]`。可改用 `in.readByte()`/`in.readInt()` 直接读头；相对每行的开销可忽略，属顺手可改。
- **L2** `DBSession.java:34,154-164`：`parsedStatements` 是普通 `HashMap`，长期存活的客户端不断 `Parse` 新 SQL 会导致会话内存无上限增长；`clearParsedStatement` 只关闭 `preparedStatement`，**不关闭 `resultSet`**。建议加上限 + LRU 淘汰，并补上 `resultSet.close()`。
- **L3** `Field.java:14-18`：`getFieldSize()` 每次都 `name.getBytes(UTF_8)`；可在 `Field` 里缓存 `nameBytes`，`RowDescription.java:76` 又 `getBytes` 了一次，可复用。
- **L4** `CopyDoneRequest.java:426,429`：`ReadyForQuery.process()` 只调用一次，却 `writeAndFlush` 了两次；`out` 已被第一次调用内的 `out.reset()`（`PostgresMessage.java:76`）清空，第二次实际发送一个空 `ByteBuffer`。删掉 `:429` 即可（CSV 错误路径 `:174-181` 同样模式）。
- **L5** `QueryRequest`/`ExecuteRequest` 反复 `dbInstance.getSession(getCurrentSessionId(ctx))`（同 M2），提取局部变量即可；`CopyDoneRequest.java:134` 已经这么做，值得统一。
- **L6** `common/LRUCache.java:25`：以整条 SQL 为 key 常驻 1000 条，长 SQL 场景是 MB 级常驻字符串；建议同时限制 key/value 长度。
- **L7** `QueryRequest.java:135-142`：只读取 `FORMAT` 选项，忽略了 `DELIMITER/HEADER/NULL/QUOTE/ENCODING`——而 `CopyVisitor.java:82-88` 已经把它们解析进 JSON 却没透传。这既是功能缺口，也限制了 H6/H10 的落盘改造（改造时应一并透传）。
- **L8** `CopyDoneRequest.java:163-184`：CSV 列数不匹配时提前 `return`，未关闭 `copyTableAppender`（会话里仍持有），下一次 COPY 会覆盖。属资源管理小问题（与第 6 节第 3 条同类）。
- **L9** `CopyInResponse.java:37-41`：每次分配小数组并把同一个 `(short)0` 写 N 次；量级极小（每 COPY 一次）。

---

## 5. dbdriver（客户端驱动）

**定位说明**：`dbdriver` 是 pgjdbc 42.x 的改写版（包名替换 + DuckDB 专用元数据实现），`dbserver` 的 Java 代码并不引用它，它是**分发给客户端**的驱动。本节关注"客户端侧如何更高效地使用服务端"，其中 D1 是默认参数与服务端行为不匹配造成的、最容易被忽视也最容易回收的收益。

### D1. 默认参数与 SlackerDB 服务端行为不匹配（首选，零代码风险）

| 参数 | 当前默认 | 位置 | 问题与建议 |
| --- | --- | --- | --- |
| `prepareThreshold` | `5` | `PGProperty.java:504-507` | 同一条 SQL 前 4 次执行使用 unnamed statement，每次都要重新 Parse；而服务端 `ParseRequest.process` 每次 Parse 都会 `conn.prepareStatement(sql)`（`ParseRequest.java:183`）+ `SQLReplacer.replaceSQL`（`:155`）。建议文档推荐 `prepareThreshold=1`，让服务端从第一次执行就命中命名 PreparedStatement 复用路径。 |
| `maxSendBufferSize` | `8192` | `PGProperty.java:418-421` | `PGStream.changeSocket` 取 `Math.min(maxSendBufferSize, Math.max(8192, socket.getSendBufferSize()))`（`PGStream.java:295`），因而**发送缓冲恒为 8KB**。`COPY IN` / `setBytes` 大对象场景下小包写次数偏多，建议默认提到 `65536`。 |
| `defaultRowFetchSize` / `adaptiveFetch` | `0` / `false` | `PGProperty.java:36-57` | 不设 fetchSize 时，`QueryExecutorImpl` 会把整个结果集累积进 `ArrayList<Tuple>`（`QueryExecutorImpl.java:2398-2403`）直到 `CommandComplete`，内存不受控。建议文档明确"大结果集用 `setFetchSize(n)` + `setAutoCommit(false)` 走游标模式"（游标判定见 `PgStatement.java:454-458`），并给出 `maxResultBuffer` / `adaptiveFetch*` 的推荐组合。 |
| `preferQueryMode` | `extended` | `PGProperty.java:474-480` | 默认走 Parse/Bind/Describe/Execute/Sync。H1 已修复服务端逐行 flush，此项不再是主要问题，但压测时需知道默认组合。 |

另注：服务端**不读取 Bind 消息里的结果列格式码**（`BindRequest.decode` 只解析到参数为止，`formatCode` 由 `RowEncoder.java:112` 的 `binaryAllowed && isBinaryType(...)` 自行决定）。因此客户端设 `binaryTransfer=false` 仍可能收到二进制结果。不是性能问题，但会造成排查困惑，建议服务端尊重客户端请求的 result format codes，或在文档中写明。

### D2. `receiveTupleV3` 每列值一次 `byte[]` 分配 + 结果集整体驻留堆

**位置**：`PGStream.java:604-633`（`answer[i] = new byte[size]` 逐列分配）、`QueryExecutorImpl.java:2384-2404`（累积进 `tuples` 列表）、`PgResultSet.java:2688-2697`（`getRawValue` 逐列取用）

100 万行 × 10 列 = 1000 万个 `byte[]` + 100 万个 `byte[][]` + `ArrayList` 反复扩容。

**改进方案**（收益明确但改动面大，建议独立立项）：
- 让 `receiveTupleV3` 返回"指向 `VisibleBufferedInputStream` 内部缓冲的 (offset, len) 视图"，把"每值一次分配"降为"每行一次分配"。涉及 `Tuple`/`Field`/`PgResultSet` 全部取值路径，风险高。
- 低风险替代：对定长基础类型（int2/int4/int8/float4/float8/bool/date/timestamp）在协议层直接解码为 Java 值，跳过 `byte[]` 与后续 `Encoding.decode`。
- **前置判断**：先用第 7 节的基准确认服务端侧修完 H3 之后，客户端是否仍然是瓶颈——很可能服务端继续优化后瓶颈才转移到这里。

### D3. DuckDB 专用元数据查询（dbdriver 新增部分，被工具反复调用）

**位置**：`PgDatabaseMetaData.java:1169-1217`（`getTables`：`duckdb_tables() UNION ALL duckdb_views()`）、`:1324-1348`（`getColumns`：`duckdb_columns()`）、`:1474`（`duckdb_indexes()`）、`:1641`（`duckdb_functions()`）

这些是 DuckDB 的 catalog 表函数，**每次调用都重新枚举整个 catalog**（含所有 attached database）。BI/IDE 工具（DBeaver、DataGrip、各类 ORM 启动时）会密集调用 `getTables`/`getColumns`，每次都是"重新枚举 + 一次 Parse/Bind/Describe/Execute 往返"。

**改进**：
- 驱动侧对同一 `DatabaseMetaData` 实例的相同参数做记忆化（按 `(catalog, schemaPattern, tableNamePattern, types)` 建 key，短 TTL 或按 catalog 版本失效）。上游 pgjdbc 不缓存，但 SlackerDB 的 catalog 表函数比 PG 系统表昂贵得多。
- `getColumns` 的 `WHERE TRUE` + 动态拼接（`:1325-1329`）可在 append 阶段就把 catalog/schema 条件下推。
- `getSchemas`（`:1224`）走 `information_schema.schemata`，可换成 `duckdb_schemas()` 保持风格一致（性能差异不大）。

### D4. 取值路径无解码缓存

`PgResultSet.getString/getTimestamp/...` 每次调用都从 `thisRow` 取 `byte[]` 并重新解码（`PgResultSet.java:2688-2697` + 各 getter 内的 `encoding.decode(value)`）；`TimestampUtils` 对每个时间戳值做字符串解析。上游即如此，但应用侧应：一次取值存入局部变量、优先用与列类型匹配的 getter（`getInt` 而不是 `getString` 再 `parseInt`）。建议写进使用文档/示例。

### D5. 建连成本

`ConnectionFactoryImpl.java:915-935` 在建连阶段依次执行 `BEGIN` → `SET extra_float_digits` →（可选）`SET application_name` → `COMMIT`，`:974` 再执行 `show transaction_read_only`；服务端 `StartupRequest.java:92-100` 还会 `getConnection` + 3 条语句。即一次建连约 5~6 个往返。

**改进**：合并服务端的三条语句为一次（或把 `current_database` 用连接参数传递）；文档明确推荐使用连接池——优先第三方池（工程已在用 HikariCP，`dbserver/pom.xml:69`），驱动自带的 `PGPoolingDataSource`（`PGPoolingDataSource.java:36-58`）按其自身注释定位也只是"便利实现"。收益只在"高频重连"场景体现。

---

## 6. 尚未修复的正确性风险

> 原清单的第 1（`TIME` 长度不一致）与第 2（未识别类型每单元格一条 WARN）项**已在 H2 中修复**；原第 2 条"`SQLReplacer` 的并发 `LinkedHashMap`"**已在 H4 中修复**。见附录 A。

1. **`PostgresServerHandler.channelRead` 异常只记日志不回包**（`PostgresServerHandler.java:91-93`）：客户端会一直等待，表现为连接"假死"。应在捕获后回 `ErrorResponse` + `ReadyForQuery`（或在协议不可恢复时先回错误再关闭），并复用 `CopyDoneRequest.java:381-397` 已写好的处理思路。
2. **`CopyDoneRequest` 错误分支提前 `return` 时未关闭 `copyTableAppender`**（`:183`、`:372`）：会话内 Appender 泄漏，下一次 COPY 会覆盖它。
3. **COPY CSV 路径用平台默认字符集解码**：`CopyDoneRequest.java:140` 的 `session.copyLastRemained.toString()` 使用 `ByteArrayOutputStream.toString()`，即平台默认字符集。客户端发来的是 UTF-8（`client_encoding=UTF8`，见 `StartupRequest.java:155`），在非 UTF-8 默认字符集的平台上（如部分 Windows 中文环境 GBK）会把非 ASCII 数据解坏。应显式 `new String(bytes, StandardCharsets.UTF_8)`。

---

## 7. 验收与基准测试建议

**已建立**（H1/H2/H9 期间使用，可复用为回归基线）：

1. **大结果集取数**：单表 20 万行，`SELECT id, name` 与 `SELECT id, name, ts` 两种形状，JDBC 扩展协议一次 Execute 取回全部行，取 3 次最优。当前基线：**728 ms / 274,725 行秒**（两种形状相同）。
2. **协议正确性**：全类型 × 全 NULL 双协议（extended / simple query）校验（`RowEncoderTest`）。
3. **SQL 改写未命中路径**：3000 条字面量各不相同、约 280 字符的 pg_catalog 查询，5 轮预热后取 5 轮最优。当前基线：**14.7 µs/语句**（H9 之前为 107.8 µs）。注意这类微基准必须做充分预热 + 取多轮最优，否则读数会被 JIT 扰动放大 3~7 倍。
4. **改写行为等价性**：金标准文件 `dbserver/src/test/resources/sqlreplacer-golden.txt`（153 条输入/输出），见附录 A。

**待建立**（对应剩余高影响项）：

5. **COPY 导入**：`COPY FROM STDIN` 导入 1 亿行（CSV 与 BINARY 各一），记录服务端峰值堆、耗时、GC 次数 —— 用于 H6/H10。
6. **高并发点查**：200 并发 × 简单主键查询，观察 P50/P99 与 `max_workers` 的关系 —— 用于 H5（EventLoop 阻塞）。
7. **审计开启对比**：`sqlHistory=ON` 与 `OFF` 下的同负载写入吞吐 —— 用于 H7；同时通过 `/status` 的 `droppedSqlHistory` / `sqlHistoryThreadAlive` 观察是否丢记录。
8. **元数据密集**：连续调用 `getTables`/`getColumns` —— 用于 D3。
9. 指标口径：服务端 CPU/线程栈采样（async-profiler 或 JFR）、`write()` 系统调用次数（`strace -c -e write` / Windows ETW）、GC 次数与停顿。

---

## 8. 建议实施顺序

**第 1 批 · 低风险，先修正确性再谈性能（一个迭代内可完成并回归）**

1. ~~**H4**：改写缓存换 Caffeine~~ **✅ 已完成**（正确性修复，无性能收益，见附录 A）。
2. ~~**H9**：`SQLReplacer.load()` 幂等 + 规则快照 + 廉价预筛~~ **✅ 已完成**（含 M10，见附录 A）。
3. **M9 / M3 / M2 / M1**：ANTLR 前缀判定、Bind 参数个数缓存、session 查找收敛、小数组（与 H3 一起做更彻底）。
4. **H7**：历史落库 `addBatch()` + 去掉固定 1 秒轮询。
5. **M4 / M5 / M6 / M11 / M12 / M13**：API/MCP/管理端点的固定开销与 I/O 方式。

**第 2 批 · 结构性改动（需设计 + 压测对比）**

6. **H3**：响应直接写 Netty `ByteBuf`（含 M1），去掉 BAOS/`toByteArray`/编码器三重拷贝。
7. ~~**H5**：业务处理迁到 `DefaultEventExecutorGroup`~~ **✅ 已完成**（见附录 A）。
8. **D1 / D3**：客户端默认参数模板与驱动侧元数据记忆化。
9. **M8 / M7 / L1~L9**：连接池语义、清理类改动。

**第 3 批 · 独立立项（收益大但风险与工作量也大）**

10. **H6 + H10**：COPY 分片落盘 + DuckDB 原生 `COPY FROM`，一次性解决内存、重复拷贝、逐格 JNI 三个问题；顺带透传 L7 的 COPY 选项。
11. **D2**：客户端 `Tuple` 零拷贝/边收边转（先确认服务端优化后客户端是否已成为瓶颈）。

每批完成后重跑第 7 节基准并记录对比；第 1 批的改动几乎都是局部等价改写，建议单独成一个 PR 便于回归定位。

---

## 附录 A：已完成项（不再展开）

| 编号 | 内容 | 关键证据 |
| --- | --- | --- |
| H1 | 结果集按 64KB 阈值批量刷出，替代扩展协议的逐行 `writeAndFlush` | 2 列形状 3339 ms → 728 ms（4.6×） |
| H2 | 行编码改为列级预解析 codec（`sql/RowEncoder.java`）+ `switch(int)` + 共享 `DateTimeFormatter` + `wasNull()` + `Column` 复用；`RowDescription` 与数据行共用同一份元数据 | 3 列（含 TIMESTAMP）形状 5378 ms → 728 ms（7.4×）；"多加一个时间戳列的增量"从 +2039 ms 降到 0 ms |
| H8 | 历史队列非阻塞入队（丢弃 + 计数）、消费线程异常隔离/自动重连、daemon + 优雅停止、`/status` 暴露 4 个可观测字段 | 改造前：一次写库失败即线程死亡、后端恢复后历史永不恢复，且收尾挂住；改造后自动恢复 |
| H9 | 新增 `sql/ReplacerRule.java` 把规则编译成不可变快照：规则级常量（`toFind/toReplace` 的规范化、正则预编译、小写字面量）全部移到 `load()` 阶段；`sampleReplace` 规则改为先做 `contains` 廉价预筛，命中才走正则。`load()` 改为幂等 + `synchronized`，迭代改用不可变快照 | 未命中路径 **107.8 µs → 14.7 µs（7.4×）**，单核约 9.3k → 68.2k 语句/秒 |
| H4 | `SQLReplacer` 的改写缓存由 `common` 里的 `LRUCache` 换成 Caffeine（容量常量化 10 000）；`load()` 末尾 `invalidateAll()` 使规则变更后旧结果失效；**删除** `common/.../utils/LRUCache.java`（替换后即成死代码） | **正确性缺陷，非性能问题**：并发下容量上限失效——单线程 5000 键 → 1000 条，8 线程并发 → **4768 条**（无界增长）。并发查表 36 ns/op → 6 ns/op，但绝对值可忽略 |
| H5 | 业务处理迁到 `DefaultEventExecutorGroup`（新配置 `business_threads`，默认 `-1` = 跟随 `max_connections`；`0` = 关闭回到旧行为）；TCP/UDS 两处 pipeline 统一挂载；关闭顺序改为最后关业务组；顺带删掉了会重命名共享线程的 `setName("Session-"+id)` | 2 个 I/O 线程 + 16 连接下跑一条 ~2.5s 重查询：**被拖累的连接数 7 → 0，探针最大延迟 2878 ms → 6 ms**（`BusinessExecutorTest` 正负对照）。**注意边界**：同一连接内串行是 PG 会话语义要求，无法也不应消除；共享同一业务线程的连接仍会排队，被拖累数 ≈ `连接数/业务线程数 − 1` |
| H5-前置 | 跨会话访问加固：`parsedStatements` 换并发容器、跨线程可读字段加 `volatile`、统一 `cancelRunningStatements()` / `killSession()` | 顺带修掉两个现存缺陷：KILL SESSION 遗留"僵尸会话"（连接已归还池、会话仍在册）；`CancelRequest` 跨线程遍历普通 `HashMap`。新增 `SessionConcurrencyTest`（3 用例），并用探针验证该用例对 `HashMap` 是敏感的 |
| M10 | `replaceSQL` 不再对每个 item 重复剥离注释（`splitSQLWithSemicolon` 已剥离过） | 并入 H9 |
| 正确性 1 | `TIME` 秒为 0 时 `LocalTime.toString()` 只输出 `HH:mm`，旧实现固定声明 8 字节 → DataRow 长度与实际内容不符 | 实测还原旧行为时**客户端连接直接挂住**（只能用强杀 JVM 结束） |
| 正确性 2 | 未识别类型的 WARN 由"每单元格一条"改为"每列一条" | 告警移入 `RowEncoder` 构造阶段 |

### H9 的等价性验证方式（值得复用）

改写规则直接决定发给 DuckDB 的语句，行为漂移等于"悄悄发错 SQL"，因此改造前后用**金标准**钉死：

1. 先写一个语料生成器（语料从规则表自动派生：每条规则各造 3 条触发样本，另加 41 条手写的真实语句、大小写变体、多语句/注释/带分号字面量、空语句），用**改造前**的实现跑出 153 条 `输入 → 输出` 并保存为 `dbserver/src/test/resources/sqlreplacer-golden.txt`；
2. 改造后由 `SqlReplacerGoldenTest` 逐条断言完全一致（153/153 通过，其中 107 条确实发生了改写，说明规则被真实覆盖）；
3. 另加 `loadIsIdempotent` 用例锁死 `load()` 幂等——该用例在改造前会失败（实测 68 → 102 条规则，正好翻倍 34 条），改造后通过。

### 关于 H9 的一处前提更正

首轮分析里把"规则翻倍"归因于**加密数据库部署**（`attachDatabase` 在"客户端下发密钥"时被二次调用）。实际上本项目**不涉及加密库部署**：`instanceSuspendForSecretKey` 只在 `dataEncrypt=true` 时才会置位，常规部署下 `attachDatabase()` 只在启动时调用一次（`DBInstance.java:966`，且早于协议端口开始监听），所以规则翻倍与"迭代时并发修改"在当前支持范围内都**不可达**，属于潜在缺陷而非现网问题。H9 实测到的 7.4× 收益与加密无关，全部来自**未命中路径上的重复计算**（21 条字面量规则无条件跑正则、13 条 regex 规则每次重新规范化 `toFind/toReplace`）。

回归覆盖：`BusinessExecutorTest`、`SessionConcurrencyTest`、`SqlReplacerCacheTest`、`SqlReplacerGoldenTest`、`RowEncoderTest`、`HistoryQueueTest`、`Sanity01Test`、`Sanity02Test`、`Sanity03Test`、`InstanceXBasicServiceTest` 共 **68 个测试**，当前全部通过。

### 新增的、需要单独立项的问题

**DuckDB 自身的并行度默认值偏低**（H5 实测中顺带发现）：`threads` 默认是 `max(1, memoryLimitGB / 10)`
（`ServerConfiguration.java:208`，其中 `memoryLimitGB = 总内存 × 0.8`），实测机器上只有 **2** ——
一台 16 核 / 32GB 的机器，DuckDB 只用 2 个线程执行查询。

H5 的实测暴露了它的影响：长查询运行期间，位于**其它 event loop**（不受 head-of-line blocking 影响）的 8 个
`SELECT 1` 从 0.95 ms 涨到 3~14 ms，约一个数量级——说明并发查询之间在 DuckDB 内部就已经互相影响。

这条 H5 改善不了，但可能比 H5 更影响整体吞吐。建议用同一套混合负载基准对比 `threads = 2` 与 `threads = CPU 核数`。
详见 [`docs/h5-offload-plan.md`](h5-offload-plan.md) §5.4。
