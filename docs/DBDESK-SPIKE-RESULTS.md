# dbDesk 前置验证（Spike）结果

> **2026-12-09（D5）**：原型页 `/s0-designer`、`ui/spike/*`、临时代理 `/desk/data/{version}/{name}` 与 `S0SpikeTest` / `S4ExportTest` 已删除，覆盖迁到 `D5ExportTest`（真实仪表板与门户）。下文的复现步骤只作历史记录，不能再按原样执行。

> 对应方案：`docs/DBDESK-PRACTICAL-PLAN.md` 第 2A、5 章。
> 本文记录每项验证的环境、做法、结果与结论。

| 项 | 结论 |
|---|---|
| S0 Vaadin 路线 | 通过，架构不变 |
| S1 SQL 补全 | `sql_auto_complete` 可用，需分发 `autocomplete` 扩展 + 客户端加工；经服务端调用待测试机 |
| S2 SQL 格式化 | 采用 `duckdb_format_sql`（同一扩展），不引入前端格式化库 |
| S3 GridStack 离线打包 | 并入 S0，通过 |
| S4 导出与打印 | ECharts 升级 6.1；SVG 用 SSR 重绘；Excel 用 write-excel-file；打印走独立打印页 |

---

## S0：Vaadin 技术路线验证

### 结论

**通过。Vaadin Flow 路线可行，按方案第 2 章的分工（Vaadin 做外壳与编辑器、TS 自定义元素承载仪表板运行时、同源 REST 代理取数）继续推进。**
没有发现需要修订架构的问题。发现了三条必须遵守的实现约束（见"约束"一节），已写进原型代码与本文。

| 项 | 结果 | 说明 |
|---|---|---|
| S0-1 GridStack 嵌入 | ✅ 通过 | light DOM 与 shadow DOM 都可用；拖动、缩放、从组件面板拖入、静态切换、窄屏单列均正常；Aura 主题不受影响 |
| S0-2 Java ↔ TS 增量同步 | ✅ 通过 | `updateWidget` 只改目标组件，所有 ECharts 实例不重建；布局事件经 Vaadin 去抖回到 Java |
| S0-3 REST 与 Vaadin 共存 | ✅ 通过 | `@RestController` 与 Vaadin servlet 共存，无需 Vaadin 会话；代理开销约 5 ms |
| S0-4 门户长期挂机 | ✅ 重启恢复通过 / ⏳ 24 h 挂机待测试机 | 重启 dbDesk 后页面约 3 秒自动重载并重新出图；24 h 挂机需在测试机上跑 |
| S0-5 离线构建 | ✅ macOS 通过 / ⏳ Windows、Linux 待测试机 | 新依赖进入 `package-lock.json`，离线插件按锁文件收集；三平台断网构建待测试机 |

### 环境

- macOS（Apple Silicon），JDK 21.0.13，Maven 3.9.16，Vaadin 25.3.2（flow-server 25.3.3），Spring Boot 4.1.1，Chrome（系统安装，headless）
- GridStack **14.1.1**（MIT），ECharts 5.6.0
- dbserver：`slackerdb-dbserver-0.2.3-standalone.jar`，内存库，`--port 15432 --portX 18080`
- dbDesk：`--port 18090 --dbdesk.data.endpoint=http://127.0.0.1:18080`

### 原型代码（随本次提交进入仓库）

| 文件 | 作用 |
|---|---|
| `dbdesk/src/main/frontend/src/desk-dashboard.ts` | `<desk-dashboard>`：GridStack 布局 + ECharts 渲染 + 经代理取数 + 每组件刷新 + 组件面板拖入 |
| `dbdesk/.../jsbridge/DeskDashboard.java` | Vaadin 包装件：`setDefinition` / `updateWidget` / `setMode`；`layout-changed`（400 ms 去抖）、`widget-selected`、`widget-added` 事件 |
| `dbdesk/.../access/data/ApiForwarder.java` | 转发到 dbserver `/api/{version}/{name}`（框架无关，放 access 层） |
| `dbdesk/.../web/DeskApiController.java` | `GET /desk/ping`、`GET|POST /desk/data/{version}/{name}` |
| `dbdesk/.../ui/SessionRecovery.java` | 会话失效直接重载页面（钉住 Vaadin 默认行为） |
| `dbdesk/.../ui/spike/S0DesignerView.java` | 原型设计器 `/s0-designer?dom=light|shadow`（不进导航） |
| `dbdesk/.../ui/spike/S0PortalView.java` | 原型门户 `/p/demo/m1`、`/p/demo/m2`、未发布 `/p/other`（D1 已删除，由正式门户 `/p/{path}` 取代） |
| `dbdesk/src/test/.../ui/S0SpikeTest.java` | 9 个浏览器验证用例（Playwright，`-Ddbdesk.ui.url` 时运行） |

原型类（`ui/spike/*`、`S0SpikeTest`）在 D1 正式实现后删除；`desk-dashboard.ts`、`DeskDashboard`、`ApiForwarder`、`DeskApiController`、`SessionRecovery` 作为正式实现的起点保留并演进。

### 复现步骤

```bash
# 1. 启动 dbserver（内存库）
java -jar dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar start --port 15432 --portX 18080 --bind 127.0.0.1

# 2. 注册两个演示服务（用文件传 JSON，避免 shell 吃掉 SQL 里的单引号）
cat > sales.json <<'EOF'
{"serviceName":"sales","serviceVersion":"1.0","serviceType":"GET","sql":"select r.region, m.month::int as month, (abs(hash(r.region||m.month::varchar)) % 1000)::int as amount from (values ('East'),('North'),('South'),('West')) r(region), range(1,13) m(month)"}
EOF
cat > big.json <<'EOF'
{"serviceName":"big","serviceVersion":"1.0","serviceType":"GET","sql":"select i as id, 'name_'||i as name, i*1.5 as v, (i % 7) as grp from range(0, ${n}) t(i)","parameters":[{"name":"n","defaultValue":"100000"}]}
EOF
curl -X POST http://127.0.0.1:18080/api/registerService -H 'Content-Type: application/json' --data-binary @sales.json
curl -X POST http://127.0.0.1:18080/api/registerService -H 'Content-Type: application/json' --data-binary @big.json

# 3. 构建并启动 dbDesk
mvn -pl dbdesk -DskipTests package
java -jar dbdesk/target/slackerdb-dbdesk-0.2.3-standalone.jar --port 18090 --dbdesk.data.endpoint=http://127.0.0.1:18080

# 4. 浏览器验证（8 个用例；第 9 个重启用例见 S0-4）
mvn -pl dbdesk test -Dtest=S0SpikeTest -Dsurefire.failIfNoSpecifiedTests=false \
    -Ddbdesk.ui.url=http://127.0.0.1:18090/ -Dvaadin.skip=true
```

macOS 实测：`Tests run: 9, Failures: 0, Errors: 0, Skipped: 1`（跳过的是需要手工重启的 S0-4 用例，单独跑通过）。
dbdesk 全量测试（含 `ArchitectureTest`、`HardcodedTextTest`）：201 个，0 失败，97 个浏览器用例因未给 `-Ddbdesk.ui.url` 跳过。

### S0-1 GridStack 嵌入

用例：`gridstackRendersLightDom`、`gridstackRendersShadowDom`、`dragResizeAndDragInLightDom`、`dragResizeAndDragInShadowDom`、`viewModeIsStaticAndNarrowScreenIsOneColumn`。

- 两种挂载方式下 4 个组件都渲染出图，10 万行经代理到达浏览器；
- GridStack 样式生效（`.grid-stack-item` 为 `position: absolute`）；
- Aura 主题不受影响：页面构造式样式表数量、`vaadin-button` 字体与没有仪表板的页面一致；
- 拖动标题栏 → 布局回到 Java；拖缩放手柄 → 图表随格子变窄；从组件面板拖入 → Java 模型多一个组件并出图；
- 浏览态（`setStatic(true)`）拖不动、组件面板隐藏；
- 画布宽度 < 768 px 时自动单列，且单列重排**不回写**布局（只在 12 列时发 `layout-changed`）。

**light 还是 shadow**：两者都能用。建议正式实现用 **light DOM**：GridStack、ECharts 的提示框、拖拽时挂到 `body` 的克隆元素都在同一样式作用域，打印样式也更好写。样式通过一个 `<style>` 元素注入 `document.head`，**不**用构造式样式表，避开 CodeMirror 曾遇到的与 Aura 互相覆盖的问题。

### S0-2 Java ↔ TS 增量同步

用例：`incrementalUpdateKeepsChartInstances`、`perWidgetRefreshCanBeTurnedOnAndOff`。

- 点组件标题 → `widget-selected` 到 Java，表单带出该组件配置；
- Java 表单改标题后调 `updateWidget(json)`：标题立即变化，**所有组件的 ECharts 实例号不变**；对照组"整体重设定义"则全部重建；
- 每组件刷新：`w4` 配置 2 秒刷新，实测按期取数；未配置刷新的组件只取一次；Java 改 `w1` 为 1 秒后开始刷新，改回 0 后停止；
- `layout-changed` 用 `@DomEvent(debounce = 400 ms, TRAILING)`，连续拖动只回传一次。

### S0-3 REST 与 Vaadin 共存

- 本模块此前没有任何 REST 控制器。新增 `@RestController("/desk/**")` 后，Spring MVC 与 Vaadin servlet 共存，`/s0-designer`、`/p/**`、`/sql` 等 Vaadin 路由不受影响；
- `curl` 直接调用（无 Cookie、无 Vaadin 会话）可用，响应不设置会话 Cookie；
- 转发实测（本机回环）：

| 请求 | 经代理 | 直连 dbserver |
|---|---|---|
| `big`，10 万行，3.1 MB | 66–81 ms | 62 ms |
| `big?n=1000000`，100 万行，34 MB | 0.67 s | — |
| 未注册服务 | 透传 dbserver 的 404 与 `retMsg` | — |

- dbDesk 进程 RSS 在上述请求后约 270 MB。数据不经过 Vaadin UIDL，也不进会话内存。

### S0-4 门户长期挂机

用例：`portalMenuAndUnpublished`、`portalRecoversAfterRestart`（需 `-Ddbdesk.s0.restart=true`，运行中手工重启 dbDesk）。

> D1 起这两个用例随原型门户一起移除，改由 `D1PortalTest` 在正式门户上覆盖（三级菜单、发布/撤销/重新发布；重启恢复需 `-Ddbdesk.d1.restart=true`）。

- 两级菜单（`SideNav`）切换仪表板，URL 随菜单变化（`/p/demo/m1` → `/p/demo/m2`）；
- 未发布路径显示"Portal not published"；
- **重启恢复**：页面打开后杀掉 dbDesk，8 秒后重新启动；服务恢复约 3 秒后页面自动重载（服务端构建时间戳从 `03:38:04` 变为 `03:38:21`），两个组件重新出图。
- Vaadin 25 默认就是会话失效时直接重载、不弹提示；`SessionRecovery` 显式钉住这一行为。

**待测试机完成**：24 h 挂机（每 10 秒刷新的 KPI），期间断网一次、重启 dbDesk 一次，确认页面不停在错误提示、浏览器内存不持续增长。步骤见 `DBDESK-TEST-GUIDE.md` 第 8 节。

### S0-5 离线构建

- `@NpmPackage(gridstack 14.1.1)` 后，`vaadin-maven-plugin` 自动写入 `package.json` 与 `package-lock.json`（含 integrity）；
- 离线插件 `NpmCollector` 以 `package-lock.json` 为来源收集 npm 包，新依赖无需改插件；
- production bundle 中 GridStack 单独成块，约 113 KB（未压缩）；
- macOS 上 `mvn -Poffline-package validate`：`BUILD SUCCESS`，`gaps.txt` 为"No gaps recorded"，目标平台 windows-x86_64 / linux-amd64 / linux-arm64；`npmrepo.zip` 181 MB（260 个 npm 包，251 个取自本机缓存、9 个现场 `npm pack`），其中有：

| 包 | 大小 |
|---|---|
| `gridstack-14.1.1.tgz` | 572 KB |
| `echarts-5.6.0.tgz` | 10.4 MB |
| `rolldown-binding-win32-x64-msvc-1.2.13.tgz` | 8.3 MB |
| `rolldown-binding-linux-x64-gnu-1.2.13.tgz` | 8.2 MB |
| `rolldown-binding-linux-arm64-gnu-1.2.13.tgz` | 7.7 MB |

**生成离线包时踩到的环境问题（与 GridStack 无关）**：本机 PATH 上没有 npm，离线插件需要用 npm 现场打包本机缓存里没有的包（这次是 Vite 的 Linux AArch64 原生绑定）。改用 Vaadin 自带的 node（`~/.vaadin/node-v24.21.0`）时发现它的 `bin/npm`、`bin/npx`、`bin/corepack` 是 **0 字节文件**——执行后什么都不做、退出码 0，插件因此报"npm pack did not produce …"。解决：PATH 上放一个真正的 `npm` 包装脚本：

```sh
#!/bin/sh
exec "$HOME/.vaadin/node-v24.21.0/bin/node" "$HOME/.vaadin/node-v24.21.0/lib/node_modules/npm/bin/npm-cli.js" "$@"
```

或直接安装官方 Node.js。仓库文档已要求构建机 PATH 上有 Node/npm，此处只是本机不满足。

**待测试机完成**：在 Windows x64、Linux x64、Linux AArch64 上用新生成的 `offline/*.zip` 断网执行 `mvn -pl dbdesk -DskipTests package`，并打开 `/s0-designer` 确认出图。（`/s0-designer` 已在 D5 删除；改按 `DBDESK-TEST-GUIDE.md` 第 4、7 节做。）

### 约束（正式实现必须遵守）

1. **GridStack 容器不能直接挂在 shadow root 下**。GridStack 初始化时用 `el.parentElement.clientWidth` 兜底取宽度，shadow root 不是元素，`parentElement` 为 `null` 会直接抛错（实测 `TypeError: Cannot read properties of null (reading 'clientWidth')`）。网格外面必须包一层容器。
2. **组件面板的拖入源必须带尺寸**（`gs-w`/`gs-h` 特性或 `setupDragIn` 的 widgets 参数），并且组件面板放在 `<desk-dashboard>` 内部，不跨 Vaadin 组件做拖放。
3. **仪表板运行时里的 JS 与 Java 交互只用两种方式**：属性/方法（Java → TS，单组件增量）和去抖事件（TS → Java）。数据、刷新、联动不经过 Vaadin。

### 测试工具备注

Playwright 的 `page.mouse()` 在按键按下后的移动中会做"拖放拦截"。light DOM 下从组件面板拖入时，这一步一直等不到结果，测试线程挂住（页面本身空闲，经 CDP 暂停取栈确认）。改用 CDP `Input.dispatchMouseEvent`（与真实鼠标同一条输入通路）后两种挂载方式都正常。这是测试工具的问题，不是产品问题；`S0SpikeTest` 的拖拽辅助方法已改为 CDP 输入，并对每个用例设置 240 秒超时。

### 附带发现

- 注册数据服务时，若用 shell 单引号字符串内嵌 JSON，SQL 里的单引号会被 shell 吃掉，服务端照单全收并在调用时才报 `Binder Error`。用 `--data-binary @file.json` 传 JSON 可避免。dbserver 本身行为正确。

---

## S1：SQL 补全（DuckDB 2.0.1.0 `sql_auto_complete`）

### 结论

**可用，作为补全的主来源；但必须随服务端分发 `autocomplete` 扩展，并在客户端做三处加工。** 经 slackerdb 服务端（pgwire）调用这一步尚未实测，见"未完成"。

### 关键事实

1. **`autocomplete` 不是 slackerdb 内置扩展。** 经 pgwire 查 `duckdb_extensions()`：`icu`、`json`、`parquet` 为 `(BUILT-IN)`，`autocomplete` 未安装；直接调用 `sql_auto_complete` 报 `Extension Autoloading Error`（dbserver 启动时 `autoinstall_known_extensions = false`，不会联网下载，行为正确）。
2. **官方为全部目标平台发布了该扩展**：`http://extensions.duckdb.org/v2.0.1/{osx_arm64,linux_amd64,linux_arm64,windows_amd64}/autocomplete.duckdb_extension.gz` 均返回 200；osx_arm64 解压后 11.5 MB。
3. **分发方式沿用现有机制**：dbInstall 的 `resource/<平台>/extensions/v<DuckDB版本>/<平台>/*.duckdb_extension`（与 httpfs、ducklake 同一目录），dbserver 用 `extension_dir` 指向它。需要把 `autocomplete` 加进 `pack/pack-hook.sh` 的必需扩展清单。
4. **同一个扩展还提供格式化函数 `duckdb_format_sql`**（见 S2）。一次分发，补全与格式化都有。

### 行为实测（DuckDB CLI v2.0.1，内置同一扩展）

建表：`sales.orders(order_id, customer_id, order_date, amount, status)`、`sales.customers(customer_id, customer_name, region)`、`main.inventory(item_id, item_name, qty)`。

| 光标前文本 | 前几个建议 | 评价 |
|---|---|---|
| `select * from ` | customers, inventory, orders, `(`, abort, absolute… | 表名在前，后面跟大量关键字 |
| `select * from sales.` | customers, inventory, orders, add_grammar_extension… | **不按 schema 过滤**（`main.inventory` 也出现） |
| `select * from sales.ord` | orders, … | 正确 |
| `select * from sales.orders where amo` | amount, order_date, order_id, status | 正确，列名在前 |
| `select * from sales.orders o where o.` | amount, customer_id, **customer_name, item_id, item_name**… | **不识别别名**，给出所有表的列 |
| `… join sales.customers c on o.customer_id = c.cus` | customer_id, customer_name, customers… | 可用 |
| `select str_spl` | str_split, str_split_regex… | 函数补全正确 |
| `select 1; select * from sales.cu` | customers… | 多语句时按最后一条补全 |
| `select '中文' from sales.cu` | customers…，`suggestion_start` = **27** | **`suggestion_start` 是 UTF-8 字节偏移**（按字符应为 23） |

性能：2000 张表的目录下，单次调用 1–3 ms；结果固定最多 100 条。大目录下 `where amou` 的候选按字母序给出所有表的 `amount_*`，当前表的列不一定排在前面。

### 客户端必须做的加工

1. **字节偏移转字符偏移**：`suggestion_start` 按 UTF-8 字节计，CodeMirror 按 UTF-16 码元计，含中文时必须换算，否则替换位置错。
2. **前缀过滤与排序**：按已输入前缀过滤；目录对象（表、列、函数）排在关键字前；前缀为空时只给目录对象。
3. **`schema.` 与 `别名.` 两种上下文由客户端处理**：用 `information_schema`（`MetadataReader` 已有）+ 本条语句里 FROM/JOIN 的别名解析，给出精确的表、列；其余上下文用 `sql_auto_complete`。

> D7 实现时第 1 条改为不需要：替换范围由 dbDesk 自己的词法（`SqlContext`）按字符算出，`suggestion_start` 不再使用。第 2、3 条照此实现，见 `DBDESK-PRACTICAL-PLAN.md` 的 D7 完成记录。

### 未完成：经 slackerdb 服务端调用

计划的验证是：把下载的 osx_arm64 扩展 `LOAD` 进运行中的 dbserver，经 pgwire 调 `sql_auto_complete`，确认它看得到 slackerdb 的目录（含 attach 的库）、并测延迟。**这一步被本机权限策略拦下（把下载的原生扩展加载进服务进程），未执行。** 需要在测试机上按正式分发方式做：

```bash
# dbserver 配置 extension_dir 指向含 autocomplete 的目录后启动，然后经 pgwire：
select * from sql_auto_complete('select * from ');      -- 应出现 slackerdb 中的表
select duckdb_format_sql('select 1 from t');            -- 应返回格式化结果
```

---

## S2：SQL 格式化（DuckDB 2.0.1.0）

### 结论

**用 DuckDB 自带的 `duckdb_format_sql`，不需要前端格式化库。** 它同样来自 `autocomplete` 扩展（经 pgwire 调用报同样的 `Extension Autoloading Error`），随 S1 一起分发。

### 两个候选

| | `json_serialize_sql` → `json_deserialize_sql` 往返 | `duckdb_format_sql(sql [, config])` |
|---|---|---|
| 输出 | 单行 | 多行缩进 |
| 注释 | **丢失** | 保留（块注释、行尾注释） |
| 语句类型 | **只支持 SELECT**（INSERT/DDL 报 "Only SELECT statements can be serialized"） | SELECT / INSERT / UPDATE / DDL / 多语句 |
| DuckDB 方言 | **改写**：列表推导展开成 `list_apply(list_filter(…))`，`{…}` 变 `struct_pack`，加大量括号 | 保留：FROM 在前、`EXCLUDE`、列表推导、lambda、`::json ->>`、`QUALIFY`、`GROUP BY ALL` |
| 结论 | 不可用 | **采用** |

### `duckdb_format_sql` 实测

```sql
select duckdb_format_sql('select a, b /* keep me */ from t where x = 1 -- trailing
 and y in (1,2) order by a');
```
```
SELECT a, b /* keep me */
FROM t
WHERE x = 1 -- trailing
  AND y IN (1, 2)
ORDER BY a
```

- 配置：`keyword_case`（`upper` | `lower` | `preserve`）、`indent_size`；未知键报错 `unknown config key`；
- 性能：300 段 `UNION ALL`（31 K 字符）格式化 5 ms；
- 中文字面量、中文别名保留；
- PL/SQL：`DO $$ … $$` 整块原样保留；裸写的 `DECLARE … BEGIN … END` 会被按普通语句拆行（`BEGIN x := 1;` 合到一行）；
- 小瑕疵：列表推导里的 `in`、`if` 被转成大写；结构体字面量 `{…}` 缩进偏深；
- **语法错误不报错**：`select from where` 照样输出三行。格式化前不能把它当语法检查。

### 客户端约定

- 有选区格式化选区，否则全文；
- 以 `DECLARE` / `BEGIN` 开头且不在 `DO $$` 里的语句跳过不格式化；
- 扩展不可用时（旧服务端），格式化按钮置灰并提示，不引入前端格式化库作为后备。

---

## S3：GridStack × Vaadin × 离线打包

已在 S0（S0-1、S0-5）中完成，见上文。

---

## S4：ECharts 导出、Excel、打印

### 结论

| 项 | 选择 |
|---|---|
| ECharts 版本 | **升级到 6.1.0**（5.6.0 是 5.x 最后一版）。原型与现有 `chart-view.ts` 编译通过，S0 全部用例在 6.1 下重跑通过 |
| 组件导出 SVG | **SSR 模式的 SVG 实例重绘**：`echarts.init(null, null, {renderer:'svg', ssr:true, width, height})` + `renderToSVGString()`；页面上照常用 Canvas |
| 组件导出 Excel | **`write-excel-file`**（MIT），按需懒加载；`exceljs` 不采用 |
| 打印 / PDF | **独立打印页**：把每个组件导出成 SVG 图片，按原 12 列布局摆进 CSS Grid，在隐藏 iframe 里 `print()`；"导出 PDF"即在打印对话框里另存为 PDF |

用例：`S4ExportTest`（3 个）全部通过；产物见下。复现：同 S0 的启动步骤，然后

```bash
mvn -pl dbdesk test -Dtest=S4ExportTest -Dsurefire.failIfNoSpecifiedTests=false \
    -Ddbdesk.ui.url=http://127.0.0.1:18090/ -Dvaadin.skip=true -Ddbdesk.s4.out=/tmp/s4
```

### SVG 导出

- 柱状图导出 5.6 KB 的 SVG：文字是 `<text>`（矢量），不含嵌入位图，`DOMParser` 可解析；
- 组件标题改成"销售额（按区域）"后导出，中文原样在 SVG 里；
- KPI 用 SVG 模板生成（标题 + 数值）；表格组件不提供 SVG；
- 组件右上角的 SVG 按钮触发真实下载（文件名取组件标题）。

### Excel：两个库对比（10 万行 × 4 列，Chrome headless，本机）

| | write-excel-file 4.1.7 | exceljs 4.4.0 |
|---|---|---|
| 懒加载 chunk | **77 KB**（gzip 21 KB） | 929 KB（gzip 256 KB） |
| 生成耗时 | **491 ms** | 741 ms |
| 文件大小 | 2.37 MB | 2.64 MB |
| 行数校验（解压 `sheet1.xml` 数 `<row`） | 100 001 ✅ | 100 001 ✅ |
| 维护状态 | 活跃：12 月 6–8 日连发 4 个版本 | 最近一次发布 2023-10 |

选 `write-excel-file`：体积小一个数量级、更快。代价是它版本迭代很快，**必须锁定版本**，升级时重跑导出用例。导出的是组件当前（联动过滤后）的行，与页面所见一致。

### 打印 / PDF

- 12 个组件（约 3 屏高）的打印页用 Chrome 生成 A4 横向 PDF：**3 页，62 KB**；逐页查看，没有组件被分页截断（`break-inside: avoid` 对 CSS Grid 项生效），布局与页面一致，图表文字在 PDF 里是矢量文本；
- 不在 Vaadin 页面上直接 `window.print()`：Vaadin 布局满高、内部滚动，直接打印只会得到第一屏；独立打印页没有这个问题，也不需要为 Vaadin 写打印样式；
- 页面上的"Print / PDF"按钮走同一路径：建隐藏 iframe → 等图片加载 → `print()` → 1 秒后移除 iframe，实测无报错、iframe 被清理。

### 体积（production bundle，未压缩 / gzip）

| chunk | ECharts 5.6（S0） | ECharts 6.1 + SVG 渲染器 + 导出（S4） |
|---|---|---|
| ECharts 核心 | 516 KB / 171 KB | 559 KB / 188 KB |
| 仪表板元素（含 GridStack） | 113 KB / 32 KB | 138 KB / 42 KB |
| write-excel-file（懒加载） | — | 77 KB / 21 KB |
| exceljs（懒加载，原型对比用，正式版删除） | — | 929 KB / 256 KB |

### 构建约束（新发现）

Vaadin 25 执行 `npm install` 时带 `--min-release-age=1`：**发布不满 1 天的 npm 版本装不上**（实测 `write-excel-file@4.1.9` 报 `ETARGET … with a date before …`）。`@NpmPackage` 锁定的版本必须至少发布满一天；这也是一道供应链冷却期，保留不改。
