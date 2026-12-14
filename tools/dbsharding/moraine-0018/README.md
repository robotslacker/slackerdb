# moraine 补丁：ducklake_plan_scan / ducklake_scan_task（归档）

`0001-plan-scans-into-tasks.patch` 是 moraine 仓库的一个提交（原提交 `fd00a55`，fork `robotslacker/moraine` 的 `p0-scan-planning` 分支），用 `git format-patch` 导出。归档在这里是为了不依赖 fork 上的分支：日后 fork 的分支删了、`poc-restapi` 移动了，照样能恢复。

内容：

* `patches/ducklake/0018-feat-plan-scans-into-tasks.patch`：DuckLake 补丁，新增 `ducklake_plan_scan`（按 Iceberg 的 plan → task 模型把表在某个快照的文件打包成任务）和 `ducklake_scan_task`（用表自己的扫描执行一个任务；快照的文件变了就报错）。设计见 `docs/DBSHARDING-DESIGN.md` §5.3、§15.1；
* `test/sql/scan_planning.test`：正确性测试；
* `patches/ducklake/README.md`、`ducklake.cmake`、`xtask/src/ducklake_patch.rs`、`xtask/src/e2e.rs`：把 0018 接进 moraine 的补丁列表和构建。

基线：原提交的父提交是 moraine fork `poc-restapi` 上的 `ef71da9`（2026-12-13）。**从未向上游（duckdb/ducklake、morainedb/moraine）提交过 issue 或 PR**，重启前也不要提交（设计文档 §12）。

恢复：

```bash
cd ~/work/moraine
git checkout -b p0-scan-planning <当前要基于的分支>
git am /path/to/slackerdb/tools/dbsharding/moraine-0018/0001-plan-scans-into-tasks.patch
```

基线变化较大时 `git am` 可能冲突。冲突多半在 `patches/ducklake/README.md` 的补丁列表、`ducklake.cmake` 的补丁顺序，以及 DuckLake 自身的源码（0018 是对 DuckLake 源码的补丁，DuckLake 升级后要重新生成）。按 `test/sql/scan_planning.test` 验证。

当时的构建：fork CI run 49196972024（Linux x86-64，扩展 sha256 `7e7ba92ecd01a2f0…`），CI 产物会过期，重启时需要重新构建。
