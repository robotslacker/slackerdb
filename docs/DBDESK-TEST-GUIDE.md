# dbDesk 测试指南（Windows x64 / Linux x64 / Linux AArch64 / macOS）

本文写给在测试机上验证 dbDesk（D1–D7）的人，按本文就能独立完成，不需要访问在线文档。
设计与各阶段记录见 [DBDESK-PRACTICAL-PLAN.md](DBDESK-PRACTICAL-PLAN.md)，用户手册见 `docs/zh_cn/16-dbDesk控制台.adoc`（英文 `docs/en/16-dbdesk.adoc`）。

## 1. 要证明什么

| # | 验证项 | 平台 | 怎么判断通过 |
|---|---|---|---|
| A | **离线构建**：断网用仓库的离线包（`offline/`）构建出 dbDesk | Windows x64、Linux x64、Linux AArch64 | 第 4 节命令 `BUILD SUCCESS`，jar 里有前端 bundle |
| B | **离线安装包**：带 `autocomplete` 扩展的安装包能打出来、能装上 dbDesk | Windows x64、Linux x64、Linux AArch64 | 第 5 节打包通过，安装后 `slackerdb-desk` 服务可访问 |
| C | **功能**：自动化用例全部通过 | 全部四个平台 | 第 6 节用例 0 失败；D7 走"有扩展"分支 |
| D | **运行期离线**：断网时所有页面正常，浏览器不访问外部地址 | 全部四个平台 | 第 7 节 `D8OfflineTest` 通过，人工检查项正常 |
| E | **门户长期挂机**：24 小时自动刷新不出错、内存不持续增长 | 任选一个平台 | 第 8 节记录 |

macOS 不在离线构建和离线安装包的目标平台里（离线插件只收集 Windows x64、Linux x64、Linux AArch64 的原生包，安装器也只打这三个平台），macOS 只做 C、D、E。

## 2. 用哪个版本

| 组件 | 来源 | 版本 |
|---|---|---|
| SlackerDB | gitee `poc/cluster` 分支（或 `master`） | 不早于 D8 的提交（含本文） |
| DuckDB | dbserver 的 `duckdb_jdbc` | 2.0.1（JDBC `2.0.1.0`） |
| `autocomplete` 扩展 | DuckDB 官方 | v2.0.1 |
| JDK | Temurin 或同等 | 21 |
| Maven | | 3.9.16（根 POM 强制） |
| Node.js | 官方 | ≥ 23.6（前端单测要求；构建只要求 PATH 上有 `node`、`npm`） |
| Chrome | 系统安装的 Google Chrome | 任意近期版本（浏览器用例用它，不下载 Playwright 浏览器） |

**`autocomplete` 扩展**（D7 的补全与格式化用）。在能上网的机器上下载，解压后核对 sha256，再拷到测试机：

```
http://extensions.duckdb.org/v2.0.1/<平台>/autocomplete.duckdb_extension.gz
```

| 平台目录 | 解压后大小（字节） | sha256 |
|---|---|---|
| `linux_amd64` | 15594262 | `6ff7a34375fd23ef2de681c8e1a0beefec446f1106fc7ed7722d097c08ae0f00` |
| `linux_arm64` | 15259846 | `768c647a501baed35845f0a8c17b763b65586d73c8146dd2e04e9e7f86488ab4` |
| `windows_amd64` | 45960214 | `2004633b4f1377cfa6dad15cdb6547582fdf30fa51cfe3182fc373427fb095ed` |
| `osx_arm64` | 11471766 | `2100f193d510b1fd535a616c72f5eab5e5a56fc334948c694059b2bff1fac829` |

核对命令：Linux `sha256sum autocomplete.duckdb_extension`；macOS `shasum -a 256 …`；Windows `Get-FileHash autocomplete.duckdb_extension`。

## 3. 环境准备

1. 克隆仓库，切到第 2 节的版本：`git log --oneline -1` 记下提交号。
2. 离线包：仓库根目录的 `offline/` 不入库，由发布者在联网机器上生成后拷贝过来（生成方法见第 9 节）。确认 `offline/gaps.txt` 是 `No gaps recorded.`，`offline/MANIFEST.txt` 的生成时间晚于 D8 的提交，`npm repository` 里有 `echarts-6.1.0`、`gridstack-14.1.1`、`write-excel-file-4.1.7`：
   ```bash
   unzip -l offline/npmrepo.zip | grep -E "echarts-6|gridstack-14|write-excel-file-4"
   ```
3. 解压离线包（目录名按下文命令约定）：
   ```bash
   cd offline && unzip -q javarepo.zip && unzip -q npmrepo.zip && cd ..
   ```
   Windows：`Expand-Archive offline\javarepo.zip offline`、`Expand-Archive offline\npmrepo.zip offline`。
4. 扩展目录：建一个目录（下文记作 `<EXT>`），把扩展放成 `<EXT>/v2.0.1/<平台目录>/autocomplete.duckdb_extension`。

## 4. A：离线构建（Windows x64、Linux x64、Linux AArch64）

**先断网**（拔网线或关闭网卡），然后在仓库根目录执行。`<OFF>` 是 `offline/` 的绝对路径，`<M2>` 是一个**空的**新目录（不要用 `~/.m2`，否则测不出离线包缺什么）。

Linux：

```bash
export NPM_CONFIG_CACHE=<OFF>/npmrepo NPM_CONFIG_OFFLINE=true
rm -rf dbdesk/node_modules
mvn -o -Dmaven.repo.local=<M2> -Dmaven.repo.local.tail=<OFF>/javarepo -pl dbdesk -am clean package -DskipTests
```

Windows（PowerShell）：

```powershell
$env:NPM_CONFIG_CACHE = "<OFF>\npmrepo"; $env:NPM_CONFIG_OFFLINE = "true"
Remove-Item -Recurse -Force dbdesk\node_modules -ErrorAction SilentlyContinue
mvn -o "-Dmaven.repo.local=<M2>" "-Dmaven.repo.local.tail=<OFF>\javarepo" -pl dbdesk -am clean package -DskipTests
```

通过的标准：

- `BUILD SUCCESS`；
- `dbdesk/target/slackerdb-dbdesk-0.2.3-standalone.jar` 存在，里面有前端 bundle：
  ```bash
  unzip -l dbdesk/target/slackerdb-dbdesk-0.2.3-standalone.jar | grep -c "META-INF/VAADIN/webapp/VAADIN/build/.*\.js"
  ```
  结果大于 0；
- 记下 `dbdesk/node_modules/@rolldown/` 下的原生绑定目录名（Linux x64 应为 `binding-linux-x64-gnu`，AArch64 为 `binding-linux-arm64-gnu`，Windows 为 `binding-win32-x64-msvc`）。

失败时把完整输出存成文件，重点看 `ENOTCACHED`（npm 缓存缺包）和 `The POM for … is missing`（Maven 仓库缺包），连同 `offline/MANIFEST.txt` 一起反馈。

整个项目也要能离线构建（发行包与安装包需要）：同样的环境变量，去掉 `-pl dbdesk -am`。

## 5. B：离线安装包（Windows x64、Linux x64、Linux AArch64）

按 `dbInstall/README.md` 准备 `dbInstall/resource/<平台>/`，扩展目录 `extensions/v2.0.1/<平台目录>/` 里除了 httpfs、ducklake、postgres_scanner，还要放第 2 节的 `autocomplete.duckdb_extension`。打包：

```bash
mvn -q clean package -DskipTests        # 可以接第 4 节的离线参数
../installer-framework/pack/pack.sh --conf pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64   # 在 dbInstall 目录执行
```

1. 先**故意不放** `autocomplete`，确认打包失败并提示 `缺少扩展 autocomplete`；放回后打包通过。
2. 用安装包安装，组件选上 dbdesk，建一个库。
3. 安装完成后：
   - 服务 `slackerdb-desk` 在运行（Linux `systemctl status slackerdb-desk`；Windows 服务管理器）；
   - 浏览器打开 `http://<主机>:<控制台端口>/` 能看到 dbDesk；
   - 安装目录的扩展目录里有 `autocomplete.duckdb_extension`；
   - 在 SQL 控制台连上刚建的库，执行 `select duckdb_format_sql('select 1')` 有结果，**格式化** 按钮可用。

## 6. C：功能用例（四个平台）

### 6.1 启动被测服务

用第 4 节构建出的 jar（macOS 用联网构建的 `mvn -pl dbdesk -am package -DskipTests`）。三个进程在不同终端里启动：

```bash
# dbserver：pgwire 端口 4409，管理端口 8409，带扩展目录
java -jar dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar start --port 4409 --portX 8409 --bind 127.0.0.1 --extension_dir <EXT> --data_service_schema <空目录>

# 注册样例数据服务（仪表板用例用；Windows 用 register-samples.ps1）
docs/dbdesk-samples/register-samples.sh http://127.0.0.1:8409

# dbDesk：控制台端口 18090，独立的数据目录和连接档案
java -Ddbdesk.profiles.file=<空目录>/profiles.json -jar dbdesk/target/slackerdb-dbdesk-0.2.3-standalone.jar --port 18090 --datadir <空目录> --dbdesk.data.endpoint=http://127.0.0.1:8409
```

`-Ddbdesk.profiles.file` 让测试用的 dbDesk 不碰本机真实的 `~/.slackerdb/profiles.json`：每个用例连接时都会存一条连接档案，
语言切换用例会写界面语言。

确认扩展能加载（任何 pgwire 客户端或 dbDesk 的 SQL 控制台）：`select duckdb_format_sql('select 1')` 返回 `SELECT 1`。

### 6.2 单元测试

```bash
mvn -o -pl dbdesk test -Dvaadin.skip=true
```

期望：0 失败。`FrontendUnitTest` **不能被跳过**（它在找不到 node ≥ 23.6 时会跳过）：在 `dbdesk/target/surefire-reports/org.slackerdb.dbdesk.FrontendUnitTest.txt` 里确认 `Skipped: 0`。Windows 上如果被跳过，把 node 加到 PATH 后重跑。

### 6.3 浏览器用例

```bash
mvn -o -pl dbdesk test -Dvaadin.skip=true \
  -Ddbdesk.ui.url=http://127.0.0.1:18090 \
  -Ddbdesk.it.url=jdbc:postgresql://127.0.0.1:4409/memory \
  -Ddbdesk.management.url=http://127.0.0.1:8409 \
  -Dtest='SqlConsoleTest,D1PortalTest,D2WidgetsTest,D3DesignerTest,D4LinkageTest,D5ExportTest,D6PortalDesignerTest,D7SqlAssistTest,D8OfflineTest,DataServicesViewTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
```

- Windows PowerShell 里每个 `-D…` 参数加双引号，去掉行尾的 `\` 写成一行。
- 找不到 Chrome 时加 `-Ddbdesk.ui.browser=<chrome 可执行文件的完整路径>`。
- 数据库名：dbserver 不指定数据目录时库名是 `memory`；如果用了别的库，改 `dbdesk.it.url`。

期望（`dbdesk/target/surefire-reports/*.txt`）：

| 用例 | 数量 | 说明 |
|---|---|---|
| `SqlConsoleTest` | 7 | |
| `D1PortalTest` | 4，跳过 1 | 跳过的是重启用例，见下文 |
| `D2WidgetsTest` | 2 | |
| `D3DesignerTest` | 2 | |
| `D4LinkageTest` | 2 | |
| `D5ExportTest` | 5 | 会下载 20 多个文件，耗时最长 |
| `D6PortalDesignerTest` | 1 | |
| `D7SqlAssistTest` | 6 | **必须走"有扩展"分支**，见下文 |
| `D8OfflineTest` | 1 | |
| `DataServicesViewTest` | 1 | 数据服务页全流程：注册（含表单校验、识别参数）、试调用、修改、复制为新版本、查找、注销、保存到服务端、加载 JSON。需要 dbserver 带 `--data_service_schema <空目录>`，否则"保存到服务端"一步失败；截图在 `dbdesk/target/data-services/` |

**D7 的检查**：在 Maven 输出里找这两行：

```
D7 completion source: extension
D7 formatted:
SELECT ...
```

如果是 `D7 completion source: catalog` 和 `D7 format unavailable …`，说明 dbserver 没加载到扩展（用例本身仍会通过），检查 `--extension_dir` 下的目录层级与文件名。

**重启用例**（手工配合）：加 `-Ddbdesk.d1.restart=true -Dtest=D1PortalTest`，看到输出 `[D1] portal loaded — restart dbDesk now` 后 3 分钟内停掉并重新启动 dbDesk（命令同 6.1），用例应自动通过。

**截图**：`dbdesk/target/d2` … `d7` 下有截图，抽看门户页（`d2/d2-all-widgets.png`）、联动（`d4/linkage.png`）、打印页（`d5/print.png`）、补全候选框（`d7/alias-columns.png`、`d7/popup-bottom.png`），图表、文字没有错位或缺字。Linux 上中文如果显示为方块，是系统缺中文字体，记录下来（不算 dbDesk 的问题）。

### 6.4 全部浏览器用例（可选）

6.3 只列了跨平台验收用的 10 个类。`org.slackerdb.dbdesk.ui` 下的其余用例（实例、插件、元数据树与导出、MCP、AI 助手等）
用同一套进程，加两样东西：

- dbserver 启动命令加 `--mcp-llm-server ollama:127.0.0.1:11499:fake`：`AiChatViewTest` 在 11499 端口自己起一个
  OpenAI 兼容的假模型（`-Ddbdesk.ui.llm.port` 可改），不需要真模型；
- `PluginAdminViewTest` 要 `plugin-example/target/slackerdb-plugin-example-<版本>.jar`（`mvn -o -pl plugin-example package`），
  其他位置用 `-Ddbdesk.plugin.jar=<路径>`。

用例需要的数据自己准备：`D1PortalTest` 注册并注销数据服务 `sales`，元数据树与导出用例（`MetadataPanelTest`、`TableExportTest`、
`ExportCancelTest`）在库里没有 `m0_probe`（100 万行）、`m0_big` 时建出来。所有用例都先通过 Connect 对话框连接，dbDesk 不自动连接。

```bash
mvn -o -pl dbdesk test -Dvaadin.skip=true \
  -Ddbdesk.ui.url=http://127.0.0.1:18090 \
  -Ddbdesk.it.url=jdbc:postgresql://127.0.0.1:4409/memory \
  -Ddbdesk.it.database=memory \
  -Ddbdesk.management.url=http://127.0.0.1:8409 \
  -Ddbdesk.profiles.file=<启动 dbDesk 时的同一个 profiles.json> \
  '-Dtest=org.slackerdb.dbdesk.ui.**' -Dsurefire.failIfNoSpecifiedTests=false
```

`-Ddbdesk.profiles.file` 给 `MainLayoutTest`：它检查连接失败时连接档案没有被写入，要读 dbDesk 用的那个文件。
`LanguageSwitchTest` 会切换并持久化界面语言，结束时把 profile 里的语言还原成用例开始前的值。

期望 0 失败；`SchedulerViewTest` 与 `DbSyncerViewTest` 跳过，它们各要自己的环境（`-Ddbdesk.scheduler.ui.url`、
`-Ddbdesk.dbsyncer.ui.url`，见类注释）。浏览器控制台里 Chrome 的 "Permissions policy violation: unload" 告警与资源 404
由 `UiTestSupport.isPageError` 统一忽略，不算页面错误。

## 7. D：运行期离线（四个平台）

1. 按 6.1 启动三个进程后**断网**（拔网线/关闭网卡；只用 127.0.0.1）。
2. 跑 `D8OfflineTest`（6.3 的命令，`-Dtest=D8OfflineTest`）。它拦截浏览器发往 dbDesk 以外主机的所有请求，走完连接 → SQL 控制台执行与补全 → 用全部样例组件搭仪表板 → 发布门户并浏览 → 打印分页，最后断言没有外部请求、浏览器控制台没有错误。
3. 人工检查（断网状态下，用系统 Chrome 打开 `http://127.0.0.1:18090/`）：
   - 各菜单页都能打开；SQL 控制台的编辑器有语法高亮，补全能弹出；
   - 打开一个门户（6.3 跑完后 `/portals` 里有很多 `/p/d2-…`），全部组件出图；
   - 按 F12 → Network，刷新页面，所有请求的域名都是 `127.0.0.1`；
   - 点 **打印 / PDF**，预览里图表完整。

## 8. E：门户长期挂机（任选一个平台）

S0 留下的验证项。

1. 建一个仪表板：一个 KPI 组件（样例服务 `desk_kpi`），**刷新** 设为每 10 秒；发布成门户，用 Chrome 打开门户页并保持在前台。
2. 打开 Chrome 任务管理器（Shift+Esc），记下该标签页的内存。
3. 挂机 24 小时，期间：
   - 第 2 小时左右断网 5 分钟再恢复：组件出现 ⚠ 角标并保留旧数值，恢复后角标消失；
   - 第 4 小时左右重启一次 dbDesk：页面在服务恢复后自动重新加载并出图，不停在错误提示上。
4. 每隔几小时记一次标签页内存。通过标准：页面一直在刷新（KPI 角标里的取数次数持续增长）；内存在重启后回落，其余时间不持续增长（波动在 ±30% 内视为正常）。

## 9. 附：重新生成离线包（联网机器）

依赖有变化时（`dbdesk/package.json`、任何 `pom.xml`）需要重新生成，测试机上的 `offline/` 必须与被测提交匹配。

```bash
git clone https://gitee.com/RobotSlacker/javatools.git           # 插件源码在独立仓库，第一次需要
mvn -f javatools/offline-package-maven-plugin/pom.xml install    # 第一次需要
mvn -Poffline-package validate -Doffline.clean=true     # 覆盖已有的 offline/
```

使用的插件版本是 offline-package-maven-plugin 1.1.0，由根 `pom.xml` 的 `offline-package-maven-plugin.version` 决定；生成的
`offline/manifest.json` 中 `generatedBy` 记录了实际使用的插件坐标，可以用来确认离线包是哪个版本生成的。

要求 PATH 上有真正的 `npm`（Vaadin 自带 node 目录里的 `bin/npm` 是 0 字节文件，不能用，见 `DBDESK-SPIKE-RESULTS.md` S0-5）。完成后检查 `offline/gaps.txt` 为 `No gaps recorded.`。

macOS 上能做的离线检查（2026-12-09 在 macOS arm64 上做过，结果见计划文档 D8 记录）：

- Maven 侧：空本地仓库 + `-o` + `-Dvaadin.skip=true` 构建 dbdesk，验证 Java 依赖齐全；
- npm 侧：把 `dbdesk/package.json`、`package-lock.json` 拷到空目录，分别执行
  `npm ci --offline --ignore-scripts --cache=<OFF>/npmrepo --os=linux --cpu=x64 --libc=glibc`（AArch64 把 `x64` 换成 `arm64`；Windows 用 `--os=win32 --cpu=x64`，不加 `--libc`），三个都应成功并装上对应的 `@rolldown/binding-*`。

## 10. 结果记录

每个平台填一份，连同第 6 节的 surefire 报告目录与截图打包反馈。

```
平台/系统版本：
CPU：
提交号（git log --oneline -1）：
offline/MANIFEST.txt 生成时间：
JDK / Maven / Node / Chrome 版本：

A 离线构建：通过 / 失败（附输出）      rolldown 绑定：
B 离线安装包：通过 / 失败 / 不适用      缺扩展时打包失败：是 / 否
C 单元测试：运行 __ 失败 __ 跳过 __     FrontendUnitTest 跳过：是 / 否
C 浏览器用例：运行 __ 失败 __ 跳过 __   D7 completion source：extension / catalog
D 运行期离线：D8OfflineTest 通过 / 失败；人工检查：
E 挂机（如做）：起止时间、内存记录、断网/重启时的表现：
其他问题：
```
