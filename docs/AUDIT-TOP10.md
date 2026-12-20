# 代码审计：Top-10 问题清单（SlackerDB 0.2.3，基于 `28074b0a`）

审计日期：2026-12-05　审计环境：macOS 27.0 / Apple Silicon (arm64) / Temurin JDK 21.0.13 / Maven 3.9.16

**范围与约束**

* 重点审计数据面的核心路径：`dbserver`（协议处理、会话、连接池、审计队列）、`dbproxy`（转发）、`common`。
  `dbdriver` 是 pgjdbc 的派生，本轮不在审计范围内。
* **安全不在范围内**：认证、鉴权、TLS 由上游应用负责，相关问题不计入。
* **本轮不做重大重构**：修复只限于局部改动（不换框架、不调整模块边界、不改对外 API）。
* 排序依据：影响面 × 触发概率。每条都有代码证据；标"已复现"的有自动化用例，修复前失败、修复后通过。

## 总览

| # | 问题 | 模块 | 严重度 | 本轮修复 |
|---|------|------|--------|----------|
| 1 | 结果集下发没有背压，慢客户端可撑爆堆外内存 | dbserver | 高 | ✅ 已复现 + 修复 |
| 2 | 客户端断开后代理不关闭上游，后端会话/事务/连接悬挂 600 秒 | dbproxy | 高 | ✅ 已复现 + 修复 |
| 3 | 代理双向转发没有背压，大结果集全部堆在代理内存 | dbproxy | 高 | ✅ 已复现 + 修复 |
| 4 | 空闲超时会误杀长查询（dbserver 查完即断并回滚；dbproxy 查询中途断开） | dbserver / dbproxy | 高 | ✅ 已复现 + 修复 |
| 5 | 审计记录会在写库失败、停机时丢失，且审计表在纯内存库里、重启即清空 | dbserver / common | 高 | ✅ 已修复（含存放位置，按决定随 data 存放） |
| 6 | 会话清理不是异常安全的，任一步出错都会泄漏连接池连接 | dbserver | 中 | ✅ 修复（无专门用例） |
| 7 | macOS 平台缺口：UDS 不可用、Intel Mac 缺原生库，且测试统计里看不出来 | dbserver / 发行 | 中 | ✅ 已决定：文档改为"UDS 仅支持 Linux" |
| 8 | `e.getMessage().contains(...)` 在 message 为 null 时抛 NPE，掩盖真实错误 | dbserver | 中 | ✅ 修复 |
| 9 | 代理会话号类型混用（Long 当 int 强转）、共享线程被改名、TRACE 下 ByteBuf 泄漏 | dbproxy | 低 | ✅ 修复 |
| 10 | `activeSessions` 实际统计的是"正在处理的请求数"，监控口径错误 | dbserver | 低 | ⏸ 已决定：暂不改动 |

---

## 1. 结果集下发没有背压，慢客户端可撑爆堆外内存

* **位置**：`dbserver/.../message/request/QueryRequest.java:499, 774`、`ExecuteRequest.java:413, 496`、
  `sql/CopyProtocolHandler.java:547, 557, 607, 619, 663`；根因在 `message/PostgresMessage.java:89-112`。
* **证据**：结果集循环每累计 64KB 调一次 `ctx.flush()`，全仓没有任何 `isWritable()` / `WRITE_BUFFER_WATER_MARK`。
  `flush()` 只是把数据交给 Netty 出站队列，客户端读得慢时数据全部堆在 `ChannelOutboundBuffer`（堆外内存）。
  `PostgresMessage` 的注释写着"避免整个结果集堆在出站缓冲区"，实际做不到。
  **复现**：客户端发出 `select repeat('x',1000) from range(300000)` 后停止读取，1.5 秒内服务端缓冲了 **296 MB**。
* **影响面**：一个慢的或卡住的客户端（BI 工具、网络抖动、`psql` 分页器停在半截）执行一次大查询，就可能让整个
  dbserver 进程 OOM，同实例的所有会话一起受影响。
* **修法**：新增 `PostgresMessage.flushWithBackpressure(ctx, maxWait)`：flush 之后如果连接不可写，就在业务线程上
  等出站缓冲排空（I/O 线程上只 flush、不等待）；连接断开或停读超过 `client_timeout` 时抛出异常并断开连接。
  监听器加上 `WRITE_BUFFER_WATER_MARK(256KB, 1MB)`（TCP 与 UDS）。9 个阈值刷出点统一改为调用这个方法。
* **本轮修不修**：修。
* **理由**：影响最大，改动集中在一个辅助方法加 9 个调用点，业务线程模型本来就允许阻塞。
  回归用例：`ConnectionRobustnessTest#slowClientDoesNotBufferWholeResultSet`（修复后峰值小于 64MB）。

## 2. 客户端断开后代理不关闭上游连接

* **位置**：`dbproxy/.../server/PostgresProxyServerHandler.java:395-411`（`channelInactive`）、`415-430`（`exceptionCaught`）、
  `306-308`（建连回调）。
* **证据**：入向连接的 `channelInactive` / `exceptionCaught` 只关闭入向连接，`outboundChannel` 没有任何地方关闭。
  另外，如果客户端在上游建连完成前就断开，回调仍会把 Startup 发给后端，留下一条没人使用的上游连接。
  **复现**：经代理连上后端，不发 Terminate 直接断开，后端会话一直存在（用例在 5 秒处失败，`expected 0 but was 1`）。
* **影响面**：后端会话要等 `client_timeout`（默认 600 秒）才回收。在此期间它占着 DuckDB 连接池里的连接，
  未提交事务一直持有锁，**被强杀客户端的长查询还会继续跑完**（dbserver 的"断连即取消"机制因为连接没断而不生效）。
  经代理的短连接业务很容易把后端连接池耗尽。
* **修法**：在 `channelInactive` / `exceptionCaught` 里关闭 `outboundChannel`；建连回调发现入向连接已断开时，
  直接关闭新建的上游连接。
* **本轮修不修**：修。
* **理由**：只改几行，语义明确（代理的会话就是一对连接）。回归用例：`ProxyConnectionRobustnessTest#clientDisconnectReleasesBackendSession`。

## 3. 代理双向转发没有背压

* **位置**：`PostgresProxyServerHandler.java:627`（后端到客户端，`OutboundHandler.channelRead`）、`379, 385`（客户端到后端）。
* **证据**：两个方向都直接 `writeAndFlush(msg)`，没有 `setAutoRead` 或 `channelWritabilityChanged` 处理。
  这是 Netty 代理的典型缺陷：后端读得快、客户端写得慢时，代理会把整个结果集读进内存。
  **复现**：经代理、客户端停止读取，1.5 秒内（代理与服务端合计）缓冲了 **548 MB**。
* **影响面**：dbproxy 是多个后端的共同入口。一个慢客户端就能让代理 OOM，所有别名的流量一起中断。
* **修法**：采用 Netty 标准的代理背压模式。一侧不可写时关闭另一侧的 `autoRead`，在 `channelWritabilityChanged` 中恢复。
  两个方向都做（客户端到后端的方向对应大批量 COPY IN）。两条链路共用同一个 EventLoop，不需要额外同步。
* **本轮修不修**：修。
* **理由**：标准写法，改动局部。回归用例：`ProxyConnectionRobustnessTest#slowClientDoesNotMakeProxyBufferWholeResultSet`。

## 4. 空闲超时误杀长查询

* **位置**：`dbserver/.../server/PostgresServerHandler.java:237-259`、`PostgresServer.java:684, 748`；
  `dbproxy/.../server/PostgresProxyServerHandler.java:435-457`、`PostgresProxyServer.java:385`。
* **证据**：
  * `IdleStateHandler(client_timeout ×3)` 只看 socket 读写。长查询执行期间两个方向都没有字节，到 `client_timeout` 就会触发空闲事件。
  * dbserver 的业务 handler 跑在业务线程上，空闲事件会**排在长查询后面**，查询一结束就被处理：
    先 `abortSession()`（回滚事务、归还连接），再断开连接。客户端拿到结果后连接立刻失效，事务块里的工作全部丢失。
  * dbserver 的 `userEventTriggered` 不论收到什么事件都会先 `abortSession()`，即使不是空闲事件也一样，
    这时会话已被注销，连接却还开着。
  * dbproxy 的空闲事件在 EventLoop 上即时处理，会在**查询中途**断开客户端，而后端查询继续跑（叠加第 2 条）。
  * **复现**：`client_timeout=2` 秒，执行一条约 3 秒以上的查询。dbserver 直连时，下一条 `select 1` 读到 EOF；
    经代理时，查询本身就读到 EOF。
* **影响面**：DuckDB 的典型负载就是分析型长查询，超过 10 分钟（默认值）的查询都会受影响。
* **修法**：
  * dbserver：只处理 `IdleStateEvent`，其他事件原样传递。会话记录最近活动时间（请求开始和结束时更新）。
    收到空闲事件时，如果距最近活动不到超时的一半，就认定是被长查询压住的陈旧事件，忽略它。
    否则只 `close()`，回滚和归还连接统一由 `channelInactive` 完成。
  * dbproxy：上游已连接时空闲判定交给后端（后端知道有没有查询在执行）；后端超时断开时，已有逻辑会把客户端一起关掉。
* **本轮修不修**：修。
* **理由**：不改超时配置的含义，只消除误判。普通空闲连接仍按原超时断开（`idleConnectionIsStillClosed` 用例覆盖）。
  回归用例：`ConnectionRobustnessTest#queryLongerThanClientTimeoutKeepsConnection`、
  `ProxyConnectionRobustnessTest#proxyIdleTimeoutDoesNotCutLongQuery`。

## 5. 审计记录会丢失（决定：审计记录不能丢，高优先）

* **位置**：`common/.../utils/BoundedQueue.java:40-70`；`dbserver/.../server/DBInstance.java:300-434`（消费线程）、
  `1789-1820`（`stop()`）、`1549-1596`（审计表建在 `memory` 库）。
* **证据**（共四处，前三处会在进程运行期间丢记录）：
  1. **写库失败时整批丢弃**：消费端每 1000 条提交一次。`execute` 失败后执行 `rollback`，已取出队列的本批记录
     （最多 999 条，加上出错的那一条）随之丢失。**复现**：用 CHECK 约束让探针语句的审计写入失败约 8 秒，
     恢复后原代码丢了 **137 条**。
  2. **停机时丢弃**：`stop()` 先中断消费线程，再停协议服务。消费线程退出时队列里还没写的记录直接丢失；
     如果会话仍在运行、队列又已写满，生产者会永久阻塞在 `offer` 上。
  3. **吞吐浪费**：消费端每次排空后固定 `sleep(1s)`，突发流量下生产者至少被多卡一秒。
  4. **跨重启丢失**：`SYSAUX.SQL_HISTORY` 建在 DuckDB 的 `memory` 库里（实例数据文件另行 `ATTACH`），
     **进程一重启（包括崩溃）审计记录就全部清空**。
  另外，`DBInstance` 的两处注释写的是"队列满后生产者丢数据"，与实际的"满则阻塞"相反。
* **影响面**：审计不完整，而且丢失没有任何告警。
* **修法与处理**：
  * 已修（1）：消费端维护 `pending` 批次，提交成功才清空；失败时保留整批，重连后按原顺序重放
    （INSERT 在回滚后重放是安全的，UPDATE 按 ID 覆盖、天然幂等）。
  * 已修（2）：`stop()` 改为先停协议服务（管理服务本来就先停），再请求消费线程"写完剩余记录后退出"，最多等 30 秒。
    超时后强制停止，未落库的记录逐条以 `[SQLHistory][UNPERSISTED]` 写入 ERROR 日志，作为最后一道兜底，可事后补录。
  * 已修（3）：改为阻塞式 `poll(200ms)` 加 `drainTo`，有数据立刻处理。
  * 修正了两处错误注释。
  * **保留**"队列满则阻塞"：这是"不能丢"的必然代价。后端持续写不进去时业务会被拖慢，由背压告警日志和
    `/status` 的 `usage.sqlHistoryThreadAlive` 暴露出来。
  * 已修（4），按决定"随 data 放在实例库里，不单独建库"：`SQL_HISTORY`、`API_HISTORY` 都建在
    `"<data>".sysaux` 下（`DBInstance#sysauxSchema()`），所有语句写明库名。磁盘实例写进 `<data>.db`，重启后仍在，
    ID 接着库里的最大值编号；纯内存实例写进那个内存实例库；只读实例两个功能都不启用（配置为 ON 时告警）。
    API_HISTORY 原来没写库名，同样落在 `memory` 里，一并修正。
  * 两类审计的消费线程合并为 `AuditHistoryWriter`：API_HISTORY 原来也有"写失败整批丢弃、停机直接中断"的问题，
    现在与 SQL_HISTORY 同样保留重放、停机先写完。另外修了 `Cached` 为 null 时拆箱 NPE 让整批失败的问题。
  * DuckLake 兼容：DuckLake 不支持 `PRIMARY KEY` 和生成列（已实测：`Not implemented Error`），照搬原 DDL 会让
    DuckLake 实例开启审计时启动失败。处理方式：`Elapsed` 改为普通列、写入时按原来的 `DATEDIFF('SECOND', StartTime, EndTime)`
    计算（所有模式统一）；主键只在非 DuckLake 模式下声明，ID 由服务端单调分配，不会重复。
    以前两张表每次启动都重建、从未落盘，所以改表结构不涉及迁移。
    注意：DuckLake 下每条审计都会执行一次 UPDATE（补结束时间），会产生较多小文件，已按每 1000 条一个事务合并提交；
    数据量大时需要定期做 DuckLake 的文件合并。
  * 审计表现在会随实例持续增长，目前没有保留期或清理机制。
* **验证**：`HistoryQueueTest#historyThreadSurvivesBackendFailureAndRecovers` 的契约从"故障期间的记录全部丢失"
  改为"故障期间产生的每一条都要在恢复后落库"，并把故障注入点改到 `execute` 阶段
  （原来的注入方式是把表结构改坏，`prepare` 阶段就失败，记录根本没出队，测不出丢失）。原代码失败（丢 137 条），新代码通过。
  新增 `AuditHistoryPlacementTest`：磁盘实例重启两次后直接打开 `.db` 文件核对两轮的 SQL/API 审计都在且 ID 不重复
  （同时覆盖了停机排空和 `Elapsed` 计算）；纯内存实例的表在实例库而不在 `memory`；只读实例不建表、照常启动；
  DuckLake 实例能建表、能写，停机后重新挂载数据湖核对记录完整。

## 6. 会话清理不是异常安全的

* **位置**：`dbserver/.../server/DBSession.java:495-546`（`closeSession`）、`548-596`（`abortSession`）。
* **证据**：两个方法按顺序关闭游标、语句、结果集、Appender，回滚，最后才 `releaseConnection`。
  中间任一步抛出 `SQLException`（例如 COPY 中途出错后 `copyTableAppender.close()` 刷出坏数据失败，或回滚报出真实错误），
  都会**跳过归还连接**。而 `DBInstance.abortSession` 在调用之前已经把会话从 `dbSessions` 摘除，
  这条连接就永远留在连接池的 used 集合里。两个方法有大约 50 行几乎相同的代码。
* **影响面**：每发生一次就少一条池化连接，累积到上限后新会话要等 30 秒获取超时。这类问题很难排查。
* **修法**：两个方法合并为 `releaseSessionResources()`：每一步单独兜住异常，**在 finally 中归还连接**，
  第一个异常在最后抛出（其余挂在 suppressed 上）。回滚失败也照样归还，连接池归还时会再回滚一次，仍失败就退役该连接。
* **本轮修不修**：修。
* **理由**：行为不变（仍然一律回滚，仍然向上抛异常），只补上异常路径，同时去掉重复代码。
  没有专门的故障注入用例（要让 DuckDB Appender 稳定地在 close 时失败比较困难），由现有的会话、COPY、事务相关用例做回归。

## 7. macOS 平台缺口（决定：UDS 仅支持 Linux，macOS 支持日后再议）

* **位置**：`dbserver/.../server/PostgresServer.java:717`（UDS 只走 epoll）；DuckDB JDBC 只带 `macos_arm64` 原生库；
  `dbserver/src/test/.../UdsTest.java:58`。
* **证据**：在 macOS 上 `Epoll.isAvailable()` 为 false，`--socket` 被忽略，只打印一条告警，但手册写的是"Linux and macOS"。
  `UdsTest` 在 `@BeforeAll` 里用 assumption 跳过，surefire 报告记为 "Tests run: 0"，不计入 Skipped。
  Intel Mac 加载 DuckDB 时直接失败（详见 `docs/MACOS-VERIFICATION.md` §0.1）。
* **处理**：按决定修改文档：`docs/en/04-jdbc.adoc`、`docs/zh_cn/04-JDBC与客户端.adoc`、`02-configuration.adoc`、`--socket` 帮助文本，以及
  `docs/MACOS-VERIFICATION.md` 都改为"UDS 仅支持 Linux；macOS/Windows 忽略并告警"。代码行为不变。
* **遗留**：Intel Mac 原生库问题仍需在发布说明中写明。

## 8. `e.getMessage().contains(...)` 的 NPE

* **位置**：`DBSession.java:537, 586`；`QueryRequest.java:464, 747`；`ExecuteRequest.java:458, 676`。
* **证据**：`SQLException#getMessage()` 可能返回 null（取消、驱动内部错误等情况）。这时判断"是不是没有活动事务"
  本身会抛 NPE，原来的 SQLException 被替换成一个看不出原因的空指针。同一段字符串匹配分散在 6 个地方，而连接池里早就有
  一个 null 安全的版本（`DBDataSourcePool.isNoActiveTransaction`）。
* **影响面**：错误信息丢失，客户端收到的是 XX000 而不是原来的 SQLSTATE；会话清理路径上还会叠加第 6 条的连接泄漏。
* **修法**：统一使用 `DBSession.isNoActiveTransaction(SQLException)`（null 安全）。
* **本轮修不修**：修。
* **理由**：改动机械，没有行为风险。

## 9. dbproxy handler 的若干小缺陷

* **位置**：`PostgresProxyServerHandler.java:399, 419`（`(long)`）、`439`（`(int)`）、`67, 401, 421, 441`（改线程名）、
  `617`（`byteBuf.copy()`）、`379`（`outboundChannel` 可能为 null）；`message/PostgresMessage.java:28`、`message/PostgresRequest.java:58`。
* **证据**：
  * 会话号以 `Long` 存进 channel attribute，但 `userEventTriggered` 和两个 `getCurrentSessionId` 用 `(int)` 强转 Object，
    实际是按 Integer 拆箱，**必然抛 `ClassCastException`**。现在空闲断开之所以还能生效，是因为这个异常碰巧走到了 `exceptionCaught` 再关闭连接。
  * 每个事件都把共享的 EventLoop 线程改名为 `Session-<id>` / `Proxy-<id>`，日志里的线程名会误导排查（dbserver 端已经明确禁止这样做）。
  * TRACE 级别下 `byteBuf.copy()` 拷贝出来的缓冲区从未释放，每个包泄漏一份；空包时 `data[0]` 会越界。
  * 上游还没建立时收到 `ProxyRequest`，会直接解引用 null。
* **影响面**：低。主要影响排障体验，打开 TRACE 时会泄漏内存。
* **修法**：统一按 `Number` 读取会话号；去掉改线程名；用 `ByteBufUtil.getBytes` 读取 TRACE 数据（不拷贝、不泄漏）；
  上游未连接时丢弃并释放消息。
* **本轮修不修**：修（和第 2、3、4 条在同一个文件里一起改）。
* **理由**：顺带修复，没有行为风险。

## 10. `activeSessions` 监控口径错误

* **位置**：`PostgresServerHandler.java:102, 159`；对外暴露在 `AdminClientRequest.java:184`（"Active Sessions"）、
  `DBInstanceX.java:1126`（`/status` 的 `usage.activeSessions`）。
* **证据**：计数器在**每条协议报文**处理开始时加一、结束时减一，统计的是"此刻正在处理的请求数"，
  而不是"活跃会话数"（会话数是 `dbSessions.size()`）。
* **影响面**：运维和 dbdesk 看到的 "Active Sessions" 几乎总是 0 或 1，容量判断会因此失真。
* **修法（建议）**：新增 `inFlightRequests` 字段承载现在的含义，`activeSessions` 改为"有请求正在执行的会话数"，
  或者直接取 `dbSessions.size()`，并同步更新 dbdesk 和文档。
* **本轮修不修**：不修（已决定暂不改动）。
* **理由**：这是对外的状态接口字段，改含义会影响 dbdesk 和外部监控，需要和接口使用方一起改。

---

## 第二轮：dbcli 审计与重构前置问题（2026-12-05）

范围：按要求重点看 dbcli，并找出"后期重构之前必须先修或先补"的问题。本节的"位置"行号以提交 `0f5bb4ce`（第一轮修复）为准。
标注 **【前置】** 的是重构的阻碍项：不先处理，重构就缺少安全网，或者会把隐患带进新结构。

### 总览

| # | 问题 | 模块 | 严重度 | 本轮 |
|---|------|------|--------|------|
| 11 | `dbcli.sh` 切到包根再启动，用户给的相对路径全部失效 | dbcli | 高 | ✅ 已复现 + 修复 |
| 12 | `_HOST` 拉起后台进程时卡 30 秒并误报失败、输出丢失；读标准输入的命令永久挂起 | dbcli | 高 | ✅ 已复现 + 修复 |
| 13 | 启动包上限 1024 字节（PG 是 10000），超出无声断开；长度小于 4 的帧会抛异常 | dbserver / dbproxy | 中 | ✅ 已复现 + 修复 |
| 14 | `common` / `plugin` / `dbproxy` 的二进制 jar 里打进了 `.java` 源码 | 构建 | 中 | ✅ 修复 |
| 15 | 启动脚本写死版本号；`cd` 没加引号，安装路径带空格就启动失败 | dbserver / dbproxy | 中 | ✅ 已复现 + 修复 |
| 16 | `instanceState` 被跨线程轮询却不是 volatile；状态机用裸字符串 | dbserver / dbproxy | 中 | 🟡 加 volatile；改枚举留给重构 **【前置】** |
| 17 | `_HOST` 输出用 `Charset.defaultCharset()` 解码（JDK 18+ 恒为 UTF-8），中文 Windows 乱码 | dbcli | 低 | ✅ 修复 |
| 18 | 随包 JDBC 驱动（6.4 万行）自身 0 个测试，服务端测试大多走官方 pgjdbc | dbdriver | 高 | ❌ **【前置】** 重构协议前先补 |
| 19 | 协议层在 dbserver / dbproxy 各有一份（9 个消息类 + 帧编解码），已经出现分叉 | dbserver / dbproxy | 中 | ❌ **【前置】** |
| 20 | 契约测试依赖仓库里不存在的 `dbdesk-docs/contract/`，在任何平台上都不会执行 | 测试 | 中 | ✅ 已修复 **【前置】** |
| 21 | dbcli 把整个结果集读进内存；退出码约定的文档与实现矛盾 | dbcli | 中 | ❌ 需要决策 **【前置】** |
| 22 | 管理服务停止时不关闭自己复制出来的系统连接，同一进程内无法重启同一个磁盘实例 | dbserver | 中 | ✅ 已复现 + 修复 |
| 23 | 只读实例只要开着管理端口就启动失败（`sysaux.definitions` 无条件建表） | dbserver | 高 | ✅ 已复现 + 修复 |

### 11. `dbcli.sh` 破坏相对路径

* **位置**：`dbcli/bin/dbcli.sh:21-22`（`cd "${SCRIPT_PATH}/.."`）；同类写法还有 `dbcli/bin/dbcli.bat:27-28`。
* **证据**：脚本先 `cd` 到包根再 `exec java`。`--home_dir` 的帮助文本明确写着"默认当前目录"，脚本注释里的示例
  `bin/dbcli.sh --execute soak.sql` 也是相对路径。**复现**：在 `/tmp/x` 下执行 `dbcli.sh --execute rel.sql`，报
  `Script file [rel.sql] does not exist (searched [...]/dbcli/rel.sql)`，dbcli 是在包根下找的文件。
* **影响面**：所有用相对路径的调用方式都会失败。HOME 和 OUTPUT 的默认值还会落进安装目录（可能只读）。
* **修法**：脚本只计算包根的绝对路径用来找 jar，不再改变当前目录。
* **本轮修不修**：修（`.sh`）。`.bat` 有相同问题，但本机无法验证 Windows，留给 Windows 回归时一起改。
* **理由**：实测修复后相对路径正常，路径带空格也正常。

### 12. `_HOST` 的子进程处理

* **位置**：`dbcli/.../engine/command/HostCommand.java:122-140`。
* **证据**：
  * 命令退出后，每路输出最多等 30 秒，等的是管道 EOF。命令如果拉起了后台进程（测试脚本里常见的
    `server.sh start &`），后台进程继承了管道写端，EOF 一直不来。**复现**：`_HOST sleep 40 &` 耗时 **30.6 秒**，
    最后报 `Host command failed: TimeoutException`，而 shell 实际已经成功退出，输出也全部丢失。
  * 子进程的标准输入是一个永远不会关闭的管道。**复现**：`_HOST cat` 永久挂起。
* **影响面**：自动化脚本里"拉起服务再继续"的写法每次多卡 30 秒，而且被判为失败。
* **修法**：标准输入改接空设备（`/dev/null` 或 `NUL`）；进程退出后只给输出管道 2 秒收尾时间，之后使用已读到的内容并关闭管道。
* **本轮修不修**：修。
* **验证**：新增 `ScriptRunnerTest#hostCommandWithBackgroundChildReturnsPromptly`、`#hostCommandDoesNotWaitOnStdin`。
  旧代码两个都失败（耗时 20 秒，以及挂起），新代码通过。修复后 `_HOST sleep 40 &` 耗时 2.3 秒，不再报错。

### 13. 启动包长度上限

* **位置**：`dbserver/.../server/PostgresServer.java:387`（`messageLen > 1024`）、`429`；
  `dbproxy/.../server/PostgresProxyServer.java:270-271`、`316`。
* **证据**：上限 1024 字节，超出时直接 `ctx.close()`，不回任何错误。**复现**：pgjdbc 带 1.5KB 的 `options` 连接，
  客户端只看到 `The connection attempt failed.`。普通消息长度为 1 到 3 时会走到 `new byte[负数]`。
* **修法**：上限改为 10000（与 PG 的 `MAX_STARTUP_PACKET_LENGTH` 一致），拒绝长度小于 4 的帧。
* **本轮修不修**：修。新增 `StartupPacketLimitTest`（修复前失败，修复后通过）。

### 14. 二进制 jar 里混入源码

* **位置**：`common/pom.xml:31`、`plugin/pom.xml:51`、`dbproxy/pom.xml:99-104`（把 `src/main/java` 整个声明为资源）。
* **证据**：`slackerdb-dbproxy-0.2.3.jar` 里有 44 个 `.java`，`slackerdb-common-0.2.3.jar` 里有 24 个；
  dbserver、dbcli 的 standalone jar 通过依赖把它们一并带上。`src/main/java` 下没有任何非 Java 文件需要这样打包，源码另有 `-sources.jar`。
* **修法**：删除这三处资源声明。
* **本轮修不修**：修。全量回归通过，运行时没有代码从 classpath 读取 `.java`。

### 15. 启动脚本的两个问题

* **位置**：`dbserver/bin/dbserver.sh:12`、`240-241`；`dbproxy/bin/dbproxy.sh:12`、`222-223`。
* **证据**：`APP_NAME=jlib/slackerdb-dbserver-0.2.3-standalone.jar` 写死了版本号（发行装配虽然开了资源过滤，
  但这里写的是字面量，过滤替换不了）；`cd ${SCRIPT_PATH}/..` 没加引号。**复现**：安装到 `My Apps/pkg` 下，
  旧脚本报 `cd: .../My: No such file or directory`。
* **修法**：切到包根后按 glob 解析 jar，`cd` 加引号，`-jar` 参数加引号。
* **本轮修不修**：修。实测在带空格的路径下 start、status、stop 全部正常。

### 16. 实例状态的可见性与类型 **【前置】**

* **位置**：`dbserver/.../server/DBInstance.java:179`、`dbproxy/.../server/ProxyInstance.java:56`。
* **证据**：`public String instanceState` 不是 volatile，但启动流程、管理口和大量测试都用
  `while (!instanceState.equalsIgnoreCase("RUNNING"))` 跨线程轮询，理论上可能永远看不到新值。
  状态值是 "IDLE" / "RUNNING" / "SHUTTING DOWN" 这样的裸字符串，分散在 43 个文件里比较。
* **修法**：本轮加 `volatile`（零风险）。重构时改成枚举并收起成私有字段，这是重构前要先把 43 处调用点理清的地方。

### 17. `_HOST` 输出编码

* **位置**：`dbcli/.../engine/command/HostCommand.java:184`。
* **证据**：注释说"用 JVM 默认字符集兼容中文 Windows 的 GBK"，但 JDK 18 起（JEP 400）`defaultCharset()` 恒为 UTF-8，
  实际做不到。scheduler 的 `ProcessTaskExecutor` 已经正确使用 `native.encoding`，两处不一致。
* **修法**：与 scheduler 对齐，改用 `native.encoding`。macOS/Linux 上行为不变。

### 18. 随包 JDBC 驱动没有测试 **【前置】**

* **位置**：`dbdriver/`（6.4 万行，派生自 pgjdbc），没有 `src/test`。
* **证据**：全仓 93 个连接数据库的测试文件里，只有 20 个走 `jdbc:slackerdb`（大多在 dbcli），
  其余 73 个用的是测试依赖里的官方 `org.postgresql`。服务端协议的任何改动，都没法证明随包驱动仍然可用。
* **修法（建议）**：重构协议层之前，先把 dbserver 的核心协议用例（Sanity、扩展协议、COPY、取消、事务状态）
  参数化为"官方驱动 + 随包驱动"两套各跑一遍，成本主要在用例改造，不改产品代码。
* **本轮修不修**：不修。这是测试工程，不是缺陷修复，建议作为重构的第一步。

### 19. 协议层重复 **【前置】**

* **位置**：`dbproxy/.../message/**` 与 `dbserver/.../message/**`，以及两边的 `RawMessageDecoder` / `RawMessageEncoder`。
* **证据**：9 个同名消息类，差异从 6 行到 563 行不等。本轮修的 Long/int 强转（第 9 条）、
  启动包上限和短帧检查（第 13 条）都要在两边各改一次，说明已经在分叉。
* **修法（建议）**：等第 18 条的安全网就位后，再把帧编解码和启动包、取消包的解析抽到 `common`。
* **本轮修不修**：不修（属于重构本身）。

### 20. 永远不会执行的契约测试 **【前置】**

* **位置**：`dbserver/src/test/.../CapabilitiesApiTest.java:218-221`、`scheduler/src/test/.../SchedulerContractApiTest.java:708`。
* **证据**：fixture 路径是 `../dbdesk-docs/contract/`，仓库里没有这个目录。两条用例在任何平台上都会被 assumption 跳过，
  但跳过原因写的是"module only checkout?"，看起来像是环境问题。
* **影响面**：对外接口（dbdesk 依赖的 `/capabilities` 等）的契约实际上没有被验证，重构时容易在无意中破坏。
* **修法（建议）**：把 fixture 放进仓库（例如 `dbserver/src/test/resources/contract/`），或者确认已经废弃后删掉这两条用例。
* **本轮修不修**：不修。fixture 的内容需要接口负责人提供或确认。
* **后续（2026-12-20）**：`CapabilitiesApiTest` 已修复。`capabilities.v1.json` 和 `health.v1.json` 按 839d9085 删除前的原样恢复到 `dbserver/src/test/resources/contract/`，改为从 classpath 读；缺文件直接失败，不再跳过。`SchedulerContractApiTest` 也用同样的方法修复：`scheduler-capabilities.v1.json` 原样恢复到 `scheduler/src/test/resources/contract/`。

### 21. dbcli 的两处设计问题 **【前置】**

* **整表读入内存**：`dbcli/.../sql/JdbcSqlExecutor.java:514` 把整个 `ResultSet` 读进 `List<List<Object>>`，
  不设 fetchSize 和 maxRows。在 dbcli 里 `select * from 大表` 会直接 OOM。
  修法需要把"表格渲染"改成流式、"断言取值"单独处理，涉及 `ResultModel` 的使用方式，属于重构范围。
* **退出码约定前后矛盾**：`dbcli/.../Main.java:13-14` 写"有错误则 1"，但 `--onerror` 默认是 `continue`，
  脚本出错时退出码仍是 0（实测：连接失败、未连接就执行 SQL 都返回 0）。CI 里直接调用 dbcli 很容易把失败当成成功。
  需要先决定：保持类 sqlplus 的"默认继续"语义（只改注释和文档），还是把默认改成 `fail`（会改变现有脚本的行为）。

### 22. 管理服务的连接泄漏

* **位置**：`dbserver/.../server/DBInstanceX.java:95`（构造时 `duplicate()`），`stop()` 从不关闭。
* **证据**：在同一个 JVM 里 `stop()` 后再 `start()` 同一个磁盘实例，报
  `Unique file handle conflict: Cannot attach "auditdisk" - the database file ... is already attached`。
  这条连接让后端 DuckDB 库一直不能释放，数据文件也就一直挂着。
* **影响面**：嵌入式使用、测试、以及任何"进程内重启实例"的场景；每次启停泄漏一个 DuckDB 库实例。
* **修法**：`DBInstanceX.stop()` 最后关闭这条连接。**本轮修**，由 `AuditHistoryPlacementTest` 覆盖。

### 23. 只读实例无法启动管理服务

* **位置**：`dbserver/.../service/DefinitionService.java:58-77`。
* **证据**：`create schema/table if not exists` 在只读库上也会被拒绝
  （`Cannot execute statement of type "CREATE" on database ... attached in read-only mode`），
  异常向上抛出，导致整个管理服务启动失败。默认配置会开启管理端口，所以只读实例基本无法启动。
* **修法**：只读时跳过建表（表已存在则照常可读，写接口本来就会被只读库拒绝）。**本轮修**，由 `AuditHistoryPlacementTest#readOnlyInstanceDisablesAudit` 覆盖。

## 本轮改动与验证

| 改动 | 文件 |
|------|------|
| 背压刷出 + 出站水位 | `dbserver/.../message/PostgresMessage.java`、`server/PostgresServer.java`、`server/DBInstance.java`（`clientWriteStallMillis`）、`QueryRequest` / `ExecuteRequest` / `CopyProtocolHandler` 的 9 个调用点 |
| 空闲事件判定 | `dbserver/.../server/PostgresServerHandler.java`、`server/DBSession.java`（`touchActivity`） |
| 会话清理异常安全 + NPE | `dbserver/.../server/DBSession.java`、`QueryRequest.java`、`ExecuteRequest.java` |
| 代理生命周期 / 背压 / 空闲 / 小缺陷 | `dbproxy/.../server/PostgresProxyServerHandler.java`、`message/PostgresMessage.java`、`message/PostgresRequest.java` |
| 新增回归用例 | `dbserver/src/test/.../ConnectionRobustnessTest.java`（3 个）、`dbproxy/src/test/.../ProxyConnectionRobustnessTest.java`（3 个） |

新增用例在**修复前的代码**上运行结果：dbserver 3 个用例里 1 个失败、1 个报错（296 MB / EOF），
dbproxy 3 个用例里 2 个失败、1 个报错（会话泄漏 / 548 MB / EOF）。修复后 6 个全部通过。
全量回归结果见 `docs/MACOS-TEST-BASELINE.md`。

**第二轮**（第 5、7、11 至 17 条）：改动涉及 `DBInstance`（审计消费端与停机顺序）、`BoundedQueue`、`HostCommand`、
`dbcli.sh` / `dbserver.sh` / `dbproxy.sh`、两个服务端的帧解码器、三个 `pom.xml`，以及 UDS 相关文档。
新增或改写的用例：`HistoryQueueTest`（原代码失败，丢 137 条）、`ScriptRunnerTest` 的两个 `_HOST` 用例（原代码失败）、
`StartupPacketLimitTest`（原代码失败）。全量 2652 个测试，0 失败、0 错误。
