# dbDesk 仪表板组件数据填充约定

> 适用版本：D2 起（2026-12-08）。配套样例：`docs/dbdesk-samples/`。
> 本文是"写什么样的数据服务、怎么填组件定义才能出图"的唯一依据；字段名、默认值以本文为准。

## 1. 数据从哪里来

仪表板组件**只有一种数据来源：dbserver 的数据服务**（API 通道）。没有数据集，也没有 JDBC 直连。

```
浏览器组件 ──GET/POST──> dbDesk  /desk/data/{仪表板id}/{version}/{service}
                         └──转发──> dbserver /api/{version}/{service}   （仪表板的"数据端点"，空则用 dbDesk 的默认端点）
```

数据服务在 dbserver 上注册（`POST /api/registerService`），格式：

```json
{
  "serviceName": "desk_top", "serviceVersion": "1.0", "serviceType": "GET",
  "sql": "select product, qty from ... order by qty desc limit ${n}",
  "parameters": [{ "name": "n", "defaultValue": "10" }]
}
```

- GET 服务：组件的 `source.params` 作为查询串传入；POST 服务：`source.params` 作为 JSON 请求体传入。
- `${参数}` 是文本替换（dbserver 的既有行为）；没传的参数用 `defaultValue`。
- 服务端缓存由服务定义的 `snapshotLimit` 控制，前端不做跨刷新周期的缓存。

### 1.1 返回格式与归一化

dbserver 返回列式结构：

```json
{ "retCode": 0, "retMsg": "Successful",
  "data": { "columnNames": ["region", "amount"], "columnTypes": ["VARCHAR", "INTEGER"],
            "dataset": [["East", 120], ["North", 80]] } }
```

前端统一归一成**行对象数组**，组件只认这个：

```js
[{ region: "East", amount: 120 }, { region: "North", amount: 80 }]
```

`retCode ≠ 0`（服务不存在、SQL 出错、超时……）时组件显示 `retMsg`：首次取数失败显示在组件内；**刷新失败保留上一次的数据**，只在组件标题栏显示 ⚠ 角标（悬停看原因）。

### 1.2 类型

| `columnTypes`（DuckDB 类型名） | 前端类别 | JSON 里的值 | 说明 |
|---|---|---|---|
| TINYINT … BIGINT、HUGEINT、U*INT、FLOAT、DOUBLE、DECIMAL(p,s) | number | 数字 | 数值列里如果出现数字字符串会自动转成数字。HUGEINT/DECIMAL(38,x) 超过 2^53 时浏览器端会丢精度——大数请在 SQL 里转成 VARCHAR 再展示 |
| BOOLEAN | boolean | true/false | |
| DATE、TIME、TIMESTAMP、TIMESTAMPTZ | time | ISO 字符串，如 `"2026-01-01"`、`"2026-01-01T08:00:00"` | 折线/柱状图的 x 轴把它当类目，**顺序就是返回顺序**——请在 SQL 里 `order by` |
| VARCHAR、UUID、ENUM | string | 字符串 | |
| BLOB | other | Base64 字符串 | 不适合作图 |
| LIST、STRUCT、MAP、JSON | other | JSON 数组/对象 | 表格里显示为 JSON 文本 |
| NULL | — | `null` | 见 1.3 |

### 1.3 空值

- 数值聚合（sum/avg/min/max）**忽略 null**；一组全是 null 时结果为 null（图上为缺口，KPI 显示 `—`）；
- `count` 只数非 null；
- 维度（类目、扇区名、系列名、筛选候选）里的 null 显示为 `(null)`；
- 散点图 x 或 y 为 null 的行不画；
- 表格里 null 显示为空。

### 1.4 行数上限

每个组件默认最多保留 **50,000 行**（`options.maxRows` 可改，0 = 不限）。超过时只用前 N 行作图，标题栏显示 ⋯ 角标（"仅显示前 N 行（共 M 行）"）。大表请在 SQL 里先聚合——浏览器不是用来扫百万行的。

## 2. 组件定义的通用字段

仪表板定义里的 `widgets` 是一个数组，每个元素：

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 仪表板内唯一 |
| `type` | 是 | `bar` `line` `pie` `scatter` `kpi` `table` `filter` `tree` `custom` |
| `title` | 否 | 标题栏文字；缺省显示 id |
| `layout` | 是 | `{x, y, w, h}`：12 列栅格，行高 80 px |
| `source` | 除 filter 外是 | `{service, version, method?: "GET"\|"POST", params?: {…}}` |
| `mapping` | 视类型 | 哪个字段扮演什么角色，见第 3 章 |
| `options` | 否 | 组件级可选项，见第 3 章 |
| `optionOverride` | 否 | 图表类组件：深合并到生成的 ECharts option 之上，见 4.2 |
| `option` | custom 必填 | 原生 ECharts option，见第 4 章 |
| `refreshSeconds` | 否 | 自动刷新间隔，0 / 不填 = 关闭；页面隐藏时暂停，回到前台立即补刷一次 |
| `linkage` | 否 | 联动：`{emit?: false, listen?: false, fields?: {选择的字段: 本组件的列}}`，缺省都开启，见第 7 章 |

**请求合并**：同一时刻多个组件引用同一服务 + 同一参数（参数顺序无关）时只发一次请求。所以"一个服务喂多个组件"是推荐用法（样例里 `desk_products` 同时喂 KPI、筛选器、饼图、散点图、表格，只请求一次）。

字段名写错时组件内显示"数据中没有字段 xxx（现有列：…）"，不会影响其他组件。

## 3. 各组件约定

聚合函数（`options.aggregate`）：`sum`（默认）`avg` `count` `min` `max` `first` `none`。
`none` = 不分组，每行一个点（类目可能重复）。分组顺序 = 首次出现的顺序。

### 3.1 柱状图 `bar` / 折线图 `line`

| mapping | 说明 |
|---|---|
| `x` | 类目字段（必填） |
| `y` | 数值字段，字符串或数组（必填）；数组 = 多条系列 |
| `series` | 可选：按该字段的取值拆成多条系列（此时只用第一个 `y`） |

数据形态：每行一个点；同一 (x, series) 多行时按 `aggregate` 合并；某个 (x, series) 组合不存在时为缺口（null）。

| options | 默认 | 说明 |
|---|---|---|
| `aggregate` | `sum` | 见上 |
| `stack` | false | 堆叠 |
| `labels` | false | 显示数值标签 |
| `horizontal` | false | 横向柱状图（仅 bar） |
| `sort` | 无 | `asc` / `desc`：按各系列合计排序类目；`x`：按类目值排序 |
| `smooth` | false | 平滑曲线（仅 line） |
| `area` | false | 面积图（仅 line） |
| `connectNulls` | false | 跨过缺口连线（仅 line） |

```sql
-- 区域 × 渠道 × 月份的销售额（样例 desk_sales）
select region, month, channel, amount from ... order by month, region, channel
```
```json
{ "id": "bar_sales", "type": "bar", "title": "Sales by region and channel",
  "layout": { "x": 0, "y": 2, "w": 6, "h": 4 },
  "source": { "service": "desk_sales", "version": "1.0" },
  "mapping": { "x": "region", "y": "amount", "series": "channel" },
  "options": { "stack": true, "labels": true } }
```

### 3.2 饼图 `pie`

| mapping | 说明 |
|---|---|
| `name` | 扇区名字段（必填） |
| `value` | 数值字段（必填） |

同名扇区按 `aggregate`（默认 sum）合并。

| options | 默认 | 说明 |
|---|---|---|
| `donut` | false | 环形 |
| `labels` | true | 显示标签 |
| `percent` | false | 标签带百分比 |
| `top` | 0 | >0 时只保留前 top−1 个最大扇区，其余合并为 `otherLabel`（默认 "Other"） |
| `legend` | 扇区 ≤ 12 时显示 | |

组件宽度小于 560 px（1600 px 宽屏上约 5 列）时外侧标签放不下，会自动隐藏标签与引导线、改为显示图例，组件变宽后恢复；SVG 导出与打印按导出时的宽度用同一规则。`labels: false` 时不做这种切换。

### 3.3 散点图 `scatter`

| mapping | 说明 |
|---|---|
| `x` | 必填。数值列 → 数值轴；时间列 → 时间轴；其他 → 类目轴 |
| `y` | 必填，数值 |
| `size` | 可选：气泡大小字段，线性映射到 `options.minSymbol`..`maxSymbol`（默认 6..36 px） |
| `series` | 可选：按该字段拆系列（不同颜色） |

每行一个点，不聚合。

### 3.4 KPI 指标卡 `kpi`

| mapping | 说明 |
|---|---|
| `value` | 必填 |
| `compare` | 可选：对比值，显示 "对比 X ▲ 12.3%"（相对变化 = (value − compare) / \|compare\|） |
| `label` | 可选：取第一行该字段作为小标题 |

| options | 默认 | 说明 |
|---|---|---|
| `aggregate` | `first` | 取第一行；也可 sum/avg/count/min/max（对所有行） |
| `format` | — | 数值格式，见 3.10 |
| `invertColors` | false | true 时上涨为红、下跌为绿（成本类指标） |

推荐写法：SQL 直接返回一行，`select sum(x) as value, sum(y) as last_year ...`。

### 3.5 数据表格 `table`

| mapping | 说明 |
|---|---|
| `columns` | 可选，缺省 = 全部列。元素为字段名或 `{field, label, width, format}` |

前端分页（`options.pageSize`，默认 20）、点表头排序（再点切换升降序；null 排最后）。数值列右对齐，`format` 见 3.10。
导出 Excel 时按显示列、显示名、当前排序导出全部行（不只当前页）。表格不提供 SVG；打印页从当前页的第一行起，打印格子里放得下的行数，页脚写明打印的是第几行到第几行、共几行（见第 8 章）。

### 3.6 全局筛选器 `filter`

| mapping | 说明 |
|---|---|
| `field` | 必填：要筛的字段名 |

| options | 默认 | 说明 |
|---|---|---|
| `control` | `select` | `select` 下拉单选、`multi` 多选、`text` 文本、`date-range` 日期区间 |
| `sortChoices` | true | 候选值排序 |
| `maxChoices` | 1000 | |

候选值：有 `source` 时取该服务结果里 `field` 的去重值（"另一个服务提供候选值"）；**没有 `source` 时取仪表板上其他组件已到达数据里同名字段的去重值**。
筛选器本身不显示数据，它的选择按第 7 章过滤其他组件：`select` / `multi` 为"等于其中之一"，`text` 为"包含（不分大小写）"，`date-range` 按 `yyyy-mm-dd` 比较（时间戳取日期部分，两端都含）。筛选器的候选值不受自己字段上的选择影响，但受其他字段的选择影响（级联）。别的组件选了同一字段时，筛选器控件跟着显示那个值。

### 3.7 树 `tree`

两种数据形态，二选一：

**父子表**

| mapping | 说明 |
|---|---|
| `id` | 必填 |
| `parent` | 必填；null / 空串 / 找不到的父节点 → 根 |
| `name` | 可选，缺省用 id |
| `value` | 可选 |

成环的数据会在环上断开一条边（该节点当根），不会死循环。

**路径式**

| mapping | 说明 |
|---|---|
| `path` | 必填，如 `Hardware/Servers/Rack`（分隔符 `options.separator`，默认 `/`） |
| `value` | 可选，同一路径多行时相加 |

| options | 默认 | 说明 |
|---|---|---|
| `style` | `tree` | `tree` 树图；`treemap` 矩形树图（可点击下钻，底部面包屑返回） |
| `orient` | `LR` | 树图方向：`LR` / `TB` |
| `depth` | 2 | 树图初始展开层数 |
| `rootLabel` | 组件标题 | 多个根时包一层虚拟根的名字；treemap 面包屑根的名字 |

### 3.8 高级自定义 `custom`

见第 4 章。

### 3.9 刷新

`refreshSeconds`：0/不填关闭。同一服务被多个组件以不同间隔刷新时，各自按自己的间隔请求（同一时刻的会合并）。

有组件开了自动刷新时，画布上方的联动条右侧有"暂停自动刷新"，暂停后所有组件都不再定时取数，恢复时立即补刷一次。页面在后台时同样不刷新、回到前台补刷（暂停中不补）。刷新后保留当前的联动选择，在新数据上重新过滤；刷新失败保留旧数据并显示 ⚠ 角标。

### 3.10 数值格式 `format`

`{ "digits": 2, "thousands": true, "percent": false, "prefix": "¥", "unit": "" }`

- `digits`：固定小数位；缺省时整数 0 位、小数最多 2 位；
- `percent`：值 × 100 后加 `%`（数据库里存 0.28 → 显示 28%）；
- 千分位用英文逗号，与界面语言无关（导出 Excel 时导出原始数值，不带格式）。

## 4. 高级自定义模式

### 4.1 写法

`custom` 组件的 `option` 就是原生 ECharts option（JSON），数据用占位符注入——**某个字符串值整个等于占位符时**才替换：

| 占位符 | 替换为 |
|---|---|
| `"$rows"` | 行对象数组（最常用：`dataset.source` + `encode`） |
| `"$columns"` | 列名数组 |
| `"$col:字段"` | 该列的值数组；字段不存在时为 `[]` |
| `"$value:字段"` | 第一行该字段的值（仪表盘等单值场景） |

```json
{ "id": "custom_top", "type": "custom", "title": "Top 8 products",
  "layout": { "x": 6, "y": 15, "w": 6, "h": 4 },
  "source": { "service": "desk_top", "version": "1.0", "params": { "n": 8 } },
  "option": {
    "dataset": { "source": "$rows" },
    "xAxis": { "type": "category" }, "yAxis": {},
    "series": [{ "type": "bar", "encode": { "x": "product", "y": "qty" } }] } }
```

限制：

- **不支持 JS 函数**（option 是 JSON，不做 eval）；`formatter` 只能用字符串模板，如 `"{b}: {c}"`；
- 可用的图表类型：bar、line、pie、scatter、tree、treemap、radar、gauge、funnel、heatmap；
  可用的组件：grid、legend、title、tooltip、dataset、transform、dataZoom、visualMap、markLine、markPoint、markArea、polar、radar。
  用到别的图表类型（如 sankey）或未提供的顶层组件（geo、toolbox、brush、timeline、graphic、calendar、parallel、singleAxis 等）时，
  组件内显示"dbDesk 未提供 ECharts 功能 xxx"（ECharts 自己遇到未注册类型只会画空白，所以 dbDesk 提前检查）。
  需要时把它加进 `desk-dashboard.ts` 的 `echarts.use` 和 `desk/widgets.ts` 的清单；
- custom 组件参与刷新与导出；联动只作为接收方（过滤后的 `$rows` 重新注入），点击不发出选择。

### 4.2 `optionOverride`（内置图表的微调）

内置图表（bar/line/pie/scatter/tree）生成的 option 可以用 `optionOverride` 微调，合并规则：

- 对象：递归合并；
- 数组：override 里的元素**全是对象**时按下标合并，并保留生成结果里多出的元素（`"series": [{"color": "#f00"}]` 只改第一条系列）；否则整体替换；
- 标量：替换。

```json
"optionOverride": { "yAxis": { "name": "CNY" }, "dataZoom": [{ "type": "inside" }] }
```

## 5. 样例与验收

`docs/dbdesk-samples/`：

| 文件 | 说明 |
|---|---|
| `services/*.json` | 8 个样例服务（纯 SQL 造数，不依赖任何表）：`desk_sales` `desk_daily` `desk_kpi` `desk_products` `desk_org` `desk_paths` `desk_top`（带参数 `n`）、`desk_big`（id, name, v, region；参数 `n` 缺省 10 万行，用于大数据量导出） |
| `register-samples.sh` / `register-samples.ps1` | 注册（已存在先注销，可重复执行） |
| `all-widgets.json` | 含全部 9 类组件（13 个）的 widgets 数组 |

步骤：

1. 注册样例服务（参数是 dbserver 管理端口）：
   - macOS / Linux：`docs/dbdesk-samples/register-samples.sh http://127.0.0.1:8080`
   - Windows：`powershell -ExecutionPolicy Bypass -File docs\dbdesk-samples\register-samples.ps1 http://127.0.0.1:8080`

   每行应输出 `retCode=0` / `"retCode":0`。
2. dbDesk 以 `--dbdesk.data.endpoint=http://<dbserver>:<管理端口>` 启动（或在仪表板上填"数据端点"）。
3. 仪表板 → 新建 → **定义 JSON** → 粘贴 `all-widgets.json` 全文 → 应用。
4. 门户 → 新建 → 菜单填 `[{"label":"All widgets","dashboardId":"<上一步仪表板的 id>"}]` → 保存 → 发布 → 打开链接。
5. 预期：13 个组件全部出图，无错误角标；KPI 显示 `¥1,234,568` 与 `▲ 12.2%`；表格 `1–10 / 共 60`；Region 下拉有 4 个区域。

自动化：`D2WidgetsTest`（`-Ddbdesk.ui.url=…`）执行同样步骤并逐项断言，截图写到 `-Ddbdesk.d2.out`。

## 6. 用设计器配置（不写 JSON）

仪表板页（`/dashboards`）是"列表 | 画布 | 组件配置抽屉"三栏。从画布上方的组件面板把组件拖到画布上，抽屉自动打开；点任一组件的标题栏也会打开它的抽屉。抽屉里的每次改动**立即**反映到画布上（只重绘这一个组件），但要点**保存**才写入定义；有未保存改动时，标题下方显示"● 有未保存的改动"，切换仪表板、新建或离开页面前会确认。

抽屉各段与定义字段的对应：

| 段 | 控件 | 写入 |
|---|---|---|
| 基本 | 标题、类型 | `title`、`type`。改类型时，新类型也有的字段映射与选项保留（柱/线图的多个 y 变散点图时只保留第一个），其余丢弃 |
| 数据 | 数据服务（列出端点上已注册的全部服务）、每个参数一个输入框、**试取数** | `source`。参数留空 = 用服务的默认值（输入框里灰色提示的就是默认值），不写进定义；换服务时参数清空。选好服务会自动试取一次，显示行数、列数、耗时与前 20 行 |
| 字段映射 | 每个角色一个下拉，选项来自试取数的列（带类型）；也可以直接输入字段名 | `mapping`。带 * 的是必填，缺了会在下方提示。树图先选"数据形态"（父子表 / 路径列），只显示该形态用到的角色 |
| 样式 | 按组件类型列出第 3 章的 `options` | `options`。只保存改过的项：选回默认值即从定义中删除 |
| 刷新 | 关闭 / 10 / 30 / 60 / 300 / 600 秒，或直接输入秒数 | `refreshSeconds` |
| 联动 | "点击本组件筛选其他组件""响应其他组件的筛选" | `linkage.emit` / `linkage.listen`（只在关闭时写 `false`）；"字段对应"填 `region=area, month=m` 写入 `linkage.fields` |
| 高级 | 行数上限；图表类的 Option 覆盖 JSON；custom 的 ECharts Option JSON | `options.maxRows`、`optionOverride`、`option`。JSON 不是对象时报错、定义不变 |

抽屉顶部还有**复制**（同样配置放在原组件下方）与**删除**。"定义 JSON"按钮仍保留为高级入口，应用即保存。

几点说明：

- **数据端点**：服务列表与试取数用仪表板上填的端点（空 = `dbdesk.data.endpoint`）。改了端点，试取数立即使用新端点；画布经代理取数，代理按**已保存**的端点转发，所以画布在保存后切换。端点连不上时"数据服务"下方显示"无法获取服务列表"。
- **服务没注册**：定义里引用的服务在当前端点上不存在时，下拉为空并提示"xxx v1.0 在此端点上未注册"，原定义不变。
- **无数据源的筛选器**：字段下拉列出本次编辑中其他组件试取数得到的列。
- 组件 id 自动按 `w1`、`w2`…… 分配（取第一个没用过的）。

验收（D3）：在空仪表板上只用拖拽与表单完成第 5 章同类的组件（柱/线图按月份 × 区域、带参数 `n=5` 的表格、带 ¥ 前缀与同比的 KPI），保存后重新打开仍一致。自动化见 `D3DesignerTest`（截图写到 `-Ddbdesk.d3.out`，缺省 `target/d3`）。

## 7. 联动

联动只在浏览器里进行：**对已经取到的行过滤后重绘，不重新请求服务**。

**谁发出选择**

| 组件 | 点击什么 | 选择 |
|---|---|---|
| 柱状图 / 折线图 | 柱子 / 数据点 | `x` 字段 = 该类目 |
| 饼图 | 扇区 | `name` 字段 = 该扇区 |
| 散点图 | 点 | 有 `series` 时为 `series` 字段 = 该系列，否则 `x` 字段 = 该点的 x |
| 表格 | 任一单元格 | 该列 = 该单元格的值 |
| 树（父子表） | 节点 | `id` 字段 = 该节点 id |
| 树（路径式） | 节点 | `path` 字段以该节点的路径开头（含子孙） |
| 筛选器 | 操作控件 | 见 3.6 |

KPI 与 custom 不发出选择。再次单击已选中的唯一一项取消；按住 Ctrl（macOS 为 ⌘）单击在多个值之间加选/减选。

**谁被过滤**：数据里有同名列的组件（或在 `linkage.fields` 里把选择的字段对应到了自己的列，如 `{"region": "area"}`）。没有这一列的组件不受影响。

**规则**

- 不同字段的选择之间是 AND；同一字段只保留最新一次选择（例如点了柱子 `region = East` 后再在筛选器里选 `West`，以筛选器为准）。
- 发出选择的组件自己不被这个选择过滤，只高亮：图表里未选中的项变淡，表格里选中的单元格加底色、同列未选中的行变淡，树里选中的节点加粗。
- `linkage.emit: false`：点击不发出；`linkage.listen: false`：不被任何选择过滤。
- 画布上方的联动条列出当前所有选择，每项可单独去掉，也可"清除全部"。
- 组件头部的行数在被过滤时显示为"过滤后 / 全部"（如 `24 of 96 rows`）。
- **边界**：只能过滤到达浏览器的数据。组件因行数上限（`options.maxRows`，缺省 5 万）被截断时，⋯ 角标的提示会写明"联动结果可能不完整"。需要按条件回源取数的场景要在服务 SQL 里做参数化，联动目前不改服务参数。

验收（D4）：`D4LinkageTest` 用 desk_sales（4 区域 × 12 月 × 2 渠道 = 96 行）搭一个含柱、饼、筛选器、KPI、表格的仪表板，逐条检查上面的规则、请求数不变、自动刷新保留选择、暂停与恢复。截图写到 `-Ddbdesk.d4.out`（缺省 `target/d4`）。

## 8. 导出与打印

| 操作 | 入口 | 内容 |
|---|---|---|
| 导出 SVG | 组件头部 **SVG** 按钮（KPI、柱、线、饼、散点、树、custom） | 矢量图（文字是 SVG 文本，不含位图），带组件标题，尺寸取组件当前显示尺寸 |
| 导出 Excel | 组件头部 **XLSX** 按钮（除筛选器外的全部组件） | 组件**当前看到的数据**：联动过滤后的行；表格按显示列、显示名与当前排序，全部行（不只当前页）；图表与 KPI 导出取到的全部列。数值保持数值类型，不带格式 |
| 打印 / PDF | 仪表板设计器与门户页右上角 **打印 / PDF** | A4 横向打印页，见下；在浏览器的打印对话框里选"另存为 PDF"即得 PDF |

筛选器没有导出按钮。导出与打印都是"所见即所得"：联动选择、发出者的高亮、表格排序都照当前状态。

**打印页**

- 第一页顶部是标题（门户里为"门户标题 · 菜单名"）、打印时间，以及有联动时的当前选择（如 `Linked: region = East`）。
- 按设计器里的 12 列布局摆放（窄屏单列显示时打印仍按 12 列布局）。图表与 KPI 是 SVG 图片；筛选器打印当前取值（未选为"(all)"）；取数失败或映射错误的组件留位并写明原因。
- **组件不跨页**：只在没有组件跨过的行之间分页，每页尽量多放。一段连续、无法切开的行本身就超过一页时（例如 14 行高的表格），这一页整体缩小行高放下，而不是切开组件。
- 表格打印格子里放得下的行（从当前页的第一行起），页脚写明 `1–42 of 125` 这样的范围；要打印更多行请调高表格组件，或导出 Excel。
- 不引入 PDF 库：PDF 由浏览器打印生成，中文字体与屏幕一致。

验收（D5）：`D5ExportTest` 在门户浏览态逐个点每类组件的 SVG / XLSX 按钮并检查文件（SVG 可解析、无位图；xlsx 行数 = 联动后的行数 + 表头）；`desk_big` 10 万行到达浏览器并导出；14 个组件（含一张超过一页高的表格）的打印页分成 4 页，任何页面与格子都不溢出，生成的 PDF 页数与打印页一致。产物（SVG、xlsx、打印页 HTML/PNG/PDF）写到 `-Ddbdesk.d5.out`（缺省 `target/d5`）。
