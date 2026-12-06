# installer-framework Linux 实测记录

> 时间：2026-12-07  
> 环境：Rocky Linux 9.5 aarch64（192.168.1.41，root）、OpenJDK 21.0.13、Maven 3.9.16、systemd 运行中  
> 方式：把当前工作区源码复制到 `/root/installer-test`，用 JDK 21 + Maven 3.9.16 构建和测试。

## 1. 结论

框架在 Linux aarch64 上可以完成真实安装：本地 `LocalTarget`、systemd 服务注册/启动、卸载（保留数据 /
`--remove-data`）、`install.sh` 打包安装、Web 向导启动都实测通过。

发现并修复了 6 个问题，其中 4 个是真正的跨平台缺陷，2 个是测试/打包细节：

1. `isWritable` 探针文件名可能和并行节点检查撞车，导致集群测试偶发失败；
2. `pack.sh` 读取 CRLF 的 `pack.conf` 时变量末尾带 `\r`，找不到 jar；
3. `install.sh.tmpl` 是 CRLF 时，生成的 `install.sh` 在 Linux 上无法执行；
4. `FullDemoTest` 的 Windows 保留名测试假设 `C:\` 可写，在 Windows 本机失败（测试问题）；
5. `pack.ps1` 无 BOM 的 UTF-8 在 Windows PowerShell 5.1 下语法解析失败；
6. `--uninstall --remove-data` 的计划仍显示“数据目录保留”（说明文字错误）。

## 2. 测试结果

```text
installer-framework:  78 tests, 0 failures, 0 errors, 6 skipped
installer-example:     7 tests, 0 failures, 0 errors, 0 skipped
```

Linux 上跳过的是平台专属用例：`WindowsLocalInstallTest` 3 个、`BuildingBlocksTest` 的
Windows 只读删除 1 个、`PlatformRobustnessTest` 的 GBK 用例 1 个。

手工验证：

| 场景 | 结果 |
|---|---|
| `mvn -f installer-framework/pom.xml test` | 通过 |
| `mvn -f installer-framework/example/pom.xml test` | 通过 |
| 真实 `LocalTarget` headless 安装（linux-aarch64） | 通过 |
| systemd 注册、`systemctl is-enabled/is-active` | 通过 |
| 卸载（保留数据） | 通过 |
| 卸载 `--remove-data` | 通过 |
| `pack.sh --host linux-aarch64` → 解压 → `install.sh -f ... --yes` | 通过 |
| Web 向导（生产模式 jar）HTTP 200 | 通过 |

## 3. 已修问题

### 3.1 `isWritable` 探针并发撞名

`PageFlow.onEachHost` 用 `parallelStream` 并行检查 n1/n2 等节点。`LocalTarget.isWritable` 原来用
`.installer-write-test-<pid>-<nanoTime>` 作固定探针名，两个节点同时检查同一目录时可能撞名，
`createFile` 抛 `FileAlreadyExistsException`，被当成“不可写”，于是出现 `clusterInstall` 偶发失败。

修复：改用 `Files.createTempFile(cur, ".installer-write-test-", ".tmp")` 生成唯一名字。

验证：远程连续跑 `FullDemoTest` 5 次，均通过。

### 3.2 `pack.conf` 的 CRLF 导致路径带 `\r`

从 Windows 工作区复制源码到 Linux 时，`pack.conf` 可能是 CRLF（`.gitattributes` 原来没有为
`*.conf` 指定 LF）。`pack.sh` 直接 `source` 后，`INSTALLER_JAR` 末尾带 `\r`，`[ -f ... ]` 失败。

修复：

- `pack.sh` 用 `source <(sed 's/\r$//' "$CONF_FILE")`；
- `.gitattributes` 增加 `*.conf text eol=lf`、`*.tmpl text eol=lf`。

### 3.3 模板 CRLF 生成不可执行的 `install.sh`

`install.sh.tmpl` 为 CRLF 时，Linux 包里的 `install.sh` 以 `#!/usr/bin/env bash\r` 开头，
运行时报 `bad interpreter`。`pack.sh` 的 `render()` 现在先 `sed 's/\r$//'`，Windows 包再单独补 `\r`。

验证：Linux 包生成后 `install.sh` 正常执行；Windows 包仍生成 CRLF `install.bat`。

### 3.4 Windows 保留名/长路径测试在 Windows 本机失败

`FullDemoTest.windowsReservedNameAndLongPathAreRejected` 用 `C:/apps/CON/demo` 和 `C:/` + 250 个字符。
普通用户在 Windows 上不能写 `C:\` 根目录，页面检查先报“父目录不可写”，引擎的 `dir.install` 检查没机会执行。

修复：测试改用临时目录下的路径（父目录一定可写），这样才真正验证 `WindowsPaths` 的保留名/长路径检查。
这不是产品代码缺陷，是测试假设错误。

### 3.5 `pack.ps1` 在 Windows PowerShell 5.1 下无法解析

`pack.ps1` 是 UTF-8 无 BOM，PowerShell 5.1 按 ANSI 读取，中文字符串变成乱码并导致语法错误。
修复：文件加 UTF-8 BOM；`.gitattributes` 增加 `*.ps1 text eol=crlf`。

### 3.6 `--remove-data` 的计划文字错误

`Steps.deleteInstallDir` 的说明固定写“数据目录保留”，即使 `--remove-data` 已经把数据目录删掉。
现在 `UninstallAction` 传入 `removeData`，计划显示“数据目录已删除”。

## 4. 实测命令

```bash
# 远程：测试
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export PATH=/root/tools/maven/bin:$JAVA_HOME/bin:$PATH
cd /root/installer-test
mvn -f installer-framework/pom.xml test -Dvaadin.skip=true
mvn -f installer-framework/example/pom.xml test -Dvaadin.skip=true

# 远程：打包 + 安装 + 卸载
pack/pack.sh --conf example/pack/pack.conf --host linux-aarch64
install.sh -f /root/response.yaml --yes
install.sh --uninstall --install-dir /opt/hello --yes
install.sh --uninstall --install-dir /opt/hello --remove-data --yes
```

## 5. 仍不在本次范围

- tar 路径穿越、JDK 解压校验、Windows 默认安装目录：产品已明确不处理。
- SSH 多节点真实集群未在远程机器上搭环境验证；集群测试仍用 `TempDirTarget` 模拟。
- 远程 Linux 的 Web 测试使用 Windows 构建的生产模式 jar（远程没有 Node，未重新构建前端）。
- 打包测试里的 JDK 用了一个 `jdk/bin/java` 包装脚本，未复制完整 JDK。
