# Windows 集群安装：实机验证步骤

框架的单元测试（`PowerShellTest`、`FullDemoTest` 的 Windows 节点场景）只覆盖命令行构造和页面检查，
**没有连过真实的 Windows sshd**。本文是在测试机上做实机验证的步骤，用 `example/` 的 Hello Server 作为被安装的产品
。框架通过之后，再用 dbInstall 验证 SlackerDB 的 Windows 集群（第 4 节）。

## 1. 环境

| 角色 | 要求 |
|---|---|
| 控制机 | Linux x86-64（或 macOS 打包 + Linux 运行）；能 SSH 到所有节点 |
| 节点 ×2 | Windows 10 1809+ / Windows 11 / Server 2019+，x64；有一个管理员账户 |
| 可选：第三个节点 | Windows 8.1 / Server 2012 R2（验证版本门槛），或一个非管理员账户（验证降级为 .bat 脚本） |

每个 Windows 节点上（管理员 PowerShell）：

```powershell
Add-WindowsCapability -Online -Name OpenSSH.Server~~~~0.0.1.0
Start-Service sshd
Set-Service sshd -StartupType Automatic
# 防火墙规则通常由安装自动创建；没有时：
New-NetFirewallRule -Name sshd -DisplayName 'OpenSSH Server' -Protocol TCP -LocalPort 22 -Action Allow -Direction Inbound
tar --version   # 必须有（Windows 10 1803 起自带）
```

密钥登录管理员账户时，公钥要放在 `C:\ProgramData\ssh\administrators_authorized_keys`，并只留 Administrators 和 SYSTEM 的权限：

```powershell
icacls C:\ProgramData\ssh\administrators_authorized_keys /inheritance:r /grant "Administrators:F" /grant "SYSTEM:F"
```

## 2. 打包

在仓库根目录：

```bash
mvn -q -pl installer-framework/example -am package -DskipTests
# 发布者资源（不入库）：
#   installer-framework/example/resource/jdk/linux_amd64/bin/java             Linux JDK 21（控制机运行安装程序用）
#   installer-framework/example/resource/jdk/windows_amd64/bin/java.exe       Windows JDK 21
#   installer-framework/example/resource/winsw/windows_amd64/WinSW-x64.exe
cd installer-framework/example/pack
../../pack/pack.sh --conf pack.conf --host linux-x64 --targets windows-x64
# 产物：仓库根目录的 dist/hello-installer-1.0.0-linux-x64.tar.gz，payload/ 里同时有 linux-x64 和 windows-x64
```

## 3. 用例

把安装包解压到控制机，进入包目录。`samples/hello-windows-cluster.yaml` 里的 `nodes` 改成两个节点的地址。

| # | 操作 | 期望 |
|---|---|---|
| W1 | `export NODE_PW=<管理员密码>; ./install.sh -f samples/hello-windows-cluster.yaml --dry-run` | 退出码 0；“连接节点”显示两台 `windows-x64`、管理员；系统检查全部通过 |
| W2 | 去掉 `--dry-run` 再执行 | 退出码 0；两个节点都“完成”。节点上：`C:\hello\jdk\bin\java.exe`、`C:\hello\conf\hello.conf` 存在；`Get-Service hello-server` 为 Running；`C:\hello-data` 下有问候语文件 |
| W3 | 密码改错：`NODE_PW=wrong` | 节点页报“认证失败：用户名、密码或密钥不正确”，按节点列出；退出码 1；节点上没有任何改动 |
| W4 | 改用密钥：去掉 `password`，加 `keyFile: ~/.ssh/<key>`；再用一把带口令的密钥加 `keyPassphrase: ${env:KEY_PW}` | 都能登录并通过 W1 |
| W5 | 用 Web 向导：`./install.sh --no-browser`，浏览器打开提示的地址；选“集群”，用“添加节点”逐个填写节点、操作系统、用户、密码、程序目录 | 节点页“下一步”逐节点验证；摘要页“保存响应文件”下载的 YAML 里**没有**密码明文 |
| W6 | 在 W2 的基础上再装一次（覆盖安装） | 退出码 0；数据目录内容保留 |
| W7 | 节点 2 上先建一个 `C:\hello` 的同名**文件**（不是目录）再安装 | 节点 2 失败并回滚，节点 1 成功；退出码 3 |
| W8 | 非管理员账户登录（可选） | 节点页给出“不是管理员”的警告；安装完成后提示在节点上以管理员执行生成的 `.bat`；执行后服务可用 |
| W9 | Windows 8.1 / 2012 R2 节点（可选） | 节点页报“需要 Windows 10 / Windows Server 2016 或更高版本” |
| W10 | 集群卸载：`./install.sh --uninstall -f samples/hello-windows-cluster.yaml --dry-run`，再换成 `--yes`；最后再执行一次 `--yes` | 预演不改动；`--yes` 退出码 0，两个节点上 `hello-server` 服务已注销（`Get-Service hello-server` 找不到）、`C:\hello` 已删除、`C:\hello-data` 保留；第二次执行也是退出码 0（目录不在，跳过） |
| W10b | 重新安装（W2）后，用 Web 向导卸载：`./install.sh --no-browser`，欢迎页点“卸载…”，“从响应文件填入”选 `samples/hello-windows-cluster.yaml`（密码框里是 `${env:NODE_PW}`，启动前已 export），先“预演”再“卸载” | 预演列出两个节点的计划且不改动；卸载结果与 W10 相同 |
| W11 | 中文路径：`dir: C:\你好\hello`、`dataDir: C:\你好\data` | 与 W2 相同；`hello.conf` 里的路径正确 |
| W12 | 从 Windows 控制机安装 Linux 节点（可选）：在 Linux 上打 `pack.sh --host windows-x64 --targets linux-x64`，在 Windows 上运行 `install.bat -f` | 退出码 0；Linux 节点上 `jdk/bin/java` 可执行，systemd 服务运行 |

## 4. SlackerDB 的 Windows 集群（dbInstall）

第 3 节通过后再做。节点同第 1 节；另外准备 S3（或 MinIO）和 DuckLake 元数据库（PostgreSQL），
或者一个 SMB 共享（共享权限和 NTFS 权限都允许两台节点的计算机账户 `域\节点名$` 读写）。
Windows 防火墙先为 dbserver / dbproxy / dbdesk 的端口和组播放行，否则 D4 的跨节点访问会失败。

打包（在仓库根目录，Linux 控制机）：

```bash
mvn -q clean package -DskipTests
# dbInstall/resource/{jdk/linux_amd64,jdk/windows_amd64,winsw/windows_amd64,extensions/linux_amd64,extensions/windows_amd64}（不入库），
# 见 dbInstall/docs/PACKAGING.md
installer-framework/pack/pack.sh --conf dbInstall/pack/pack.conf --host linux-x64 --targets windows-x64
# 产物：dist/slackerdb-installer-<版本>-linux-x64.tar.gz
```

响应文件用 `samples/install-cluster-windows.yaml`，改好节点地址和存储。

| # | 操作 | 期望 |
|---|---|---|
| D1 | `export NODE1_PASSWORD=... NODE2_PASSWORD=... S3_ACCESS_KEY=... S3_SECRET_KEY=... LAKE_META_PASSWORD=...; ./install.sh -f samples/install-cluster-windows.yaml --dry-run` | 退出码 0；两台节点都是 `windows-x64` |
| D2 | 去掉 `--dry-run` | 退出码 0；日志里每个节点都有“共享存储 …… 和元数据库可以访问”；`C:\slackerdb\.install\probe\` 下没有残留的 `probe.cmd`；`Get-Service slackerdb-desk` 为 Running |
| D3 | 用 `samples/create-database.yaml` 改成 `type: cluster-lake`、集群节点，建库 | 两台节点的 `slackerdb-<库名>-server`、`-proxy` 服务 Running；从控制机能连两台节点的 dbproxy 端口并查询 |
| D4 | 在节点 1 上写入数据，从节点 2 查询 | 能读到（共享存储与元数据库生效；组播发现正常） |
| D5 | 存储改成 SMB：`type: fs`，`path: \\fs01\lake\slackerdb`，重做 D2–D4 | 完成页没有“看不到探针文件”的提示；服务（LocalSystem）能读写共享。再试一次 `path: S:\lake`（映射盘符）：节点页之后给出“不是 UNC 路径”的警告 |
| D6 | 集群卸载：`./install.sh --uninstall -f samples/install-cluster-windows.yaml --yes` | 两台节点的 `slackerdb-*` 服务全部注销、`C:\slackerdb` 已删除；共享存储和元数据库不动 |

## 5. 需要记录的结果

每个用例记录退出码、`logs/` 下的本机日志和各节点日志（失败时）。特别留意：

- 中文输出是否乱码（远程命令统一 UTF-8 输出，PowerShell 5.1 的控制台编码在 SSH 会话里可能不同）；
- 有没有 `#< CLIXML` 之类的残留出现在错误信息里；
- 上传 JDK（约 200 MB）用时，与在节点上 `tar` 解压的用时；
- 每个节点上残留的临时文件（`%TEMP%\installer-*.ps1`、`C:\hello\.install\*.tar.gz` 都应已删除）。
