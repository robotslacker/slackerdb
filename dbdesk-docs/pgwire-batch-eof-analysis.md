# 批处理变 I/O 错误（EOF）的根因与修复

> 现象来源：控制台的 CSV 导入最初用 `PreparedStatement.executeBatch()` 写数据，在某台长跑的服务端上
> 只要一批里有坏值，客户端收到的不是 `Conversion Error`，而是
> `BatchUpdateException: ... An I/O error occurred while sending to the backend`（无 SQLSTATE、无行号），
> 服务端日志里也什么都没有。重启服务端后同一段代码立刻恢复正常。

## 1. 结论先说

**是 bug，而且是两个叠加的 bug：**

| # | 缺陷 | 性质 |
|---|---|---|
| A | 失败批处理在**连接池的物理连接**上留下未关闭的语句；池归还时一律**退役**（物理销毁）该连接 | 资源泄漏 + 连接抖动 |
| B | 连接级异常在 `exceptionCaught` 里**以 trace 级别静默关闭**连接，不回任何错误报文 | 可观测性缺陷（用户只看到 EOF） |

批处理语义本身没有错：在**干净**的服务端上，同样的代码拿到的就是
`ERROR: Conversion Error: Could not convert string 'bad' to INT64`。

## 2. 复现矩阵

| 场景 | 客户端看到 | 服务端日志 |
|---|---|---|
| 刚启动的实例，批里一条坏值 | `Conversion Error`（正确） | 每次 WARN：`release() ... 1 statement(s) not closed; retiring it` |
| 同一实例连续 40 次失败批处理 | 40 次都是 `Conversion Error` | **40 条退役 WARN**（每次销毁一条 DuckDB 连接） |
| 长跑约 22 小时、跑过大量测试（杀会话、取消、百万行查询）的实例 | **`An I/O error occurred ...`（EOF）** | 无任何 ERROR/WARN |
| 重启后同一实例 | `Conversion Error`（恢复） | 无退役 |

线上抓包（临时 TCP 代理）看到的关键帧：

```
C->S  P(S_1, INSERT ... VALUES ($1,$2)) D(S, S_1) S
S->C  1 (ParseComplete)
S->C  EOF          ← 没有 ErrorResponse，没有 Describe 的响应
```

即：服务端在 **Describe/Prepare** 阶段直接关了连接。

## 3. 根因链

1. **失败批处理泄漏一条语句**：`Execute` 里那条参数化语句在出错时不会被关掉，会话结束时
   仍登记在连接池句柄的 `trackedStatements` 里（用创建栈定位到 `ParseRequest:391`）。
2. **池的反应是退役**：`PooledConnection.recycle()` 看到"归还时仍有未关闭语句"就
   `retireConnectionFromHandle()` —— 物理关闭。这个策略本身是保守且安全的，但代价是
   **每次失败批处理销毁一条 DuckDB 连接**。
3. **长跑累积**：反复"建连接 / 销毁连接"之后，池里出现了状态不干净的连接
   （DuckDB 的 pending result 没被消费）。这些连接上 `Prepare/Describe` 会抛错。
4. **错误被吞掉**：`PostgresServerHandler.exceptionCaught` 只 `logger.trace(...)` 然后
   `ctx.close()`，客户端只看到 EOF —— 没有任何线索。

> 第 3 步的状态为什么能进池：退役是**异步**的（登记到待关闭队列、锁外物理关闭），
> 而"语句残留"的判定只看句柄自己登记的语句表。一旦某条连接在"残留判定"与"物理关闭"
> 之间被复用，它带着未消费结果进入下一个会话，Describe 就炸了。

## 4. 修复

### 4.1 池：先修复再复用，探活失败才退役

`PooledConnection.recycle()`：残留语句**已经由池关掉**之后，调用新增的
`DBDataSourcePool.recoverConnectionAfterResidue()`：

```
复位（回滚 + 恢复 autoCommit） → 探活 SELECT 1 → 成功则归还空闲池；失败才退役
```

- 探活用 `SELECT 1` 而不是 `isValid()`：DuckDB 的 `isValid` 不保证走真实执行路径，
  而"未消费的 pending result"恰恰只在执行路径上暴露；
- **有语句仍在别的线程执行时（in-flight）依旧直接退役**：DuckDB 单连接非线程安全，
  这条不能松。
- 安全性没有降低：探活不过的连接进不了空闲池。

### 4.2 协议层：关连接前先回错误

`PostgresServerHandler.exceptionCaught()`：从 `trace` 提到 `warn`，并且在 `close()` 之前
尽力写一条 `XX000` ErrorResponse。客户端从此至少能拿到明确错误，而不是一个裸的 EOF。

## 5. 验证

| 验证 | 修复前 | 修复后 |
|---|---|---|
| 40 次失败批处理（真机 4416） | 40 次正确错误 + **40 次退役** | 40 次正确错误 + **0 次退役 / 40 次复用** |
| 40 次失败批处理（m0 4409，生产式实例） | — | 40/40 `Conversion Error`，0 退役，0 连接异常 |
| `BatchErrorPropagationTest`（新增，10 轮） | — | 通过：每次都是 `Conversion Error`，服务端仍可用 |
| `DBDataSourcePoolTest`（24 个用例，其中 1 个语义更新） | — | 通过（`testHandleCloseWithOutstandingStatementRecoversConnection`：残留 → 复用） |
| dbserver 协议/池相关 66 个用例 | — | 全绿 |
| 控制台全量（含调度页） | — | 87/87 全绿；调度器契约 18/18 |

新增/更新的用例：

- `dbserver`：`BatchErrorPropagationTest`（新增）、`DBDataSourcePoolTest#testHandleCloseWithOutstandingStatementRecoversConnection`（语义更新）；
- 诊断工具（未入库）：`dbdesk/target/probe/*`，其中 `WireProxy.java` 是抓包用的最小代理。

## 6. 仍然存在的限制（如实记录）

1. **JDBC 批处理在 autocommit 下不是原子的**：pgjdbc 逐条提交，坏值之前的好行会落库。
   要"要么全进要么不进"必须显式开事务 —— 控制台的导入器就是这么做的（`stopOnError` 模式走单事务）。
2. 即便有了探活，"连接池在退役与复用之间有窗口"这类并发问题仍建议长期观察：
   池的退役是异步的，本修复降低了触发概率并让失败可观测，但没有改成同步关闭（那会牺牲吞吐）。
3. 控制台导入器现在默认走 **COPY FROM STDIN（分块）**，只在"某块 COPY 失败"时对**那一块**回落逐行，
   以保留"第几行错了"的能力；它不使用 `executeBatch`（批量拿不到行号，且 autocommit 下非原子）。
   实测：1M 行 **1.81 s（约 55 万行/秒）**，逐行路径约 776 行/秒。
