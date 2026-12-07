# moraine Windows x86-64 编译说明

状态：**未验证**。上游 CI 以「Windows is unverified」为由排除了 `windows_amd64`（见 `.github/workflows/extension.yml`），
本说明根据上游构建脚本、`extension-ci-tools` 的 Windows 构建流程以及 macOS 上的实际编译经验整理，需在 Windows 上实测后修订。

目标产物：

- `moraine/build/release/extension/moraine/moraine.duckdb_extension`：供 SlackerDB（`duckdb_jdbc 2.0.1.0`）加载的扩展
- `moraine/build/release/duckdb.exe`：同版本（v2.0.1）的 DuckDB CLI，用于验证

## 1. 准备环境

| 工具 | 要求 | 说明 |
| --- | --- | --- |
| Windows | 10/11 x64 | |
| Visual Studio 2022 Build Tools | 「使用 C++ 的桌面开发」工作负载（MSVC v143 + Windows SDK） | C++ 编译器 `cl` |
| Git for Windows | 最新版 | 同时提供 Git Bash（构建必须在 bash 中运行，见下文） |
| Rust | rustup，主机工具链 `x86_64-pc-windows-msvc` | 版本由 `rust-toolchain.toml` 固定为 1.96.1，首次构建时自动安装 |
| CMake | 3.x 或 4.x | macOS 上用 4.5.1 编译通过 |
| Ninja | 1.11 以上 | |
| GNU Make | 4.x | `cargo xtask build-extension` 内部调用 `make` |
| Python | 3.x | DuckDB 构建脚本需要 |
| curl | Windows 10 起自带 | |

可用 winget 安装（管理员 PowerShell）：

```powershell
winget install --id Microsoft.VisualStudio.2022.BuildTools --override "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended"
winget install --id Git.Git
winget install --id Rustlang.Rustup
winget install --id Kitware.CMake
winget install --id Ninja-build.Ninja
winget install --id ezwinports.make
winget install --id Python.Python.3.12
```

Git 与长路径设置（DuckDB 与 vcpkg 的目录层级很深）：

```powershell
git config --global core.longpaths true
git config --global core.autocrlf false
# 开启系统长路径支持（管理员 PowerShell，设置后重新登录）
New-ItemProperty -Path "HKLM:\SYSTEM\CurrentControlSet\Control\FileSystem" -Name LongPathsEnabled -Value 1 -PropertyType DWORD -Force
```

建议把仓库放在较短的路径下，例如 `C:\src\slackerdb`。

`moraine/.gitattributes` 已禁止本目录的行尾转换。如果仓库是在设置 `core.autocrlf=false` 之前检出的，
请重新检出 `moraine` 目录，确保 `moraine/patches/ducklake/*.patch` 为 LF 行尾，否则补丁会应用失败。

## 2. 获取源码与子模块

```bash
git clone https://gitee.com/RobotSlacker/slackerdb.git C:/src/slackerdb
cd C:/src/slackerdb
git submodule update --init --depth 1 moraine/duckdb moraine/extension-ci-tools
git submodule status
#  8d78114e90a53823803660bf821f6073ac87da8c moraine/duckdb
#  71304ce91a20127650bb65335da5b8dadc28a3ea moraine/extension-ci-tools
```

两个 commit 必须与上面一致（DuckDB v2.0.1），详见 `UPSTREAM.md`。

## 3. 打开构建终端

构建要同时满足两点：有 MSVC 环境变量（`cl`、`link`、`INCLUDE`、`LIB`），并且在 POSIX shell 中运行
（`extension-ci-tools` 的 Makefile 使用 `test`、`$(shell ...)` 等 shell 语法，cmd/PowerShell 下的 make 会失败）。做法：

1. 从开始菜单打开 **x64 Native Tools Command Prompt for VS 2022**。
2. 在其中启动 Git Bash，继承 MSVC 环境：

   ```bat
   "C:\Program Files\Git\bin\bash.exe"
   ```

3. 检查工具是否都可用：

   ```bash
   which cl link cargo cmake ninja make python curl
   cl 2>&1 | head -1          # 应显示 x64 的 Microsoft C/C++ 编译器
   cmake --version; ninja --version; make --version | head -1
   ```

   注意：Git Bash 自带的 `/usr/bin/link` 会遮蔽 MSVC 的 `link.exe`。若 `which link` 指向 `/usr/bin/link`，执行：

   ```bash
   export PATH="$(dirname "$(which cl)"):$PATH"
   ```

## 4. 编译

```bash
cd C:/src/slackerdb/moraine

# 与上游 CI 的 windows_amd64 构建保持一致
export CC=cl
export CXX=cl
export VCPKG_TARGET_TRIPLET=x64-windows-static-release
export VCPKG_HOST_TRIPLET=x64-windows-static-release
export VCPKG_OVERLAY_TRIPLETS="$(pwd)/extension-ci-tools/toolchains"

# 先单独编译 Rust 工作区，尽早暴露 Rust 侧的平台问题
cargo build --workspace --locked

# 编译 DuckDB v2.0.1 与 moraine 扩展
cargo xtask build-extension
```

必须使用 `cargo xtask build-extension`，**不要直接 `make release`**：浅克隆的 duckdb 子模块没有 tag，直接 make 会把版本识别为
`v2.0.0-dev1` 并报 `No patched DuckLake source pin`。xtask 会传入 `OVERRIDE_GIT_DESCRIBE=v2.0.1`，
并在 `moraine/target/patched-ducklake/` 下准备打过补丁的 DuckLake 源码与 vcpkg（Windows 上用 `bootstrap-vcpkg.bat`）。

首次编译需要下载 vcpkg 依赖并完整编译 DuckDB，耗时较长；安装 `ccache` 或 `sccache` 可加速后续编译。

成功后检查产物（Ninja 为单配置生成器，产物应在下列路径；若不在，请在 `build/release` 下搜索）：

```bash
ls -la build/release/extension/moraine/moraine.duckdb_extension build/release/duckdb.exe
```

## 5. 验证

### 5.1 DuckDB CLI 加载与读写

```bash
mkdir -p C:/tmp/lake1
./build/release/duckdb.exe -unsigned \
  -c "LOAD './build/release/extension/moraine/moraine.duckdb_extension';" \
  -c "SELECT version();" \
  -c "SELECT extension_name, loaded, extension_version FROM duckdb_extensions() WHERE extension_name IN ('ducklake','moraine');" \
  -c "ATTACH 'ducklake:moraine:C:/tmp/lake1' AS lake; CREATE TABLE lake.t(id INT, v VARCHAR); INSERT INTO lake.t VALUES (1,'a'),(2,'b'); SELECT * FROM lake.t; SELECT snapshot_id FROM ducklake_snapshots('lake');"
```

期望：`version()` 为 `v2.0.1`；ducklake 与 moraine 均为 loaded；能查到两行数据；快照为 0、1、2。
`C:/tmp/lake1` 下应生成 `wal/`、`manifest/`、`compacted/` 等 SlateDB 目录。

如路径写法报错，依次尝试 `C:/tmp/lake1`、`C:\tmp\lake1`、`file:///C:/tmp/lake1`，并记录哪种可用。

### 5.2 JDBC 加载与双写者 fencing

用 SlackerDB 同版本的 `duckdb_jdbc-2.0.1.0.jar`（Maven 本地仓库 `%USERPROFILE%\.m2\repository\org\duckdb\duckdb_jdbc\2.0.1.0\`）运行下面的 `FenceTest.java`
（JDK 21，单文件直接运行）：

```bash
java -cp "$USERPROFILE/.m2/repository/org/duckdb/duckdb_jdbc/2.0.1.0/duckdb_jdbc-2.0.1.0.jar" FenceTest.java \
  "C:/src/slackerdb/moraine/build/release/extension/moraine/moraine.duckdb_extension" "C:/tmp/lake2"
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

期望（与 macOS 结果一致）：

```text
A OK  : SELECT version() -> v2.0.1
...
A FAIL: INSERT INTO lake.t VALUES (99) -> TransactionContext Error: Failed to commit: writer fenced: ...
B OK  : SELECT string_agg(...) -> 1,2,3
```

### 5.3 Rust 单元测试（可选）

```bash
cargo test --workspace --locked
```

部分测试带 `#[cfg(unix)]`，在 Windows 上会被跳过；`cargo xtask e2e` 等辅助任务含 Unix 专属逻辑，不作为本阶段的通过条件。

## 6. 可能遇到的问题

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| `make: command not found` 或 Makefile 中 `test` 报错 | 没在 Git Bash 中运行，或没装 GNU Make | 按第 3 节在 Git Bash 中构建 |
| 找不到 `cl`，或链接时 `/usr/bin/link: extra operand` | 没从 x64 Native Tools 终端启动 bash；或 Git 的 `link` 遮蔽了 MSVC 的 `link.exe` | 按第 3 节处理 PATH |
| `No patched DuckLake source pin for DuckDB v2.0.0-dev1` | 直接运行了 `make release` | 改用 `cargo xtask build-extension` |
| 补丁应用失败（`patch does not apply`） | `.patch` 文件被转换成 CRLF | 设置 `core.autocrlf=false` 后重新检出 `moraine` 目录 |
| 路径过长、文件找不到 | Windows 260 字符路径限制 | 开启长路径，缩短仓库路径 |
| `LNK2038: RuntimeLibrary 不匹配`（MT/MD） | vcpkg 静态 CRT 与 Rust 库的 CRT 设置不一致 | 记录完整报错，这是需要修改 moraine 构建配置的移植点 |
| vcpkg 报缺少 `pkg-config` | Windows 上 vcpkg 通常会自动下载；若未下载成功 | 手工安装 pkg-config（如 `choco install pkgconfiglite`）并确认 `which pkg-config` 可见后重试 |
| DuckDB 拒绝加载扩展、提示版本或平台不符 | 扩展与 CLI/JDBC 的 DuckDB 版本字符串或平台不一致 | 确认子模块 commit，确认使用 xtask 构建 |

## 7. 结果记录

验证完成后：

1. 把结果（每一步通过或失败、报错原文、耗时、工具版本）补充到方案文档「前期准备记录」中，新增 Windows 一节。
2. 如对 moraine 源码或构建配置做了修改，登记到 `UPSTREAM.md` 的「本地修改记录」，并评估是否向上游提交补丁。
3. 根据实测结果修订本说明。
