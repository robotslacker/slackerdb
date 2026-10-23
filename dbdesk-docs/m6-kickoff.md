# DbDesk M6 启动说明：门户对外（生命周期 / 访问日志）

> 一句话：M5 把定义搬上了服务端，**门户已经可以发给别人**；M6 补的是"发出去之后可控"——
> 链接能过期、能撤销、能查到谁在什么时候看过。

---

## 0. 目标与边界

| 做 | 不做 |
|---|---|
| 门户生命周期：过期时间、撤销（保留记录，可追溯） | 账号体系 / RBAC（内网 token 够用） |
| 访问日志：谁、何时、打开哪个分享链接 | 访问频控 / 限流（网关层更合适） |
| 管理页展示：状态、过期时间、最近访问 | 日志导出/归档（有需要再加） |
| 失效页给出**明确原因**（过期 / 撤销），不是笼统"无效" | 门户页登录态 |

---

## 1. 数据模型（只加字段，向后兼容）

```jsonc
// portal（新增 expiresAt / revoked）
{ "id": "...", "name": "运营看板（对外）", "dashboardId": "...",
  "token": "32 位十六进制", "autoRefreshSeconds": 60,
  "expiresAt": "2026-12-31T23:59:59Z",   // null = 长期
  "revoked": false,
  "updatedAt": "..." }
```

- `expiresAt` 解析失败 → **按过期处理**（宁可误判失效，也不要"写错时间变成永久可访问"）；
- `revoked=true` 保留记录（删记录会让"这个链接曾经存在过"无法追溯）。

访问日志（服务端表 `<库名>.sysaux.portal_access`）：

```sql
create table <库名>.sysaux.portal_access (
  id varchar, portal_id varchar, token varchar, path varchar, accessed_at varchar
);
```

> 注意列名用 `accessed_at` 而不是 `at` —— `at` 是 DuckDB 保留字（实测建表直接语法错误）。

---

## 2. 接口

| 方法 | 路径 | 语义 |
|---|---|---|
| POST | `/portal-access` | 记录一次访问 `{portalId, token, path}` → 204（缺 portalId → 400） |
| GET | `/portal-access?portalId=&limit=` | 最近访问（新在前，limit 钳到 1..500） |

门户页是公开只读的，日志接口**也不鉴权**：它只写"访问事实"，不含敏感数据；真要访问控制应在网关层做。

---

## 3. 控制台

- `access.portal.Portal`：新增 `expiresAt` / `revoked`、`usableAt(now)`、`statusAt(now)`；
- `access.portal.PortalAccessLog`：有管理口就写服务端，否则追加 `~/.dbdesk/portal-access.jsonl`；
  **写日志尽力而为**（门户渲染不因日志失败而报错）；文件行坏了跳过（进程被杀会留半截行）；
- `ui.PortalView`：打开时先判生命周期 → 过期/撤销给不同文案；可用才记日志并渲染；
- `ui.PortalsView`：新增「过期时间」「已撤销」输入、列表新增「状态」「最近访问」列。

---

## 4. 切片与验收项

### M6-1 门户生命周期 —— 完成

- [x] `Portal.expiresAt/revoked` + `usableAt/statusAt`；存储读写（文件与服务端两种后端都覆盖）
- [x] 门户页：过期 / 撤销给出**不同**提示，且不渲染任何图表
- [x] 管理页：过期时间、撤销开关、状态列
- 验收：`PortalLifecycleTest`（5，纯逻辑+持久化）、`PortalLifecycleViewTest`（1，浏览器：两种失效原因可区分、canvas=0）

### M6-2 访问日志 —— 完成

- [x] 服务端 `POST/GET /portal-access`（`accessed_at` 列、limit 钳位、缺 portalId 400）
- [x] 控制台 `PortalAccessLog`（服务端/文件双后端、尽力而为、坏行跳过）
- [x] 门户页渲染时记一条；管理页「最近访问」列；独立日志页 `/portal-access`
- 验收：`PortalAccessApiTest`（2，dbserver 契约）、`PortalLifecycleTest#accessLogFileBackend`（文件后端）

### M6-3 日志查看页 —— 完成

- [x] `/portal-access` 独立页：按门户过滤、条数档位（50/200/500）、时间倒序
- [x] 日志文件可用 `-Ddbdesk.portal-access.file` 覆盖（测试/多环境隔离）
- 验收：`PortalAccessViewTest`（1，浏览器：打开门户 → 日志页出现该条记录，含门户名与路径）

---

## 5. 风险与已知边界

| 风险 | 处置 |
|---|---|
| 日志接口无鉴权 | 只写访问事实；要防刷在网关做 |
| 日志同步写入可能拖慢门户首屏 | 目前是渲染前同步写（一次 HTTP/一次文件追加）；量大时改成异步队列 |
| 访问日志无保留策略 | 表会一直长；后续按时间清理（与调度器历史同一套思路） |
| 过期时间手填 ISO 字符串 | 写错按过期处理（安全默认）；以后可换日期选择器 |
| 日志无来源 IP | 管理口在反向代理后面时拿不到真实 IP；需要时加 `X-Forwarded-For` 解析 |
