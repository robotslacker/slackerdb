# DbDesk M4 验证报告：图表 / 数据集 / 仪表板 / 数据门户

> 范围：2026-10-22 评审定的四项（定制化图表、数据集、仪表板、数据门户）。
> 结论：**M4-1…M4-4 全部完成**，控制台全量 **136/136 绿**（其中 M4 新增 44 个用例）。
> 四层的地基是"数据集"：图表引用数据集、仪表板引用图表、门户引用仪表板，**SQL 只存在数据集一处**。

---

## 1. 交付物（四层）

| 层 | 位置 | 职责 |
|---|---|---|
| **数据集** | `access.dataset` / `ui.DatasetsView`（`/datasets`） | 命名查询 + `:name` 参数 + 列语义（dimension/measure）；只读、限行、参数绑定 |
| **图表** | `access.chart` / `ui.ChartsView`（`/charts`） | 引用 datasetId + 类型/X/Y/分组/聚合；生成 ECharts option |
| **仪表板** | `access.dashboard` / `ui.DashboardsView`（`/dashboards`） | 12 列栅格卡片 + 全局筛选；逐卡渲染、单卡失败不影响其它 |
| **门户** | `access.portal` / `ui.PortalsView`（`/portals`）、`ui.PortalView`（`/portal/{token}`） | 只读分享链接（128 位 token）+ 自动刷新；无侧边栏、无编辑器 |

存储：`~/.dbdesk/{datasets,charts,dashboards,portals}.json`，全部原子写、坏定义跳过、同名拒绝；
可用 `-Ddbdesk.<kind>.file=` 覆盖（测试与 CI 用这个隔离数据）。

---

## 2. 实测数据（本机 m0 库，100 万行）

| 场景 | 结果 |
|---|---|
| 数据集执行：`select id % 10, count(*) from m0_probe group by 1`（扫描 100 万行） | **8–9 ms**，返回 10 个点（首跑 120 ms 含建连） |
| 数据集执行：拉明细 `select id from m0_probe` | 12 ms **被 2000 行上限截断**（`truncated=true`） |
| 图表预览（2 分类 / 1 序列） | 端到端"点预览 → 出图"在本机为**几十毫秒**量级 |
| 看板刷新（1 张卡片） | 4–76 ms（含数据集执行 + option 生成 + SSR 更新） |

> 结论：**聚合下推到 SQL** 之后，浏览器只拿到个位数~几千个点；这是"看板不卡"的根本原因，
> 而不是靠前端优化。

---

## 3. 设计决策（以及为什么）

1. **先做数据集**：图表编辑器先做的话，SQL 会被塞进每个图表定义里，口径改一次要满世界改。
2. **图表存语义、不存 ECharts option**：存"line / x=month / y=[amount] / 按 g 分组"，
   option 渲染时生成 —— 换渲染库或升级 ECharts 不用迁数据。
3. **参数一律 `:name` → `?` 绑定**：注入值只是值（有专门用例），且仪表板筛选能天然下发。
4. **数据集只读 + 限行**：单条 SELECT/WITH，多语句与写语句直接拒绝；默认 5000 行上限、撞上限标记 `truncated`。
5. **看板用 12 列栅格 + 行高**，坐标钳位到合法范围：不做自由像素拖拽（窗口一变就错位，调试成本高）。
6. **逐卡容错**：一张卡片的数据集被删/报错，只在该卡显示错误，其余照常 —— 运维看板不能"一块坏整页白"。
7. **门户只读靠"没有东西可点"**：不套 MainLayout（无导航）、不加载编辑器；
   浏览器用例直接断言 `sql-editor` 数 = 0、`vaadin-side-nav-item` 数 = 0。
8. **本地文件优先、按可迁移设计**：定义是稳定 id + `updatedAt` + 整段 JSON；
   要搬到服务端（M5）时只换存储实现，不动数据形状与调用方。

---

## 4. 验收证据（M4 新增 44 个用例）

| 层 | 用例 | 数量 | 验证内容 |
|---|---|---|---|
| 数据集 | `DatasetStoreTest` | 7 | 增删改查、同名拒绝、坏文件降级、原子写无 `.tmp` |
| 数据集 | `DatasetCompileTest` | 5 | `:name`→`?`、字符串/注释/`::` 不误伤、只读校验 |
| 数据集 | `DatasetRunnerTest` | 5 | 参数绑定与默认值、注入防护、行数截断、写语句拒绝、WITH 聚合 |
| 数据集 | `DatasetsViewTest` | 1 | 浏览器：新建 → 试跑 → 推断列 → 保存 → 刷新仍在 → 删除 |
| 图表 | `ChartDataTest` | 5 | 分类顺序、分组拆序列、聚合（sum/none）、缺列报错、饼图无 X |
| 图表 | `ChartOptionsTest` | 3 | 折线有坐标轴、饼图点集、失败只给标题 |
| 图表 | `ChartsViewTest` | 1 | 浏览器：选数据集 → 预览出 canvas → option 含 series → 保存 → 刷新仍在 |
| 仪表板 | `DashboardStoreTest` | 5 | 增删改查、同名拒绝、坐标钳位、追加卡片、坏文件降级 |
| 仪表板 | `DashboardDataTest` | 3 | 默认筛选、覆盖筛选下发、坏卡片不影响好卡片（真库） |
| 仪表板 | `DashboardsViewTest` | 1 | 浏览器：加卡片 → 刷新出 canvas → 保存 → 刷新仍在 → 删除 |
| 门户 | `PortalStoreTest` | 7 | token 随机/唯一、按 token 查（大小写不敏感）、删除即失效、刷新钳位、坏文件降级、排序 |
| 门户 | `PortalViewTest` | 1 | 浏览器：发布 → 只读页出图（editors=0 / nav=0）→ 删除后链接失效 |
| **合计** | — | **44** | 控制台全量 136/136 绿 |

---

## 5. 已知边界

| 限制 | 影响 | 处置 |
|---|---|---|
| 服务端对**无类型参数列**（`select :p as x`）给不出可靠列名/类型，pgjdbc 取元数据会断言失败 | 数据集列推断失败、图表映射不到列 | 约定：参数放在有类型的上下文（`where col = :p`）或显式 `cast(:p as integer)`；`DatasetRunner` 已对类型名做容错 |
| 定义存在**本机文件** | 换台机器看不到、多人不能共享、无审计 | M5：搬到服务端（接口与数据形状已按可迁移设计） |
| 门户 token **无过期、无频率限制** | 链接泄露即长期可看 | 先内网用；要收紧时加"过期时间/撤销/限流"，数据模型不用改 |
| 看板卡片位置**不能拖拽** | 调布局要改数值（默认自动排布） | 先用默认排布 + 移除/添加；要拖拽再加前端交互 |
| 图表类型仅 line/bar/pie/scatter，无样式面板 | 复杂可视化做不了 | 先覆盖 80% 场景；样式后续进 `Chart.options` |
| 10 分钟级自动刷新 | 门户看板不是实时大屏 | 需要实时另做（推送/短轮询），不在 M4 范围 |

---

## 6. 复现

```powershell
# 1) 服务端 + 控制台（用隔离的测试存储，避免污染 ~/.dbdesk）
java -jar dbserver/target/slackerdb-dbserver-0.2.2-standalone.jar start `
  --port 4409 --portX 8409 --data m0 --data_dir dbdesk/target/m0db

java -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8090 --no-server `
  "-Ddbdesk.datasets.file=dbdesk/target/it-datasets.json" `
  "-Ddbdesk.charts.file=dbdesk/target/it-charts.json" `
  "-Ddbdesk.dashboards.file=dbdesk/target/it-dashboards.json" `
  "-Ddbdesk.portals.file=dbdesk/target/it-portals.json"

# 2) 一键跑 M4 全部用例
mvn -B -Pdbdesk -pl dbdesk -am test `
  "-Ddbdesk.ui.url=http://127.0.0.1:8090/" `
  "-Ddbdesk.it.url=jdbc:postgresql://127.0.0.1:4409/m0" `
  "-Dtest=Dataset*,Chart*,Dashboard*,Portal*,DatasetsViewTest,ChartsViewTest,DashboardsViewTest,PortalViewTest"
```

---

## 7. 本阶段新增/复现的坑

| 坑 | 表现 | 办法 |
|---|---|---|
| Playwright 谓词里直接 `.textContent` | 元素未渲染时抛 TypeError，**Playwright 立刻失败而不是重试** | 谓词先判空：`const el = document.querySelector(...); return !!el && ...` |
| Grid 单元格断言 | `document.querySelectorAll`（evaluate 内）不穿透 shadow DOM | 用 Playwright locator（会穿透）或扫描 `vaadin-grid-cell-content` |
| pgjdbc 元数据 | `getColumnTypeName` 对 unknown 类型抛 `AssertionError`（不是 SQLException） | 单独 try/catch，降级按 JDBC 类型推断 |
| 状态被后续渲染覆盖 | 载入后自动渲染把"已载入"改成"预览成功/失败" | 先渲染、再写状态；失败信息不被覆盖 |
| 饼图分类两次计算 | 分类键与分组键对不上，整列 null | 行分类值只算一次，后续复用 |

---

## 8. 下一步（M5 建议）

**把四类定义从本地文件搬到服务端**，让"数据门户"真的能分发给别人：

- 新增能力标志 `definitions`（`/capabilities`），控制台按能力选择存储后端（文件 / 服务端）；
- 服务端提供 `/definitions/{kind}` 的 CRUD（kind = datasets / charts / dashboards / portals），
  payload 就是现在文件里的那段 JSON，用 `sysaux` schema 存表（含 `updated_at` 做乐观并发）；
- 控制台侧抽 `DefinitionBackend` 接口，两种实现（`FileBackend` / `ServerBackend`），
  页面代码不动 —— 这是 M4 全程按"稳定 id + updatedAt + 整段 JSON"设计换来的。
