# moraine Windows x86-64 编译说明

> **2026-12-07 起 moraine 改在独立克隆中维护**（https://github.com/robotslacker/moraine ，`main` 分支）。文中的
> `moraine/...`、`C:/src/slackerdb/moraine/...` 路径指当时 SlackerDB 仓库里的副本，在独立克隆中对应仓库根目录；
> 子模块在克隆的根目录执行 `git submodule update --init --depth 1 duckdb extension-ci-tools` 初始化。
>
> **集群 PoC 测试用 fork `main` 不早于 `7297573` 的构建**（等于上游 `main` `e05c31f`，已含 #581、#593、#595、#596；fork `main` 2026-12-08 重写过，旧克隆要 `git reset --hard origin/main`），步骤与验证项见
> [../CLUSTER-POC-TEST-GUIDE.md](../CLUSTER-POC-TEST-GUIDE.md)。下文 5.x 的记录是 2026-12-07 的结果，未在新构建上重跑。

状态：**已验证**（2026-12-07，DuckDB v2.0.1）。上游 CI 以「Windows is unverified」为由排除了 `windows_amd64`
（见 `.github/workflows/extension.yml`），本说明按此机器上的实测结果编写，记录每一步的通过/失败、报错原文与耗时。

目标产物：

- `moraine/build/release/extension/moraine/moraine.duckdb_extension`：供 SlackerDB（`duckdb_jdbc 2.0.1.0`）加载的扩展（实测 92.7 MB，只依赖系统 DLL）
- `moraine/build/release/duckdb.exe`：同版本（v2.0.1）的 DuckDB CLI，用于验证（实测 42.5 MB）

验证结论：

| 项目 | 结果 |
| --- | --- |
| `cargo build --workspace --locked` | 通过（先修 `xtask` 的 Unix 平台门控） |
| `cargo clippy -p xtask --all-targets -- -D warnings`、`cargo fmt --check` | 通过 |
| `cargo xtask build-extension` | 通过（再修 `EXT_FLAGS` 路径与 `crypt32`），首次约 55 分钟，重链约 1 分钟 |
| `cargo test -p moraine --lib` | 通过：1182 passed，0 failed，25 ignored，耗时 107 s |
| DuckDB CLI 加载、读写、快照 | 通过（见 5.1） |
| JDBC（`duckdb_jdbc 2.0.1.0`）加载与双写者 fencing | 通过，与 macOS 结果一致（见 5.2） |
| `DATA_PATH` 指向本地目录 | 2026-12-07 首测**失败**；修复（`CacheIdentity::unrooted_local`）后**复验通过**：单测 9 passed、CLI 端到端 5000 行回读一致，见 5.4 |
| 提交被取消报 unknown outcome（`block_on_commit`） | 通过：单测 `a_submit_cancelled_after_it_began_reports_an_unknown_outcome`，见 5.5 |
| S3 secret 的不带协议 endpoint（`endpoint_url`） | 通过：单测 + RustFS 上 `s3://` catalog 端到端读写，修复前同一命令会 panic，见 5.5 |

本机环境（实测）：

| 工具 | 版本 |
| --- | --- |
| Windows | 10.0.26300（Windows 11 x64） |
| Visual Studio Build Tools | 2022 Build Tools，MSVC 19.44.35230，工具集 14.44.35207，Windows SDK 10.0.26100 |
| Rust | 1.96.1（`31fca3adb`，2026-06-26），rustup 1.29.3，主机 `x86_64-pc-windows-msvc` |
| CMake | 4.5.1 |
| Ninja | 1.13.2 |
| GNU Make | 4.4.1（ezwinports，无 guile 版） |
| Python | 3.12.10（仅测试脚本需要） |
| vcpkg | vcpkg tool 2026-07-27，`roaring` 用 `x64-windows-static-release` 三元组 |
| JDK | 21.0.10（运行 `FenceTest.java`） |

## 1. 准备环境

| 工具 | 要求 | 说明 |
| --- | --- | --- |
| Windows | 10/11 x64 | |
| Visual Studio 2022 Build Tools | 「使用 C++ 的桌面开发」工作负载（MSVC v143 + Windows SDK） | 提供 `cl`、`link`、`lib` |
| Git for Windows | 最新版 | 同时提供 `/usr/bin/sh.exe`：`make` 的配方是 POSIX 语法 |
| Rust | rustup，主机工具链 `x86_64-pc-windows-msvc` | 版本由 `rust-toolchain.toml` 固定为 1.96.1，首次构建时自动安装 |
| CMake | 4.x | 用 4.5.1 通过 |
| Ninja | 1.11 以上 | |
| GNU Make | 4.x | `cargo xtask build-extension` 内部调用 `make` |
| Python | 3.x | 可选：只有 `make test` 的 DuckDB 测试脚本需要 |
| curl | Windows 10 起自带 | 下载 vcpkg、DuckDB CLI 与 Corrosion |

安装方式（实测可用）：

```powershell
# 1) MSVC：在管理员 PowerShell 里跑 VS 安装引导程序（或 winget install Microsoft.VisualStudio.2022.BuildTools）
.\vs_BuildTools.exe --quiet --wait --norestart `
  --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended

# 2) Rust：rustup-init，无需管理员
.\rustup-init.exe -y --default-toolchain 1.96.1 --profile minimal

# 3) CMake / Ninja：GitHub Releases 的便携 zip，解压后加入 PATH 即可
#    cmake-4.5.1-windows-x86_64.zip、ninja-win.zip

# 4) GNU Make：ezwinports 的 make-4.4.1-without-guile-w32-bin.zip，解压后把 bin 加入 PATH
#    SHA1 f5d9f5450536bfb6dc11c5053cd36ba3699aafa5
```

MSVC 也可以用 winget 装：`winget install --id Microsoft.VisualStudio.2022.BuildTools --override "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended"`。

Git 与长路径设置（DuckDB 与 vcpkg 的目录层级很深）：

```powershell
git config --global core.longpaths true
# 仓库内禁止行尾转换，否则 patches/ducklake/*.patch 会被转成 CRLF
git config --local core.autocrlf false
# 开启系统长路径支持（管理员 PowerShell，设置后重新登录）
New-ItemProperty -Path "HKLM:\SYSTEM\CurrentControlSet\Control\FileSystem" -Name LongPathsEnabled -Value 1 -PropertyType DWORD -Force
```

建议把仓库放在较短的路径下，例如 `C:\src\slackerdb`；本机用 `C:\Work\slackerdb` 通过。

## 2. 获取源码与子模块

```powershell
git clone https://gitee.com/RobotSlacker/slackerdb.git C:/src/slackerdb
cd C:/src/slackerdb
git submodule update --init --depth 1 moraine/duckdb moraine/extension-ci-tools
git submodule status
#  8d78114e90a53823803660bf821f6073ac87da8c moraine/duckdb
#  71304ce91a20127650bb65335da5b8dadc28a3ea moraine/extension-ci-tools
```

两个 commit 必须与上面一致（DuckDB v2.0.1），详见 `UPSTREAM.md`。

若 `git clone` 出现 `Recv failure: Connection was reset`，说明直连 GitHub 不稳定：给 git 设本地代理
（`$env:HTTPS_PROXY='http://127.0.0.1:7897'`，或 `git config --local http.proxy ...`）后重试，
`git submodule update` 失败可以重复执行，它在成功一次后不再重下。

## 3. 打开构建终端

构建需要两件事：MSVC 的环境变量（`cl`、`link`、`lib`、`INCLUDE`、`LIB`）与一个 POSIX shell
（`extension-ci-tools` 的 Makefile 用 `mkdir -p`、`test -e`、`$(shell ...)`，cmd/PowerShell 直跑 make 会失败）。
不必开「x64 Native Tools 命令提示符」再套 Git Bash：在 PowerShell 里导入 `vcvars64.bat` 的环境，
并让 PATH 上有 Git 的 `sh.exe` 即可，`make` 会自动用它当配方 shell。

```powershell
$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$vs = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
$vcvars = Join-Path $vs 'VC\Auxiliary\Build\vcvars64.bat'
# vcvars 只改自己那个 cmd 进程，把环境回显出来导入本进程
foreach ($line in cmd /c "`"$vcvars`" >nul 2>&1 && set") {
    if ($line -match '^([^=]+)=(.*)$') { [Environment]::SetEnvironmentVariable($matches[1], $matches[2], 'Process') }
}

# Git 的 usr\bin 放最后：它自带一个 link.exe，会遮蔽 MSVC 的链接器
$env:PATH = @(
    "$env:USERPROFILE\.cargo\bin"
    "C:\Work\_tools\cmake-4.5.1-windows-x86_64\bin"   # 解压位置
    "C:\Work\_tools\ninja"
    "C:\Work\_tools\make\bin"
    $env:PATH
    "$env:ProgramFiles\Git\usr\bin"
) -join ';'

$env:CC = 'cl'
$env:CXX = 'cl'
$env:GEN = 'ninja'
$env:VCPKG_TARGET_TRIPLET = 'x64-windows-static-release'
$env:VCPKG_HOST_TRIPLET = 'x64-windows-static-release'

# 受限环境（沙箱、无写权限的 %TEMP%）必做：否则 cl 报 D8050、lib 报 LNK1104
New-Item -ItemType Directory -Force C:\src\slackerdb\moraine\target\tmp | Out-Null
$env:TMP = 'C:\src\slackerdb\moraine\target\tmp'
$env:TEMP = $env:TMP
```

检查：

```powershell
Get-Command cl, link, cmake, ninja, make, cargo
# link 必须指向 MSVC 的 link.exe；make 为 GNU Make 4.4.1
```

`VCPKG_TARGET_TRIPLET=x64-windows-static-release` 来自 vcpkg 自带的 `triplets/community`，
与 DuckDB 的静态 CRT（`CMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded`）一致，不需要覆盖三元组。

## 4. 编译

```powershell
cd C:\src\slackerdb\moraine

# 先单独编译 Rust 工作区，尽早暴露 Rust 侧的平台问题
cargo build --workspace --locked

# 编译 DuckDB v2.0.1 与 moraine 扩展
cargo run --locked -p xtask -- build-extension
```

`cargo run -p xtask -- build-extension` 等价于 `cargo xtask build-extension`（`.cargo/config.toml` 的别名）。
必须走 xtask，**不要直接 `make release`**：浅克隆的 duckdb 子模块没有 tag，直接 make 会把版本识别为
`v2.0.0-dev1` 并报 `No patched DuckLake source pin`。xtask 会传入 `OVERRIDE_GIT_DESCRIBE=v2.0.1`，
并在 `moraine/target/patched-ducklake/` 下准备打过补丁的 DuckLake 源码与 vcpkg。

Rust 静态库要和 DuckDB 用同一套 CRT。DuckDB 在 MSVC 下固定 `/MT`，而 cargo 默认 `/MD`，
两者混进同一个 DLL 会得到 `LNK4098: 默认库“LIBCMT”与其他库的使用冲突`（能链接，但堆跨 CRT，属于隐患）。
另外 Corrosion 在 configure 时探测到的 Rust 链接参数会写进 `LINK_FLAGS` 的 `/defaultlib:msvcrt`，
只加 `+crt-static` 仍会从 MSVCRT 引入 `VCRUNTIME140.dll`。两处一起处理：

```powershell
$env:RUSTFLAGS = '-C target-feature=+crt-static'
$env:EXT_RELEASE_FLAGS = '-DCMAKE_SHARED_LINKER_FLAGS=/NODEFAULTLIB:MSVCRT'
cargo run --locked -p xtask -- build-extension
```

`EXT_RELEASE_FLAGS` 是 `extension-ci-tools` Makefile 认的变量，`make` 会把同名环境变量当作变量读入，
所以上面这行会进到 cmake 的 configure 命令行，不需要改仓库里的文件。

实测结果：`dumpbin /directives` 显示 Rust 静态库、DuckLake、shim 的全部对象都是 `/DEFAULTLIB:LIBCMT`，
最终 DLL 的依赖只剩系统 DLL（无 `VCRUNTIME140.dll`、无 `api-ms-win-crt-*`），即目标机不需要 VC++ 运行库。

实测耗时（本机）：首次全量约 55 分钟（vcpkg 编 `roaring` + Rust release 依赖 + DuckDB 699 个目标）；
只换 CRT 参数时 Rust 侧重编 15 分钟、重链 85 秒；改 C++ 或链接参数时约 1 分钟。
安装 `ccache`/`sccache` 可加速 C++ 部分（DuckDB 的 cmake 会自己识别 PATH 上的 ccache）。

成功后检查产物（Ninja 为单配置生成器，产物应在下列路径；若不在，请在 `build/release` 下搜索）：

```powershell
Get-ChildItem build\release\extension\moraine\moraine.duckdb_extension, build\release\duckdb.exe |
  Select-Object Name, Length
```

`duckdb.exe` 不是额外要求，而是 `make release` 的默认产物（DuckDB 的 `BUILD_SHELL=1`）：与扩展共享同一次
DuckDB 编译，只多一次链接。真正必需且耗时的是 `src/duckdb_static.lib`（loadable 扩展链接它）。
验证阶段用官方发布版也可以：扩展 footer 里 stamped 的是 `v2.0.1` 与 `windows_amd64`，与官方二进制一致，
上一轮的 JDBC 验证用的就是官方 `duckdb_jdbc 2.0.1.0`。自建 CLI 的价值在于同树、同编译器、同 pin 的自洽验证，
以及 `cargo xtask e2e` 硬性要求 `build/release/duckdb.exe` 且其 `SELECT version()` 必须等于
`.github/duckdb-versions` 的 pin。只想省编译时间可以 `EXT_RELEASE_FLAGS` 里加 `-DBUILD_SHELL=0`。

## 5. 验证

### 5.1 DuckDB CLI 加载与读写

lake 的目录必须落在**当前进程可写**的位置。实测把 lake 放在仓库内（`target\lake-cli`）正常；
放在受限环境不可写的路径（例如沙箱里的 `C:\tmp`）时，`ATTACH` 会**挂起**而不是报错（见第 6 节）。
先用 `COPY (SELECT 1) TO '...'` 确认目录可写，再跑下面这段：

```powershell
$lake = 'C:/src/slackerdb/moraine/target/lake-cli'
New-Item -ItemType Directory -Force ($lake -replace '/', '\') | Out-Null

& .\build\release\duckdb.exe -unsigned `
  -c "LOAD './build/release/extension/moraine/moraine.duckdb_extension';" `
  -c "SELECT version();" `
  -c "SELECT extension_name, loaded, extension_version FROM duckdb_extensions() WHERE extension_name IN ('ducklake','moraine');" `
  -c "ATTACH 'ducklake:moraine:$lake' AS lake; CREATE TABLE lake.t(id INT, v VARCHAR); INSERT INTO lake.t VALUES (1,'a'),(2,'b'); SELECT * FROM lake.t; SELECT snapshot_id FROM ducklake_snapshots('lake');"
```

实测输出（2026-12-07）：

```text
version()          = v2.0.1
ducklake  loaded   = true   32721f5b28
moraine   loaded   = true   9a38718b76
id | v          快照：0、1、2
1  | a
2  | b
```

`target/lake-cli` 下生成 `wal/`、`manifest/`、`compacted/`、`compactions/`。

注意：如果从交互式终端以外的方式（如 `Start-Job`）驱动 `duckdb.exe`，要给它 `< NUL`，
否则 CLI 会停在 stdin 上等输入，看起来像挂死。

### 5.2 JDBC 加载与双写者 fencing

用 SlackerDB 同版本的 `duckdb_jdbc-2.0.1.0.jar`（Maven 本地仓库
`%USERPROFILE%\.m2\repository\org\duckdb\duckdb_jdbc\2.0.1.0\`，可从 Maven Central 下载）运行下面的
`FenceTest.java`（JDK 21，单文件直接运行）。lake 同样放在可写目录：

```powershell
java -cp "$env:USERPROFILE\.m2\repository\org\duckdb\duckdb_jdbc\2.0.1.0\duckdb_jdbc-2.0.1.0.jar" `
  FenceTest.java `
  "C:/src/slackerdb/moraine/build/release/extension/moraine/moraine.duckdb_extension" `
  "C:/src/slackerdb/moraine/target/lake-jdbc"
```

```java
import java.sql.*;
import java.util.Properties;

// 两个独立的 DuckDB 实例以读写方式挂载同一个 lake：B 挂载后，A 的提交必须被拒绝。
public class FenceTest {
    static Connection open(String ext, String lake) throws SQLException {
        Properties p = new Properties();
        p.setProperty("allow_unsigned_extensions", "true");
        Connection c = DriverManager.getConnection("jdbc:duckdb:", p);
        try (Statement s = c.createStatement()) {
            s.execute("LOAD '" + ext + "'");
            s.execute("ATTACH 'ducklake:moraine:" + lake + "' AS lake");
        }
        return c;
    }

    static void q(Connection c, String label, String sql) {
        try (Statement s = c.createStatement()) {
            if (s.execute(sql)) {
                ResultSet rs = s.getResultSet();
                StringBuilder sb = new StringBuilder();
                while (rs.next()) sb.append(rs.getString(1)).append(' ');
                System.out.println(label + " OK  : " + sql + " -> " + sb);
            } else {
                System.out.println(label + " OK  : " + sql);
            }
        } catch (SQLException e) {
            System.out.println(label + " FAIL: " + sql + " -> " + e.getMessage().split("\n")[0]);
        }
    }

    public static void main(String[] a) throws Exception {
        String ext = a[0], lake = a[1];
        Connection ca = open(ext, lake);
        q(ca, "A", "SELECT version()");
        q(ca, "A", "CREATE TABLE lake.t(id INT)");
        q(ca, "A", "INSERT INTO lake.t VALUES (1)");
        Connection cb = open(ext, lake);
        q(cb, "B", "INSERT INTO lake.t VALUES (2)");
        q(ca, "A", "INSERT INTO lake.t VALUES (99)");   // 旧写者：必须失败
        q(cb, "B", "INSERT INTO lake.t VALUES (3)");
        q(cb, "B", "SELECT string_agg(id::VARCHAR, ',' ORDER BY id) FROM lake.t");
        ca.close();
        cb.close();
    }
}
```

实测输出（与 macOS 一致）：

```text
A OK  : SELECT version() -> v2.0.1
A OK  : CREATE TABLE lake.t(id INT)
A OK  : INSERT INTO lake.t VALUES (1)
B OK  : INSERT INTO lake.t VALUES (2)
A FAIL: INSERT INTO lake.t VALUES (99) -> TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog read-write and took over as the writer; this handle can no longer commit — re-attach to write
B OK  : INSERT INTO lake.t VALUES (3)
B OK  : SELECT string_agg(id::VARCHAR, ',' ORDER BY id) FROM lake.t -> 1,2,3
```

### 5.3 Rust 单元测试

```powershell
cargo test -p moraine --lib
# test result: ok. 1182 passed; 0 failed; 25 ignored
```

带 `#[cfg(unix)]` 的测试在 Windows 上被跳过；`cargo xtask e2e` 等辅助任务含 Unix 专属逻辑，
不作为本阶段的通过条件。全量 `cargo test --workspace --locked` 另需编译十余个集成测试目标，未在本阶段跑完。

### 5.4 本地 `DATA_PATH` 复验（已通过）

先拉取最新代码并重新编译扩展（CRT 相关环境变量同第 4 节）：

```powershell
cd C:\src\slackerdb
git pull
cd moraine
$env:RUSTFLAGS = '-C target-feature=+crt-static'
$env:EXT_RELEASE_FLAGS = '-DCMAKE_SHARED_LINKER_FLAGS=/NODEFAULTLIB:MSVCRT'
cargo run --locked -p xtask -- build-extension
```

1. 单元测试：覆盖以本地 `DATA_PATH` 重新挂载的路径（修复前在 Windows 上应失败）：

   ```powershell
   cargo test -p moraine-duckdb --lib data_path
   # 期望：全部通过，0 failed（macOS 上为 9 passed）
   ```

2. CLI 端到端：写入 5000 行，强制生成 Parquet 数据文件（少量行会被内联进 catalog，覆盖不到数据文件读取），再用新进程读回：

   ```powershell
   $lake = 'C:/src/slackerdb/moraine/target/lake-dp'
   $data = 'C:/src/slackerdb/moraine/target/lake-dp-data/'
   Remove-Item -Recurse -Force ($lake -replace '/', '\'), ($data -replace '/', '\') -ErrorAction SilentlyContinue
   New-Item -ItemType Directory -Force ($lake -replace '/', '\') | Out-Null
   $load = "LOAD './build/release/extension/moraine/moraine.duckdb_extension';"

   & .\build\release\duckdb.exe -unsigned -c $load `
     -c "ATTACH 'ducklake:moraine:$lake' AS lake (DATA_PATH '$data'); CREATE TABLE lake.t(id INT, v VARCHAR); INSERT INTO lake.t SELECT i, 'x' || i FROM range(5000) r(i);"

   Get-ChildItem -Recurse ($data -replace '/', '\') -Filter *.parquet | Select-Object FullName

   & .\build\release\duckdb.exe -unsigned -c $load `
     -c "ATTACH 'ducklake:moraine:$lake' AS lake; SELECT count(*), sum(id), max(v) FROM lake.t; SELECT data_file FROM ducklake_list_files('lake','t');"
   ```

   期望（与 macOS 实测一致）：`DATA_PATH` 下生成 1 个 `.parquet` 文件；读回结果为 `5000 | 12497500 | x999`；
   `ducklake_list_files` 列出该 Parquet 文件的路径。修复前第一条命令会报 `cannot identify local data store`。

3. 实测记录（2026-12-07，`1042ce8a` 之后的扩展，92.6 MB）：

   - 单元测试：`9 passed; 0 failed; 0 ignored; 0 measured; 120 filtered out`（0.76 s），与 macOS 的 9 passed 一致；
     修复前这批 ABI 测试在 Windows 上会因 `cannot identify local data store` 失败。
   - CLI 端到端：写侧 `exit=0`（不再报 `cannot identify local data store`），`DATA_PATH` 下生成 1 个 42 KB 的
     `.parquet`；新进程读回 `5000 | 12497500 | x999`，与 macOS 完全相同。
   - `data_file` 列显示 **Windows 原生反斜杠路径**：
     `C:\Work\slackerdb\moraine\target\lake-dp-data\main\t\ducklake-<uuid>.parquet`
     （不是 `C:/...`，也不是 `/C:/...`；macOS 上为 POSIX 绝对路径）。
   - 同一脚本用**官方发布版 `duckdb v2.0.1` CLI**（`duckdb-cli-windows-amd64.tar.gz`，自报 `v2.0.1`）重跑，
     结果逐字相同——即验证不依赖自建的 `build/release/duckdb.exe`。

### 5.5 集群 PoC 发现的两个修复（`0d3fabee`，Windows 复验）

两个修复分别是「提交已发出后被取消要报 unknown outcome」与「DuckDB S3 secret 的不带协议 endpoint 按
`USE_SSL` 补协议」，见 `UPSTREAM.md` 的两条记录。

1. 单元测试（`cargo test -p moraine-duckdb --lib`，130 passed / 0 failed / 1 ignored，2.2 s）：

   ```text
   test abi::tests::a_bare_s3_endpoint_takes_its_scheme_from_use_ssl ... ok
   test commit_request::tests::a_submit_cancelled_after_it_began_reports_an_unknown_outcome ... ok
   ```

   取消类修复的触发点是竞态：只有测试用的「提交开始后挂起」注入点能让它确定复现，所以这一类只能用单测验证；
   S3 endpoint 的修复另做了端到端。

2. S3 endpoint 端到端（本机 RustFS 1.0.0，`rustfs-windows-x86_64-v1.0.0.zip`，SHA-256 与发布页
   `SHA256SUMS` 一致）：建 bucket 后，用**不带协议**的 DuckDB secret 挂载 `s3://` catalog：

   ```sql
   CREATE SECRET s3minio (TYPE S3, KEY_ID 'moraineadmin', SECRET 'moraineadmin',
     REGION 'us-east-1', ENDPOINT '127.0.0.1:9130', USE_SSL false, URL_STYLE 'path');
   ATTACH 'ducklake:moraine:s3://lake/meta' AS lake (DATA_PATH 'C:/.../target/lake-s3-data/');
   CREATE TABLE lake.t(id INT, v VARCHAR); INSERT INTO lake.t VALUES (1,'a'),(2,'b');
   ```

   实测：写侧 `write-exit=0`，新进程（不再传 `DATA_PATH`）读回 `1/a`、`2/b`，快照 `0,1,2`，`read-exit=0`，
   stderr 为空。作为对照，**修复前的扩展**（`1042ce8a` 构建）在同一条命令上 panic：

   ```text
   thread '<unnamed>' panicked at object_store-0.14.2/src/aws/credential.rs:461:43:
   request valid: InvalidUri(InvalidUri(InvalidFormat))
   INTERNAL Error: Failed to attach DuckLake MetaData ... moraine-duckdb: internal error
   (a panic was caught at the FFI boundary)
   ```

   即所述「原样交给 object_store 会 panic，并使整个 DuckDB 实例失效」在 Windows 上同样成立，修复后消失。

   环境注意：DuckDB 的 `s3` secret 类型在 `httpfs` 扩展里，需先 `INSTALL httpfs; LOAD httpfs;`；
   受限环境下把 `extension_directory` 指到仓库内（本机 `target/duckdb-ext`），否则会去写
   `%USERPROFILE%\.duckdb` 而被拒绝。

3. 回归（同一制品，`moraine` 版本号即 `0d3fabee49`）：5.1、5.4、5.2 全部照旧通过。

## 6. 已知问题

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `cl : 命令行 error D8050 : …未能将命令行放入调试记录中` | 子进程无法写 `%TEMP%`（受限/沙箱环境），cl 写调试记录失败 | 把 `TMP`/`TEMP` 指到有写权限的目录（例如仓库内 `target\tmp`）后重试 |
| `LINK : fatal error LNK1104: 无法打开文件 …\Temp\lnk{GUID}.tmp` | 同上：`lib.exe` 在 `%TEMP%` 建临时文件失败 | 同上 |
| `ATTACH 'ducklake:moraine:...'` 长时间无输出、lake 目录为空 | lake 目录对当前进程不可写；SlateDB 打开被阻塞而不是报错。判据：`COPY (SELECT 1) TO '<dir>\x.csv'` 会直接报「拒绝访问」 | 把 lake 放到进程可写的目录（例如仓库内 `target\`）；先做一次 COPY 探测 |
| `vcpkg … Could not fetch powershell-core` | 设了 `VCPKG_FORCE_SYSTEM_BINARIES`，但系统没有 PowerShell Core | 不要设该变量，让 vcpkg 自己下载工具 |
| `add_subdirectory given source "C:Workslackerdbmoraine…"` | `EXT_FLAGS` 里的 Windows 反斜杠被 `make` 配方的 shell 吃掉 | 已修：`xtask` 用 `recipe_path` 输出正斜杠路径 |
| `LNK2019: 无法解析的外部符号 __imp_CertOpenStore` 等 | `rustls-platform-verifier` 用 Windows 证书 API，缺 `crypt32.lib` | 已修：`moraine/CMakeLists.txt` 在非 APPLE/UNIX 分支加 `crypt32` |
| `LNK4098: 默认库“LIBCMT”与其他库的使用冲突`，或成品 DLL 依赖 `VCRUNTIME140.dll` | Rust 默认 `/MD`，DuckDB 固定 `/MT`；Corrosion 还把 `/defaultlib:msvcrt` 写进链接参数 | 按第 4 节设 `RUSTFLAGS=-C target-feature=+crt-static` 与 `EXT_RELEASE_FLAGS=-DCMAKE_SHARED_LINKER_FLAGS=/NODEFAULTLIB:MSVCRT` |
| `make: command not found` 或 Makefile 里 `test` 报错 | 没装 GNU Make，或 PATH 上没有 `sh.exe` | 装 ezwinports Make，并把 Git 的 `usr\bin` 放进 PATH |
| 找不到 `cl`，或链接时 `/usr/bin/link: extra operand` | 没导入 vcvars 环境；或 Git 的 `link` 遮蔽了 MSVC 的 `link.exe` | 按第 3 节导入环境，把 Git 的 `usr\bin` 放在 PATH 末尾 |
| `No patched DuckLake source pin for DuckDB v2.0.0-dev1` | 直接运行了 `make release` | 改用 `cargo xtask build-extension` |
| 补丁应用失败（`patch does not apply`） | `.patch` 文件被转换成 CRLF | `core.autocrlf=false` 后重新检出 `moraine` 目录 |
| 路径过长、文件找不到 | Windows 260 字符路径限制 | 开启长路径，缩短仓库路径 |
| `cargo xtask s3` 在 Windows 上直接报 `no pinned rustfs mapping for windows/x86_64` | 该任务只映射了 macOS/Linux：除 `rustfs_download_platform` 缺 Windows 一条外，`sha256_of` 依赖 `sha256sum`/`shasum`、解压用 `unzip`、并期望解出的文件名是 `rustfs`（Windows 上是 `rustfs.exe`） | 本阶段的 S3 验证手工完成：直接下载 `rustfs-windows-x86_64-v1.0.0.zip`、用 `tar -xf` 解压、用 SigV4 `PUT /bucket` 建桶（见 5.5）；要把该任务移植到 Windows 需处理上述四处 |
| `DATA_PATH` 指向本地目录时：`cannot identify local data store: … Unable to convert URL "file:///.moraine-cache-identity"` | `abi/attach.rs` 的 `open_data_files` 用无根的 `LocalFileSystem::new()`（以便读取 `DATA_PATH` 之外的绝对路径文件），再用 `CacheIdentity::local` 解析其根来命名缓存；Windows 上没有单一的根可解析 | **已修并复验**：新增 `CacheIdentity::unrooted_local()` 直接命名无根本地存储（Unix 上取值与原来相同，已有缓存不失效），`open_data_files` 改用它；Windows 结果见 5.4 |
| DuckDB 拒绝加载扩展、提示版本或平台不符 | 扩展与 CLI/JDBC 的 DuckDB 版本字符串或平台不一致 | 确认子模块 commit，确认使用 xtask 构建 |

## 7. 结果记录

2026-12-07，DuckDB v2.0.1，Windows 11 x64。逐项结果见开头表格。要点：

1. 首次编译耗时约 55 分钟；只换 CRT 参数时 Rust 重编 13–15 分钟、重链 85 秒；`cargo test -p moraine --lib` 107 s。
2. 成品 `moraine.duckdb_extension` 92.6–92.7 MB，`dumpbin /dependents` 只剩系统 DLL：目标机不需要 VC++ 运行库。
3. 为了让它在 Windows 上编译，对 moraine 源码/构建配置做了 4 处本地修改，见 `UPSTREAM.md` 的「本地修改记录」：
   `xtask` 的 `std::os::unix` 平台门控、`make_executable` 的 Windows 空实现、`EXT_FLAGS` 的正斜杠路径、
   `CMakeLists.txt` 的 `crypt32`。是否向上游提交补丁，建议按 UPSTREAM.md 的流程评估。
4. `DATA_PATH` 问题（上游 `CacheIdentity::unrooted_local`）已按 5.4 复验通过，CLI 端到端结果与 macOS 一致；
   集群 PoC 发现的两个修复（取消提交的 unknown outcome、S3 secret 的裸 endpoint）已按 5.5 在 Windows 上复验通过
   （后者有修复前 panic / 修复后通过的对照）；5.1 / 5.4 / 5.2 在 `0d3fabee` 上重跑无回归；
   全量 `cargo test --workspace --locked` 尚未在 Windows 上跑完。
5. 方案文档里的「前期准备记录」不在本仓库中；Windows 一节的原始记录即本文件与 `UPSTREAM.md`。
