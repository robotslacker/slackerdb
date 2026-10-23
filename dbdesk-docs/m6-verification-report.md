# DbDesk M6 验证报告：门户对外（生命周期 / 访问日志）

> 范围：M5 把门户搬上服务端后，M6 补"发出去之后可控" —— 链接能过期、能撤销、能查到谁在什么时候看过。
> 结论：**M6-1 / M6-2 / M6-3 全部完成**，控制台全量 **150/150 绿**。

---

## 1. 交付物

### 1.1 门户生命周期（M6-1）

- `Portal` 新增 `expiresAt`（null = 长期）与 `revoked`（保留记录，可追溯"这个链接曾经存在过"）；
- `usableAt(now)` / `statusAt(now)`：**时间解析失败按过期处理**（写错时间不能变成永久可访问）；
- 门户页：过期与撤销给**不同**文案，且不渲染任何图表；
- 管理页：过期时间输入、撤销开关、列表新增「状态」「过期时间」。

### 1.2 访问日志（M6-2）

- 服务端 `POST /portal-access`（204，缺 portalId → 400）、`GET /portal-access?portalId=&limit=`（新在前，limit 钳到 1..500）；
- 表：`<库名>.sysaux.portal_access(id, portal_id, token, path, accessed_at)`；
- 控制台 `PortalAccessLog`：有管理口写服务端，否则追加 `~/.dbdesk/portal-access.jsonl`；
  **写失败不影响门户渲染**；坏行（进程被杀留下的半截）跳过；
- `-Ddbdesk.portal-access.file=` 可覆盖日志文件（测试/多环境隔离）。

### 1.3 日志查看页（M6-3）

- `/portal-access`：按门户过滤、条数档位（50/200/500）、时间倒序、显示门户名而不是 UUID、token 截断展示；
- 导航新增「门户访问日志」。

---

## 2. 实测

| 场景 | 结果 |
|---|---|
| 打开有效门户 | 正常渲染；日志新增一条（`/portal-access` 页可查到，含门户名与路径） |
| 过期链接 | 标题"该分享链接已过期"，canvas = 0 |
| 撤销链接 | 标题"该分享链接已被撤销"，canvas = 0 |
| 日志页过滤 | 选门户后 `全部门户：最近 N 条` → 只显示该门户 |
| 服务端日志接口 | `POST` 204 → `GET` 能按 portalId 过滤到 2 条 |

---

## 3. 验收证据

| 用例 | 数量 | 覆盖 |
|---|---|---|
| `PortalLifecycleTest` | 5 | `usableAt`/`statusAt`（含"时间写坏按过期"）、文件持久化、日志文件后端（写入/过滤/新在前/坏行跳过） |
| `PortalLifecycleViewTest` | 1 | 浏览器：过期 vs 撤销文案可区分、canvas=0、无 console error |
| `PortalAccessApiTest` | 2 | 契约：写入 204、按 portalId 过滤、缺 portalId 400、limit 钳位 |
| `PortalAccessViewTest` | 1 | 浏览器：打开门户 → 日志页出现该记录 |
| dbserver 协议/池回归 | 34 | 不受影响 |
| **控制台全量** | **150** | 含 M0–M6 全部用例 |

---

## 4. 过程中踩到的三个坑（都修了）

1. **`at` 是 DuckDB 保留字**：建表直接语法错误 → 列名改 `accessed_at`。
2. **页面里直接 `new PortalAccessLog(...)` 导致覆盖参数失效**：测试用 `-Ddbdesk.portal-access.file` 指到 target，
   但门户页自己拼了一个 `~/.dbdesk/...` 的路径，日志写到了用户目录 → 统一改成 `PortalAccessLog.defaultLog()`。
   *教训：配置入口只能有一个，构造器不要被页面直接用。*
3. **文案包含关系**：页面是"该分享链接**已被撤销**"，测试断言 `contains("已撤销")` 失败（中间夹了"被"）。
   → 断言改成 `contains("撤销")`；这类"看起来一样"的字符串断言要按子串最小化。

---

## 5. 已知边界

| 限制 | 影响 | 处置 |
|---|---|---|
| 日志同步写 | 门户首屏多一次 HTTP/文件追加 | 量大时改异步队列（当前内网可接受） |
| 无来源 IP | 代理后拿不到真实 IP | 需要时解析 `X-Forwarded-For` |
| 日志无保留策略 | 表会一直长 | 后续按时间清理（与调度器历史同一套思路） |
| 日志接口无鉴权 | 只写"访问事实"，不含敏感数据 | 防刷在网关层做 |
| 过期时间手填 ISO | 写错按过期处理（安全默认） | 以后换日期选择器 |

---

## 6. 复现

```powershell
# 服务端（含 /portal-access）
java -jar dbserver/target/slackerdb-dbserver-0.2.2-standalone.jar start `
  --port 4409 --portX 8409 --data m0 --data_dir dbdesk/target/m0db

# 控制台（日志落到 target，避免污染 ~/.dbdesk）
java -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8090 --no-server `
  "-Ddbdesk.portals.file=dbdesk/target/it-portals.json" `
  "-Ddbdesk.portal-access.file=dbdesk/target/it-portal-access.jsonl"

# 测试
mvn -B -Pdbdesk -pl dbdesk -am test "-Ddbdesk.ui.url=http://127.0.0.1:8090/" `
  "-Dtest=PortalLifecycleTest,PortalLifecycleViewTest,PortalAccessViewTest"
mvn -B -pl dbserver -am test "-Dtest=PortalAccessApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

---

## 7. 下一步（M7 建议）

1. **日志治理**：保留策略（按天清理）+ 异步写入 + 来源 IP；
2. **定义版本历史**：`payload` 原样存储，加 `definitions_revisions` 即可回滚；
3. **多实例共享**：定义后端已抽象，接中央实例或导出/导入；
4. **保存冲突的可恢复性**：`If-Match` 409 目前只提示刷新，可加"对比合并"。
