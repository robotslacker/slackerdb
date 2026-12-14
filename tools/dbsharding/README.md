# dbsharding（已归档，2026-12-14）

dbsharding 是"一条大查询分到集群多个节点上执行"的设计与 P0 验证。**2026-12-14 起暂停，不再推进**；全部结论和设计在 [docs/DBSHARDING-DESIGN.md](../../docs/DBSHARDING-DESIGN.md)，开头的"归档说明"写了结论摘要、未解决的问题、重启的前提和步骤。

本目录是 P0 用过的工具，原样保留：

| 目录 | 内容 | 设计文档 |
|---|---|---|
| `moraine-0018/` | moraine 补丁 0018（`ducklake_plan_scan` / `ducklake_scan_task`）的导出，可用 `git am` 恢复，不依赖 fork 上的分支 | §5.3、§15.1 |
| `hash-compare/` | DuckDB `hash()` 跨平台一致性比对（x86-64 / ARM64 / Windows） | §15.4 |
| `p0-tpch/` | TPC-H 阶段 SQL 测试：手工把查询拆成阶段 SQL 在 PVE 集群上执行，与单机对比；含共享存储并发上限和存储延迟探针 | §15.5～§15.7 |

产品代码里**没有** dbsharding 的任何改动（P1 没有开始），所以现有功能不受影响。P0 期间顺带做的两项 cluster / dbserver 改进已独立合入 master，与 dbsharding 无关：SQL 历史的执行统计 `sql_history_stats`（`0574fe5c`）、租约时序配置项 `cluster.lease_*`（`1f9c3004`）。
