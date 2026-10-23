# DbDesk M5 验证报告：定义上服务端

> 范围：把 M4 的四类定义（数据集 / 图表 / 仪表板 / 门户）从**本机文件**搬到**服务端**，
> 让"数据门户"真的能分享给别的机器。
> 结论：**完成。** 服务端契约、控制台后端切换、幂等迁移三段都落地，控制台全量 **141/141 绿**，
> 端到端验证（迁移 → 删本地文件 → 门户仍可打开）通过。

---

## 1. 交付物

### 1.1 服务端（dbserver）

`DefinitionService`，路由注册在 `APIService` 之后、管理口通配之前：

| 方法 | 路径 | 语义 |
|---|---|---|
| GET | `/definitions/{kind}` | 列表（按 name 排序） |
| GET | `/definitions/{kind}/{id}` | 单条 / 404 |
| POST | `/definitions/{kind}` | 新建（服务端生成 id）→ 201 |
| PUT | `/definitions/{kind}/{id}` | 全量替换，带 `If-Match` |
| DELETE | `/definitions/{kind}/{id}` | 204 / 404 |

- 存储：`<库名>.sysaux.definitions(kind, id, name, payload, updated_at)`，主键 `(kind,id)`；
- 服务端**不解析 payload 业务字段**（加字段不用发服务端）；
- 校验：kind 白名单、id `[A-Za-z0-9_-]{1,64}`、name 1..200 且同 kind 唯一（409）、
  payload ≤ 1 MB（413）、非 JSON 400、`If-Match` 过期 409；
- `/capabilities.features.definitions = true`。

### 1.2 控制台（dbdesk）

- `DefinitionBackend`（list / find / save / delete）：
  - `FileDefinitionBackend`：沿用 M4 文件格式（`{"version":1,"<kind>":[...]}`）；
  - `ServerDefinitionBackend`：管理口调用，409→`ConflictException`，PUT 404 自动回落 POST（upsert）；
- `DefinitionBackends`：`auto` 探测 `features.definitions`，失败一律退回文件；
  `-Ddbdesk.definitions.backend=file|server|auto` 可强制；
- **四个 Store 全部接入**：只有 `defaultStore()` 走服务端，显式传路径的（测试/迁移）仍用文件 —— 页面代码零改动；
- `DefinitionMigration`：文件 → 服务端，**幂等**（已存在同 id 跳过），冲突只记 `failed`；
- `/definitions` 页面：显示当前后端、各类型条数（当前后端 vs 本地文件）、一键迁移。

---

## 2. 端到端验证（真服务端 + 真浏览器）

1. 用 `-Ddbdesk.definitions.backend=server` 起独立控制台（8093），页面显示后端 = `server（服务端）`；
2. 本地文件预置 4 条定义（数据集 / 图表 / 看板 / 门户）→ 点"把本地定义导入服务端"；
3. 结果：**新增 4 条，跳过 0，失败 0**；
4. **删掉四个本地文件**后打开 `/portal/{token}`：标题 = 迁移看板，**canvas = 1**（图表渲染成功）。

> 这证明门户读的已经是服务端，而不是本地文件 —— 正是 M5 的目标。

---

## 3. 验收证据

| 用例 | 数量 | 覆盖 |
|---|---|---|
| `DefinitionsContractApiTest`（dbserver） | 3 | 能力声明、CRUD 往返、六种校验分支（400/409/413） |
| `ServerDefinitionBackendTest`（控制台→真服务端） | 6 | CRUD、`If-Match` 冲突、重名冲突、四类 Store 委托、迁移幂等 |
| `CapabilitiesApiTest`（夹具只增不减） | 5 | `definitions` 新字段不破坏契约 |
| dbserver 协议/池回归 | 34 | 定义服务不影响既有协议路径 |
| **控制台全量** | **141** | 包含上述 6 个后端用例与全部 M0–M4 用例 |

---

## 4. 过程中修掉的真实缺陷（值得单列）

**现象**：加完 M5-1 后，调度器的历史接口开始 500，`SchedulerViewTest` 因"历史失败：HTTP 500"超时。

**根因**：`create schema if not exists sysaux` **不带库名**时，DDL 落到了连接池默认的 `memory` 目录，
于是 `memory.sysaux` 这个**空 schema** 在 search_path 里排在前面，把插件真正的
`sysaux.scheduler_history` 遮住了。

**修复**：定义表一律用**全限定名** `<库名>.sysaux.definitions`（`create schema <库名>.sysaux` 同理）。

**教训**：服务端内部服务访问业务库，要么 `set search_path = 'memory.duck_catalog,<库名>'`（APIService 的做法），
要么全限定；**不要**依赖连接的默认目录。已写进 `m5-kickoff` 风险表。

---

## 5. 已知边界

| 限制 | 影响 | 处置 |
|---|---|---|
| 管理口**无鉴权** | 能连管理口的人可改定义 | 内网部署；需要时前置网关（契约里已注明） |
| 单实例存储 | 多实例不共享定义 | 文档写明；跨实例同步不在 M5 范围 |
| 并发写 | 两人同时改同一看板 | `If-Match` 409，界面提示刷新 |
| 迁移**没有版本/审计** | 不知道谁改了什么 | 表里有 `updated_at` 但无操作者；要做审计需加列 |
| 门户 token 不过期 | 链接泄露长期有效 | M6 候选（过期/撤销/访问日志） |
| 定义页没有"反向同步" | 服务端 → 本地不可导出 | 按需再加（契约已支持读全量） |

---

## 6. 复现

```powershell
# 1) 服务端（带 /definitions）
java -jar dbserver/target/slackerdb-dbserver-0.2.2-standalone.jar start `
  --port 4409 --portX 8409 --data m0 --data_dir dbdesk/target/m0db

# 2) 契约测试
mvn -B -pl dbserver -am test "-Dtest=DefinitionsContractApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"

# 3) 控制台 → 服务端后端测试
mvn -B -Pdbdesk -pl dbdesk -am test "-Ddbdesk.management.url=http://127.0.0.1:8409" `
  "-Dtest=ServerDefinitionBackendTest"

# 4) 服务端模式的控制台（手工验收迁移/门户）
java -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8093 --no-server `
  "-Ddbdesk.management.url=http://127.0.0.1:8409" "-Ddbdesk.definitions.backend=server"
```

---

## 7. 下一步（M6 建议）

- **门户对外**：token 过期 / 撤销 / 访问日志（谁在什么时候看了哪个看板）；
- **多实例共享**：定义存储已经抽象成 backend，接一个"中央实例"或导出/导入即可；
- **定义版本历史**：`payload` 原样存储，加一张 `revisions` 表就能回滚。
