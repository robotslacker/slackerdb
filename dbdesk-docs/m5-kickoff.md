# DbDesk M5 启动说明：定义上服务端（共享数据集 / 图表 / 仪表板 / 门户）

> 一句话：M4 把"看板"做出来了，但定义存在**本机文件**里 —— 换台机器看不到、别人也共享不了。
> M5 把四类定义搬到服务端，门户才能真正"发出去"。

---

## 0. 目标与边界

| 做 | 不做 |
|---|---|
| 四类定义的 CRUD 上服务端（datasets / charts / dashboards / portals） | RBAC / 多租户（沿用"内网无鉴权 + 门户 token"的现实约束） |
| 乐观并发（`If-Match` + `updatedAt`，冲突 409） | 实时协同编辑（冲突就让用户重载，够用） |
| 控制台按能力自动选择"文件 / 服务端"后端 | 定义版本历史 / 审计（先记录不做的理由） |
| 一次性迁移：本地文件 → 服务端 | 跨实例同步（多实例各存各的） |

---

## 1. 契约（新增，向后兼容）

能力标志（`GET /capabilities` 的 `features` 里新增一项）：

```json
{ "features": { "definitions": true, "...": "其它不变" } }
```

> 老客户端不认识这个字段也没关系；新客户端**先探测再决定**，探测不到就继续用本地文件。

端点（`kind ∈ {datasets, charts, dashboards, portals}`，未知 kind → `400`）：

| 方法 | 路径 | 语义 |
|---|---|---|
| `GET` | `/definitions/{kind}` | `{"items":[<定义>, ...]}`（按 name 排序） |
| `GET` | `/definitions/{kind}/{id}` | 单条定义；不存在 → `404` |
| `POST` | `/definitions/{kind}` | 新建（服务端生成 id）→ `201` + `Location` + 定义体 |
| `PUT` | `/definitions/{kind}/{id}` | 全量替换；带 `If-Match: <updatedAt>`，不匹配 → `409` |
| `DELETE` | `/definitions/{kind}/{id}` | `204`；不存在 → `404` |

定义体就是现在文件里的那段 JSON（字段名不变）：
`dataset` / `chart` / `dashboard` / `portal` 各自的结构见 [m4-kickoff.md](m4-kickoff.md) §2。

### 存储

```sql
create table if not exists sysaux.definitions (
  kind       varchar not null,
  id         varchar not null,
  name       varchar not null,
  payload    varchar not null,   -- 定义体 JSON（原样存，服务端不解析业务字段）
  updated_at varchar not null,   -- ISO-8601，做乐观并发
  primary key (kind, id)
);
```

**服务端不解析 payload 的业务字段**（只认 kind/id/name/updated_at）：以后加字段不用改服务端。

### 命名与校验

- `id`：`[A-Za-z0-9_-]{1,64}`（URL 安全；现网 id 是 UUID，符合）；
- `name`：1..200 字符，同 kind 内唯一（`409`）；
- `payload` 上限 1 MB（超过 `413`）；
- 所有写入都返回**服务端存储后的定义**（含 `updatedAt`），客户端据此更新本地缓存。

---

## 2. 控制台侧改造

抽一个接口，页面只依赖它：

```java
public interface DefinitionBackend {
    List<Map<String, Object>> list(String kind);
    Optional<Map<String, Object>> find(String kind, String id);
    Map<String, Object> save(String kind, Map<String, Object> definition); // id 为空则新建
    boolean delete(String kind, String id);
}
```

- `FileBackend`：包住现有的 `DatasetStore` / `ChartStore` / `DashboardStore` / `PortalStore`（**默认**，零依赖）；
- `ServerBackend`：走管理口 `/definitions/*`（复用 `ManagementClient` 的超时/错误封装）；
- 选择逻辑：启动时读 `/capabilities`，`features.definitions == true` 则用 `ServerBackend`，否则 `FileBackend`；
  单一开关 `-Ddbdesk.definitions.backend=file|server|auto`（默认 `auto`）便于排查。

**页面代码不动**：`DatasetsView` / `ChartsView` / `DashboardsView` / `PortalsView` 只把 Store 换成 Backend。

---

## 3. 迁移

- 控制台加一次性按钮（`/portals` 或独立页）：「把本地定义导入服务端」——
  逐个 `POST`，冲突时跳过并报告；
- 也提供 CLI 形式（`-Ddbdesk.migrate=file-to-server` 启动即执行并退出），便于批量环境。

---

## 4. 切片与验收项

### M5-1 服务端存储与接口（≈1.5 天）

- [x] `sysaux.definitions` 建表 + `DefinitionService`（Javalin 路由，注册在 `APIService` 之后、通配路由之前）
- [x] 5 个端点 + 校验（kind/name/id 长度、payload ≤1 MB→413、同名 409、`If-Match` 409）；`/capabilities.features.definitions=true`
- 验收：`DefinitionsContractApiTest`：
  - 增删改查往返；未知 kind → 400；重名 → 409；`If-Match` 过期 → 409；
  - 1 MB 以上 payload → 413；id 含非法字符 → 400；
  - `GET /capabilities` 的 `features.definitions == true` 且与夹具一致（只增不减）。

### M5-2 控制台后端切换（≈1 天）

- [x] `DefinitionBackend` + `FileDefinitionBackend` + `ServerDefinitionBackend` + 能力探测（auto/file/server）
- 验收：`ServerDefinitionBackendTest`（6）覆盖 CRUD/冲突/重名/四类 Store 委托/迁移幂等；页面用例在 file 后端下全绿
  （服务端模式下，页面数据确实来自服务端：删掉本地文件后仍能看到定义）。

### M5-3 迁移与门户分发（≈0.5 天）

- [x] 本地文件 → 服务端导入（`DefinitionMigration`，幂等；冲突跳过并报告）
- 验收（已实测）：迁移 4 条 → **删掉本地文件** → 门户链接仍可访问、看板照常渲染。详见 [m5-verification-report.md](m5-verification-report.md)。

---

## 5. 风险与已知边界

| 风险 | 处置 |
|---|---|
| 无鉴权：任何能连管理口的人都能改定义 | 记录为已知边界（内网部署）；需要时在管理口前置网关 |
| 并发写：两人同时改同一看板 | `If-Match` 乐观并发，冲突返回 409，界面提示刷新 |
| payload 原样存储 → 服务端不校验语义 | 客户端负责；坏定义在读取时逐条跳过（沿用 M4 行为） |
| 单实例存储 | 多实例不共享；文档写明 |
| **内部服务建 schema 必须全限定** | 用 `create schema sysaux`（不带库名）会在 `memory` 目录建一个空 schema，把插件的 `sysaux.scheduler_history` 遮住 → 历史接口 500。必须写 `<库名>.sysaux` |
| 门户 token 存在服务端后，删除门户 = 链接失效 | 与 M4 行为一致，测试覆盖 |

---

## 6. 复用

- `ManagementClient` 的错误/超时封装（M1 已有）；
- 插件里"静态路由注册在通配之前"的经验（M2 踩过）；
- `sysaux` schema 由服务端自己建（M2 踩过）；
- M4 的四类 Store（作为 `FileBackend` 的实现，逻辑不重写）。
