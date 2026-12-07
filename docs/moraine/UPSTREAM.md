# moraine 来源说明

> **2026-12-07 起不再在 SlackerDB 仓库中保存 moraine 源码。** moraine 改在独立克隆中维护：fork 仓库
> https://github.com/robotslacker/moraine （`main` 分支，本地路径 `~/work/moraine`）。下面记录的本地修复
> （#558、#559、#560）都已合入该 fork 的 `main`。本文件保留为 vendored 期间的来源与修改记录；
> 文中的 `moraine/...` 路径指当时 SlackerDB 仓库里的副本，在独立克隆中对应仓库根目录。

本目录曾是 moraine 的源码副本（vendored），由 SlackerDB 工程统一维护。

## 来源

| 项目 | 值 |
| --- | --- |
| 来源仓库 | https://github.com/robotslacker/moraine （fork 自 https://github.com/morainedb/moraine ） |
| 分支 | main |
| 来源 commit | `92356318ba51c8ca5722cbcd7492833674093a7e` |
| commit 时间 | 2026-12-05 21:55:04 -0500 |
| commit 标题 | test: name the key-spreading offset and borrow handles in one place (#555) |
| moraine 版本 | 0.10.0（`Cargo.toml` workspace 版本） |
| 引入 SlackerDB 的时间 | 2026-12-06 |
| 许可 | MIT OR Apache-2.0（见本目录 `LICENSE-MIT`、`LICENSE-APACHE`） |

## 子模块（在 SlackerDB 仓库根目录的 `.gitmodules` 中登记）

| 路径 | 仓库 | 固定的 commit | 说明 |
| --- | --- | --- | --- |
| `moraine/duckdb` | https://github.com/duckdb/duckdb | `8d78114e90a53823803660bf821f6073ac87da8c` | 即 tag `v2.0.1`，与 SlackerDB 使用的 `duckdb_jdbc 2.0.1.0` 一致 |
| `moraine/extension-ci-tools` | https://github.com/duckdb/extension-ci-tools | `71304ce91a20127650bb65335da5b8dadc28a3ea` | 位于 `v2.0-cyanoptera` 分支（v2.0.x 系列分支，上游无单独的 v2.0.1 分支） |

这两个 commit 与 `.github/duckdb-versions` 中的主 pin `v2.0.1` 一致，`cargo xtask check-pins` 会校验。

初始化子模块（在 SlackerDB 仓库根目录执行）：

```sh
git submodule update --init --depth 1 moraine/duckdb moraine/extension-ci-tools
```

## 与上游相比的差异

引入时对上游文件不做修改，只做了以下调整：

1. 去掉了 moraine 自身的 `.git` 与 `.gitmodules`。子模块改由 SlackerDB 根目录的 `.gitmodules` 管理，路径前缀为 `moraine/`。
2. 未引入上游的编辑器配置 `.claude/settings.json`、`.vscode/*`（被 SlackerDB 根 `.gitignore` 排除）。
3. 新增本文件 `UPSTREAM.md`、Windows 编译说明 `WINDOWS-BUILD.md`、`.gitattributes`（禁止行尾转换，保证 Windows 检出后补丁文件与上游逐字节一致）。

之后对 moraine 源码的每一处本地修改，都要在下面的「本地修改记录」中登记，便于将来与上游比对、提交上游补丁或同步上游。

## 本地修改记录

| 日期 | 修改 | 原因 | 是否已提交上游 |
| --- | --- | --- | --- |
| 2026-12-06 | 无（初次引入） | — | — |
| 2026-12-07 | `xtask/src/benchmarks.rs`、`xtask/src/clickbench.rs`、`xtask/src/duckdb.rs`、`xtask/src/s3.rs`：Unix 专属代码加 `cfg(unix)` 门控，`make_executable` 增加 Windows 空实现 | xtask 在 Windows 上无法编译（`process_group`、`PermissionsExt`、`make_executable` 缺失） | 已提交：[morainedb/moraine#556](https://github.com/morainedb/moraine/pull/556)（2026-12-07，fork main 已合入 `d882e4c`） |
| 2026-12-07 | `xtask/src/duckdb.rs`：新增 `recipe_path`，`EXT_FLAGS` 中的路径改为正斜杠 | `make` 配方的 shell 会吃掉 Windows 反斜杠，CMake 收到损坏的 `DUCKLAKE_PATCH_SOURCE` | 已提交：[morainedb/moraine#556](https://github.com/morainedb/moraine/pull/556)（2026-12-07，fork main 已合入 `d882e4c`） |
| 2026-12-07 | `CMakeLists.txt`：非 APPLE/UNIX 分支的 `RUST_PLATFORM_LIBS` 设为 `crypt32` | `rustls-platform-verifier` 调用 Windows `Cert*` API，扩展链接报 `LNK2019` | 已提交：[morainedb/moraine#556](https://github.com/morainedb/moraine/pull/556)（2026-12-07，fork main 已合入 `d882e4c`） |
| 2026-12-07 | `crates/moraine/src/store/cache_identity.rs`：新增 `CacheIdentity::unrooted_local()`；`crates/moraine-duckdb/src/abi/attach.rs`：本地 `DATA_PATH` 改用它命名缓存 | Windows 上 `CacheIdentity::local(&LocalFileSystem::new())` 无法解析根，本地 `DATA_PATH` 挂载报 `cannot identify local data store`；Unix 上取值不变 | 已提交：[morainedb/moraine#557](https://github.com/morainedb/moraine/pull/557)（2026-12-07，Windows 复验通过后提交；fork main 已合入 `5108154`） |
| 2026-12-07 | `crates/moraine-duckdb/src/commit_request.rs`：提交改用 `block_on_commit` 等待；`runtime.rs`：新增仅测试用的「提交开始后挂起」注入点；`commit_request/tests.rs`：回归测试 | 提交已发出后被取消，返回 `Interrupted!`（误报失败），但提交实际会生效；应返回 `COMMIT_OUTCOME_UNKNOWN`。集群 PoC M0 在 S3 中断场景发现 | 已提交：[morainedb/moraine#558](https://github.com/morainedb/moraine/pull/558)（2026-12-07，fork 分支 `fix/commit-outcome-on-cancel` `8de8e91`；fork main 已合入 `b60f3d2`）；Windows 复验通过（单测，2026-12-07，见 `WINDOWS-BUILD.md` 5.5） |
| 2026-12-07 | `crates/moraine-duckdb/src/abi/attach.rs`：新增 `endpoint_url`，不带协议的 endpoint 按 `USE_SSL` 补 `http://` / `https://`；`abi/tests.rs`：回归测试 | DuckDB S3 secret 惯用不带协议的 endpoint，原样交给 object_store 会 panic，并使整个 DuckDB 实例失效。集群 PoC M0 在 SILO 上发现 | 已提交：[morainedb/moraine#559](https://github.com/morainedb/moraine/pull/559)（2026-12-07，fork 分支 `fix/s3-endpoint-scheme` `dbb7f68`；fork main 已合入 `b60f3d2`）；Windows 复验通过（单测 + RustFS 上 `s3://` 端到端，修复前同一命令会 panic，2026-12-07，见 `WINDOWS-BUILD.md` 5.5） |
| 2026-12-07 | `crates/moraine/src/store/retry.rs`：新增 `check_credentials`；`crates/moraine/src/catalog/handle.rs`：`open` 与 `open_read_only` 先做一次凭据检查；`catalog/handle/tests.rs`：回归测试 | S3 拒绝凭据（401/403）时，SlateDB 把 `PermissionDenied`/`Unauthenticated` 当作临时错误无限重试，ATTACH 永不返回也不报错。集群 PoC M2 发现 | 已提交：[morainedb/moraine#560](https://github.com/morainedb/moraine/pull/560)（2026-12-07，fork main 已合入 `5dbbb9a`）；SlateDB 侧 issue [slatedb/slatedb#2320](https://github.com/slatedb/slatedb/issues/2320)。未覆盖：完全没有凭据时（AWS 默认凭据链连不上实例元数据）仍会无限等待 |
| 2026-12-07 | `WINDOWS-BUILD.md`：改写为实测通过的版本（环境、构建、验证、已知问题） | 原文件标注「未验证」，Windows 上实测后修订 | 不适用（本仓库自有文档） |

## 同步上游的方法

1. 在临时目录 clone 上游，检出目标 commit。
2. 用目录比对工具将其与本目录比较，合入上游改动，保留「本地修改记录」中的改动。
3. 若上游改变了 DuckDB pin（`.github/duckdb-versions`），同步更新 SlackerDB 根目录 `.gitmodules` 对应子模块的 commit，并确认与 SlackerDB 的 `duckdb_jdbc` 版本一致。
4. 更新本文件「来源」表格中的 commit。

注意：上游的 `cargo xtask bump-duckdb` 会改写 moraine 自身的 `.gitmodules`，该文件在本仓库中已不存在；升级 DuckDB 时请手工更新 SlackerDB 根目录的 `.gitmodules` 与子模块 commit。

## 编译

- macOS：见 `CONTRIBUTING.md`；已验证的步骤记录在方案文档「前期准备记录：Mac」一节。核心命令为 `cargo xtask build-extension`（不要直接 `make release`）。
- Windows：见 `WINDOWS-BUILD.md`（2026-12-07 在 Windows 11 x64 + DuckDB v2.0.1 上实测通过：工作区编译、扩展编译、CLI 与 JDBC 加载、双写者 fencing）。核心命令为 `cargo xtask build-extension`（不要直接 `make release`）。
