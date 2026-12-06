# installer-framework Windows 实测与改进分析

> 时间：2026-12-06  
> 环境：Windows 11（10.0.26300）、JDK 21.0.10、Maven 3.9.16、Node 24.19.0、Git Bash（MSYS2）  
> 范围：`installer-framework` 运行时、测试、`pack/install.bat.tmpl`、`pack/pack.sh` 的 Windows 路径；不包含 products 的具体安装逻辑。

## 1. 结论

框架在 Windows 上**可以完成真实安装**：真实 `LocalTarget` / `WindowsProbe`、`install.bat`、打包后的 zip、
中文安装目录、失败回滚、root `.bat` 生成、Web 向导启动都已实测通过。

但原来的测试在 Windows 上是**整体跳过**的（`@DisabledOnOs(OS.WINDOWS)`），所以 Windows 代码路径基本没有回归保护。
解除跳过后暴露出一批真实缺陷，主要集中在：

1. Windows 权限判断方式不对（`Files.isWritable` 按 ACL 判断，和实际可写性不一致）；
2. Windows 路径比较区分大小写，**可能让回滚误删数据目录**；
3. 只读文件删不掉，回滚/卸载会失败；
4. 生成的 `.bat` 是 UTF-8，却没有切换代码页，中文路径会解析失败；
5. WinSW 不能直接启动 `.cmd` / `.bat`；
6. 损坏或别的产品的 `.installed` 标记会被当成“自己的安装”，存在误覆盖/误删风险；
7. 安装包目录只读时，`install.bat` 无法准备自带 JDK；
8. Windows 包在没有 `zip` 的机器上打不出来。

下面按“已验证的修复”和“仍存在的不足”分开说明。

## 2. 已验证的修复

### 2.1 `Files.isWritable` 在 Windows 上会误报（已修）

`LocalTarget.isWritable` 原来用 `Files.isWritable`。它按 ACL 判断，不按当前进程的实际访问权限判断；
在受限令牌、低完整性级别、继承的 DENY ACE 下会出现“能创建文件，却报告不可写”。
这会让安装目录/数据目录检查直接失败，安装无法开始。

修复：在最近的已存在上级目录里创建再删除一个探针文件（`LocalTarget.isWritable`）。

验证：`FullDemoTest`、`PageFlowTest`、`HelloInstallerTest` 在 Windows 上全部通过；修复前有 20+ 个失败。

### 2.2 Windows 路径比较必须不区分大小写（已修）

`TargetPaths.isSameOrUnder` 原来严格区分大小写。Windows 文件系统不区分大小写，因此：

- `install.dir=C:/App`、`data.dir=c:/app/data` 会被当成两棵无关的树；
- 回滚 `C:/App` 时 `Journal.touchesProtected` 判不出 `c:/app/data`，可能把数据目录一起删掉；
- “安装目录不能放在数据目录里”的页面检查也会被绕过。

修复：

- 盘符路径（`C:...`）和 UNC 路径（`//server/share`）按不区分大小写比较；POSIX 路径仍然区分大小写。
- `normalize` 保留 UNC 的两个前导斜杠，不再把 `//server/share` 折叠成 `/server/share`。
- `parent` 不再把 `C:/` 的上级返回成自己（否则向上找目录会死循环），也不会越过 UNC 共享根。
- `isRoot` 拒绝盘符根和 UNC 共享根作为删除目标。

验证：`BuildingBlocksTest.paths` 新增大小写、UNC、盘符根用例；`FullDemoTest` 新增
`installDirInsideDataDirIsCaseInsensitiveOnWindows`。

### 2.3 只读文件导致回滚失败（已修）

Windows 上 `Files.delete` 遇到 `dos:readonly` 文件会抛 `AccessDeniedException`；`deleteRecursive` 同样失败。
tar 解压出的 0444 文件、被管理员标记为只读的配置文件都会触发。

修复：`LocalTarget.delete` / `deleteRecursive` 删除前先清 `dos:readonly`。只影响本次显式删除的路径；
数据红线仍由 `Journal` 把关。

验证：`BuildingBlocksTest.deletesReadOnlyFiles`（Windows 专属）。

### 2.4 生成的 root `.bat` 中文路径不可用（已修）

`PrivilegedScript` 生成 UTF-8 的 `.bat`，但 `cmd.exe` 默认按系统 ANSI 代码页解析；中文注释会乱码，
包含中文的安装路径会找不到文件。

修复：`.bat` 开头写 `chcp 65001 >NUL`。已经用中文安装目录 `...\中文安装2-...` 实测：
生成的脚本能正确解析中文路径（脚本执行到不存在的假 exe 时，报错信息里的中文路径是正确的）。

### 2.5 WinSW 不能直接启动 `.cmd` / `.bat`（已修）

`WinswServiceManager.renderXml` 原来把 `spec.command().getFirst()` 原样写进 `<executable>`。
WinSW 通过 `CreateProcess` 启动，`.cmd` / `.bat` 不是可执行映像，服务会启动失败。示例 `HelloService`
在 Windows 上正好把命令设成 `${installDir}\bin\hello-server.cmd`。

修复：`.cmd` / `.bat` 自动改成 `<executable>cmd.exe</executable>` +
`<arguments>/c "脚本路径" 参数...</arguments>`。

验证：`BuildingBlocksTest.serviceRendering` 新增带空格 `.cmd` 路径的断言。

### 2.6 `.installed` 标记的安全性问题（已修）

`InstallMarker.read` 在 YAML 解析失败时返回一个空标记，等于把**任何**带损坏 `.installed` 的目录当成
“本程序安装过的目录”。`Steps.deleteInstallDir` 会因此允许删除该目录；`ensureInstallDir` 也允许覆盖。

另外，标记里有 `product` 字段，但 `ensureInstallDir` 和页面检查只比较了平台，没有比较产品：
产品 B 可以覆盖产品 A 的安装目录。

修复：

- 解析失败返回空（按“不是本程序的安装”处理，非空目录会被拒绝）。
- 页面检查和引擎步骤都比较 `product`；不一致时拒绝，并给出新消息
  `check.installDir.otherProduct` / `step.otherProduct`。

验证：`FullDemoTest.installDirOfAnotherProductIsRefused`、`corruptedMarkerIsNotTreatedAsOwnInstallation`。

### 2.7 `install.bat` 在只读包目录下无法运行（已修）

`install.sh` 原来有“包目录只读 → 解压到 `~/.cache`”的兜底，`install.bat` 没有。
从 CD、`Program Files`、只读共享运行时，`.runtime` 创建/解压失败。

修复：`install.bat.tmpl` 先试 `.runtime`，写不进时退回
`%LOCALAPPDATA%\<productId>-installer-<version>\windows-x64`；已经有完整 JDK 时跳过解压。

验证：把 `.runtime` 做成普通文件模拟不可用目录，设置 `LOCALAPPDATA` 指向带 JDK junction 的临时目录，
`install.bat --version` 正常输出 `Hello Server 1.0.0`，且不再打印多余错误。

### 2.8 没有 `zip` 时打不出 Windows 包（已修）

`pack.sh` 打 Windows 包时硬性要求 `zip`；Windows 开发机（Git Bash）通常没有 `zip`，会在最后一步失败。

修复：优先用 `zip`；没有时用 Windows 10 / Server 2019+ 自带的
`%WINDIR%\system32\tar.exe -a -c -f ...zip`（bsdtar 支持写 zip）。

验证：在本机（无 `zip`）执行 `pack.sh --host windows-x64` 成功生成
`hello-installer-1.0.0-windows-x64.zip`；解压后 `install.bat --version`/`--help`/真实 headless 安装均通过。

### 2.9 `.bat` 参数里的 `%` 展开（已修）

`Shell.quoteCmd` 原来只加引号，不处理 `%`。在 `.bat` 里 `"100%"` 仍会触发变量展开。
修复：`.bat` 里把 `%` 写成 `%%`，引号按 MSVCRT 规则用 `\"`。

### 2.10 Windows 测试重新纳入回归

去掉了 `FullDemoTest`、`PageFlowTest`、`HelloInstallerTest` 的 `@DisabledOnOs(OS.WINDOWS)`；
把 POSIX shell 专用的断言拆成单独测试（在 Windows 上按平台跳过），其余路径断言在 Windows 上真实执行。
新增 `windows/WindowsLocalInstallTest`，只在 Windows 上运行，使用真实 `LocalTarget` / `WindowsProbe`：

- 普通盘符临时目录安装；
- 中文安装目录 + 中文数据目录；
- Windows tar 解压、安装标记 `platform: windows-x64`；
- 失败注入后回滚，数据目录保留。

### 2.11 覆盖已有文件的回滚（已修）

`TargetFiles.write(..., OVERWRITE)` 覆盖已有配置、`.installed`、服务 XML 时，原来只写新内容，不保存旧内容；
后续步骤失败时无法恢复。现在写入前读取旧文本并登记 `CUSTOM_UNDO`，回滚时恢复。

验证：`FullDemoTest.overwrittenConfigIsRestoredOnRollback`。

注意：`TargetFiles.copy(..., OVERWRITE)` 覆盖二进制文件仍不备份，见 4.1。

### 2.12 空 `.installed` 标记（已修）

空文件/只有注释的 YAML 会被解析成空 Map，原来会被当成“有效安装标记”。现在要求至少有一个
`product` / `version` / `platform` 字段，否则按没有标记处理。

验证：`FullDemoTest.emptyMarkerIsNotTreatedAsOwnInstallation`。

## 3. 本次测试结果

```text
installer-framework:  63 tests, 0 failures, 0 errors, 1 skipped
installer-example:     7 tests, 0 failures, 0 errors, 0 skipped
```

跳过的是 POSIX shell 专用的 `printf` 引号测试（Windows 上没有 `sh`/`printf`，符合预期）。

另外手工验证：

| 场景 | 结果 |
|---|---|
| `install.bat --help` / `--version` | 通过 |
| 包含空格的包路径 + 包含空格的响应文件路径 | 通过 |
| 真实 `LocalTarget` headless 安装（windows-x64） | 通过 |
| 中文安装目录 headless 安装 | 通过 |
| 失败回滚（保留数据） | 通过 |
| 生成 root `.bat`，执行时中文路径正确 | 通过 |
| 打包 zip → 解压 → `install.bat -f ... --yes` | 通过 |
| Web 向导（Vaadin 生产模式）HTTP 200 | 通过 |
| 只读包目录 → `%LOCALAPPDATA%` 运行时兜底 | 通过 |

## 4. 仍存在的不足与改进建议

<<<<<<< HEAD
> 下面三项经产品决定**明确不处理**，仅作为已知风险记录，不再列为待办：
> tar 路径穿越、JDK 解压完整性校验、Windows 默认安装目录。
> 其余条目按优先级继续维护。

### 4.1 安全 / 数据正确性（优先级高）

1. **二进制文件覆盖仍不能回滚**
   文本文件（配置、标记、服务 XML）已经会备份旧内容（见 2.11）；`TargetFiles.copy(..., OVERWRITE)`
   覆盖已有二进制文件时仍不保存旧内容。建议把旧文件复制到 `.install/backup/`，回滚时恢复，
   或在文档中明确“二进制覆盖不可回滚”。
=======
> **处理状态（后续提交）**：4.1 第 1 项为**已知限制，不处理，已写入 USER-GUIDE 2.4**；
> 第 6、7、10、11 项和 4.2 第 4、5、6、7、8 项已修复；卸载流程已提供（`--uninstall`，见 USER-GUIDE §3）。
> 下面各项保留原始描述，修复项标题后标注“已修”。

### 4.1 安全 / 数据正确性（优先级高）

1. **覆盖已有文件不能回滚**（已知限制：不处理，文档已说明）
   `Journal` 只记录 `CREATED_DIR` / `CREATED_FILE`；`TargetFiles.write(..., OVERWRITE)` 覆盖已有配置、
   `.installed`、服务 XML 时没有保存旧内容。安装进行到后面的步骤失败时，回滚只删除“本次新建”的文件，
   被覆盖的原文件保持被改后的内容。这与 R1（撤销本次新建或修改的内容）不一致。
   建议给 Journal 增加 `MODIFIED_FILE`，写入前把旧内容备份到 `.install/backup/`（或内存），回滚时恢复；
   `TargetFiles.copy` 覆盖已有二进制文件也要同样处理。
>>>>>>> c794540ad58a0b7bfa0f92e03db2a7fb9e390909

2. **root 脚本可能落盘敏感命令**
   `PrivilegedScript` 会把特权命令原样写进 `.install/root-actions-*.bat|.sh`。如果产品用
   `ctx.execPrivileged(..., "--password", secret)`，敏感值会落盘，和 R6 冲突。
   建议在生成脚本时检测/拒绝包含敏感值的命令行，或明确文档说明“root 脚本不算日志、但会落盘”。

3. **`.installed` 可以被伪造**
   已补产品比较和空标记校验；但 `InstallMarker` 仍是纯文本 YAML，任何程序都能伪造。
   对“防误删”够用，对“防恶意”不够。卸载/升级功能落地时应加入产品 ID、版本、安装时间、组件列表的校验，
   并考虑签名。

<<<<<<< HEAD
4. **符号链接 / junction**
   `deleteRecursive` 使用 `Files.walk`，不跟随符号链接，但 Windows junction 在 NIO 里不一定是 `isSymbolicLink`，
   极端情况下可能被当作普通目录遍历。滚动删除前应检测 reparse point，或改用能识别 junction 的删除方式。

5. **进程树终止**
=======
6. **符号链接 / junction**（已修：自写递归删除，不进入重解析点）
   `deleteRecursive` 使用 `Files.walk`，不跟随符号链接，但 Windows junction 在 NIO 里不一定是 `isSymbolicLink`，
   极端情况下可能被当作普通目录遍历。滚动删除前应检测 reparse point，或改用能识别 junction 的删除方式。

7. **进程树终止**（已修：先终止后代快照，Windows 再 `taskkill /T /F` 兜底）
>>>>>>> c794540ad58a0b7bfa0f92e03db2a7fb9e390909
   `LocalTarget.exec` 超时只 `destroyForcibly` 直接子进程；`cmd /c` 启动的孙进程可能残留。
   建议 Windows 使用 Job Object，或 `taskkill /T /F` 终止进程树。

6. **`isWritable` 的探针副作用**
   探针文件会短暂出现在目标目录里。对数据目录、被监控目录可能有副作用；进程崩溃时可能留下文件。
   可以考虑用 `CreateFile` + `DELETE` 权限做无文件探测（JNA），或至少把探针目录限制在安装/数据目录。
   当前实现对框架场景可接受，但值得在文档中说明。

7. **`WindowsProbe.isPortListening` 的误报**
   通过绑定 `0.0.0.0:port` 判断，会受 TIME_WAIT、IPv6-only 监听、双栈影响。
   建议改为“尝试连接 127.0.0.1:port + 尝试绑定”的组合，或读取 `GetExtendedTcpTable`。

<<<<<<< HEAD
8. **目标机输出编码**
   `LocalTarget.exec` 固定按 UTF-8 解码。Windows 上 `cmd` 内建命令、部分工具输出 ANSI/GBK，
   中文输出会乱码（日志、`Host.exec` 结果）。建议按 `native.encoding` 或显式 `chcp 65001` + UTF-8 解码，
   并允许产品覆盖。

9. **编辑已有配置文件不转码**
   `Target.readText` / `writeText` 统一 UTF-8。目标机上已有的 GBK/ANSI 配置文件被 `EditConfigAction` 读写后，
   非 ASCII 内容会损坏。建议检测 BOM/编码，或提供 `charset` 配置。
=======
10. **目标机输出编码**（已修：UTF-8 失败回退本地编码）
    `LocalTarget.exec` 固定按 UTF-8 解码。Windows 上 `cmd` 内建命令、部分工具输出 ANSI/GBK，
    中文输出会乱码（日志、`Host.exec` 结果）。建议按 `native.encoding` 或显式 `chcp 65001` + UTF-8 解码，
    并允许产品覆盖。

11. **编辑已有配置文件不转码**（已修：沿用原编码与 BOM）
    `Target.readText` / `writeText` 统一 UTF-8。目标机上已有的 GBK/ANSI 配置文件被 `EditConfigAction` 读写后，
    非 ASCII 内容会损坏。建议检测 BOM/编码，或提供 `charset` 配置。
>>>>>>> c794540ad58a0b7bfa0f92e03db2a7fb9e390909

### 4.2 Windows 体验 / 兼容性（优先级中）

1. **没有 UAC 提权入口**
   `install.bat` 不检测管理员权限，也不自动 `runas`/`elevate`。需要注册服务时只能生成 root 脚本让用户手工执行。
   可以考虑提供“以管理员身份重新启动”的入口（`ShellExecute runas`），或在打包时加 manifest。

2. **`install.bat` 的中文输出依赖控制台代码页**
   脚本内部 `chcp 65001`，但不同终端/重定向组合下仍可能出现乱码（本次测试在 `Start-Process` 重定向时观察到）。
   功能不受影响，但建议关键提示做成英文 + 中文双行，或者把中文写到 UTF-8 日志文件。

<<<<<<< HEAD
3. **没有 `pack.ps1` / `pack.bat`**
   Windows 原生打包仍要 Git Bash / WSL。`pack.sh` 是 bash 脚本，`pack.conf` 也是 bash 片段。
   如果目标用户是 Windows 开发者，建议提供 PowerShell 版打包脚本，或至少提供 `.cmd` 包装器。

4. **`pack.conf` 里的 Windows 路径**
   `pack.sh` 的 `abs()` 只认 `/...` 和相对路径；写 `C:/Work/...` 会被拼成 `<conf目录>/C:/Work/...`。
   Windows 用户必须写 MSYS 路径（`/c/Work/...`）。建议自动识别盘符路径并用 `cygpath -u` 转换。

5. **`pack.sh` 的 glob 不支持空格**
   `first_glob` 用 `for f in $pattern` 做词拆分；`COMMON_DIST` 路径含空格会失败。Windows 路径很常见。
   建议用 `compgen -G` + 数组。

6. **长路径 / 保留名**
   Windows 260 字符路径限制、`CON`/`NUL`/`AUX` 等保留名、结尾空格/点，框架都没有特殊处理。
   安装目录很深或产品名特殊时可能失败。建议在 `SelectSoftwareTargetPage` 做基本校验。

7. **安装包重复携带 JDK**
=======
4. **没有 `pack.ps1` / `pack.bat`**（已修：`pack/pack.ps1`；未在真实 Windows 上跑过，见下）
   Windows 原生打包仍要 Git Bash / WSL。`pack.sh` 是 bash 脚本，`pack.conf` 也是 bash 片段。
   如果目标用户是 Windows 开发者，建议提供 PowerShell 版打包脚本，或至少提供 `.cmd` 包装器。

5. **`pack.conf` 里的 Windows 路径**（已修：`pack.sh` 识别盘符路径）
   `pack.sh` 的 `abs()` 只认 `/...` 和相对路径；写 `C:/Work/...` 会被拼成 `<conf目录>/C:/Work/...`。
   Windows 用户必须写 MSYS 路径（`/c/Work/...`）。建议自动识别盘符路径并用 `cygpath -u` 转换。

6. **`pack.sh` 的 glob 不支持空格**（已修：`compgen -G`）
   `first_glob` 用 `for f in $pattern` 做词拆分；`COMMON_DIST` 路径含空格会失败。Windows 路径很常见。
   建议用 `compgen -G` + 数组。

7. **长路径 / 保留名**（已修：`dir.install` 检查）
   Windows 260 字符路径限制、`CON`/`NUL`/`AUX` 等保留名、结尾空格/点，框架都没有特殊处理。
   安装目录很深或产品名特殊时可能失败。建议在 `SelectSoftwareTargetPage` 做基本校验。

8. **安装包重复携带 JDK**（已修：`runtime-<host>.tar.gz` + `PRODUCT_JDK`）
>>>>>>> c794540ad58a0b7bfa0f92e03db2a7fb9e390909
   `PLATFORM_DIRS_WINDOWS="jdk winsw"` 时，`install.bat` 先把 `payload/windows-x64.tar.gz` 里的 `jdk`
   解压到 `.runtime`，随后 `InstallFilesAction` 又把同一个 payload 的 `jdk` 解压到安装目录。
   产品会多一份完整 JDK。建议：
   - 打包时把安装器自用 JDK 和产品运行 JDK 分成两个归档；或
   - 在 `components.yaml` 里把 `jdk` 排除出产品组件；或
   - `InstallFilesAction` 支持排除安装器运行时目录。

### 4.3 架构 / 可维护性（优先级中低）

1. **`RunReport` 暴露在公开 API**
   `SystemCheckPage.getReport()`、`FinishPage.getReport()` 返回 `internal.engine.RunReport`，与
   “公开 API 不暴露 internal 类型”的约定冲突。应提供公开只读视图。

2. **单一 Web 会话 + 无认证**
   设计如此（D11），但安装程序监听 `0.0.0.0` 时同一网段任何人都能操作安装。
   文档已提示，但建议默认监听 `127.0.0.1`，需要远程时显式 `--bind 0.0.0.0`；或加一次性 token。

3. **没有卸载 / 升级流程**
   目前重复安装覆盖程序文件、保留数据。`.installed` 已经具备实现卸载的基础，但缺少：
   服务停止/注销、程序目录删除（保留数据）、数据目录保留策略、升级前备份/迁移。

4. **检查/步骤执行不可恢复**
   安装中断后只能重跑；没有幂等恢复点、没有“从失败步骤继续”。对大型安装/慢网络不友好。

5. **没有结构化日志/诊断包**
   `NodeLog` 是文本；失败时收集日志、journal、环境信息需要手工。建议提供 `--diagnostics` 打包。

6. **公开 API 的边界**
   `Checks`、`Field`、`Result` 等在公开包；`HostImpl` 强转（`SelectSoftwareTargetPage` 里 `(HostImpl) host`）
   说明公开 API 仍依赖 internal 实现。第三方实现 `Host` 会 `ClassCastException`。

7. **i18n 只有中/英**
   增加语言需要改 `Language`、加资源文件、改 `install.sh` 提示；没有回退到英文的机制（当前回退中文）。

### 4.4 测试 / CI（优先级中）

1. **没有 Windows CI**
   本次修复前，Windows 测试是整体跳过的；这类问题只会在真机上暴露。建议 CI 加
   `windows-latest` + `mvn -o test -pl installer-framework,installer-framework/example -Dvaadin.skip=true`。

2. **`TempDirTarget` 模拟 Linux 为主**
   `FullDemoTest` 默认模拟 `linux-x64`，Windows 分支只覆盖一个 `windowsHasNoModePage`。
   本次新增的 `WindowsLocalInstallTest` 补了真实 `LocalTarget`，但还缺：
   - 真实 WinSW 注册/启动/停止（需要真实 `WinSW-x64.exe` 和可注册服务的权限）；
   - 重复安装/升级；
   - 只读目录、只读文件、长路径、UNC 路径；
   - 非管理员 + 管理员两种权限。

3. **没有浏览器自动化**
   Web 向导只验证到 HTTP 200；页面交互、语言切换、上传响应文件、进度/完成页没有自动测试。
   DEV-GUIDE 已把 Playwright 列为待办。

4. **没有安装包签名/校验测试**
   `SHA256SUMS` 由 Java 侧校验 payload，但安装器自身、JDK 的解压没有校验；应加篡改测试。

### 4.5 明确不处理（已接受的风险）

| 项 | 风险 | 决定 |
|---|---|---|
| tar 路径穿越 | 恶意/错误 payload 可以把文件写出安装目录 | 产品决定不处理；安装包视为可信输入 |
| JDK 解压不校验 | `install.sh`/`install.bat` 解压 JDK 前不比对 `SHA256SUMS` | 产品决定不处理；依赖分发渠道完整性 |
| Windows 默认目录 | 默认 `C:\<productId>` / `C:\<productId>-data`，普通用户可能不可写 | 产品决定不处理；由产品在页面里设置合适的默认目录 |

## 5. 建议的优先级

| 优先级 | 事项 |
|---|---|
| P0 | 二进制文件覆盖回滚、root 脚本敏感命令、真实 WinSW 服务测试、Windows CI |
| P1 | UAC 提权入口、进程树终止、编码处理、卸载/升级 |
| P2 | `pack.ps1`、`pack.conf` Windows 路径/空格、长路径校验、Web 绑定默认值、结构化诊断 |

## 6. 复现命令

```powershell
# 全部测试（Windows 上会执行 Windows 专属用例）
mvn -o test -pl "installer-framework,installer-framework/example" "-Dvaadin.skip=true"

# 只跑真实 Windows 本机安装
mvn -o test -pl installer-framework "-Dtest=WindowsLocalInstallTest" -DfailIfNoTests=false

# 打 Windows 包（Git Bash / WSL）
pack/pack.sh --conf example/pack/pack.conf --host windows-x64
```
