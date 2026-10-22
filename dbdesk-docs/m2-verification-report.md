# DbDesk M2 验证报告：调度中心（桶 A 调度器部分）

> 续 [dbdesk-verification-report.md](dbdesk-verification-report.md)（M0/M1）。**结论：调度器这条线可交付** ——
> 能力矩阵里除 `sqlTask`（按设计恒 false）外全部为 true，插件在默认服务端可启动，控制台能建/改/删/跑/查历史。
> 过程记录见 [m2-kickoff.md](m2-kickoff.md)。

---

## 1. 能力矩阵（`GET /scheduler/capabilities` 实测）

| 能力 | 值 | 含义 | 证据 |
|---|---|---|---|
| `contractVersion` | 1 | 契约版本 | 契约测试 |
| `runCrud` | **true** | run 建/列表/启动/停止/中止/丢弃 | 控制台 + 真机 |
| `taskCrud` | **true** | 任务建/改/删（局部更新） | 契约 17/17 |
| `templateRead` | **true** | 读项目模板目录 | 控制台下拉 |
| `templates` | **true** | 模板写（上传/读/删） | 契约 + UI |
| `globalHistory` | **true** | 跨 run 执行流水（时间窗/汇总） | 契约 + UI |
| `zipImport` | **true** | 整包导入模板 zip | 契约 + UI |
| `sqlTask` | false | SQL 不是任务类型（写进 HOP 工作流的 SQL action） | 设计如此 |
| `quartz.started / threads` | true / 10 | Quartz 真实状态（不是硬编码常量） | 契约 |
| `hop.ready` | **true** | `hop.runScript` + `projects/default/` 都到位 | §4 |

---

## 2. 服务端（plugin-scheduler）本阶段交付

| 端点 | 语义 |
|---|---|
| `POST /run/{id}/task/create|update|delete` | 任务写接口；局部更新；与内联任务**同一套校验** |
| `GET /history?hours=&runId=&taskName=&limit=` | 跨 run 流水 + `summary{success,failed,running}` |
| `GET /project/{type}/file?path=` | 读模板 |
| `POST /project/{type}/upload` | 写模板（**先校验 JSON 后落盘**） |
| `POST /project/{type}/delete` | 删模板 |
| `POST /project/{type}/import` | zip 整包导入（base64；逐条目路径校验；条目/大小上限） |

## 3. 控制台（dbdesk）本阶段交付

- `SchedulerClient`：capabilities / runs / 任务 CRUD / 登记调度 / 日志尾巴 / 模板读写删 / zip 导入 / 历史；
- `SchedulerView`（`/scheduler`，挂 `MainLayout`）：
  - Run：列表、新建（项目类型下拉 + runId）、启动/停止/丢弃、**选中显示 `runId · 项目 · 状态 · workDir`**；
  - 任务：列表（类型/策略/cron/开关/调度/运行态）、表单（脚本/类型/策略/cron/超时/**启用/分组/顺序/描述**）、建/改/删/登记调度；
  - 日志：**按任务下拉 + 行数 + 刷新**；
  - 历史：时间范围（1h/24h/7d/全部）+ 刷新 + 汇总 + 表格（开始/耗时/结果/信息）；
  - 模板：内联面板（路径 + JSON + 读取/上传/删除 + **上传 zip**）。
- 菜单「ETL 调度」**只在该实例声明 `contributes.etl` 时出现**；没有插件的实例直接访问会显示"调度器不可用"而不是白屏。

---

## 4. 四个环境阻塞点（都修了，都记进 m2-kickoff）

| # | 症状 | 根因 | 修复 |
|---|---|---|---|
| 1 | 插件起不来 | 命令行参数被统一 `toLowerCase()`，camelCase 插件参数取不到 | 含 `.` 的参数保留原样大小写 |
| 2 | `Schema sysaux does not exist` | 服务端只在开启 SQL 历史时建 `sysaux` | 插件自己建 schema（自给自足） |
| 3 | 状态 `RESOLVED`、`/scheduler/*` 全 404、**无异常** | 插件把 `quartz` 声明为 `provided`，宿主没带 | dbserver 加 `quartz`（runtime） |
| 4 | `404 Project not found: list` | `/project/list` 被 `{projectType}` 路由吃掉 | 静态路由先注册 + 回归用例 |

## 5. 五个已记录的坑

1. `mvn test` 不更新正在跑的 jar（改完要 `package` 再重启）；
2. Vaadin `Dialog` 在本组合下**不生成 overlay**，内容内联到页面底部 → 改用内联面板；
3. Vaadin `TabSheet` 只把"选中 tab"的内容放进 DOM，切换瞬间元素不存在 → 改上下堆叠；
4. Grid 行在 shadow root、单元格经 slot 投到 light DOM：`evaluate` 里 `querySelector('#grid tr')` 拿不到行，`textContent` 会被回收单元格骗到；
5. 服务端把会话从 `/status` 摘掉有延迟，`kill` 之后要**轮询到真的消失**再刷表。

---

## 6. 验收数据

| 套件 | 结果 |
|---|---|
| `SchedulerContractApiTest`（内存 DuckDB + Javalin） | **17/17** |
| `SchedulerViewTest`（真机，`-Ddbdesk.scheduler.ui.url` 门控） | **4/4** |
| dbdesk 全量 | **78 个用例：74 绿 + 4 条件跳过** |
| 真机链路 | run 建/启/停/丢弃；任务建改删；SHELL 任务真跑 → 历史"成功"；HOP 经桩跑通（retCode=0） |

---

## 7. 已知边界

1. **桩 HOP** 只证明调用参数正确，不执行真实工作流；真 ETL 需 `-HopRunScript` 指向真实 `hop-run`。
2. **`/scheduler/*` 与管理口同源**：没有额外鉴权（沿用服务端 `access_mode`），公网部署需要前置网关。
3. **历史只存元数据**（retCode/时间段/日志路径），日志正文在文件里、按 tail 读；没有做日志聚合检索。
4. **Quartz 非持久化**：重启后靠 `/scheduler/state/lost` 列出"定义还在、调度已丢"的任务，由客户端触发恢复。
5. **模板写接口**直接落盘到 `projects/<type>/`，没有版本/审计（本地控制台定位，暂不需要）。

---

## 8. 复现

```powershell
# 1) 带调度器的实例（含 HOP 桩；真 HOP 用 -HopRunScript）
pwsh -File dbdesk/m2/Start-SchedulerInstance.ps1
# 或只准备环境不启动：
pwsh -File dbdesk/m2/Start-SchedulerInstance.ps1 -NoStart

# 2) 控制台指向它（-D 必须在 -jar 之前）
java -Ddbdesk.connections.file=dbdesk/target/m2-connections.json `
     -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar --no-browser --port 8091 --no-server

# 3) 验证
mvn -B -pl plugin-scheduler -am test "-Dtest=SchedulerContractApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -B -Pdbdesk -pl dbdesk test "-Ddbdesk.scheduler.ui.url=http://127.0.0.1:8091/" "-Dtest=SchedulerViewTest"
```
