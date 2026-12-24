# 制作 dbInstall 安装包

[English](PACKAGING_en.md)

本文面向发布人员：如何从源码和第三方文件制作 SlackerDB 的离线安装包。安装包的使用方法见项目文档的“dbInstall（安装与管理）”一章。

安装包由 `installer-framework/pack/pack.sh` 制作，**不经过 Maven**；Maven 只负责产生其中的程序文件。步骤：

1. [构建程序文件](#第一步构建程序文件)
2. [准备资源目录](#第二步准备资源目录)
3. [打包](#第三步打包)
4. [验证安装包](#第四步验证安装包)

下文的命令都在源码根目录执行。

## 打包机器的要求

- 构建源码所需的 JDK 21、Maven、Node。
- `bash`、`tar`、`unzip`、`sha256sum` 或 `shasum`；打 Windows 包时还需要 `zip`（Windows 上没有 `zip` 时，脚本使用系统自带的 `tar.exe`）。
- Linux 包可以在 Linux 或 macOS 上打；Windows 包需要 bash（Linux、macOS，或 Windows 的 Git Bash / WSL）。
- 资源文件可以在联网机器上下载好再拷过来，打包本身不需要联网。

## 第一步：构建程序文件

```bash
mvn -q clean package -DskipTests
```

完成后应当有：

- `dist/slackerdb-dist_<版本>.zip`：发行包；
- `dbInstall/target/dbinstall.jar`：安装器。

`dist/` 中只能有一个 `slackerdb-dist_*.zip`：`pack.conf` 取找到的第一个，旧版本留在那里会被打进包里。换版本前先清理 `dist/`。

## 第二步：准备资源目录

第三方文件（JDK、DuckDB 离线扩展、silo、WinSW）放在 `dbInstall/resource/` 下，先按种类、再按平台分目录。平台名用 DuckDB 的写法：

| 目录名 | 平台 | `pack.sh` 的 `--host` / `--targets` |
|---|---|---|
| `linux_amd64` | Linux x86-64 | `linux-x64` |
| `linux_arm64` | Linux aarch64 | `linux-aarch64` |
| `windows_amd64` | Windows x86-64 | `windows-x64` |

执行 `pack.sh` 之前，目录应当是这样（只需要准备实际要打包的平台）：

```
dbInstall/resource/
├── jdk/                                   JDK 21，解压后的内容，不要多套一层目录
│   ├── linux_amd64/
│   │   ├── bin/java                       必须存在
│   │   ├── lib/
│   │   ├── conf/
│   │   └── ...
│   ├── linux_arm64/
│   │   └── bin/java ...
│   └── windows_amd64/
│       └── bin/java.exe ...
├── extensions/                            DuckDB 离线扩展，版本与 dbserver 内置的 DuckDB 一致
│   ├── linux_amd64/
│   │   ├── httpfs.duckdb_extension
│   │   ├── ducklake.duckdb_extension
│   │   ├── moraine.duckdb_extension
│   │   ├── postgres_scanner.duckdb_extension
│   │   ├── sqlite_scanner.duckdb_extension
│   │   ├── quack.duckdb_extension
│   │   └── autocomplete.duckdb_extension
│   ├── linux_arm64/                       同上
│   └── windows_amd64/                     同上，moraine 可以没有
├── silo/                                  silo（S3 对象存储），可选
│   ├── linux_amd64/
│   │   ├── silo                           可执行文件
│   │   └── LICENSE、NOTICE、README.md
│   ├── linux_arm64/                       同上
│   └── windows_amd64/
│       └── silo.exe ...
└── winsw/
    └── windows_amd64/
        └── WinSW-x64.exe                  只有 Windows 需要
```

这些目录已经在仓库里，每个需要文件的位置都有一个占位文件 `<文件名>.placeholder`，写明这里要放什么、从哪里下载、怎么放。
实际文件与占位文件放在同一目录，去掉 `.placeholder` 后缀。占位文件不用删除，它不会打进安装包；实际文件已被 `.gitignore` 忽略。

不确定缺什么时，直接执行第三步：`pack.sh` 会列出缺少的文件、应放的完整路径和准备方法。

### JDK

- JDK 21，对应平台的完整 JDK，例如 [Eclipse Temurin](https://adoptium.net/temurin/releases/?version=21)。它既用来运行安装器，也会装到目标机的 `<安装目录>/jdk/`。
- 把 JDK 的**内容**放到 `jdk/<平台>/` 下，使 `bin/java`（Windows：`bin/java.exe`）存在；`jdk/linux_amd64/jdk-21.0.x/bin/java` 是错的：

  ```bash
  tar -xzf <JDK 包>.tar.gz --strip-components=1 -C dbInstall/resource/jdk/linux_amd64
  ```
- Linux 的 JDK 要用 glibc 版本（不是 musl / Alpine 版本）。

### DuckDB 离线扩展

| 扩展 | 用途 | 来源 |
|---|---|---|
| `httpfs` | 访问 S3，读写加密库 | DuckDB 扩展仓库 |
| `ducklake` | DuckLake（standalone-lake、cluster-lake） | DuckDB 扩展仓库 |
| `postgres_scanner` | PostgreSQL 元数据库 | DuckDB 扩展仓库 |
| `sqlite_scanner` | SQLite 元数据库 | DuckDB 扩展仓库 |
| `quack` | Quack 元数据库 | DuckDB 扩展仓库 |
| `autocomplete` | dbDesk SQL 控制台的补全和格式化 | DuckDB 扩展仓库 |
| `moraine` | moraine 元数据库（安装集群时的默认类型） | SlackerDB 的 moraine 分支，见下 |

全部都是必须的，只有 Windows 的 `moraine` 例外：没有它也能打包，但 Windows 节点不能使用 moraine 元数据库。

版本必须与 dbserver 内置的 DuckDB **完全一致**。不需要按版本建目录：`pack.sh` 从扩展文件里读出版本和平台，不符时报错，打包时再整理成
DuckDB 要求的 `extensions/v<版本>/<平台>/`。当前版本会在打包时显示（`pack-hook: dbserver 使用 DuckDB v2.0.1`）。

从扩展仓库下载（以 v2.0.1、linux_amd64 为例；仓库里是 `.gz`，**必须解压**）：

```bash
VER=v2.0.1
PLAT=linux_amd64
for ext in httpfs ducklake postgres_scanner sqlite_scanner quack autocomplete; do
    curl -fsSL "https://extensions.duckdb.org/$VER/$PLAT/$ext.duckdb_extension.gz" \
        | gunzip > "dbInstall/resource/extensions/$PLAT/$ext.duckdb_extension"
done
```

**moraine** 不要用 DuckDB 社区扩展仓库里的文件，它缺少 SlackerDB 需要的修复。使用 SlackerDB 的分支
（<https://github.com/robotslacker/moraine> 或 <https://gitee.com/RobotSlacker/moraine>，分支 `slackerdb`）构建的文件，具体做法见
`moraine.duckdb_extension.placeholder`。

需要离线使用其他扩展时，一并放进同一目录即可，它们会装到目标机的 `<安装目录>/extensions/`。

### silo（可选）

[silo](https://github.com/pgsty/silo) 是兼容 S3 的对象存储。安装包里有它，安装集群时才能选择由安装器部署 silo；没有也能打包，这时只能使用已有的 S3 或共享文件系统。
打包时会提示哪些平台没有 silo。

从 <https://github.com/pgsty/silo/releases> 下载对应平台的发行包（验证过的版本：`RELEASE.2026-12-16T00-00-00Z`），核对校验和，解压到 `silo/<平台>/`：

```bash
tar -xzf silo_<版本>_linux_amd64.tar.gz -C dbInstall/resource/silo/linux_amd64
tar -xzf silo_<版本>_linux_arm64.tar.gz -C dbInstall/resource/silo/linux_arm64
unzip silo_<版本>_windows_amd64.zip -d dbInstall/resource/silo/windows_amd64
```

silo 使用 AGPL-3.0 许可证：请保留发行包里的 `LICENSE` 和 `NOTICE`，它们随安装包分发。每个平台约使安装包增大 38 MB。

### WinSW

Windows 上的服务由 WinSW 托管。从 <https://github.com/winsw/winsw/releases> 下载 64 位可执行文件，保存为
`dbInstall/resource/winsw/windows_amd64/WinSW-x64.exe`（文件名必须是这个）。

### 从旧的目录结构移过来

以前的结构是 `resource/<linux-x64 等>/{jdk,extensions/v<版本>/<平台>,winsw}`。已经准备好的文件可以直接移动，例如 Linux x86-64：

```bash
cd dbInstall/resource
cp -a linux-x64/jdk/. jdk/linux_amd64/ && rm -r linux-x64/jdk
mv linux-x64/extensions/v*/linux_amd64/*.duckdb_extension extensions/linux_amd64/
```

`pack.sh` 发现旧目录里还有文件时，也会给出相应的命令。

## 第三步：打包

```bash
PACK=installer-framework/pack/pack.sh

# Linux x86-64；要向 aarch64 节点安装时，同时带上 linux-aarch64
$PACK --conf dbInstall/pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64

# 在 aarch64 机器上运行的安装包
$PACK --conf dbInstall/pack/pack.conf --host linux-aarch64

# Windows
$PACK --conf dbInstall/pack/pack.conf --host windows-x64
```

| 参数 | 说明 |
|---|---|
| `--host` | 运行安装器的平台：`linux-x64`、`linux-aarch64` 或 `windows-x64` |
| `--targets` | 包里包含哪些平台的程序，逗号分隔，缺省只含 host。要向哪些平台的节点安装，就要有哪些平台，可以任意组合（例如同时有 Linux 和 Windows 节点：`linux-x64,windows-x64`） |
| `--version` | 覆盖版本号（缺省取 dist 文件名中的版本） |
| `--out` | 输出目录（缺省是源码根目录下的 `dist/`） |
| `-h`、`--help` | 显示用法 |

参数不对时退出码为 2，并显示用法；缺少文件或校验失败时退出码为 1。提示信息按系统 locale 显示中文或英文。

- 脚本没有执行权限时（例如源码从 Windows 拷过来），用 `bash installer-framework/pack/pack.sh ...` 执行。
- 识别不了 DuckDB 版本时，用环境变量指定：`DUCKDB_VERSION=2.0.1 $PACK ...`。
- Windows 上也可以用 `pack.ps1`：`installer-framework\pack\pack.ps1 -Conf dbInstall\pack\pack.conf -Version <版本>`。它必须指定版本，并且机器上要有 `bash`（执行校验脚本）。

成功时最后一行输出安装包的位置。安装包 `slackerdb-installer-<版本>-<host>.tar.gz`（Windows 为 `.zip`）的内容：

```
slackerdb-installer-0.2.3-linux-x64/
├── install.sh / install.bat         启动脚本：用包内的 JDK 运行安装器
├── installer/dbinstall.jar          安装器（来自 dbInstall/target/）
├── payload/common.tar.gz            与平台无关的程序文件（来自 dist/slackerdb-dist_<版本>.zip）
├── payload/linux-x64.tar.gz         平台文件：jdk/、extensions/、silo/（准备了时），Windows 另有 winsw/（来自 dbInstall/resource/）
├── payload/linux-aarch64.tar.gz     用 --targets 加入的其他平台
├── samples/                         示例响应文件（来自 dbInstall/samples/）
├── README.txt                       来自 dbInstall/pack/README.txt
└── SHA256SUMS                       校验和
```

## 第四步：验证安装包

1. 解压并核对校验和：

   ```bash
   tar -xzf dist/slackerdb-installer-0.2.3-linux-x64.tar.gz -C /tmp
   cd /tmp/slackerdb-installer-0.2.3-linux-x64
   sha256sum -c SHA256SUMS        # macOS：shasum -a 256 -c SHA256SUMS
   ```
2. `./install.sh --version` 输出正确的版本号，`./install.sh --print-sample` 输出完整样例。
3. 预演：`./install.sh -f samples/install-standalone.yaml --dry-run`，退出码应为 0（只检查，不做改动）。
4. 在一台干净的测试机上实际安装并创建一个库，确认服务启动、能连接、dbDesk 可以打开：

   ```bash
   ./install.sh -f samples/install-standalone.yaml
   ./install.sh -f samples/create-database.yaml
   ```
5. 要发布集群安装包时，再在测试集群上执行一次 `samples/install-cluster.yaml`，确认每个节点的共享存储探针都通过；带有 silo 时再执行一次 `samples/install-cluster-silo.yaml`。

## 常见错误

| 提示 | 处理 |
|---|---|
| `参数 --conf 缺少值`、`未知参数：...` | 按显示的用法修改命令 |
| 缺少 `dbinstall.jar` 或 `slackerdb-dist_*.zip` | 执行第一步 |
| 缺少 `bin/java`、`WinSW-x64.exe` 等 | 按每一项的“准备”放好文件；JDK 多套了一层目录时，把里面的内容上移一层 |
| 缺少 `<名称>.duckdb_extension` | 执行提示里的下载命令；moraine 见占位文件 |
| `....duckdb_extension.gz 还没有解压` | 执行提示里的 `gunzip` 命令 |
| `... 不是 DuckDB 扩展` | 文件下载不完整或没有解压，重新下载 |
| `... 是 ... 平台的扩展`、`... 是 DuckDB v... 的扩展` | 换成提示里要求的平台和版本 |
| `... 不是 ... 平台的可执行文件，请换成 ... 的 silo` | 按目录的平台重新下载 silo |
| `... 里有文件，但没有 silo` | 发行包多套了一层目录或改了名，按上文重新解压 |
| `无法从 ... 识别 DuckDB 版本` | 用 `DUCKDB_VERSION=x.y.z` 指定 |

## 升级版本时

- **SlackerDB 新版本**：先清理 `dist/` 中的旧发行包，再从第一步开始；资源可以沿用。
- **DuckDB 升级**：按新版本重新准备全部扩展（包括 moraine），覆盖旧文件；仓库里占位文件中写的版本也要改。
- **silo 更新**：清空 `resource/silo/<平台>/` 后重新解压，保留占位文件。
- **JDK 更新**：清空并重新解压 `resource/jdk/<平台>/`，保留占位文件。
