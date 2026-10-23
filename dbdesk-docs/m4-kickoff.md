# DbDesk M4 启动说明：定制化图表 / 数据集 / 仪表板 / 数据门户

> 一句话：**先有"数据集"这一层，图表、仪表板、门户才有共同的地基**；否则每个图表各存一条 SQL，
> 改一次口径要满世界改。

---

## 0. 目标与边界

| 做 | 不做 |
|---|---|
| 数据集（命名查询 + 参数 + 列语义） | 通用 ETL / 调度编排（M2 已有调度器，不重复） |
| 图表（绑定数据集 + ECharts 配置） | 任意 SQL 的拖拽建模（先按"写 SQL"来，够用且可控） |
| 仪表板（多卡片布局 + 全局筛选 + 刷新） | 多租户 / RBAC（先做"本机单用户 + 门户只读链接"） |
| 门户（只读展示、可分享、自动刷新） | 前端自定义组件市场（不做插件化渲染） |

---

## 1. 分层与依赖方向

```
Dataset（SQL + 参数 + 列语义）
   ↑ 只在 access.dataset 里执行、只读、限行
Chart（dataset + 图表类型 + X/Y/分组/聚合 + 样式）
   ↑ 渲染复用 M0 的 ECharts 包装件（jsbridge/ChartView）
Dashboard（多个 Chart 卡片 + 布局 + 全局筛选）
   ↑ 保存/加载布局
Portal（Dashboard 的只读投影 + 分享链接 + 自动刷新）
```

依赖只允许向上：门户不知道 SQL，图表不知道布局，数据集不知道图表。

---

## 2. 数据模型（JSON，先在本地存文件）

```jsonc
// dataset
{ "id": "uuid", "name": "订单日趋势", "jdbcUrl": "jdbc:postgresql://…",
  "sql": "select d::date as day, count(*) as orders from orders where d >= :from group by 1 order by 1",
  "params": [{"name":"from","type":"date","defaultValue":"2026-01-01","description":""}],
  "columns": [{"name":"day","type":"date","role":"dimension"},
              {"name":"orders","type":"number","role":"measure"}],
  "updatedAt": "2026-10-23T00:00:00Z" }

// chart
{ "id": "uuid", "name": "订单趋势", "datasetId": "…", "type": "line",
  "x": "day", "y": ["orders"], "series": null, "aggregate": "none",
  "options": { "smooth": true }, "updatedAt": "…" }

// dashboard
{ "id": "uuid", "name": "运营看板",
  "filters": [{"name":"from","type":"date","defaultValue":"2026-01-01"}],
  "cards": [{"chartId":"…","x":0,"y":0,"w":6,"h":4}], "updatedAt": "…" }

// portal
{ "id": "uuid", "name": "运营看板（对外）", "dashboardId": "…",
  "token": "随机串", "autoRefreshSeconds": 60, "updatedAt": "…" }
```

---

## 3. 关键设计决策

1. **聚合下推到 SQL**：数据集里写 `group by`，浏览器只画几百~几千个点。**绝不把明细拉进浏览器聚合**（AP 库的明细量级浏览器扛不住）。
2. **参数一律绑定**（`:name` → `?`），不做字符串拼接；参数值再脏也只是值。
3. **数据集只读**：只允许单条 `SELECT`/`WITH`，多语句与非查询直接拒绝。
4. **行数上限**：默认 5000 行（图表够用），撞上限标记 `truncated` 并在图表上提示"已截断"。
5. **配置与渲染解耦**：存的是语义（类型/X/Y/分组/聚合），ECharts `option` 由渲染时生成；将来换渲染库不用迁数据。
6. **门户只读**：独立路由 + 不加载编辑器/连接切换；带随机 token 的分享链接。
7. **缓存单飞**：同一数据集 + 同一参数哈希只跑一次；门户自动刷新不并发打库。
8. **本地文件 → 服务端可迁移**：id 稳定、定义整段 JSON；以后换成服务端 API 只换实现。

> 已实现的第一层（本次提交）：`access.dataset.{Dataset, DatasetStore, DatasetRunner}` + 17 个用例。

---

## 4. 切片与验收项

每个切片的验收项都必须是**可自动化断言**的（沿用 M0–M3 的口径）。

### M4-1 数据集（≈1.5 天）

- [x] `Dataset` / `DatasetStore`（`~/.dbdesk/datasets.json`，原子写、坏文件降级、同名保护）
- [x] `DatasetRunner`：`:name` → `?` 绑定、默认值、行数上限、只读校验、注入防护
- [x] 数据集管理页 `/datasets`（列表 / 新建 / 编辑 / 试跑 / 列类型与角色自动推断 / 删除）
- [x] 试跑与保存都从编辑器读回真实值（JS 组件缓存值会过期）；未保存也能先试跑
- 验收：`DatasetStoreTest`(7) + `DatasetCompileTest`(5) + `DatasetRunnerTest`(5) + `DatasetsViewTest`(1，浏览器)（已绿）；
  页面：新建一个数据集 → 试跑出表格 → 保存 → 刷新后仍在。

### M4-2 图表（≈1.5 天）

- [x] 图表编辑器 `/charts`：选数据集 → 类型（line/bar/pie/scatter）→ X / Y 多选 / 分组 / 聚合 → 预览
- [x] 保存为图表定义（引用 datasetId，不复制 SQL）；打开已保存的图表自动出图
- [x] 选数据集时自动给默认映射（第一个维度当 X、所有度量当 Y），少点几下
- 验收：`ChartDataTest`(5) + `ChartOptionsTest`(3) + `ChartsViewTest`(1，浏览器：预览出 canvas + option 含 series + 保存后刷新仍在)；
  分组/聚合在 `ChartData` 里单测覆盖（同一分类多行时按 sum/avg/count/min/max 合并）。

### M4-3 仪表板（≈2 天）

- [x] 卡片布局（12 列栅格 + 行高）、卡片标题、刷新全部
- [x] 全局筛选（仪表板参数 → 下发到各数据集参数；数据集没有该参数就忽略）
- 验收：保存布局 → 重新打开位置一致；改全局筛选 → 至少一个卡片的数据变化（断言序列和）。

### M4-4 门户（≈1 天）

- [x] 只读路由 `/portal/{token}`，无编辑入口（无侧边栏、无 SQL 编辑器）；自动刷新
- [x] 分享链接生成（128 位 token）/ 删除门户后链接立即失效
- 验收：未登录打开门户能看到卡片；页面上不存在 `#export-csv-button`/编辑器等编辑元素；
  错误 token → 明确的"链接无效"页（不是 500）。

---

## 5. 风险与已知边界

| 风险 | 处理 |
|---|---|
| 服务端对"无类型参数列"（`select :p`）支持不好，pgjdbc 取元数据会炸 | 参数放在有类型的上下文（`where col = :p`）或用 `cast(:p as varchar)`；已记入 `Dataset` 注释 |
| 明细数据太大 | 靠"聚合下推 + 行数上限"两道闸；图表上显示"已截断" |
| 门户鉴权过简 | 先 token（够内网用）；要 RBAC 时再上，数据模型不用改 |
| 定义存在本地，多人共享难 | 先文件；桶 C 再谈服务端存储（接口已按可迁移设计） |
| 图表测试易脆（像素级） | 只断言"canvas 存在 + 数据点数量/序列和"，不做截图对比 |

---

## 6. 复用既有能力（避免重复实现）

- **ECharts 包装件**：M0-V3 的 `jsbridge/ChartView`（已按需构建、gzip ≤700 KB 的预算内）。
- **导出**：图表数据导出直接复用 M3 的 `ResultExporter`（数据集 SQL + 参数）。
- **只读校验**：`StatementSplitter` 已在用的分号扫描。
- **连接配置**：C-4 的 `profiles.json` 提供 JDBC URL 选项。

---

## 7. 建议的优先级（我的意见）

1. **先 M4-1 的数据集页**，不要先做图表编辑器：图表编辑器一旦先做，就会顺手把 SQL 塞进图表定义里，
   数据集层白设计。
2. **图表类型先只做 line/bar/pie**：覆盖 80% 场景，scatter/heatmap 等有人用再加。
3. **仪表板用固定栅格（12 列）+ 卡片尺寸档位**，不做自由像素拖拽 —— 后者调试成本高、收益低。
4. **门户最后做**：它只是"仪表板的只读投影"，前面不稳时做门户等于把问题暴露给外部。
