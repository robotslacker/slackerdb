# dbDesk 实用化总体方案

> 状态：规划稿（2026-12-08）。定位：slackerdb 的客户端与管理工具，内部使用，**不考虑任何安全特性**（无登录、无鉴权、无 token 校验）。
> 目标：把当前偏演示的 dbDesk 变成日常可用的工具，重点是 **SQL 控制台** 与 **仪表板 / 门户**。

---

## 1. 现状分析

### 1.1 模块概览

| 区域 | 现有内容 | 评价 |
|---|---|---|
| SQL 工作台 | `SqlWorkbenchView` + `QueryPanel` + CodeMirror 6（`sql-editor.ts`，仅 `@codemirror/lang-sql` 关键字高亮/补全） | 可用；无库表列补全、无格式化 |
| 运维管理 | 集群、实例、备份、日志、调度、插件、MCP、数据服务、导入、AI Chat | 已基本可用，本方案不动 |
| BI 链路 | 数据集 → 图表 → 仪表板 → 门户 四层（`access/dataset`、`chart`、`dashboard`、`portal`） | **演示性质**，是本方案的改造重点 |
| 定义存储 | `DefinitionBackend`（file / server 两种实现），服务端 `DefinitionService` 按 kind 存整段 JSON，kind 白名单 `datasets/charts/dashboards/portals` | 机制可复用，kind 需调整 |
| 前端资源 | `package.json` 已含 `echarts 5.6.0`（按需引入 line/bar/pie）、`codemirror`；Vaadin production bundle 打进 jar | 运行期已离线；新增 npm 依赖需同步进 `offline-package-maven-plugin` 的 `NpmCollector` |

### 1.2 现有 BI 链路的问题

1. **数据集绕开了 API 通道**：`DatasetRunner` 直接用 pgjdbc 执行 SQL，与 dbserver 已有的数据服务（`/api/{version}/{name}`，带缓存、`filter`、超时控制）是两套口径。
2. **服务端渲染**：`DashboardData` 在 Java 侧逐卡片 取数 → `ChartData` 聚合 → `ChartOptions` 生成 option，再整体推给浏览器。联动、单组件刷新、导出都只能走 Vaadin 往返，做不出"前端内存级"的交互。
3. **布局不可拖拽**：12 列栅格靠表单填 `x/y/w/h`。
4. **图表类型少**：只有 line/bar/pie/scatter，没有 KPI、表格、筛选器、树，也没有原生 option 模式。
5. **门户只是"一个仪表板 + 一个 token"**：没有菜单、没有多仪表板、没有发布/撤销发布的概念（只有 revoke）。
6. **刷新粒度**：只有门户级 `autoRefreshSeconds`，组件不能各自配置。
7. **导出**：只有 `getRenderedDataUrl()`（PNG），没有 SVG / Excel / 打印。

---

## 2. 目标架构

### 2.1 核心决定：仪表板运行时整体搬到浏览器

```
┌──────────────────── 浏览器 ────────────────────┐
│ <desk-dashboard>  (Vaadin custom element, TS)  │
│  ├─ GridStack 布局（编辑态可拖拽 / 浏览态静态）    │
│  ├─ Widget 注册表：line bar pie scatter kpi     │
│  │   table filter tree custom(原生 option)       │
│  ├─ DataStore：按 (服务, 参数) 取数 + 去重 + 缓存  │
│  ├─ LinkageBus：内存级联动（选择 → 过滤 → 重绘）   │
│  ├─ RefreshScheduler：每组件独立定时器            │
│  └─ Export：SVG / Excel / 打印 / PDF             │
└───────────────┬────────────────────────────────┘
                │ fetch 同源 /desk/data/{version}/{name}
┌───────────────▼──── dbDesk (Spring + Vaadin) ───┐
│ DataProxyController：原样转发到 dbserver /api/* │
│ 定义存储：dashboards / portals（DefinitionBackend）│
│ 编辑器 UI（Vaadin Java）：仪表板设计器、门户设计器  │
│ 路由：/p/{publishPath} 门户运行页                 │
└───────────────┬────────────────────────────────┘
                │ HTTP
        dbserver 数据服务 /api/{version}/{name}
```

理由：

- 联动要求"前端内存级过滤"，数据必须在浏览器里；
- 每个组件独立刷新，用浏览器定时器 + fetch 最简单，不占 Vaadin 会话推送；
- SVG 导出、打印都依赖浏览器里的 ECharts 实例；
- Java 侧只剩"保存定义"和"转发数据"，服务端逻辑大幅变薄。

**同源代理**（`/desk/data/**` → dbserver `/api/**`）而不是浏览器直连 dbserver：避免跨域、门户页不需要知道 dbserver 地址，切换连接时只改 dbDesk 一处。代理不做任何鉴权（内部工具）。

### 2.2 Vaadin 与前端的分工

| 层 | 负责 | 不负责 |
|---|---|---|
| Java（`ui`、`access`） | 定义的增删改查、编辑表单、服务列表、发布路径管理、代理 | 取数、聚合、生成 option |
| TS（`frontend/src/dashboard/*`） | 布局、取数、字段映射、联动、刷新、渲染、导出 | 持久化 |
| 接口 | 属性 `definitionJson`（Java → TS）、属性 `mode`（edit/view）；事件 `layout-changed`、`widget-selected`（TS → Java） | — |

`ArchitectureTest` 增加规则：dashboard / portal 相关类不得依赖 `java.sql`（防止回退到直连 JDBC）。

### 2.3 数据端点归属

代理需要知道转发到哪个 dbserver。门户访问者没有 dbDesk 会话（也就没有 `ConnectionManager` 里的当前连接），所以端点不能取自会话：

- 仪表板定义里存 `endpoint`（dbserver 管理口地址，如 `http://10.0.0.5:8080`），为空时取"保存定义所在的 dbserver"（server 后端）或 dbDesk 全局默认端点（file 后端）；
- 代理路径带仪表板 id：`/desk/data/{dashboardId}/{version}/{name}`，由代理查定义得到端点，浏览器不接触 dbserver 地址；
- 设计器里切换端点后，"试取数"立即生效。

---

## 2A. Vaadin 技术路线可行性评估

结论先行：**Vaadin Flow 能完成本方案的全部功能，前提是采用"Vaadin 做外壳与编辑器、重交互放进 TS 自定义元素"的分工**（即 2.1 的架构）。如果试图用 Vaadin Java 组件直接实现仪表板运行时（每次联动/刷新都走服务端往返），联动延迟、刷新开销、导出都会出问题——这是路线的边界，而不是 Vaadin 做不到。

仓库里已有可行性证据：`chart-view.ts`（ECharts）与 `sql-editor.ts`（CodeMirror）都是"本地 npm + 自定义元素 + `@JsModule` 包装"，并已打进 production bundle 离线运行；`QueryPanel` 已验证"后台线程 + `@Push` + `ui.access`"不占 UI 锁。

### 2A.1 逐项评估

| 功能 | 实现位置 | 依赖 Vaadin 的点 | 风险 | 验证 |
|---|---|---|---|---|
| ECharts 全部组件 + 自定义 option | TS 元素 | `@NpmPackage` / `@JsModule`，已有先例 | 低 | S4 |
| GridStack 拖拽布局 | TS 元素 | 无（元素内部自管 DOM） | **中**：GridStack 依赖全局 CSS，与 Aura 主题、shadow DOM 的关系需实测（CodeMirror 已踩过同类坑）；组件面板必须放在同一元素内，不跨 Vaadin 组件做拖放 | S0-1 |
| 设计器配置抽屉（Java 表单）与画布同步 | Java + TS | 属性/方法调用：`element.callJsFunction("updateWidget", json)`；事件 `layout-changed`、`widget-selected` 回 Java | 低：只需避免每次改动整体重设 `definitionJson`（会重建全部图表），改为按组件增量调用 | S0-2 |
| 取数 / 联动 / 刷新 | TS 元素 + 同源代理 | 代理是 Spring `@RestController`，与 Vaadin servlet（映射 `/*`）共存 | **中**：本模块目前没有任何 REST 控制器，需确认 Vaadin 25 下 `/desk/**` 不被 Vaadin 路由吞掉，且不需要 Vaadin 会话 | S0-3 |
| 数据传输量 | 浏览器 ↔ 代理 | 不经过 Vaadin UIDL | 低：大结果集不进 Vaadin 会话内存，也不受推送消息大小影响 | S0-3 |
| SVG / Excel 导出 | TS 元素 | 无（Blob + `<a download>`） | 低 | S4 |
| 打印 / PDF | TS + 打印 CSS | 门户页不套 `AppLayout`；Vaadin 自带的加载条、重连提示需在 `@media print` 中隐藏 | 低 | S4 |
| 门户运行页 `/p/{path}/{menuId}` | Vaadin 路由 + 菜单（`SideNav` 支持多级） | 每位访问者占一个 Vaadin 会话 | **中**：大屏长期挂着时，dbDesk 重启或会话失效会出现"会话过期"提示且不自动恢复；需配置自动重载（会话过期即刷新页面）并实测 24h 挂机 | S0-4 |
| 门户并发访问 | 同上 | 会话内存 | 低：门户页 Java 侧只有菜单与一个元素，数据不进会话；内部工具访问量小 | S0-4 |
| SQL 补全（服务端建议） | CodeMirror + 后端接口 | **不走** `@ClientCallable`：Vaadin 同一会话的请求串行处理，按键级调用会和其它 UI 交互互相排队；改为 REST 接口 `/desk/sql/complete` | 中 → 低（换成 REST 后） | S1 + S0-3 |
| SQL 格式化 | 前端或后端 | 同上 | 低 | S2 |
| 离线多平台包 | Vaadin production build | `forceProductionBuild`，新依赖需进 `NpmCollector`；构建机需 npm 缓存 | **中**：每加一个 npm 包都要走一遍离线收集与三平台构建 | S0-5 |

### 2A.2 不选的替代路线

- **整体改用 Hilla / React 前端**：功能上同样可行，但现有 20+ 个 Java 视图要重写，收益只在仪表板一处。不选。
- **门户做成脱离 Vaadin 的纯静态页**：省会话，但要为 `<desk-dashboard>` 单独建一套 Vite 构建、与 Vaadin bundle 分离维护。先用 Vaadin 路由；若 S0-4 证明长期挂机不可靠，再作为退路。

---

## 3. 架构调整：删除"数据集"

### 3.1 删除清单

| 位置 | 处理 |
|---|---|
| `access/dataset/*`（`Dataset`、`DatasetStore`、`DatasetRunner`） | 删除 |
| `ui/DatasetsView`、导航项 `datasets` | 删除 |
| `access/chart/ChartData`、`ChartOptions`、`ChartStore`、`ui/ChartsView` | 删除（字段映射与 option 生成迁到 TS；图表不再是独立定义，见 3.2） |
| `access/dashboard/DashboardData` | 删除（不再服务端渲染） |
| `access/definitions/DefinitionMigration` 中 datasets/charts 部分 | 删除 |
| dbserver `DefinitionService.KINDS` | 改为 `dashboards`, `portals` |
| i18n 中 `dataset.*`、`chart.*` 相关 key、对应测试 | 删除 |

**不做旧定义迁移**：内部工具，旧的数据集/图表/仪表板定义直接作废（服务端表里残留行可在升级时一次性 `delete where kind in ('datasets','charts')`）。

### 3.2 新数据模型

组件（widget）直接内嵌在仪表板定义里，不再有独立的"图表"定义。所有组件的数据来源只有一种：**数据服务**。

```jsonc
// kind = dashboards
{
  "id": "…", "name": "销售看板", "updatedAt": "…",
  "grid": { "columns": 12, "cellHeight": 80 },
  "refreshPaused": false,
  "widgets": [
    {
      "id": "w1", "type": "bar", "title": "各区域销售额",
      "layout": { "x": 0, "y": 0, "w": 6, "h": 4 },
      "source": {
        "service": "salesByRegion", "version": "1.0", "method": "GET",
        "params": { "year": "2026" }          // 传给 /api/{v}/{name}
      },
      "mapping": { "x": "region", "y": ["amount"], "series": null },
      "options": { "stack": false, "labels": true },   // 组件级可选项
      "optionOverride": null,                 // 合并到生成的 option 之上
      "refreshSeconds": 60,                   // 0 = 关闭自动刷新
      "linkage": { "emit": true, "listen": true, "fields": null }
    }
  ]
}
```

```jsonc
// kind = portals
{
  "id": "…", "name": "经营门户",
  "publishPath": "sales",                     // null = 未发布
  "title": "经营分析", "logo": null,
  "menu": [
    { "id": "m1", "label": "总览", "dashboardId": "d1" },
    { "id": "m2", "label": "销售", "children": [
        { "id": "m21", "label": "区域", "dashboardId": "d2" },
        { "id": "m22", "label": "产品", "dashboardId": "d3" } ] }
  ],
  "defaultMenuId": "m1"
}
```

---

## 4. 功能设计

### 4.1 组件清单与数据约定

API 返回的是 `columnNames / columnTypes / dataset`（行数组）。前端统一先归一成**行对象数组**：

```js
// /api/1.0/salesByRegion 的返回
{ columnNames: ["region","amount"], dataset: [["华东",120],["华北",80]] }
// 归一后
[{ region: "华东", amount: 120 }, { region: "华北", amount: 80 }]
```

各组件只通过 `mapping` 声明"哪个字段扮演什么角色"：

| 组件 | mapping | 数据形态要求 |
|---|---|---|
| 折线 `line` / 柱状 `bar` | `x`（类目字段）、`y`（一个或多个数值字段）、`series`（可选，分组字段，按其取值拆多条线） | 每行一个点；同一 (x, series) 多行时按 `aggregate`（sum/avg/count/min/max/none）合并 |
| 饼图 `pie` | `name`、`value` | 每行一个扇区 |
| 散点 `scatter` | `x`、`y`（数值）、`size`、`series`（可选） | 每行一个点 |
| KPI 指标卡 `kpi` | `value`、`compare`（可选，对比值）、`label`（可选） | 取第一行；`format` 选项控制千分位/百分比/单位 |
| 数据表格 `table` | `columns`（可选，默认全部列，可改显示名/宽度/格式） | 原样展示，前端分页/排序 |
| 全局筛选器 `filter` | `field`（要筛的字段）、`optionsFrom`（可选：另一个服务提供候选值） | 控件类型：下拉（单/多选）、日期区间、文本；只产生联动选择，不显示数据 |
| 树 `tree` | 父子表：`id`、`parent`、`name`、`value`；或路径式：`path`（`a/b/c`）、`value` | ECharts `tree` / `treemap`（`options.style` 切换） |
| 高级自定义 `custom` | 无 mapping | 见 4.2 |

完整约定（含类型转换、空值、时间字段、超限行为、每种组件的样例 JSON 与样例服务 SQL）写在专门文档 **`docs/DBDESK-WIDGET-DATA-GUIDE.md`**（阶段 D2 交付）。

### 4.2 高级自定义模式

- 用户直接写原生 ECharts option JSON；
- 数据注入点约定：option 中出现字符串 `"$rows"` 的位置替换为归一后的行对象数组，`"$columns"` 替换为列名数组，`"$col:amount"` 替换为该列的值数组；最常用写法是配合 ECharts `dataset.source: "$rows"` + `encode`；
- 不支持 JS 函数（option 是 JSON，`formatter` 只能用字符串模板）——不做 eval；
- 自定义组件同样参与刷新、导出；联动只作为**接收方**（过滤后的 `$rows` 重新注入），不发出选择。

### 4.3 拖拽布局

- 依赖：`gridstack`（MIT）本地 npm，打入 Vaadin production bundle，**禁止 CDN**；
- `<desk-dashboard mode="edit">`：可拖动、可缩放、可从组件面板拖入新组件；每次变更触发 `layout-changed`，Java 侧去抖后保存；
- `mode="view"`（门户、预览）：`grid.setStatic(true)`；
- 窄屏（< 768px）GridStack 自动单列；
- 组件尺寸变化时调用 `echart.resize()`（ResizeObserver，沿用现有 `chart-view.ts` 的做法）。

### 4.4 联动（前端内存级）

- **选择**：`{ sourceWidgetId, field, values: [...] }`。点击柱/扇区/散点/表格行/树节点，或操作筛选器，都发出选择；再次点击同一项取消；仪表板工具栏有"清除全部联动"；
- **过滤**：其它组件若其数据含同名字段（或在 `linkage.fields` 里显式映射了字段名），则对**已缓存的行**做 `field IN values` 过滤后重新生成 option、重绘；**不重新请求服务**；
- 多个选择之间为 AND；同一字段的新选择覆盖旧选择；发出选择的组件自身不被过滤，只高亮；
- 每个组件可关闭 `emit` / `listen`；
- **边界**：联动只能过滤已到达浏览器的数据。服务返回被截断（行数上限，默认每组件 50,000 行，可配置）时，组件右上角显示"数据已截断，联动结果可能不完整"。需要按条件回源的场景，通过 `source.params` 绑定筛选器值来做（后续可选，不在首期）。

### 4.5 自动刷新

- 每组件 `refreshSeconds`（0 = 关闭；下拉 0/10/30/60/300/600/自定义）；
- 仪表板级"暂停全部刷新"开关；
- 页面隐藏（`visibilitychange`）时暂停，回到前台立即补刷一次；
- 同一时刻多个组件引用**同一服务 + 同一参数**时只发一次请求（DataStore 按键合并 in-flight 请求）；
- 刷新后保留当前联动选择，在新数据上重新过滤；
- 刷新失败：组件保留旧数据并显示错误角标，不清空。

### 4.6 导出与打印

| 能力 | 方案 |
|---|---|
| 组件导出 SVG | 运行时用 Canvas 渲染；导出时用当前 option 在 SSR 模式的 SVG 实例（`echarts.init(null, null, {renderer:'svg', ssr:true})`）上重绘，取 `renderToSVGString()` 后销毁。KPI 用简单 SVG 模板生成；表格不提供 SVG（S4 已验证） |
| 组件导出 Excel | 导出**当前过滤后的行**（所见即所得），浏览器端生成 xlsx。S4 选定 `write-excel-file`（MIT，懒加载 77 KB，10 万行 0.5 s），锁定版本 |
| 仪表板打印 | 独立打印页：每个组件导出为 SVG 图片，按原 12 列布局放进 CSS Grid（`break-inside: avoid`），在隐藏 iframe 中 `print()`。不在 Vaadin 页面上直接打印（满高布局只能打出第一屏）（S4 已验证：12 个组件 → 3 页 A4 横向，无截断） |
| 仪表板导出 PDF | 走同一套打印样式，浏览器打印对话框选"另存为 PDF"。**不引入** jsPDF/html2canvas（栅格化、体积大、中文字体问题多）。如果后续确需"一键生成 PDF 文件"，再评估 |

### 4.7 门户

- **结构**：门户 = 多级菜单树（不限层级，界面建议 ≤ 3 级），**叶子菜单**绑定一个仪表板；
- **运行页** `/p/{publishPath}`：左侧（或顶部）菜单 + 右侧 `<desk-dashboard mode="view">`；URL 带菜单 id（`/p/sales/m21`），可直接收藏某个页面；不套 `MainLayout`（不出现管理导航）；
- **发布**：为门户配置 `publishPath`（字母数字与 `-`，全局唯一），保存即生效；
- **撤销发布**：清空 `publishPath`，原地址立刻返回"门户未发布"页；
- 现有 token 机制、`revoked` / `expiresAt` 字段全部移除；
- 门户设计器：菜单树编辑（增删、拖动排序、改名、选仪表板）、预览、发布/撤销按钮、复制访问地址。

### 4.8 SQL 控制台

见第 5 章 Spike 的结论再定实现。目标能力：

1. 补全：关键字、函数、库/表/列（随光标上下文）。`sql_auto_complete` 为主来源；`schema.`、`别名.` 两种上下文由客户端用 `information_schema` + 本语句别名解析补足；`suggestion_start` 是 UTF-8 字节偏移，客户端换算（S1）；
2. 格式化：选区或全文，快捷键 `Shift+Alt+F`，用 `duckdb_format_sql`（支持 `keyword_case`、`indent_size`）；裸写的 PL/SQL 块跳过；它不做语法检查（S2）；
3. 两者都来自 DuckDB 的 `autocomplete` 扩展，**slackerdb 默认没有**：随 dbInstall 的扩展目录分发（与 httpfs、ducklake 同一机制），并加入打包脚本的必需扩展清单；服务端没有该扩展时补全退回纯 `information_schema`，格式化按钮置灰；
4. 经 pgwire 在当前连接的 slackerdb 上执行，dbDesk 不内嵌 DuckDB。

---

## 5. 前置验证（Spike，阶段 D0）

每项产出一页结论写入 `docs/DBDESK-SPIKE-RESULTS.md`，含实测命令与输出。**S0 最先做**：它决定 2A 的结论是否成立；任何一项失败，先修订架构再继续。

### S0：Vaadin 路线验证

> **状态（2026-12-08）：macOS 上通过**，路线成立，架构不需修订。24 h 挂机与 Windows / Linux 断网构建待测试机。详见 `docs/DBDESK-SPIKE-RESULTS.md`；由此确定的实现约束：仪表板运行时用 light DOM、GridStack 网格外包一层容器、拖入源带尺寸。

在 dbdesk 里做一个最小原型页（不进正式导航），逐项验证 2A.1 中标"中"的风险：

1. **GridStack 嵌入**：`<desk-dashboard>` 内含组件面板与 GridStack 画布，light DOM 与 shadow DOM 两种方案各试一次；在 Aura 主题下拖拽、缩放、拖入、`static` 切换、窄屏单列都正常；ECharts 随格子缩放正确 `resize`。
2. **Java ↔ TS 增量同步**：Java 表单改一个组件的配置 → 只有该组件重绘（其它组件实例不重建，可通过 ECharts 实例 id 不变来验证）；拖拽后 `layout-changed` 事件在 Java 侧去抖保存。
3. **REST 与 Vaadin 共存**：新增 `@RestController`（`/desk/data/**`、`/desk/sql/complete`），无 Vaadin 会话（curl 直接调）可用；Vaadin 路由、`/p/**` 不受影响；代理转发 10 万行结果的耗时与 dbDesk 内存占用。
4. **门户长期挂机**：一个已发布门户 `/p/{path}`（D1 起；原型 `/p/demo` 已删除）挂 24h，期间重启 dbDesk 一次、断网一次，页面能自动恢复（会话过期自动重载），组件刷新不中断。
5. **离线构建**：加入 gridstack、Excel 库、sql-formatter 后，`NpmCollector` 收集齐全，断网环境在 Windows / Linux x64 / Linux AArch64 / macOS 上完成 production 构建并运行。

### S1：DuckDB 2.0.1.0 SQL 补全

> **状态：可用，需分发 `autocomplete` 扩展。** 经 slackerdb 服务端调用待测试机（本机加载下载的扩展被权限策略拦下）。

- 验证 `autocomplete` 扩展的 `sql_auto_complete('select * from my_t')` 是否可用：
  - 能否经 slackerdb 的 pgwire 调用（表函数、结果列 `suggestion` / `suggestion_start`）；
  - 是否随 slackerdb 内置/离线可加载（Windows x64、Linux x64/AArch64、macOS）——与集群 PoC 中"CI 构建扩展"的问题同类，需确认离线包里带上；
  - 对 slackerdb 的 catalog（含 attach 的库、schema）补全是否正确；
  - 延迟：单次调用 < 50 ms 才适合按键触发。
- 前端接法：CodeMirror `autocompletion({ override: [source] })`，source 调 REST 接口 `/desk/sql/complete` 取建议（不用 `@ClientCallable`，原因见 2A.1）。接口需知道当前连接：由 Java 把当前连接 id 作为属性写给编辑器元素。
- **回退方案**：`@codemirror/lang-sql` 的 `schema` 选项 + `MetadataReader`（information_schema）一次性加载库表列，纯前端补全。

### S2：DuckDB 2.0.1.0 SQL 格式化

> **状态：采用 `duckdb_format_sql`**（2.0.1 新增，同在 `autocomplete` 扩展里，保留注释、支持 DML/DDL/多语句）。以下 `json_serialize_sql` 的预期限制已证实，不采用；`sql-formatter` 回退方案取消。

- DuckDB 没有专门的格式化函数；候选是 `json_serialize_sql` → `json_deserialize_sql` 往返：
  - 预期限制：只支持 SELECT、输出为单行规范化 SQL、**丢失注释**、可能改写写法（大小写、括号、隐式转换）；
  - 需验证 2.0.1.0 中这几点是否有变化，以及是否有新的 pretty-print 能力。
- 判定标准：只要丢注释或不能多行缩进，就**不作为默认格式化器**；可保留为"规范化 SQL"的附加动作。
- **回退方案**：本地 npm `sql-formatter`（MIT，有 DuckDB 方言），纯前端执行。

### S3：GridStack × Vaadin custom element × 离线打包

> **状态：并入 S0，通过。**

- GridStack 放在 custom element 的 light DOM 还是 shadow DOM（CSS 注入方式，参考 `sql-editor.ts` 中 CodeMirror 与 Aura 主题冲突的教训）；
- 拖拽、缩放、组件拖入、`static` 切换、窄屏单列；
- `mvn -Pproduction` 打包后在**断网**环境运行正常；`NpmCollector` 收集到新依赖。

### S4：ECharts 导出与 Excel 库

> **状态：通过。** ECharts 升级 6.1.0；SVG 用 SSR 重绘；Excel 用 `write-excel-file`；打印走独立打印页。

- ECharts 升级到当前 5.x 最新或 6.x（评估 API 变化）；按需引入新增的 scatter / tree / treemap / SVGRenderer 后 bundle 体积；
- 离屏 SVG 导出中文字体、主题一致性；
- `write-excel-file` vs `exceljs`：体积、中文、数字/日期类型、10 万行耗时；
- 打印样式在 Chrome / Edge 下的分页效果。

---

## 6. 实施阶段

| 阶段 | 内容 | 验收 |
|---|---|---|
| **D0 Spike** | S0（Vaadin 路线）→ S1–S4 | `DBDESK-SPIKE-RESULTS.md` 给出每项的结论与选型；S0 不通过则先修订第 2 章 |
| **D1 架构清理** ✅ | 按 3.1 删除数据集/图表/服务端渲染；`DefinitionService` kind 调整；新增 `DataProxyController`；新模型与 Store | 编译通过、测试通过；导航不再有数据集/图表；代理能转发任意已注册服务 |
| **D2 前端运行时** ✅ | `<desk-dashboard>`、DataStore、Widget 注册表、8 类组件 + custom 模式；`DBDESK-WIDGET-DATA-GUIDE.md` | 用样例服务搭一个含全部组件的仪表板，浏览态正确渲染 |
| **D3 仪表板设计器** ✅ | GridStack 编辑态；组件面板；组件配置抽屉（选服务 → 填参数 → 试取数预览 → 字段映射 → 样式 → 刷新 → 联动）；保存 | 纯拖拽 + 表单完成一个仪表板，无需写 JSON（custom 除外） |
| **D4 联动 + 刷新** ✅ | LinkageBus、筛选器组件、RefreshScheduler、请求合并 | 4.4 / 4.5 中所列行为逐条有测试 |
| **D5 导出 + 打印** ✅ | SVG、Excel、打印、PDF | 每类组件导出可打开；A4 横向打印不截断 |
| **D6 门户** ✅ | 菜单树模型与设计器、`/p/{path}` 运行页、发布/撤销 | 三级菜单门户发布、访问、撤销、重新发布全流程 |
| **D7 SQL 控制台** ✅ | 按 S1/S2 结论实现补全与格式化 | 表/列补全、格式化快捷键可用 |
| **D8 收尾** 🟡 | 离线包三平台验证（Windows、Linux x64/AArch64、macOS）、用户文档（`docs/zh_cn` / `docs/en` 新增 dbDesk 章节）、测试指南 | 测试机按仓库内文档独立完成验证 |

D0 完成前不动 D1 之后的代码；D7 只依赖 D0，可与 D2–D6 并行。

### D1 完成记录（2026-12-08）

- **删除**：`access/dataset/*`、`access/chart/*`、`access/dashboard/DashboardData`、`ui/DatasetsView`、`ui/ChartsView`、原型 `ui/spike/S0PortalView` 及其测试；导航去掉"数据集""图表"；对应 i18n key 全部移除（149 条），换成 D1 的 74 条。
- **服务端**：`DefinitionService.KINDS` = `dashboards, portals`；`/definitions/datasets` 现在返回 400（契约测试已加断言）。
- **模型**：`Dashboard{id, name, endpoint, widgets[不透明 JSON], updatedAt}`、`Portal{id, name, title, publishPath, menu[树], updatedAt}`，存储带 `"format": 2`。没有这个标记的旧定义**不迁移**：列表里忽略，页面提示数量并提供一键删除（`legacyIds` / `purgeLegacy`）。
- **Store**：`DashboardStore` / `PortalStore` 只是 `DefinitionBackend` 的薄封装（文件或服务端由 `DefinitionBackends` 决定）；门户名称、发布路径全局唯一，发布路径 `[a-z0-9][a-z0-9-]{0,62}`。
- **本地文件位置变了**：`~/.dbdesk/<kind>.json` → `<datadir>/definitions/<kind>.json`（跟随 `--datadir`）。旧位置的文件不再读取。
- **代理**（第 2 章的 `DataProxyController`，实现为 `web/DeskApiController`）：`GET|POST /desk/data/{dashboardId}/{version}/{name}`，按仪表板的 `endpoint` 转发，空则用 `dbdesk.data.endpoint`（其次 `dbdesk.management.url`）；未知仪表板 404。`/desk/data/{version}/{name}` 只给 S0 原型设计器用，已随原型在 D5 删除。
- **页面**：`/dashboards` 列表 + 名称/端点 + `<desk-dashboard>` 画布（拖入、移动、缩放即时保存；组件配置抽屉是 D3）；`/portals` 名称/标题/菜单（D1 用 JSON 编辑，D6 换树形设计器）+ 发布/撤销；`/p/{path}/{menuId?}` 多级菜单 + 浏览态仪表板，未发布显示"未发布"。
- **前端**：`exceljs` 移除（S4 结论），离线包里不再有它；`<desk-dashboard>` 文案由 Java 按语言下发（`labelsJson`）；新拖入的组件不再带演示数据源。
- **守卫**：`ArchitectureTest` 新增"仪表板/门户/取数类不依赖 `java.sql`"。
- **验证**：dbdesk 单元测试 166 个通过（86 个需浏览器/服务端的跳过）；dbserver `DefinitionsContractApiTest` 通过；浏览器用例 `D1PortalTest`（导航、按仪表板代理、三级菜单门户发布→访问→撤销→重新发布、重启恢复）与 `S0SpikeTest`、`S4ExportTest` 在 macOS 上全部通过。

### D2 完成记录（2026-12-08）

- **结构**：`desk-dashboard.ts` 只管 DOM / GridStack / ECharts 实例 / 刷新 / 导出；纯逻辑拆到 `frontend/src/desk/`：
  `types.ts`（组件定义）、`data.ts`（归一化、类型、聚合）、`data-store.ts`（取数与请求合并）、`widgets.ts`（组件注册表：9 类组件 → ECharts option 或视图模型）、`custom.ts`（`$rows` 等占位符注入、`optionOverride` 深合并）、`format.ts`。
- **组件**：bar、line、pie、scatter、kpi、table（前端分页/排序）、filter（下拉/多选/文本/日期区间；无数据源时从其他组件取候选）、tree（父子表或路径；tree / treemap）、custom（原生 option）。组件面板列出全部 9 类。
- **取数**：同一服务 + 同一参数的并发请求合并（样例 13 个组件只发 7 个请求）；每组件默认 5 万行上限，超出显示角标；刷新失败保留旧数据、显示 ⚠ 角标；映射错误（字段名不对、未提供的 ECharts 类型）显示在组件内并指出原因。页面回到前台时补刷开了自动刷新的组件。
- **导出/打印**：KPI 与全部图表类组件可导出 SVG；表格按显示列与排序导出 Excel；打印页里表格打印当前页。
- **编辑入口**：仪表板页新增"定义 JSON"对话框（D3 设计器之前配置组件的唯一方式，之后作为高级入口保留），非法定义不落盘。
- **文档与样例**：`docs/DBDESK-WIDGET-DATA-GUIDE.md`；`docs/dbdesk-samples/`（7 个纯 SQL 样例服务、sh/ps1 注册脚本、含全部组件的 `all-widgets.json`）。
- **联动不在 D2**：筛选器只发出 `filter-changed` 事件，按选择过滤其他组件、图表点击发出选择、清除联动属于 D4。
- **验证**：前端单测 32 个（`node:test`）；`D2WidgetsTest` 在门户浏览态逐个断言 13 个组件渲染、请求合并、表格排序、SVG 导出与打印页，错误用例检查映射错误与取数错误只影响本组件；截图人工核对过。

### D3 完成记录（2026-12-08）

- **设计器**：`/dashboards` 改为"列表（可按名称筛选）| 画布 | 组件配置抽屉"。拖入组件自动选中并打开抽屉，点标题栏打开；抽屉按"基本 → 数据 → 字段映射 → 样式 → 刷新 → 联动 → 高级"分段，与定义字段的对应见 `DBDESK-WIDGET-DATA-GUIDE.md` 第 6 章。抽屉改动经 `updateWidget` 增量重绘（ECharts 实例不重建）；新增 `addWidget` / `removeWidget` / `selectWidget` 供复制、删除、高亮。
- **保存方式变了**：D1/D2 的"布局改动即时保存"改为显式**保存** + "未保存"标记；切换仪表板、新建、离开页面（`BeforeLeaveObserver`）前确认。保存按钮在打开仪表板后始终可用（改名后直接点保存也生效）。
- **声明与编辑分离**：`access/dashboard/WidgetSchema`（每类组件的映射角色、选项、默认值、拖入尺寸）驱动表单；`WidgetEdits` 是纯函数的编辑规则（改类型保留兼容映射、默认值不落定义、换服务清参数、树形态切换等）。`WidgetSchemaTest` 对照 `types.ts` 的类型清单、`widgets.ts` 实际读取的选项与映射键、两份资源文件的动态文案键。
- **取数**：`access/data/DataEndpoints`（默认端点，web 层启动时注入，设计器与代理共用）；`access/data/ServicePreview`（试取数，走与浏览器相同的 `ApiForwarder`，返回列、类型、前 20 行、总行数、耗时或错误）。
- **组件 id**：浏览器拖入与 Java 复制都按 `w1`、`w2`…… 取第一个未用的（原来是时间戳）。
- **没做**：S0 原型（`ui/spike/*` 与 `/desk/data/{version}/{name}`）**推迟到 D5 删除**——`S0SpikeTest` / `S4ExportTest` 仍是自动刷新开关、窄屏浏览态、10 万行导出的唯一覆盖，D5 把它们改到真实仪表板上再删。组件参数绑定筛选器仍按第 7 章 #5 不做。
- **验证**：新增 Java 单测 16 个（`WidgetSchemaTest`、`WidgetEditsTest`、`ServicePreviewTest`）；`D3DesignerTest` 只用拖拽与表单搭出柱/线图、带参数的表格、带格式的 KPI，覆盖试取数、映射、改样式不重建实例、改类型、刷新、复制/删除、非法 JSON、未保存确认、保存后重开、离开页面确认，以及端点不可达的提示；浏览器用例 D1/D2/D3/S0/S4 共 18 个连续三轮通过（1 个重启用例按约定手动跑）。

### D4 完成记录（2026-12-08）

- **结构**：联动逻辑是纯模块 `frontend/src/desk/linkage.ts`（`LinkageState`、谓词 `in / contains / between / prefix`、`applyLinkage`、`clickTarget`、`highlightFor`），由 `node:test` 覆盖；`widgets.ts` 的 build 增加 `highlight` 参数（发出者高亮）；`desk-dashboard.ts` 负责点击、重绘与联动条。
- **行为**：按 4.4 / 4.5 实现，细则写进 `DBDESK-WIDGET-DATA-GUIDE.md` 第 7 章与 3.6、3.9。与 4.4 原文相比的补充：Ctrl/⌘ 单击多选；表格按单元格发出（点哪列筛哪列）；路径树按路径前缀筛子孙；筛选器不按自己字段上的选择收窄候选值（否则选一次就换不了），但随其他字段级联；别的组件改了筛选器的字段时控件同步显示。
- **刷新**：仪表板级"暂停 / 恢复自动刷新"放在联动条右侧（有组件开了自动刷新才出现）；恢复时立即补刷。请求合并、页面隐藏暂停、失败保留旧数据在 D2 已有。
- **设计器**：联动段新增"字段对应"（`region=area, month=m` → `linkage.fields`），格式错误就地提示、定义不变。
- **对外**：`<desk-dashboard>` 新增 `getLinkage()`、`clearLinkage()`、`setRefreshPaused()`、`isRefreshPaused()`、事件 `linkage-changed`；Excel 导出改为导出联动过滤后的行（看到什么导什么）。
- **不做**：选择不持久化（刷新页面即清空），不回写到服务参数（第 7 章 #5）。
- **验证**：前端单测 42 个（新增 linkage 10 个）；Java 单测新增字段对应解析；`D4LinkageTest` 两个用例（联动规则逐条 + 请求数不变；自动刷新保留选择、暂停/恢复）；D1–D4、S0、S4 浏览器用例共 20 个连续两轮通过。

### D5 完成记录（2026-12-09）

- **打印分页**：新增纯模块 `frontend/src/desk/print.ts`（`paginate`、`printDocument`，`node:test` 覆盖，含 200 组随机布局"不切组件"的检查）。只在没有组件跨过的行之间分页；连续不可切的一段超过一页时整页缩小行高。打印页第一页带标题、打印时间与联动选择；筛选器打印当前取值；表格打印格子里放得下的行并在页脚写明范围；无数据/出错的组件留位写原因。原来的单一 CSS Grid + `break-inside: avoid` 依赖浏览器分页，无法保证、也无法测试"不截断"。
- **门户页**新增"打印 / PDF"按钮（标题为"门户标题 · 菜单名"）；设计器的按钮 D2 已有。PDF 仍按 4.6 走浏览器"另存为 PDF"，不引入 PDF 库。
- **修复**：窄屏单列时 `getLayout()` 会把 GridStack 临时的 1 列坐标写回组件定义，之后打印（以及设计器里取布局）用的就是错的布局；现在只在 12 列时同步。
- **窄饼图**：组件宽度小于 560 px 时自动隐藏外侧标签、改用图例（`ChartModel.compact`，随组件缩放切换，SVG 导出同规则），解决 D2 以来窄饼图标签被截成"…"的问题。
- **删除 S0 原型**：`ui/spike/*`、临时代理 `/desk/data/{version}/{name}`、`S0SpikeTest`、`S4ExportTest`。它们的覆盖迁到 `D5ExportTest`，改用真实仪表板与门户：10 万行导出（新样例服务 `desk_big`）、浏览态不可拖动、窄屏单列且不回写布局、Aura 样式不受影响、缩放、单组件刷新开与关。shadow DOM 挂载方式不再有测试（正式页面只用 light DOM，代码保留）。
- **文档**：`DBDESK-WIDGET-DATA-GUIDE.md` 新增第 8 章"导出与打印"，3.2 饼图、3.5 表格、第 5 章样例同步。
- **验证**：前端单测 52 个（新增打印分页 9 个、窄饼图 1 个）；dbdesk 单元测试 187 个通过（89 个需浏览器/服务端的跳过）；`D5ExportTest` 5 个用例：每类组件的 SVG/XLSX 按钮下载并校验文件（联动后的行数）、10 万行导出（约 0.5 s，2.3 MB）、14 个组件打印为 4 页且页面与格子都不溢出、PDF 页数一致、门户打印按钮；D1–D5 浏览器用例共 14 个连续两轮通过（1 个重启用例按约定手动跑）。打印页截图人工核对过。
- **测试注意**：Chrome 对同一标签页连续自动下载有次数限制（第 11 次起静默不下载），用例每 8 次下载重新打开页面。

### D6 完成记录（2026-12-09）

- **模型**：菜单节点增加显式的 `group` 标记，空分组也能保存（存储里写 `"children": []`）；D1 的写法（有 children 即分组）照常读取。编辑规则是纯函数 `access/portal/MenuEdits`（添加、删除、改名、绑定仪表板、拖放移动、上移/下移、升级/降级、检查），`MenuEditsTest` 覆盖；不能把分组移进自己的子孙、不能往页面里放子项。
- **设计器**（`/portals`）：JSON 文本框换成菜单树。工具栏有添加页面/分组（选中分组时加在里面，选中页面时加在后面）、上移、下移、升级、降级、删除（连同子项）；支持拖动排序：拖到行的上/下半部放在前/后，拖到分组上放进分组。选中节点后在右侧改名、为页面选仪表板；新页面选了仪表板后默认用仪表板名做菜单名。下方列出问题（未选仪表板、仪表板已删除、空分组、超过 3 级），只提示、不阻止保存和发布。"菜单 JSON"对话框保留为高级入口。
- **保存与确认**：与仪表板设计器一致，改为显式保存加"未保存"标记；切换门户、新建、离开页面前确认。有未保存改动时点发布会先保存。删除门户需要确认，已发布的门户会写明地址将失效。删除仪表板也改为需要确认，并列出菜单引用了它的门户。
- **预览与地址**：新增 `/portal-preview/{门户 id}/{菜单 id?}`，按已保存的版本显示，未发布也能看，顶部有预览横幅。门户已发布时可"复制地址"（按页面的 base URI 拼出完整地址）。
- **运行页**：`/p/{path}` 不带菜单 id 时转到第一个页面，地址可收藏，侧边菜单高亮当前项；空分组不可点击。
- **修复**：发布时如果有未保存的改动，先保存会重新打开门户，地址框被恢复成已保存的值，导致新地址丢失。现在先记下地址再保存。
- **测试**：仪表板设计器画布带 `data-dashboard-id` 属性；`UiTestSupport.setPortalMenuJson` 供 D1/D2/D5 用例快速搭菜单（原来直接填 JSON 文本框）。
- **验证**：dbdesk 单元测试 194 个通过（90 个需浏览器/服务端的跳过）；`D6PortalDesignerTest` 只用设计器（按钮、拖放、表单，不写 JSON）搭三级菜单门户，走完未保存确认 → 保存 → 预览 → 发布 → 复制地址 → 访问（转到第一个页面、高亮、点开第三级）→ 撤销 → 预览仍可用 → 带未保存改动重新发布到新地址 → 删除被引用的仪表板（确认框列出门户，运行页与设计器都提示）→ 删除门户；D1–D6 浏览器用例共 15 个连续两轮通过（1 个重启用例按约定手动跑）。设计器与运行页截图人工核对过。

### D7 完成记录（2026-12-09）

- **结构**：规则是纯函数，取数单独放。`access/sql/SqlContext` 负责光标上下文：当前语句、前缀、`x.` 限定名、本语句 FROM/JOIN/UPDATE/INTO 的表与别名、光标前的关键字，跳过字符串、注释和 `$$`。`access/sql/SqlAssist` 负责合并、排序和格式化计划，`SqlAssistTest` 覆盖。`access/sql/SqlAssistService` 经 pgwire 取数：每个 JDBC URL 一条专用连接，断了下次重建；目录缓存 30 秒，扩展探测缓存 60 秒；控制台执行过非查询语句后让目录失效。
- **接口**：`POST /desk/sql/complete` 和 `POST /desk/sql/format`（`web/DeskSqlController`）。编辑器按键时直接调用，不经 Vaadin 往返：按键级请求走 Vaadin 会排进 UI 事件队列，还会和执行中的查询抢会话锁。浏览器只拿到服务端登记的连接 key，拿不到 JDBC URL。补全出错时返回空候选，不打扰输入。
- **补全规则**：
  - `别名.` / `表.` / `schema.表.` 给该表的列，`schema.` 只给该 schema 的表。这两类都由目录精确给出，不调用 `sql_auto_complete`（S1：它不识别别名，也不按 schema 过滤）。
  - 其余位置有扩展时以 `sql_auto_complete` 为主：按前缀过滤，目录对象排在关键字前，前缀为空时不给关键字和符号；本语句所用表的列排最前。
  - 没有扩展时按上下文从目录给：FROM/JOIN 后给表与 schema，有前缀时给表、函数（`duckdb_functions()`）和关键字（`duckdb_keywords()`）。
  - 替换范围由 `SqlContext` 按字符算，不使用 `suggestion_start`，因此不需要做 S1 说的 UTF-8 字节换算（`SqlAssistTest` 用含中文的语句钉住）。
  - 自动触发只在输入标识符或刚敲了 `.` 时；Ctrl+Space 总是触发。
- **格式化**：工具栏"格式化"按钮和 `Shift+Alt+F`。有选区时格式化选中的整行，否则格式化全文。没有裸 PL/SQL 块时整段交给 `duckdb_format_sql`，语句之间的注释得以保留；有裸块时逐条处理，`DECLARE`/`BEGIN … END;`（含嵌套 BEGIN）整块原样保留，`DO $$ … $$` 照常格式化。等待期间用户改了内容就放弃这次结果。服务端没有扩展时按钮置灰（后台探测，提示原因），接口回 422。
- **分发**：`dbInstall/pack/pack-hook.sh` 的必需扩展加入 `autocomplete`，README 同步。
- **修复**：
  - 补全候选框原来偏到编辑器右下方（实测偏 447/218 px）。原因是 Vaadin 标签页内部的 `vaadin-tabsheet-scroller` 有 `contain: paint`，成了 `position: fixed` 的包含块。现在候选框改用 `absolute` 定位，宿主不再裁溢出，候选框可以伸到编辑器下沿之外；去掉了随之露出的 CodeMirror 虚线焦点框。
  - `SqlConsoleTest` 原来在建会话之后才设语言，界面仍是英文，中文断言全部超时；运行键在 macOS 上是 Cmd+Enter，用例改按 `ControlOrMeta+Enter`；忽略 Chrome 的 `unload` 策略提示。这些问题都在 D7 之前就有。
- **没验证**：本机的 slackerdb 没有 `autocomplete` 扩展（下载的原生扩展在本机加载被权限策略拦下，与 S1 相同），所以浏览器用例只跑了"无扩展"分支：来源为 catalog、格式化置灰、接口 422。有扩展的分支（来源为 extension、格式化把关键字转大写）由同一个用例的另一分支覆盖，需要在装好扩展的测试机上跑（D8）。
- **验证**：
  - 前端单测 56 个（新增 `sql-assist` 4 个）。
  - dbdesk 单元测试 205 个通过（96 个需浏览器/服务端的跳过）。
  - `D7SqlAssistTest` 6 个用例：别名列补全并回车插入、候选框贴着光标、`schema.` 自动触发且只列该 schema、靠近编辑器下沿的候选框不被裁、本语句表的列排前、格式化按扩展有无分支、未知 key 退化为空候选。
  - `SqlConsoleTest` 7 个和 D1–D6 共 15 个浏览器用例通过（1 个重启用例按约定手动跑）。
  - 截图人工核对过。

### D8 记录（2026-12-09，macOS 部分完成，待测试机）

- **离线构建包重新生成**：原来的 `offline/` 生成于 2026-12-08 20:43，早于 D1，缺 echarts 6.1.0、write-excel-file。用 `mvn -Poffline-package validate -Doffline.clean=true` 重新生成：`gaps.txt` 为 "No gaps recorded"；npm 部分 1003 个文件、218 MB（含 `echarts-6.1.0`、`gridstack-14.1.1`、`write-excel-file-4.1.7`），Maven 部分不变（860 MB）。`offline/` 不入库，测试机需要拷贝。
- **macOS 上的离线检查**：
  - macOS 不在离线插件的目标平台里（`Platform.DEFAULTS` 只有 Windows x64、Linux x64、Linux AArch64），在 Mac 上完整离线构建会因缺 Vite（rolldown）的 macOS 原生绑定而失败，这是预期结果。安装器同样不打 macOS 包，所以 macOS 只验证功能与运行期离线。
  - Maven 侧：干净克隆 + 空本地仓库 + `-o` + `-Dvaadin.skip=true` 构建 dbdesk 成功，Java 依赖齐全。
  - npm 侧：用离线缓存为三个目标平台各执行一次 `npm ci --offline`（`--os/--cpu`，Linux 加 `--libc=glibc`），都成功，并装上了各自的 `@rolldown/binding-*`。
  - 三个平台的真实断网构建要在测试机上做。
- **运行期离线**：新增 `D8OfflineTest`。浏览器上下文拦截发往 dbDesk 以外主机的所有请求，走完连接、SQL 执行与补全、13 个样例组件的仪表板、门户发布与浏览、打印分页，断言零外部请求、控制台无错误。用例末尾主动发一个外部请求，确认拦截确实生效。macOS 上通过。
- **用户手册**：新增 `docs/zh_cn/16-dbDesk控制台.adoc`、`docs/en/16-dbdesk.adoc`（放在路线图之前），内容包括：
  - 启动参数、安装器部署时改 JVM 参数的位置、连接；
  - SQL 控制台的补全与格式化；
  - 仪表板的取数地址、设计、联动、刷新、导出与打印；
  - 门户；
  - 数据保存位置。
  插图 4 张取自浏览器用例截图（`docs/images/img/dbdesk-*.png`）。两种语言的"数据服务"一章加了锚点 `data-service`，供交叉引用；路线图里 dbdesk 由"计划中"改为已提供。`mvn -Ppdf -pl docs package` 无警告。
- **测试指南**：`docs/DBDESK-TEST-GUIDE.md`。验证项 A–E 依次为：离线构建、离线安装包、功能用例、运行期离线、24 小时挂机（S0-4 的遗留项）。指南给出四个平台 `autocomplete` 扩展的下载地址与 sha256、各平台命令、期望的用例数和结果记录模板。D7 的"有扩展"分支、S0-5 的三平台断网构建都在这里落地。
- **验证**：dbdesk 单元测试 206 个通过（97 个需浏览器/服务端的跳过）；`SqlConsoleTest`、D1–D8 浏览器用例共 30 个通过（1 个重启用例按约定手动跑）。
- **待测试机**：Windows x64、Linux x64、Linux AArch64 上的 A–D，以及任一平台的 E。结果回来后补进本节，D8 再标完成。

### 测试策略

- TS 部分：字段映射、聚合、联动过滤、`$rows` 注入写成纯函数（`frontend/src/desk/*.ts`，不碰 DOM、不 import echarts），用 node 自带的 `node:test` 单测（`src/test/frontend/`，node ≥ 23.6 直接跑 TS），由 `FrontendUnitTest` 接进 `mvn test`。不用 Vitest：少一个 npm 依赖，离线包与 npm min-release-age 都省事；
- Java 部分：Store、代理、发布路径唯一性用 JUnit；
- 端到端：沿用现有 Playwright（Java API、系统 Chrome、`-Ddbdesk.ui.url` 开关）覆盖拖拽、联动、导出下载、门户发布/撤销。

---

## 7. 风险与待决事项

已确认（2026-12-08）：图表内嵌到仪表板、不再独立复用（提供"复制组件到另一个仪表板"替代）；旧的数据集/图表/仪表板定义直接作废、不迁移。

| # | 事项 | 建议 |
|---|---|---|
| 1 | Vaadin 路线的中风险项（GridStack 嵌入、REST 共存、门户长期挂机、离线构建） | S0 逐项验证，见 2A |
| 2 | 大结果集：数据服务一次性物化、无分页，前端内存过滤有上限 | 每组件行数上限 + 截断提示；建议在服务 SQL 里先聚合 |
| 3 | `autocomplete` 扩展需随服务端分发（官方已发布四个平台的 2.0.1 版本） | D7 已加入打包脚本必需清单；服务端缺扩展时补全回退 information_schema、格式化置灰。有扩展的分支待 D8 在测试机上跑 `D7SqlAssistTest` |
| 4 | ECharts 升级到 6.1（S4 已在原型中完成，S0/S4 用例通过） | D2 时检查现有 `chart-view` 页面的视觉差异 |
| 7 | Vaadin 安装 npm 包有 1 天冷却期（`--min-release-age=1`） | `@NpmPackage` 只锁定发布满一天的版本 |
| 8 | `write-excel-file` 迭代很快 | 锁定版本，升级时重跑导出用例 |
| 5 | 组件参数与筛选器绑定（回源过滤） | 首期不做，模型里预留 `source.params` 引用筛选器的写法 |
| 6 | 旧定义作废（已确认） | 升级说明里写清 |

## 8. 文档交付

全部提交到仓库（测试机看不到在线文档）：

- `docs/DBDESK-PRACTICAL-PLAN.md`（本文）
- `docs/DBDESK-SPIKE-RESULTS.md`（D0）
- `docs/DBDESK-WIDGET-DATA-GUIDE.md`（D2：各组件数据填充约定与样例）✅，样例在 `docs/dbdesk-samples/`
- `docs/zh_cn/16-dbDesk控制台.adoc`、`docs/en/16-dbdesk.adoc`（D8：用户手册）✅
- `docs/DBDESK-TEST-GUIDE.md`（D8：三平台验证步骤）✅
