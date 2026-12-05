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
| 5 | 审计队列"满则阻塞"+ 消费端持续失败时退化到 1 条/5 秒，可拖垮整个服务 | dbserver / common | 高 | ❌ 需要产品决策 |
| 6 | 会话清理不是异常安全的，任一步出错都会泄漏连接池连接 | dbserver | 中 | ✅ 修复（无专门用例） |
| 7 | macOS 平台缺口：UDS 不可用、Intel Mac 缺原生库，且测试统计里看不出来 | dbserver / 发行 | 中 | ❌ 需要产品决策 |
| 8 | `e.getMessage().contains(...)` 在 message 为 null 时抛 NPE，掩盖真实错误 | dbserver | 中 | ✅ 修复 |
| 9 | 代理会话号类型混用（Long 当 int 强转）、共享线程被改名、TRACE 下 ByteBuf 泄漏 | dbproxy | 低 | ✅ 修复 |
| 10 | `activeSessions` 实际统计的是"正在处理的请求数"，监控口径错误 | dbserver | 低 | ❌ 改名会影响对外字段 |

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

## 5. 审计队列"满则阻塞"可拖垮整个服务

* **位置**：`common/.../utils/BoundedQueue.java:40-70`（`offer` 用 `put` 一直等到有空位）；
  `dbserver/.../server/DBInstance.java:326-434`（消费线程），以及 `330`、`1896` 两处注释。
* **证据**：
  * 生产者（所有协议路径，每条语句 INSERT 和 UPDATE 各一条记录）在队列满（1 万条）时会**无限期阻塞**。
  * 消费者每次排空后 `sleep(1s)`，突发流量下生产者至少要等这一秒。
  * 消费者写库持续失败时（磁盘满、`sysaux.SQL_HISTORY` 被改动），每轮失败会丢掉当前这条记录，再退避 5 秒重连，
    **实际消费速度退化到约 1 条/5 秒**，队列很快写满，所有业务线程卡在 `offer`，整个服务看起来像挂死。
  * `DBInstance.java:330, 1896` 的注释写的是"队列满后生产者丢数据"，和代码的实际行为相反。
* **影响面**：审计写入出故障时，整个数据库服务不可用（不只是审计受影响）。
* **修法（建议）**：
  1. 消费端改为阻塞式 `poll(timeout)`，去掉固定的 `sleep(1s)`（纯性能改进，没有争议）；
  2. 生产端改为"有限等待"（例如最多等 `N` 毫秒），超时后按策略**丢弃并计数/告警**，或**拒绝语句**；
  3. 消费端持续失败时进入"熔断"状态，并在 `/status` 中暴露出来。
* **本轮修不修**：不修。
* **理由**：`BoundedQueue` 的注释明确写着"审计数据任何情况下都不能丢"，这是产品层面的取舍
  （优先审计完整还是优先服务可用），需要负责人决定策略后再改。只改第 1 点不能解决根本问题，所以本轮不单独改。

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

## 7. macOS 平台缺口

* **位置**：`dbserver/.../server/PostgresServer.java:717`（UDS 只走 epoll）；DuckDB JDBC 只带 `macos_arm64` 原生库；
  `dbserver/src/test/.../UdsTest.java:58`。
* **证据**：在 macOS 上 `Epoll.isAvailable()` 为 false，`--socket` 被忽略，只打印一条告警，但手册写的是"Linux and macOS"。
  `UdsTest` 在 `@BeforeAll` 里用 assumption 跳过，surefire 报告记为 **"Tests run: 0"，不计入 Skipped**，所以在测试统计里看不到这个缺口。
  Intel Mac 加载 DuckDB 时直接失败（详见 `docs/MACOS-VERIFICATION.md` §0.1）。
* **影响面**：macOS 上使用 UDS 的部署会悄悄退化为"没有监听"；Intel Mac 完全不可用。
* **修法（建议）**：(a) 用 Netty `KQueue`（`netty-transport-native-kqueue`）实现 macOS 的 UDS，或者
  (b) 修改文档，写明"Linux only"，并让 `--socket` 在不支持的平台上**启动失败**而不是只告警。
  另外，`UdsTest` 应改为方法级 assumption，让"跳过"出现在统计里。
* **本轮修不修**：不修。
* **理由**：(a) 要新增原生依赖，属于平台支持范围的决策，(b) 是对外行为变更。本轮只把它写进测试基线
  （`docs/MACOS-TEST-BASELINE.md`），保证不被遗漏。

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
* **本轮修不修**：不修。
* **理由**：这是对外的状态接口字段，改含义会影响 dbdesk 和外部监控，需要和接口使用方一起改。

---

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
