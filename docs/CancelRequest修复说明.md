# CancelRequest 修复说明（dbserver）

> 修复日期：本次提交
> 相关原始分析：`docs/新特性规划.md` 第 1.4 节缺陷清单 BUG-10 / BUG-20，以及 P0 批次 A9（协议语义修正）

---

## 1. 问题现象

客户端发出的标准 PostgreSQL `CancelRequest`（`psql` 的 Ctrl+C、JDBC 的 `Statement.cancel()` /
`setQueryTimeout()`）**完全无效**：目标查询不会被中断，而是一直执行到底；服务端还会回一个错误包并关闭取消连接。

## 2. 根因

真实客户端的取消报文是**新连接上的第一个报文**，没有消息类型字节，固定 16 字节：

```
Int32(16) | Int32(80877102) | Int32(pid) | Int32(secret)
```

而 `PostgresServer.RawMessageDecoder` 在连接开头只识别两种前导报文：

- `SSLRequest.SSLRequestHeader`
- `AdminClientRequest.AdminClientRequestHeader`

取消码 `80877102` **没有任何分支**。于是首 8 字节不匹配任何一个头之后，指针被回退，
报文按 `StartupMessage` 解析：

1. 长度域读出来是 `16`，通过了 `messageLen <= 1024` 的合理性校验；
2. 剩余 12 字节（pid + secret）被当成"参数名/参数值"解析；
3. 结果里永远没有 `database` 键；
4. `StartupRequest.process()` 命中"缺少 database 参数"分支 → 回 `SLACKERDB-00001` 并关闭连接。

`switch (messageType)` 里的 `case 'F'`（本该处理取消）位于"带类型字节的消息循环"内，
而取消报文是**首包**，因此那段代码在真实时序下**不可达**——取消逻辑从未被调用过。

**第二个独立缺陷**：即使入口修好，简单查询路径（`QueryRequest`，走 `Q` 消息）**从未登记可取消的语句句柄**
（`parsedStatements` 只服务于扩展协议），`cancelRunningStatements()` 取不到句柄，简单查询仍然取消不了。

## 3. 改动清单

| # | 文件 | 改动 |
| --- | --- | --- |
| 1 | `server/PostgresServer.java` | 解码器在 SSLRequest / AdminClient 之后新增**取消前导报文分支**：精确匹配 `CancelRequestHeader`，读满 8 字节尾部（数据未到齐则回退等待），构造 `CancelRequest` 并 `return`。**必须放在"回退指针按 StartupMessage 解析"之前** |
| 2 | `message/request/CancelRequest.java` | 新增 `CancelRequestHeader` 常量；新增 `decodeTail(byte[])` 解析"尾 8 字节"，与既有 `decode(byte[])`（`'F'` 兼容形态）**并存但不合并**；`process()` 改为**不发送任何响应**、`finally` 中 `ctx.close()`，并对会话查找做空值防抖 |
| 3 | `server/DBSession.java` | 新增 `runningStatements` 注册表（`id → PreparedStatement`，`ConcurrentHashMap`）与 `registerRunningStatement` / `unregisterRunningStatement`；`cancelRunningStatements()` 优先遍历注册表、再兼容性遍历 `parsedStatements`；`closeSession` / `abortSession` 清理注册表 |
| 4 | `message/request/QueryRequest.java` | 简单查询路径登记执行句柄，并用 `try/finally` 注销 + 关闭（关闭失败只告警，不掩盖原始异常） |
| 5 | `message/request/ExecuteRequest.java` | 扩展协议路径同时登记到注册表，并在 `finally` 中注销，让取消只依赖注册表一处 |
| 6 | `server/DBInstance.java` | `abortSession` / `closeSession` 补充"会话不存在则静默返回"的幂等语义说明与空值防抖 |

### 并发约定（沿用既有设计，未改变）

- 注册表必须是并发容器：`CancelRequest` / `KILL SESSION` 会从**其它线程**遍历；
- 取消方只调用 `PreparedStatement.cancel()`，不改目标会话的其他字段；
- 登记 / 注销只在**会话自己的线程**上发生；
- `abortSession` 中刻意**不**跨线程 `close()` 语句句柄（违反 JDBC 线程安全约定），只清空引用。

## 4. 测试

| 测试 | 内容 |
| --- | --- |
| `CancelRequestTest`（统一文件，8 例） | **帧格式契约**：`CancelRequestHeader` 与协议字节一致、不与 SSLRequest 冲突；`decodeTail` 正确解析 pid/secret（含负数边界）。**端到端行为**（真实 TCP + 真实线协议）：① `Statement.cancel()` 中断简单查询；② 中断扩展协议（portal 分批）查询；③ 同一会话反复取消后句柄不残留、会话仍可用；④ 裸 socket 跨连接取消且**服务端零响应字节**；⑤ 空闲会话取消无害；⑥ 不存在的 pid 静默忽略。全部断言"取消后 5 秒内结束"（目标查询自然耗时约 11 秒）、异常必须是取消语义、取消后会话数回到基线 |
| `SessionConcurrencyTest`（既有，已改造） | 并发安全回归：不再无差别吞掉 `SQLException`（只放行取消类异常），并新增"取消后无残留会话"断言 |

### 验证过的"修复前必失败"

- 用 `git stash` 暂存全部生产改动后运行端到端用例：**5/5 失败**，失败特征是
  `PSQLException: Expected an EOF from server, got: 69`（`0x45` = `'E'`，即 `ErrorResponse` 首字节）
  以及裸帧用例读到 `69` —— 精确对应"被当成 StartupMessage 拒绝"的根因；
- 恢复改动后：**全部通过**，取消在 0~20ms 内生效。

### 回归验证

`Sanity01/02/03`、`CopySanityTest`(43)、`RowEncoderTest`、`BusinessExecutorTest`、
`ClientTest`、`HistoryQueueTest`、`MultiDBInstanceTest`、`InstanceXSqlReplTest`、
`InstanceXBasicServiceTest`、`SqlReplacerGoldenTest`、`PlSqlTest` 等 **100+ 用例全部通过**。

## 5. 客户端侧的已知边界（非服务端问题）

`PGConnection.cancelQuery()` **只能取消本连接的查询**：驱动内部 `PgConnection.cancelQuery()`
直接使用自身的 `queryExecutor`（即自身连接的 pid/secret），因此"A 连接去取消 B 连接的查询"
在客户端侧就不成立——用 WireShark/服务端日志可以看到取消报文里带的是**发起方自己的 pid**。

- 用 `Statement.cancel()` / `setQueryTimeout()` 的常规场景**不受影响**（作用于本连接）；
- 跨连接取消（如"管理界面杀掉某条查询"）需要客户端具备该能力，或用 `KILL <sessionId>` 管理通道；
  已验证服务端对"携带目标 pid 的取消报文"处理正确（裸 socket 用例）。

> 这与上游 pgjdbc 的形态一致（`cancelQuery()` 语义即"this connection"），属于接口设计边界，
> **本次未改动驱动**。

## 6. 后续项（未包含在本次改动）

1. **代理侧取消仍未打通**：`dbproxy/PostgresProxyServerHandler` 对没有 `database` 键的前导报文直接
   `return`，且代理未维护 `pid/secret → 出向连接` 映射。经代理的取消依旧无效，需单独排期。
2. 解码器的"前导报文识别"仍以"逐个头比较 + 回退指针"实现，建议后续抽成显式的小状态机
   （SSLRequest / CancelRequest / AdminClient / StartupMessage），避免每加一种前导报文就踩同一个坑。
3. `BackendKeyData.FIXED_SECRET = 5678` 与会话 ID 可预测问题按约定本次未处理（内网自用）。
