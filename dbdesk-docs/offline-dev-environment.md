# 离线开发环境准备（SlackerDB）

---

部署方式：

| 方案               | 适用               | 做法                                                       |
|------------------|------------------|----------------------------------------------------------|
| **A. 单机全离线**     | 只有一两台机器，没有 Nexus | 在线机做一次全量构建，拷 `maven repository` + `npm cache` + Node 安装包 | 
| **B. Nexus 无外网** | 完全隔离             | 在线机准备依赖 → 手工上传 Nexus（Maven deploy / npm publish / raw）   |

---

## 1. 版本矩阵

| 组件    | 锁定版本                                  | 检查命令            |
|-------|---------------------------------------|-----------------|
| JDK   | **21**                                | `java -version` |
| Maven | **3.9+**                              | `mvn -v`        |
| Git   | 2.4x                                  | `git --version` |
| Node  | **24.x**                              | `node -v`       |
| npm   | **11.x**                              | `npm -v`        |
| 浏览器   | 系统 Edge（Playwright 直接驱动，不下载 Chromium） | 仅跑 UI 用例时需要     |

> **Node 必须在 PATH 里**。否则 Vaadin 会尝试去 `nodejs.org` 下载自己的 Node（日志出现
> `Downloading https://nodejs.org/dist/...`），离线环境会直接卡死。

---

## 2. Nexus 仓库规划

建议一次建好下面这些仓库（名字可换，后文命令按这套写）：

| 仓库                | 类型                | 用途                                                          |
|-------------------|-------------------|-------------------------------------------------------------|
| `maven-central`   | proxy             | 代理 `https://repo1.maven.org/maven2/`（有外网时）                  |
| `maven-releases`  | hosted (release)  | 本仓库的发布版构件                                                   |
| `maven-snapshots` | hosted (snapshot) | 快照（本项目当前版本号是 `0.2.2`，属发布版）                                  |
| `maven-public`    | group             | `maven-releases + maven-snapshots + maven-central`，构建机只认这一个 |
| `npm-proxy`       | proxy             | 代理 `https://registry.npmjs.org/`（有外网时）                      |
| `npm-hosted`      | hosted            | 内网自己发布/镜像的 npm 包（Nexus 无外网时用）                                    |
| `npm-group`       | group             | `npm-hosted + npm-proxy`，构建机只认这一个                           |
| `raw-thirdparty`  | raw               | Node 安装包、离线包、`dist` zip 等大文件                                |

权限：给 CI/构建账号 `nx-repository-view-*-*-read`；发布账号额外给 `*-add`/`*-edit`。

---

## 3. 在线机器：把依赖"抓全"

> 目的：得到一份完整可用的 Maven 本地仓库、一份 npm 缓存、一个 Node 安装包。
> 如果 Nexus 能出网（走代理），这一步可以跳过——Nexus 自己会缓存。

### 3.1 Maven：做一次**真实的全量构建**

不要只跑 `dependency:go-offline`：它抓不全插件（尤其是 Vaadin / Spring Boot 的构建插件），
真正能证明"依赖齐了"的是一次完整构建。**在线机器上**：

```powershell
# Node 进 PATH（路径按实际安装位置改）
$env:PATH = "C:\Program Files\nodejs;" + $env:PATH

# 1) 服务端 10 个模块 + 本仓库自身装进本地仓库
mvn -DskipTests install

# 2) 控制台（会跑 Vite/npm，首次较慢：含下载 + bundle 构建）
mvn -Pdbdesk -DskipTests install
```

产物：

- 本地 Maven 仓库：`%USERPROFILE%\.m2\repository`（本机若在 `settings.xml` 里改过
  `localRepository`，以那个为准；本项目开发机实测在 `C:\work\repository`）。
- `dbdesk/target/slackerdb-dbdesk-0.2.2.jar`（Spring Boot 可执行 jar，约 40 MB）。

磁盘预算：带 dbdesk 的完整 Maven 仓库约 **1.5–2 GB**（DuckDB JDBC 单个 jar 就 ~80 MB，
再加 Vaadin / Spring Boot 4 的依赖）；npm 依赖约 **300–500 MB**。

### 3.2 npm：按 lockfile 预热缓存

```powershell
cd C:\Work\slackerdb\dbdesk
npm ci --cache D:\offline\npm-cache
```

- `dbdesk/package.json` + `dbdesk/package-lock.json`（lockfileVersion 3）已入库，
  `npm ci` 会严格按 lock 安装，不会顺手升级版本。
- `node_modules` 不必带走；**要带走的是 `--cache` 指定的目录**（里面是 tarball 缓存）。
- **缓存要跨平台灌**：`npm ci` 只缓存**当前平台**的原生可选依赖（rolldown / lightningcss /
  typescript 都有平台专属包）。在 Windows 上做包、到 Linux 上离线构建会缺
  `@rolldown/binding-linux-x64-gnu` 之类的 tarball，`npm install` 直接失败。
  `prepare-offline-bundle.ps1` 会按 lockfile 把 **Linux（x64/arm64）** 的可选包也写进缓存
  （用 `npm cache add <pkg>@<ver> --cache <dir>`）；本项目只支持 Windows / Linux，macOS 不处理。
- 本项目离线包里的 npm 缓存约 **193 MB**（含 Windows + Linux 原生包）。
- 如果在线机器走 npm 镜像（npmmirror 等），锁文件里的 `resolved` 可能指向镜像地址；
  换到 Nexus 时 npm 会按 registry 重写，通常无影响；若出现 404，删掉 `node_modules` 与
  `package-lock.json` 中的 `resolved` 字段重新生成（不建议，优先保持 lock 原样）。

### 3.3 Node 安装包

从 <https://nodejs.org/dist/> 下载与团队约定一致的版本，例如：

- `node-v24.22.1-win-x64.msi`（简单）
- 或 `node-v24.22.1-win-x64.zip`（免安装，解压后把目录加进 PATH，适合无管理员权限）

Linux 用 `node-v24.x-linux-x64.tar.xz`。

### 3.4 一键生成离线包（Maven 任务，默认不执行）

仓库内置了 profile `offline-bundle`，只有显式激活才会运行：

```powershell
# 生成到 <仓库根>/offline
mvn -Poffline-bundle validate

# 生成到指定目录
mvn -Poffline-bundle validate -Doffline.dir=D:\slackerdb-offline
```

它会调用 `tools/offline/prepare-offline-bundle.ps1`，产出：

```
offline/
  m2/          完整 Maven 本地仓库（按真实构建抓取，含插件与测试依赖）
  npm-cache/   npm 缓存（npm ci --offline 可用）
  node/        Node 安装包（Windows x64 zip）
  docs/        本说明
  MANIFEST.txt 版本/工具链/大小/恢复步骤
```

设计要点：

- 绑定在 `validate` 阶段，并且 `<inherited>false</inherited>`：只在根工程跑一次，子模块不会重复执行；
- **默认的 `mvn package` 完全不受影响**（没有这个 profile 时插件根本不在构建里）；
- 内部会再跑一次完整构建，并把依赖写进包内 `m2/`——这是"按真实构建抓依赖"，
  比 `dependency:go-offline` 猜得准；重复执行会复用已有内容，只补缺失；
- **额外补一次 `surefire-junit-platform`**：surefire 的 provider 是运行时按测试框架动态解析的，
  `-DskipTests` 的构建和 `dependency:go-offline` 都不会拉它；不补的话离线机上
  `mvn test` 会报 `surefire-junit-platform ... has not been downloaded`；
- 需要 Node 在 PATH（否则 Vaadin 会尝试联网下载自己的 Node）；
- 脚本支持 `-Clean`（从零开始）、`-Zip`（额外生成下面两个 zip）、
  `-SkipBuild` / `-SkipNpm` / `-SkipNode`，需要这些开关时直接调用脚本：
  `powershell -File tools\offline\prepare-offline-bundle.ps1 -OutputDir D:\offline -Clean -Zip`；
- 想用 PowerShell 7：`-Doffline.shell=pwsh`。

生成的目录可以直接拷到离线机器，按 §6.3 的方式使用（`-Dmaven.repo.local=<包>\m2` +
`NPM_CONFIG_CACHE=<包>\npm-cache`）。

### 3.5 把仓库内容打成 zip（Windows / Linux）

Maven 本身没有"导出整个本地仓库"的目标（`deploy` 是上传单个构件、`install` 是写本地仓库），
npm 也没有"导出缓存"的命令，所以离线包用脚本打包。两个包分开打，用途不同：

| 脚本 | 打包内容 | 默认输出 |
|---|---|---|
| `tools/offline/pack-maven-repo.ps1` / `.sh` | `offline/m2`（Maven 本地仓库） | `offline/dist/slackerdb-<version>-m2.zip` |
| `tools/offline/pack-npm-repo.ps1` / `.sh` | `offline/npm-cache`（npm 缓存） | `offline/dist/slackerdb-<version>-npm-cache.zip` |

Windows：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\offline\pack-maven-repo.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File tools\offline\pack-npm-repo.ps1
```

Linux / macOS：

```bash
chmod +x tools/offline/pack-maven-repo.sh tools/offline/pack-npm-repo.sh
./tools/offline/pack-maven-repo.sh
./tools/offline/pack-npm-repo.sh
```

两者都支持指定源目录/输出路径（Windows 用 `-Source` / `-Output` / `-Force`；
Linux 用位置参数 `[源目录] [输出.zip] [--force]`），实现都基于 JDK 自带的 `jar`
（标准 zip、支持 Zip64），不依赖 7z/zip 命令。脚本会打印条目数、大小和 SHA256。

> `mvn -Poffline-bundle` 不会自动打 zip；需要 zip 时加脚本参数即可（见 §3.4 的 `-Zip`，
> 它会调用这两个脚本）。

### 3.6 本地解包与使用

Windows：

```powershell
Expand-Archive .\slackerdb-0.2.2-m2.zip -DestinationPath D:\offline\m2
Expand-Archive .\slackerdb-0.2.2-npm-cache.zip -DestinationPath D:\offline\npm-cache
```

Linux / macOS：

```bash
unzip slackerdb-0.2.2-m2.zip -d /opt/offline/m2
unzip slackerdb-0.2.2-npm-cache.zip -d /opt/offline/npm-cache
```

然后：

```powershell
# 服务端：只用解开的 Maven 仓库
mvn -o -Dmaven.repo.local=D:\offline\m2 -DskipTests package

# 控制台：再叠加 npm 缓存
$env:NPM_CONFIG_CACHE = "D:\offline\npm-cache"
$env:NPM_CONFIG_OFFLINE = "true"
mvn -o -Dmaven.repo.local=D:\offline\m2 -Pdbdesk -pl dbdesk -am -DskipTests package
```

> 解包目录必须保留 `m2/`、`npm-cache/` 的**内容结构**（zip 里没有外层目录），
> 不要把 zip 解成 `m2/m2/...`。
>
> 交付目录也可以**只保留 zip**（例如 `D:\1024` 删掉了解包后的 `m2/`、`npm-cache/`）：
> 用前解包到临时目录即可。`MANIFEST.txt` 会标注 `m2`/`npm-cache` 是"已解包"还是"未解包"，
> `check-playwright` 检测到未解包时会先给出解包命令。

### 3.7 UI 测试（Playwright）的离线准备

UI 用例（`dbdesk/src/test/java/.../ui/`）用 **Playwright Java** 驱动浏览器。它需要的三样东西
都必须在离线包里，否则用例会在 `Playwright.create()` 或 `launch()` 处失败：

| 需要什么 | 在哪 | 离线包是否已包含 |
|---|---|---|
| `com.microsoft.playwright:playwright` + `driver-bundle` | Maven 仓库（`m2/`） | ✅；`driver-bundle` 约 **205 MB**，内含 **各平台 Node**，**不需要系统 Node** |
| 一个 Chromium 内核浏览器 | 系统（默认 Edge） | 操作系统自带 Edge 即可；不在默认路径时用 `-Ddbdesk.ui.edge=...` 指定 |
| `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` | 环境变量/测试代码 | 测试代码 `UiTestSupport` 里已设；CI 里建议同时设环境变量 |

关键事实：

- **不需要联网**：`driver-bundle` 自带 Node 与 Playwright 驱动，浏览器默认用系统 Edge；
  不设 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` 时 `Playwright.create()` 会去
  `cdn.playwright.dev` 下载约 **180 MB** 的 Chromium（内网会卡住）。
- **不需要系统 Node**：与"构建 dbdesk 需要 Node"是两回事；跑测试只用 jar 里的 Node。
- 测试默认**跳过**（`@EnabledIfSystemProperty(named = "dbdesk.ui.url")`），必须显式给 URL 才跑。
- 浏览器版本会漂移：仓库文档记录时是 Edge 138，本机现在是 Edge 155；断言对版本敏感时，
  用 `-Ddbdesk.ui.edge` 固定到一个受控的 Chrome/Edge 目录，别依赖自动升级的系统浏览器。

**自检**（离线包根目录里有同名脚本，源码仓库在 `tools/offline/`）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\check-playwright.ps1
# 或 Linux/macOS
./check-playwright.sh
```

它会检查：`m2/` 里有没有 `playwright-*.jar`、`driver-bundle-*.jar`，能不能找到浏览器，
`PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD` 是否设置；缺项时退出码为 1。

**运行 UI 用例**：

```powershell
# 1) 起服务端 + 控制台（Launcher 会复用/拉起 dbserver）
java -jar dbdesk\target\slackerdb-dbdesk-0.2.2.jar

# 2) 另开一个终端，给 URL 才会真正执行（不加则全部跳过）
mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/"

# 浏览器不在默认路径（例如 Linux 的 Chrome/Chromium，或固定版本的 Edge）
mvn -Pdbdesk -pl dbdesk test `
  "-Ddbdesk.ui.url=http://127.0.0.1:8090/" `
  "-Ddbdesk.ui.edge=D:\tools\msedge-155\msedge.exe"
```

**Linux 没有 Edge 时**：装 Chrome/Chromium，然后用 `-Ddbdesk.ui.edge=/usr/bin/chromium`
告诉测试（Playwright 可以驱动任意 Chromium 内核浏览器）。

**浏览器二进制（browsers/，自带 Chrome for Testing）**：

Playwright Java 的 `driver-bundle` 只带 **Node 驱动**，**不带浏览器**；测试代码又设置了
`PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`，所以默认**不会**下载任何浏览器
（Windows 上 `%LOCALAPPDATA%\ms-playwright` 是空的）。没有 Edge 的机器需要自备：

| 平台 | 离线包内文件 | 大小 | 解包后可执行文件 |
|---|---|---|---|
| Windows x64 | `browsers/chrome-win64.zip` | 179 MB | `chrome-win64\chrome.exe` |
| Linux x64 | `browsers/chrome-linux64.zip` | 170 MB | `chrome-linux64/chrome` |
| Linux arm64 | `browsers/chromium-linux-arm64.zip` | 183 MB | `chrome-linux/chrome` |

准备（在线机执行，脚本在 `tools/offline/`，离线包里也有副本）：

```powershell
# 官方 CDN（本机实测 ~250 KB/s）
powershell -File tools\offline\fetch-playwright-browsers.ps1

# 国内建议用 npmmirror 镜像（实测 ~1.7 MB/s，快 5 倍）
powershell -File tools\offline\fetch-playwright-browsers.ps1 -Mirror npmmirror
```

- 版本从 `driver-bundle` 里的 `browsers.json` 读取，与 Playwright 1.59 匹配
  （Chrome for Testing **147.0.7727.15** / chromium revision **1217**），不会出现协议不匹配；
- x64 用 Chrome for Testing，linux-arm64 用 Playwright 的 chromium 构建（官方未提供 arm64 CFT）；
- 只保留 zip（与 m2/npm-cache 一致），解包命令与 `-Ddbdesk.ui.edge` 用法写在 `browsers/README.txt`。

Linux 运行库（Chrome 需要）：

```bash
sudo apt-get install -y libnss3 libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 \
  libgbm1 libasound2 libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 \
  libxrandr2 libpango-1.0-0 libcairo2
```

> Windows 上仍推荐直接用系统 Edge（本仓库测试的默认路径）；自带 Chrome for Testing 主要用于
> 固定版本和 Linux。若在受限/沙箱环境里 Chrome 报
> `Failed to create a ProcessSingleton ... Lock file can not be created`，改用系统 Edge 或
> 在普通用户会话下运行测试。

---

## 4. 上传到 Nexus

### 4.1 Maven 构件（`mvn deploy`）

先在 `%USERPROFILE%\.m2\settings.xml` 里配置发布账号（`<id>` 要与 deploy 命令里的仓库 id 一致）：

```xml
<settings>
  <servers>
    <server>
      <id>nexus-releases</id>
      <username>deployer</username>
      <password>******</password>
    </server>
    <server>
      <id>nexus-snapshots</id>
      <username>deployer</username>
      <password>******</password>
    </server>
  </servers>
</settings>
```

> 本仓库 `pom.xml` **没有** `<distributionManagement>`，所以用 `-DaltDeploymentRepository`
> 指定目标，不必改 pom。格式：`<仓库id>::default::<仓库URL>`。

发布版（当前 `0.2.2`）：

```powershell
mvn -DskipTests deploy `
  -DaltDeploymentRepository=nexus-releases::default::https://nexus.example.com/repository/maven-releases/
```

带控制台一起发布（需要 Node 在 PATH，且会跑前端构建）：

```powershell
$env:PATH = "C:\Program Files\nodejs;" + $env:PATH
mvn -Pdbdesk -DskipTests deploy `
  -DaltDeploymentRepository=nexus-releases::default::https://nexus.example.com/repository/maven-releases/
```

要点：

- `deploy` 会把**父 pom + 所有在 reactor 里的模块**（jar/pom）一起上传；`-Pdbdesk` 才包含控制台。
- 快照版本把 URL 换成 `maven-snapshots`，仓库 id 用 `nexus-snapshots`。
- 只想上传单个构件（例如 `dist` zip）：

```powershell
mvn deploy:deploy-file `
  -DgroupId=org.robotslacker -DartifactId=slackerdb-dist -Dversion=0.2.2 `
  -Dpackaging=zip -Dfile=build\target\slackerdb-dist_0.2.2.zip `
  -Durl=https://nexus.example.com/repository/maven-releases/ -DrepositoryId=nexus-releases
```

验证（用临时本地仓库，强制从 Nexus 取，避免被本机缓存骗过）：

```powershell
mvn -Dmaven.repo.local=D:\tmp\m2-verify dependency:get `
  -Dartifact=org.robotslacker:slackerdb-dbserver:0.2.2 `
  -DremoteRepositories=nexus::default::https://nexus.example.com/repository/maven-public/
```

### 4.2 npm 包（先想清楚再上传）

**推荐**：让 Nexus 建 `npm-proxy`（Nexus 能出网即可），构建机指向 `npm-group`，
第三方包由 Nexus 按需缓存——不需要逐个上传。

只有在 **Nexus 完全不能出网**时才需要手工灌 `npm-hosted`。做法与注意点：

1. 认证写进 `%USERPROFILE%\.npmrc`（不要提交到仓库）：

   ```ini
   registry=http://nexus.example.com/repository/npm-group/
   //nexus.example.com/repository/npm-hosted/:_authToken=NpmToken-******
   ```

2. 发布**自己的包**（本项目目前没有要发布的 npm 包，前端产物直接打进 jar）：

   ```powershell
   npm publish --registry http://nexus.example.com/repository/npm-hosted/
   ```

3. 镜像**第三方包**：先 `npm pack <name>@<version>` 得到 tarball，再发布 tarball：

   ```powershell
   npm publish .\echarts-5.6.0.tgz --registry http://nexus.example.com/repository/npm-hosted/
   ```

   同名同版本重复发布会返回 409；Nexus 的 hosted 仓库不校验包的"所有权"，因此这种方法
   可以镜像别人的包。

4. **最大的坑是传递依赖**：`package-lock.json` 直接/间接依赖几百个包，只上传顶层包不够，
   构建时会在某个深层依赖上 404。两种可行做法：
   - 让 Nexus 走 `npm-proxy`（强烈推荐）；
   - 或者不要 hosted，直接用 §3.2 的 npm 缓存 + `--offline`（见 §6.3），
     把"缓存目录"当成离线源，避免手工枚举依赖闭包。

5. 验证：

   ```powershell
   npm view @vaadin/react-components@25.3.3 version `
     --registry http://nexus.example.com/repository/npm-group/
   ```

### 4.3 大文件（Node 安装包、离线包、`dist` zip）

```powershell
curl.exe -u deployer:****** `
  --upload-file .\node-v24.22.1-win-x64.zip `
  https://nexus.example.com/repository/raw-thirdparty/node/node-v24.22.1-win-x64.zip
```

下载侧就是同一路径。`build/target/slackerdb-dist_<version>.zip`、`slackerdb-src_<version>.zip`
也可以放 raw（或按 §4.1 用 `deploy:deploy-file`）。

### 4.4 离线依赖包 zip（Maven 仓库 / npm 缓存）

Nexus 的 maven/npm 仓库**不能**从"整包 zip"导入（没有这种导入 API），所以离线包 zip 的
正确落点是 **raw 仓库**：需要离线构建的人从 raw 下载、解开、按 §3.6 指向本地目录。

```powershell
curl.exe -u deployer:****** `
  --upload-file .\offline\dist\slackerdb-0.2.2-m2.zip `
  https://nexus.example.com/repository/raw-thirdparty/slackerdb/0.2.2/slackerdb-0.2.2-m2.zip

curl.exe -u deployer:****** `
  --upload-file .\offline\dist\slackerdb-0.2.2-npm-cache.zip `
  https://nexus.example.com/repository/raw-thirdparty/slackerdb/0.2.2/slackerdb-0.2.2-npm-cache.zip
```

Linux：

```bash
curl -u deployer:****** --upload-file ./offline/dist/slackerdb-0.2.2-m2.zip \
  https://nexus.example.com/repository/raw-thirdparty/slackerdb/0.2.2/slackerdb-0.2.2-m2.zip
```

> 如果目标是"让团队直接从 Nexus 的 maven/npm 仓库拿依赖"（而不是下载 zip），那不应该上传 zip，
> 而应该：Maven 让 Nexus `maven-central` **proxy** 缓存、npm 让 Nexus `npm-proxy` 缓存
> （Nexus 代理）；或者用 §4.1 / §4.2 的方式逐个发布构件。zip 只用于"完全隔离的离线机器"。

---

## 5. 离线机器：配置

### 5.1 安装工具链

1. 安装 JDK 21（`JAVA_HOME` 指向它，`%JAVA_HOME%\bin` 进 PATH）。
2. 解压 Maven 3.9+（`MAVEN_HOME`，`bin` 进 PATH）。
3. 安装 Node 24（MSI 或解压 zip），确认 `node -v`、`npm -v` 可用。
4. 确认：

   ```powershell
   java -version        # 21.x
   mvn -v               # 3.9.x + Java 21
   node -v              # v24.x
   cmd /c npm -v        # 11.x（PowerShell 执行策略禁 npm.ps1 时用 cmd /c）
   ```

> Git Bash / WSL 里构建时注意 PATH 顺序：Windows 的 `node` 和 WSL 的 `node` 是两个东西，
> 统一用 PowerShell 构建最省事。

### 5.2 Maven：指向 Nexus

`%USERPROFILE%\.m2\settings.xml`：

```xml
<settings>
  <localRepository>C:\work\repository</localRepository>

  <mirrors>
    <mirror>
      <id>nexus</id>
      <mirrorOf>*</mirrorOf>
      <url>https://nexus.example.com/repository/maven-public/</url>
    </mirror>
  </mirrors>

  <servers>
    <server>
      <id>nexus-releases</id>
      <username>deployer</username>
      <password>******</password>
    </server>
  </servers>
</settings>
```

- `mirrorOf=*` 会把所有仓库（central、插件仓库）都导到 Nexus 的 group；如果 Nexus 的 group
  没包含某个上游仓库，把对应 proxy 加进 group，而不是在构建机上放开直连。
- 公司有 HTTP 代理时，在 `<proxies>` 里配；Nexus 用自签证书时，把 CA 导入 JDK 的
  `cacerts`（`keytool -importcert`），不要长期用 `-Dmaven.wagon.http.ssl.insecure=true` 绕过。

方案 A（没有 Nexus）：跳过 mirror，把在线机的整个 `~/.m2/repository` 拷到离线机同一路径，
构建时加 `-o`。

### 5.3 npm：指向 Nexus

**不要**把内网地址写进仓库里的 `.npmrc`（会泄露且对开源用户无意义）。用用户级配置：

```powershell
npm config set registry https://nexus.example.com/repository/npm-group/
npm config set //nexus.example.com/repository/npm-group/:_authToken NpmToken-******
```

或环境变量（适合 CI）：

```powershell
$env:NPM_CONFIG_REGISTRY = "https://nexus.example.com/repository/npm-group/"
$env:NPM_CONFIG_CACHE    = "D:\offline\npm-cache"   # 方案 A 才需要
```

Vaadin 的前端构建调用的是 PATH 里的 npm，会继承用户级 `.npmrc` 与环境变量。

### 5.4 常用环境变量

```powershell
# UI 用例（默认跳过）不要触发 Chromium 下载
$env:PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD = "1"
# Windows 上 Maven 输出中文乱码时
$env:MAVEN_OPTS = "-Duser.language=en"
```

---

## 6. 构建

### 6.0 在新环境从零重建（本离线包的完整用法）

把 `D:\1024` 整个拷到新机器后，按顺序：

```powershell
# 1) 工具链：解压 jdk/、apache-maven-3.9.9.zip、PortableGit、node/ 里对应平台的包
#    并确认：java -version（21）、mvn -v（3.9+）、node -v（24.x）、git --version

# 2) 源码（二选一）
#    a. 完整历史（推荐，等价于 clone）：
git clone D:\1024\dist\slackerdb-0.2.2.bundle slackerdb
#    b. 仅工作区快照：
Expand-Archive D:\1024\dist\slackerdb-src_0.2.2.zip -DestinationPath D:\work
#       解压后是 slackerdb-0.2.2/（无 .git；需要版本管理就 git init）

# 3) 解包依赖（包里只保留 zip）
Expand-Archive D:\1024\dist\slackerdb-0.2.2-m2.zip -DestinationPath D:\offline\m2
Expand-Archive D:\1024\dist\slackerdb-0.2.2-npm-cache.zip -DestinationPath D:\offline\npm-cache

# 4) 离线构建服务端
cd slackerdb
mvn -o -Dmaven.repo.local=D:\offline\m2 -DskipTests package

# 5) 离线构建控制台（Node 在 PATH；npm 只读缓存）
$env:NPM_CONFIG_CACHE = "D:\offline\npm-cache"
$env:NPM_CONFIG_OFFLINE = "true"
mvn -o -Dmaven.repo.local=D:\offline\m2 -Pdbdesk -pl dbdesk -am -DskipTests package
```

`dist/` 里的其它东西：

| 文件 | 用途 |
|---|---|
| `slackerdb-0.2.2-m2.zip` / `-npm-cache.zip` | 离线依赖（上面第 3 步） |
| `slackerdb-src_0.2.2.zip` | 源码快照（含 dbdesk、tools、dbdesk-docs） |
| `slackerdb-0.2.2.bundle` | 完整 git 历史，`git clone <bundle>` 即可 |
| `slackerdb-dist_0.2.2.zip` | 发布包（standalone jar + conf + bin + 插件），不想编译时直接用 |

### 6.1 服务端（不需要 Node）

有 Nexus：

```powershell
mvn clean package -DskipTests
mvn test
```

全离线（方案 A）：

```powershell
mvn -o clean package -DskipTests
mvn -o test
```

`-o` 是 Maven 离线模式：任何本地仓库缺失的依赖/插件都会**立刻失败**，这正是我们要的"离线自检"。

### 6.2 DbDesk 控制台（需要 Node）

```powershell
# 1) 确认 Node 在 PATH（必须！否则 Vaadin 会去下载 Node）
$env:PATH = "C:\Program Files\nodejs;" + $env:PATH
node -v

# 2) 构建（-Pdbdesk 才把模块加进 reactor）
mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package
```

判断成功的日志特征：

- `Using globally installed Node.js version 24.x`（说明用的是系统 Node，没有下载）；
- `A production mode bundle build is needed`（说明真的跑了 Vite/npm）；
- 末尾 `BUILD SUCCESS`，产物 `dbdesk/target/slackerdb-dbdesk-0.2.2.jar`（约 40 MB）。

耗时参考（前端缓存热）：首次含 npm 下载约 **168 s**，清 bundle 缓存的冷构建约 **35 s**，
日常增量 **28–35 s**。

### 6.3 完全无外网、也无 Nexus 的 npm（方案 A）

```powershell
$env:PATH = "C:\Program Files\nodejs;" + $env:PATH
$env:NPM_CONFIG_CACHE   = "D:\offline\npm-cache"   # 从在线机拷来的缓存
$env:NPM_CONFIG_OFFLINE = "true"                   # 强制离线，缺包立即失败

mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package
```

缓存必须是在线机用**同一份 `package-lock.json`** 跑 `npm ci --cache <dir>` 得到的；换了 lock
就要重新预热。

### 6.4 运行

```powershell
java -jar dbdesk\target\slackerdb-dbdesk-0.2.2.jar
```

默认会起控制台并探测/复用本机 dbserver；浏览器访问日志里的地址（默认 `http://127.0.0.1:8090/`）。
运行不需要 Node，也不需要 npm。

---

## 7. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| 构建卡在 `Downloading https://nodejs.org/dist/...` | PATH 里没有 node，Vaadin 去下自己的 Node | 先把 Node 目录加进 PATH，再重跑 |
| `npm ERR! 404 ...` 指向某个深层依赖 | Nexus 无外网、只上传了顶层包，传递依赖缺失 | 改用 `npm-proxy`，或改用 npm 缓存 + `--offline` |
| `Could not resolve dependencies ... was cached in the local repository` | 拷贝来的本地仓库里 `_remote.repositories` 记录了旧仓库 id | 删掉对应构件目录下的 `_remote.repositories` 后重试；或直接用 Nexus |
| `mvn -o` 报缺插件 | 在线机没跑过对应构建（只跑了 `dependency:go-offline`） | 在线机完整跑一遍 `mvn -Pdbdesk -DskipTests install` |
| PowerShell 把 `-D` 参数拆开（`Unknown lifecycle phase ".failIfNoSpecifiedTests=false"`） | PowerShell 参数解析 | 每个 `-D` 参数加引号：`"-Dtest=X" "-Dfoo=bar"` |
| jar 从 34 MB 涨到 40 MB | `dbdesk/src/main/bundles` 缓存累积了旧 chunk | 发布前删掉该目录，强制冷构建 |
| `frontend/generated` 里几百个文件 | Vaadin 生成物，已 gitignore | 可随时删除，构建会自动重建 |
| UI 用例卡在下载 Chromium | 没禁 Playwright 浏览器下载 | 设 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`，用系统 Edge |
| 离线 `mvn test` 报 `surefire-junit-platform ... has not been downloaded` | provider 是运行时动态解析的，`go-offline` 抓不到 | 在线机补：`mvn -Dmaven.repo.local=<包>\m2 dependency:get -Dartifact=org.apache.maven.surefire:surefire-junit-platform:3.5.5`（`-Poffline-bundle` 已自动做） |
| `mvn clean` 后网格测试全挂 | `clean` 删掉了 `dbdesk/target/m0db` 里的百万行夹具 | 重跑 `FetchProbe` 生成夹具，再跑用例 |

---

## 8. 验收清单

- [ ] `java -version` = 21.x，`mvn -v` = 3.9.x，`node -v` = 24.x
- [ ] `mvn -o -DskipTests package` 成功（服务端；证明 Maven 侧离线完整）
- [ ] `mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package` 成功（Node 在 PATH）
- [ ] 构建日志含 `Using globally installed Node.js version` 与 `A production mode bundle build is needed`
- [ ] `dbdesk/target/slackerdb-dbdesk-0.2.2.jar` 存在且约 40 MB
- [ ] `java -jar` 启动后 `GET /` 返回 200
- [ ] `git status --short` 干净：没有 `target/`、`node_modules/`、`frontend/generated/`
- [ ] `mvn -Poffline-bundle validate` 生成 `offline/{m2,npm-cache,node,docs,MANIFEST.txt}`
- [ ] `pack-maven-repo.ps1` / `.sh` 生成 `offline/dist/slackerdb-<version>-m2.zip`（脚本打印条目数与 SHA256）
- [ ] `pack-npm-repo.ps1` / `.sh` 生成 `offline/dist/slackerdb-<version>-npm-cache.zip`
- [ ] 把两个 zip 解包后，用 `-Dmaven.repo.local` + `NPM_CONFIG_CACHE`/`NPM_CONFIG_OFFLINE` 能离线构建
- [ ] 离线 `mvn -o test` 能跑（`surefire-junit-platform` 已在 `m2/`；用 `dependency:get` 补过）
- [ ] `browsers/` 有 `chrome-win64.zip`、`chrome-linux64.zip`、`chromium-linux-arm64.zip`（或确认用系统 Edge）
- [ ] Linux 机器解包对应浏览器的 zip，`-Ddbdesk.ui.edge` 指向解包后的 `chrome` 能跑 UI 用例
- [ ] `check-playwright.ps1` / `check-playwright.sh` 通过（`m2/` 里有 playwright + driver-bundle，能找到 Edge/Chrome）
- [ ] `mvn -o -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/"` 能跑（完全离线；先起服务端 + 控制台）
- [ ] （走 Nexus 时）用临时本地仓库从 `maven-public` 拉取 `slackerdb-dbserver:0.2.2` 成功
- [ ] （走 Nexus 时）`npm view @vaadin/react-components@25.3.3` 从 `npm-group` 成功
- [ ] （走 Nexus 时）两个 zip 已上传到 `raw-thirdparty`，能匿名/授权下载
