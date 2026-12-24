package org.slackerdb.dbinstall;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbinstall.pages.DatabasePage;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.testing.InstallerTester;
import org.slackerdb.installer.testing.TestPayloads;
import org.slackerdb.installer.testing.TestRun;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileSystems;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 安装器端到端测试：在临时目录里像 {@code install.sh -f} 一样真实执行（不需要虚拟机、root 或 DuckDB）。
 *
 * <p>安装包里的 {@code jdk/bin/java} 是一个脚本，代替真正的 JDK 执行共享存储探针：它在共享路径下写探针文件、
 * 记下收到的环境变量，输出 PROBE_OK（共享路径下有 FAIL 文件时失败）。</p>
 *
 * <p>注意：测试里的“集群节点”共用本机文件系统（同一个安装目录），所以多节点场景只检查各节点的结果和命令，
 * 不检查节点之间文件是否独立。</p>
 */
class DbInstallTest {

    static final String FAKE_JAVA = """
            #!/bin/sh
            # args: -cp <jar> <probe> <extDir> <storageRoot> <metaType> <metaLocation> <node> <token>
            root="$5"
            # Windows 上用 Git Bash 的 sh 执行时，把 C:/... 转成 /c/... 再写文件
            if command -v cygpath >/dev/null 2>&1; then root="$(cygpath -u "$root")"; fi
            count=$#
            eval "node=\\${$((count - 1))}"
            eval "token=\\${$count}"
            case "$root" in
              s3://*) echo PROBE_OK; exit 0 ;;
            esac
            if [ -f "$root/FAIL" ]; then echo "PROBE_FAILED storage write: denied"; exit 1; fi
            mkdir -p "$root/_install_probe"
            echo "$token" > "$root/_install_probe/$node.parquet"
            echo "$6 $7" > "$root/_install_probe/$node.meta"
            env | grep -E '^(AWS_|DUCKDB_|SLACKERDB_PROBE)' > "$root/_install_probe/$node.env"
            echo PROBE_OK
            """;

    static final String INSTALL = """
            operation: install
            install:
              dir: ${root}/slackerdb
            console:
              port: 18080
            """;

    static final String CREATE = """
            operation: createDatabase
            install:
              dir: ${root}/slackerdb
            database:
              name: sales
              server:
                port: 14309
                portX: 14310
                dataDir: ${root}/data
            """;

    static final String CLUSTER = """
            operation: install
            install:
              mode: cluster
              nodes: [n1, n2]
              dir: ${root}/slackerdb
            shared:
              storage:
                type: fs
                path: ${root}/shared
              metadata:
                url: postgres:dbname=lake host=pg.local?user=slacker
                password: ${env:META_PW}
            console:
              port: 18080
            """;

    @TempDir
    Path tmp;
    InstallerTester tester;

    @BeforeEach
    void setUp() throws Exception {
        Path pkg = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("LICENSE", "Apache-2.0")
                .common("jlib/slackerdb-dbserver-0.9-standalone.jar", "server")
                .common("jlib/slackerdb-dbproxy-0.9-standalone.jar", "proxy")
                .common("jlib/slackerdb-dbdesk-0.9-standalone.jar", "desk")
                .common("jlib/slackerdb-dbcli-0.9-standalone.jar", "cli")
                .common("bin/dbserver.sh", "#!/bin/sh\n")
                .common("conf/dbserver.conf", "port=4309\n")
                .platform("linux-x64", "jdk/bin/java", FAKE_JAVA)
                .platform("linux-x64", "extensions/v1.4.0/linux_amd64/httpfs.duckdb_extension", "ext")
                .platform("linux-x64", "extensions/v1.4.0/linux_amd64/ducklake.duckdb_extension", "ext")
                .platform("linux-x64", "extensions/v1.4.0/linux_amd64/postgres_scanner.duckdb_extension", "ext")
                .platform("linux-x64", "extensions/v1.4.0/linux_amd64/sqlite_scanner.duckdb_extension", "ext")
                .platform("linux-x64", "extensions/v1.4.0/linux_amd64/quack.duckdb_extension", "ext")
                .platform("linux-x64", "extensions/v1.4.0/linux_amd64/moraine.duckdb_extension", "ext")
                .platform("windows-x64", "jdk/bin/java.exe", "stub")
                .platform("windows-x64", "winsw/WinSW-x64.exe", "stub")
                .platform("windows-x64", "extensions/v1.4.0/windows_amd64/httpfs.duckdb_extension", "ext")
                .platform("windows-x64", "extensions/v1.4.0/windows_amd64/ducklake.duckdb_extension", "ext")
                .platform("windows-x64", "extensions/v1.4.0/windows_amd64/postgres_scanner.duckdb_extension", "ext")
                .build();
        tester = InstallerTester.of(DbInstallApp.class, Files.createDirectories(tmp.resolve("root")))
                .packageHome(pkg)
                .env("META_PW", "pg-secret-1");
    }

    private TestRun ok(String yaml) {
        TestRun run = tester.run(yaml);
        assertEquals(0, run.exitCode(), run::toString);
        return run;
    }

    private boolean anyPrivileged(TestRun run, String node, String text) {
        return run.privilegedCommands(node).stream().anyMatch(c -> c.contains(text));
    }

    /** 测试目标机上累计的特权命令数（用来只看某一次执行新增的命令）。 */
    private int privilegedCount(String node) {
        return tester.target(node).privilegedCommands().size();
    }

    private List<String> privilegedSince(String node, int before) {
        List<String> all = tester.target(node).privilegedCommands();
        return all.subList(before, all.size());
    }

    /** 安装器生成的配置/服务文件用 / 分隔（目标是 Linux）；测试在 Windows 上跑时要归一化。 */
    private static String slash(Path p) {
        return p.toAbsolutePath().toString().replace('\\', '/');
    }

    /** 只有文件系统支持 POSIX 权限时才检查 600；Windows 的 ACL 在 TempDirTarget 上不模拟。 */
    static void assertPrivate(Path p) throws Exception {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(p)), p.toString());
        }
    }

    // ------------------------------------------------------------------ 安装

    @Test
    void installsProgramAndConsole() {
        TestRun run = ok(INSTALL);
        assertTrue(run.exists("slackerdb/jlib/slackerdb-dbserver-0.9-standalone.jar"));
        assertTrue(run.exists("slackerdb/jdk/bin/java"));
        assertTrue(run.exists("slackerdb/databases"));
        assertTrue(run.read("slackerdb/node/dbdesk.env").contains("DBDESK_PORT=18080"));
        assertTrue(run.read("slackerdb/node/dbdesk-profiles.json").contains("\"profiles\""));
        String unit = run.read("slackerdb/service/slackerdb-desk.service");
        assertTrue(unit.contains("-Ddbdesk.profiles.file=" + slash(tester.root().resolve("slackerdb/node/dbdesk-profiles.json"))), unit);
        assertTrue(unit.contains("--port 18080"), unit);
        assertTrue(anyPrivileged(run, "local", "systemctl restart slackerdb-desk"));
        assertFalse(run.exists("slackerdb/.install/probe"), "本机模式不探测共享存储");
    }

    @Test
    void installCanBeRepeated() {
        ok(INSTALL);
        ok(INSTALL);
    }

    /** 本机模拟 Windows 节点（任何 OS 上都跑）：路径、WinSW 服务 XML。 */
    @Test
    void windowsInstallAndCreate() throws Exception {
        tester.platform("windows-x64");
        TestRun install = ok(INSTALL);
        assertTrue(install.exists("slackerdb/jdk/bin/java.exe"));
        assertTrue(install.exists("slackerdb/service/slackerdb-desk.xml"));
        assertTrue(install.read("slackerdb/service/slackerdb-desk.xml").contains("java.exe"),
                install.read("slackerdb/service/slackerdb-desk.xml"));

        TestRun create = ok(CREATE);
        String conf = create.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("data_dir=" + tester.root().resolve("data") + "\n"), conf);
        assertTrue(conf.contains("extension_dir=" + tester.root().resolve("slackerdb/extensions")), conf);
        assertTrue(create.exists("slackerdb/service/slackerdb-sales-server.xml"));
        assertTrue(create.read("slackerdb/service/slackerdb-sales-server.xml").contains("java.exe"));
        assertTrue(create.exists("slackerdb/node/dbdesk-profiles.json"));
        // 回归：POSIX 安装目录被换成 \var\... 后，文件会写到当前目录下名字带反斜杠的文件里
        try (Stream<Path> cwd = Files.list(Path.of("").toAbsolutePath())) {
            assertEquals(List.of(), cwd.map(p -> p.getFileName().toString()).filter(n -> n.contains("\\")).toList());
        }
    }

    @Test
    void installWithoutConsole() {
        TestRun run = ok(INSTALL.replace("  dir:", "  components: [dbserver, dbcli]\n  dir:"));
        assertFalse(run.exists("slackerdb/jlib/slackerdb-dbdesk-0.9-standalone.jar"));
        assertFalse(run.exists("slackerdb/node/dbdesk.env"));
    }

    // ------------------------------------------------------------------ 建库

    @Test
    void createStandaloneDatabase() throws Exception {
        ok(INSTALL);
        TestRun run = ok(CREATE);
        String conf = run.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("data=sales\n"), conf);
        assertTrue(conf.contains("data_dir=" + slash(tester.root().resolve("data")) + "\n"), conf);
        assertTrue(conf.contains("daemon=false\n"), conf);
        assertTrue(conf.contains("port=14309\n"), conf);
        assertTrue(conf.contains("port_x=14310\n"), conf);
        assertTrue(conf.contains("extension_dir=" + slash(tester.root().resolve("slackerdb/extensions"))), conf);
        assertTrue(conf.contains("advertise_address=239.255.66.66:14309\n"), conf);
        String proxy = run.read("slackerdb/databases/sales/dbproxy.conf");
        assertTrue(proxy.contains("listener_address=239.255.66.66:14309\n"), proxy);
        assertTrue(proxy.contains("port=4320\n"), proxy);
        assertTrue(run.read("slackerdb/databases/sales/instance.yaml").contains("type: standalone"));
        assertTrue(run.exists("data"), "数据目录已创建");
        assertPrivate(tester.root().resolve("slackerdb/databases/sales/dbserver.conf"));
        assertTrue(anyPrivileged(run, "local", "systemctl restart slackerdb-sales-server"));
        assertTrue(anyPrivileged(run, "local", "systemctl restart slackerdb-sales-proxy"));
        String unit = run.read("slackerdb/service/slackerdb-sales-server.service");
        assertTrue(unit.contains("$SLACKERDB_JAVA_OPTS"), unit);
        assertTrue(unit.contains("--conf " + slash(tester.root().resolve("slackerdb/databases/sales/dbserver.conf")) + " start"), unit);
        assertTrue(run.read("slackerdb/service/slackerdb-sales-server.env").contains("SLACKERDB_JAVA_OPTS=\"-Xms4g -Xmx4g\""));
        assertTrue(run.read("slackerdb/service/slackerdb-sales-proxy.service").contains("After=network-online.target slackerdb-sales-server.service"));
        String profiles = run.read("slackerdb/node/dbdesk-profiles.json");
        assertTrue(profiles.contains("\"alias\" : \"sales\"") && profiles.contains("\"databasePort\" : 14309"), profiles);
    }

    @Test
    void createIsRepeatableButNotSilentlyChanged() {
        ok(INSTALL);
        TestRun first = ok(CREATE);
        String inst = first.read("slackerdb/databases/sales/instance.yaml");
        int before = privilegedCount("local");
        TestRun again = ok(CREATE);
        assertEquals(inst, again.read("slackerdb/databases/sales/instance.yaml"), "已存在且相同：跳过");
        assertTrue(privilegedSince("local", before).isEmpty(), "没有重新注册服务");
        TestRun changed = tester.run(CREATE.replace("port: 14309", "port: 14399"));
        assertNotEquals(0, changed.exitCode());
        assertTrue(changed.output().contains("alterDatabase"), changed.output());
    }

    @Test
    void createStandaloneLake() {
        ok(INSTALL);
        TestRun run = ok(CREATE.replace("  name: sales", "  name: sales\n  type: standalone-lake"));
        String conf = run.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("data_dir=:ducklake:\n"), conf);
        assertTrue(conf.contains("ducklake_meta=" + slash(tester.root().resolve("data/sales.ducklake")) + "\n"), conf);
        assertTrue(conf.contains("ducklake_path=" + slash(tester.root().resolve("data/sales_lake")) + "/\n"), conf);
    }

    @Test
    void portClashWithAnotherDatabase() {
        ok(INSTALL);
        ok(CREATE);
        TestRun run = tester.run(CREATE.replace("name: sales", "name: hr").replace("portX: 14310", "portX: 14311"));
        assertNotEquals(0, run.exitCode());
        assertTrue(run.output().contains("14309") && run.output().contains("sales"), run.output());
    }

    @Test
    void databaseNameRules() {
        DatabasePage page = tester.page(DatabasePage.class, CREATE.replace("name: sales", "name: Sales"));
        assertTrue(page.validate().isError());
        page = tester.page(DatabasePage.class, CREATE.replace("name: sales", "name: admin"));
        assertTrue(page.validate().message().contains("保留"), page.validate().message());
        TestRun run = tester.run(CREATE.replace("name: sales", "name: sales\n  type: cluster-lake"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("cluster-lake 只能用于集群部署"), run.output());
    }

    @Test
    void managementNeedsExistingInstall() {
        TestRun run = tester.run(CREATE);
        assertNotEquals(0, run.exitCode());
        assertFalse(run.exists("slackerdb/databases"));
    }

    // ------------------------------------------------------------------ 安装时一并建库

    private static final String INSTALL_WITH_DB = INSTALL + """
            database:
              create: true
              name: sales
              server:
                port: 14309
                portX: 14310
                dataDir: ${root}/data
              proxy:
                port: 14320
                portX: 14321
            """;

    @Test
    void installCreatesAndStartsDatabase() {
        TestRun run = ok(INSTALL_WITH_DB);
        assertTrue(run.exists("slackerdb/databases/sales/instance.yaml") && run.exists("data"));
        for (String s : List.of("slackerdb-desk", "slackerdb-sales-server", "slackerdb-sales-proxy")) {
            assertTrue(anyPrivileged(run, "local", "systemctl restart " + s), s);
        }
        assertTrue(run.output().contains("数据库 sales 已创建") && run.output().contains(":14309（代理端口 14320）")
                && run.output().contains(":18080"), run.output());
        ok(INSTALL_WITH_DB);   // 重复安装：同样定义的库跳过
        TestRun changed = tester.run(INSTALL_WITH_DB.replace("portX: 14310", "portX: 14319"));
        assertEquals(1, changed.exitCode());
        assertTrue(changed.output().contains("database.create: false"), changed.output());
    }

    @Test
    void installWithoutStartingServices() {
        TestRun run = ok(INSTALL_WITH_DB + "service:\n  start: false\n");
        assertTrue(run.exists("slackerdb/service/slackerdb-sales-server.service"));
        assertFalse(anyPrivileged(run, "local", "systemctl restart"), run.output());
        assertTrue(anyPrivileged(run, "local", "systemctl enable"));
        assertTrue(run.output().contains("sudo systemctl start slackerdb-sales-server slackerdb-sales-proxy slackerdb-desk"), run.output());

        // 没有启动的服务，端口也是它们的
        TestRun clash = tester.run(CREATE.replace("name: sales", "name: hr").replace("14309", "18080").replace("14310", "14320"));
        assertEquals(1, clash.exitCode());
        assertTrue(clash.output().contains("端口 18080（数据库 hr）已经用于Web 控制台")
                && clash.output().contains("端口 14320（数据库 hr）已经用于数据库 sales"), clash.output());
        assertTrue(clash.output().contains("没有做任何改动") && !clash.output().contains("已撤销"), clash.output());
        assertEquals(1, tester.run(INSTALL + "service:\n  start: maybe\n").exitCode());
    }

    @Test
    void installWithoutDatabase() {
        TestRun run = ok(INSTALL);
        assertFalse(run.exists("slackerdb/databases/sales"));
        assertTrue(run.output().contains("还没有数据库"), run.output());
        run = ok(INSTALL + "database:\n  name: sales\n");
        assertTrue(run.output().contains("database.create: true"), "写了库但没有要求创建时提示");
        assertFalse(run.exists("slackerdb/databases/sales"));
    }

    @Test
    void databaseOnOneOfSeveralNodes() {
        String yaml = """
                operation: install
                install:
                  nodes:
                    - host: n1
                      dir: ${root}/n1/sdb
                    - host: n2
                      dir: ${root}/n2/sdb
                console:
                  port: 18080
                database:
                  create: true
                  name: sales
                  server:
                    dataDir: ${root}/data
                """;
        assertEquals(1, tester.run(yaml).exitCode(), "要指定节点");
        // 数据库的端口在另一个节点上被占用没有关系
        tester.target("n1").fakeProbe().listeningPorts.add(4309);
        TestRun run = ok(yaml.replace("  name: sales", "  name: sales\n  nodes: [n2]"));
        assertTrue(run.exists("n2/sdb/databases/sales") && !run.exists("n1/sdb/databases/sales"), run.output());
        assertTrue(run.output().contains("http://n1:18080") && run.output().contains("http://n2:18080"), run.output());
    }

    @Test
    void allBusyPortsAreReportedBeforeAnyChange() {
        tester.target("local").fakeProbe().listeningPorts.addAll(List.of(18080, 14309, 14321));
        TestRun run = tester.run(INSTALL_WITH_DB);
        assertEquals(1, run.exitCode());
        assertTrue(run.checkFailed("ports"));
        for (String p : List.of("18080（Web 控制台）", "14309（数据库 sales）", "14321（数据库 sales）")) {
            assertTrue(run.output().contains("端口 " + p + "已被其他程序占用"), p + run.output());
        }
        assertFalse(run.exists("slackerdb"));
    }

    // ------------------------------------------------------------------ 删库 / 改库

    @Test
    void dropKeepsData() throws Exception {
        ok(INSTALL);
        ok(CREATE);
        Files.writeString(tester.root().resolve("data/sales.db"), "data");
        TestRun run = ok(CREATE.replace("operation: createDatabase", "operation: dropDatabase"));
        assertFalse(run.exists("slackerdb/databases/sales"));
        try (Stream<Path> s = Files.list(tester.root().resolve("slackerdb/databases/.dropped"))) {
            Path moved = s.findFirst().orElseThrow();
            assertTrue(moved.getFileName().toString().startsWith("sales-"));
            assertTrue(Files.exists(moved.resolve("instance.yaml")));
        }
        assertEquals("data", Files.readString(tester.root().resolve("data/sales.db")), "数据保留");
        assertTrue(anyPrivileged(run, "local", "systemctl disable --now slackerdb-sales-server"));
        assertTrue(anyPrivileged(run, "local", "systemctl disable --now slackerdb-sales-proxy"));
        assertFalse(run.read("slackerdb/node/dbdesk-profiles.json").contains("sales"));
        assertFalse(run.read("slackerdb/.install/services").contains("slackerdb-sales-server"));
        TestRun missing = tester.run(CREATE.replace("operation: createDatabase", "operation: dropDatabase"));
        assertEquals(1, missing.exitCode());
    }

    @Test
    void alterChangesOnlyWhatIsGiven() throws Exception {
        ok(INSTALL);
        ok(CREATE);
        Path conf = tester.root().resolve("slackerdb/databases/sales/dbserver.conf");
        Files.writeString(conf, Files.readString(conf) + "# mine\ncustom_key=1\n");
        int before = privilegedCount("local");
        TestRun run = ok("""
                operation: alterDatabase
                install:
                  dir: ${root}/slackerdb
                database:
                  name: sales
                  server:
                    memoryLimit: 8G
                    jvmOpts: -Xms8g -Xmx8g
                  params:
                    threads: 8
                """);
        String text = run.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(text.contains("memory_limit=8G\n"), text);
        assertTrue(text.contains("threads=8\n"), text);
        assertTrue(text.contains("port=14309\n"), "没写的设置保持节点上的值");
        assertTrue(text.contains("# mine\ncustom_key=1\n"), "手工加的内容保留");
        String inst = run.read("slackerdb/databases/sales/instance.yaml");
        assertTrue(inst.contains("memoryLimit: 8G") && inst.contains("threads: '8'"), inst);
        assertTrue(run.read("slackerdb/service/slackerdb-sales-server.env").contains("-Xms8g -Xmx8g"));
        assertFalse(privilegedSince("local", before).stream().anyMatch(c -> c.contains("systemctl restart slackerdb-sales")),
                "修改不重启服务");
        assertTrue(run.output().contains("systemctl restart slackerdb-sales-server"), run.output());
        assertTrue(run.read("slackerdb/databases/sales/dbproxy.conf").contains("port=4320"));
    }

    @Test
    void alterUnknownDatabaseFails() {
        ok(INSTALL);
        TestRun run = tester.run(CREATE.replace("operation: createDatabase", "operation: alterDatabase"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("没有数据库 sales"), run.output());
    }

    // ------------------------------------------------------------------ 集群

    @Test
    void clusterInstallProbesSharedStorage() throws Exception {
        TestRun run = ok(CLUSTER);
        assertTrue(run.nodeSucceeded("n1") && run.nodeSucceeded("n2"));
        assertTrue(run.exists("shared/_install_probe/n1.parquet"), run::toString);
        assertTrue(run.exists("shared/_install_probe/n2.parquet"), run::toString);
        assertTrue(run.read("shared/_install_probe/n1.env").contains("SLACKERDB_PROBE_META_PASSWORD=pg-secret-1"));
        assertFalse(run.exists("slackerdb/.install/probe/probe.env"), "探针用的凭据文件用完即删");
        assertFalse(run.output().contains("看不到"), run.output());
        String saved = tester.saved(CLUSTER);
        assertFalse(saved.contains("pg-secret-1"), saved);
        assertTrue(saved.contains("${env:META_PW}"), saved);
        assertFalse(run.output().contains("pg-secret-1"), "口令不出现在日志里");
    }

    @Test
    void clusterUninstallWithInstallResponseFile() throws Exception {
        ok(CLUSTER);
        TestRun create = ok(CLUSTER.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: sales
                  type: cluster-lake
                  server:
                    port: 14309
                    portX: 14310
                """);
        assertTrue(create.exists("slackerdb/service/slackerdb-sales-server.service"), create.output());
        TestRun run = tester.uninstall(CLUSTER, false, false);
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.exists("slackerdb"), run.output());
        // 数据库服务（建库时登记）也一并注销；共享存储上的内容不动
        assertTrue(tester.target("n1").privilegedCommands().stream().anyMatch(c -> c.contains("slackerdb-sales-server")),
                tester.target("n1").privilegedCommands().toString());
        assertTrue(run.exists("shared/_install_probe/n1.parquet"));
    }

    @Test
    void clusterAcceptsWindowsNodes() {
        // 预演：Windows 节点通过节点页和各项检查；共享文件系统写 UNC 路径时没有提示
        tester.nodePlatform("n1", "windows-x64").nodePlatform("n2", "windows-x64");
        TestRun run = tester.dryRun(CLUSTER.replace("path: ${root}/shared", "path: \\\\fs01\\lake"));
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.output().contains("windows-x64"), run.output());
        assertFalse(run.output().contains("UNC"), run.output());
        assertFalse(run.exists("slackerdb"), "预演不写文件");
    }

    @Test
    void windowsClusterWarnsAboutDriveLetterSharedPath() {
        // Windows 服务以 LocalSystem 运行，看不到映射的盘符：提示改用 UNC，但不阻止
        tester.nodePlatform("n1", "windows-x64").nodePlatform("n2", "windows-x64");
        TestRun run = tester.dryRun(CLUSTER.replace("path: ${root}/shared", "path: S:\\lake"));
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.output().contains("不是 UNC 路径"), run.output());
    }

    @Test
    void failedProbeRollsBackTheNode() throws Exception {
        Files.createDirectories(tester.root().resolve("shared"));
        Files.writeString(tester.root().resolve("shared/FAIL"), "");
        TestRun run = tester.run(CLUSTER);
        assertEquals(2, run.exitCode(), run::toString);
        assertTrue(run.output().contains("无法访问共享存储"), run.output());
        assertFalse(run.exists("slackerdb/jlib"), "失败节点的程序文件被撤销");
    }

    @Test
    void sharedStorageValidation() {
        TestRun run = tester.run(CLUSTER.replace("url: postgres:", "url: mysql:"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("moraine 用于多个节点时"), run.output());
        run = tester.run(CLUSTER.replace("url: postgres:", "type: postgres\n    url: mysql:"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("PostgreSQL 的连接串应为"), run.output());
        run = tester.run(CLUSTER.replace("url: postgres:", "type: quack\n    url: postgres:"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("quack:主机:端口"), run.output());
        run = tester.run(CLUSTER.replace("type: fs", "type: s3"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("s3://"), run.output());
    }

    static final String CLUSTER_S3 = """
            operation: install
            install:
              mode: cluster
              nodes: [n1, n2]
              dir: ${root}/slackerdb
            shared:
              storage:
                type: s3
                path: s3://lake/slackerdb
                endpoint: http://minio.local:9000
                region: us-east-1
                accessKey: AKIA123
                secretKey: ${env:S3_SECRET}
              metadata:
                url: quack:meta.local:7777
                password: tok-1
            console:
              port: 18080
            """;

    @Test
    void clusterLakeDatabaseOnS3() throws Exception {
        tester.env("S3_SECRET", "s3-secret-9");
        ok(CLUSTER_S3);
        TestRun run = ok(CLUSTER_S3.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: sales
                  type: cluster-lake
                  server:
                    port: 14309
                    portX: 14310
                """);
        String conf = run.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("ducklake_meta=quack:meta.local:7777?token=tok-1\n"), conf);
        assertTrue(conf.contains("ducklake_path=s3://lake/slackerdb/sales/\n"), conf);
        Path env = tester.root().resolve("slackerdb/service/slackerdb-sales-server.env");
        String envText = Files.readString(env);
        assertTrue(envText.contains("AWS_SECRET_ACCESS_KEY=s3-secret-9"), envText);
        assertTrue(envText.contains("DUCKDB_S3_ENDPOINT=minio.local:9000"), envText);
        assertTrue(envText.contains("DUCKDB_S3_USE_SSL=false"), envText);
        assertPrivate(env);
        assertTrue(anyPrivileged(run, "n1", "systemctl restart slackerdb-sales-server"));
    }

    // ------------------------------------------------------------------ 元数据库类型

    /** 只有一个节点的集群，元数据库段换成 {@code metadata}。 */
    private static String oneNode(String metadata) {
        return CLUSTER.replace("nodes: [n1, n2]", "nodes: [n1]")
                .replace("    url: postgres:dbname=lake host=pg.local?user=slacker\n    password: ${env:META_PW}\n", metadata);
    }

    private static String create(String install, String name) {
        return install.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: %s
                  type: cluster-lake
                  server:
                    port: 14309
                    portX: 14310
                """.formatted(name);
    }

    @Test
    void moraineIsTheDefaultMetadata() throws Exception {
        tester.env("S3_SECRET", "s3-secret-9").env("LAKE_TOKEN", "rest-secret-7");
        String cluster = CLUSTER_S3.replace("    url: quack:meta.local:7777\n    password: tok-1\n",
                "    restToken: ${env:LAKE_TOKEN}\n");
        ok(cluster);
        TestRun run = ok(create(cluster, "sales") + "    restPort: 14311\n");
        String conf = run.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("ducklake_meta=moraine:s3://lake/slackerdb/_moraine/sales/catalog?rest_port=14311\n"), conf);
        assertTrue(conf.contains("ducklake_path=us-east-1:http://minio.local:9000/lake/slackerdb/sales/\n"), conf);
        assertFalse(conf.contains("ducklake_metadata_schema"), "只有 PostgreSQL 和 quack 用 schema 区分库");
        String env = Files.readString(tester.root().resolve("slackerdb/service/slackerdb-sales-server.env"));
        assertTrue(env.contains("SLACKERDB_CLUSTER_REST_TOKEN=rest-secret-7"), env);
        String yaml = run.read("slackerdb/databases/sales/instance.yaml");
        assertTrue(yaml.contains("metadataType: moraine") && yaml.contains("restPort: 14311"), yaml);
        assertFalse(yaml.contains("rest-secret-7") || conf.contains("rest-secret-7") || run.output().contains("rest-secret-7"));

        // 第二个库的元数据服务端口（缺省 4311）不能与已有的相同
        TestRun clash = tester.run(create(cluster, "orders").replace("14309", "14409").replace("14310", "14410")
                + "    restPort: 14311\n");
        assertEquals(1, clash.exitCode(), clash::toString);
        assertTrue(clash.output().contains("已经用于数据库 sales"), clash.output());

        // 修改端口，其余不变
        TestRun alter = ok(cluster.replace("operation: install", "operation: alterDatabase") + """
                database:
                  name: sales
                  server:
                    restPort: 14312
                """);
        conf = alter.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("rest_port=14312\n") && conf.contains("port=14309\n"), conf);
    }

    @Test
    void moraineOnSharedFileSystemNeedsOneNode() {
        TestRun run = tester.run(CLUSTER.replace("    url: postgres:dbname=lake host=pg.local?user=slacker\n    password: ${env:META_PW}\n",
                "    type: moraine\n"));
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("共享存储必须是 S3"), run.output());
        String one = oneNode("    type: moraine\n");
        run = ok(one);
        assertTrue(run.read("shared/_install_probe/n1.meta").startsWith("moraine "), run::toString);
        run = ok(create(one, "sales"));
        assertTrue(run.read("slackerdb/databases/sales/dbserver.conf").contains("/shared/_moraine/sales/catalog?rest_port=4311\n"));
    }

    @Test
    void fileMetadataNeedsOneNode() {
        for (String type : List.of("sqlite", "duckdb")) {
            String meta = "    type: " + type + "\n    path: ${root}/meta-" + type + "\n";
            TestRun run = tester.run(oneNode(meta).replace("nodes: [n1]", "nodes: [n1, n2]"));
            assertEquals(1, run.exitCode(), run::toString);
            assertTrue(run.output().contains("只能用于一个节点"), run.output());
            run = tester.run(oneNode("    type: " + type + "\n"));
            assertEquals(1, run.exitCode(), run::toString);
            assertTrue(run.output().contains("请填写存放元数据文件的目录"), run.output());
        }
        String one = oneNode("    type: sqlite\n    path: ${root}/meta\n");
        ok(one);
        TestRun run = ok(create(one, "sales"));
        String conf = run.read("slackerdb/databases/sales/dbserver.conf");
        assertTrue(conf.contains("ducklake_meta=sqlite:" + slash(tester.root()) + "/meta/sales/catalog.sqlite\n"), conf);
        assertTrue(run.exists("meta/sales"), "目录由安装器建好");

        run = tester.run(one.replace("operation: install", "operation: addNodes") + "cluster:\n  addNodes: [n2]\n");
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("只能用于一个节点"), run.output());

        // 换成另一种元数据库：已有的库不能跟着变
        run = tester.run(create(oneNode("    type: duckdb\n    path: ${root}/meta\n"), "sales"));
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("元数据库类型是 sqlite"), run.output());
    }

    @Test
    void windowsPackageWithoutMoraine() {
        tester.nodePlatform("n1", "windows-x64");
        String yaml = oneNode("    type: moraine\n").replace("path: ${root}/shared", "path: \\\\fs01\\lake");
        TestRun run = tester.dryRun(yaml);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("windows-x64 平台没有 moraine 扩展"), run.output());
    }

    // ------------------------------------------------------------------ 单机部署到多个节点

    @Test
    void standaloneOnSeveralNodes() {
        String install = INSTALL.replace("install:\n", "install:\n  mode: standalone\n  nodes: [local, n1]\n");
        TestRun run = ok(install);
        assertTrue(run.nodeSucceeded("local") && run.nodeSucceeded("n1"), run.output());
        assertFalse(run.output().contains("共享存储"), "单机不涉及共享存储\n" + run.output());

        String create = CREATE.replace("install:\n", "install:\n  mode: standalone\n  nodes: [local, n1]\n");
        run = tester.run(create);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("只能部署在一个节点上"), run.output());
        int local = privilegedCount("local");
        run = ok(create.replace("  name: sales\n", "  name: sales\n  nodes: [n1]\n"));
        assertTrue(anyPrivileged(run, "n1", "slackerdb-sales-server"));
        assertTrue(privilegedSince("local", local).isEmpty(), "只在指定节点上创建");
    }

    @Test
    void standaloneNodesCanBeAddedAndRemoved() {
        ok(INSTALL);
        TestRun run = ok(INSTALL.replace("operation: install", "operation: addNodes") + "cluster:\n  addNodes: [n1]\n");
        String updated = run.updatedResponse();
        assertTrue(updated != null && updated.contains("- local") && updated.contains("- n1"), String.valueOf(updated));
        run = ok(INSTALL.replace("operation: install", "operation: removeNodes")
                .replace("install:\n", "install:\n  nodes: [local, n1]\n") + "cluster:\n  removeNodes: [local]\n");
        updated = run.updatedResponse();
        assertTrue(updated != null && updated.contains("- n1") && !updated.contains("- local"), String.valueOf(updated));
    }

    private static String clusterCreate(String name) {
        return CLUSTER.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: %s
                  type: cluster-lake
                """.formatted(name);
    }

    /** 回归：多个 cluster-lake 库共用一个元数据库时，每个库必须有自己的 schema，否则挂到同一个 DuckLake catalog。 */
    @Test
    void clusterLakeDatabasesGetTheirOwnMetadataSchema() {
        ok(CLUSTER);
        TestRun sales = ok(clusterCreate("sales").replace("type: cluster-lake", """
                type: cluster-lake
                  server:
                    port: 14309
                    portX: 14310"""));
        TestRun orders = ok(clusterCreate("orders").replace("type: cluster-lake", """
                type: cluster-lake
                  server:
                    port: 14409
                    portX: 14410
                  proxy:
                    port: 4420
                    portX: 4421"""));
        String salesConf = sales.read("slackerdb/databases/sales/dbserver.conf");
        String ordersConf = orders.read("slackerdb/databases/orders/dbserver.conf");
        assertTrue(salesConf.contains("ducklake_metadata_schema=sales\n"), salesConf);
        assertTrue(ordersConf.contains("ducklake_metadata_schema=orders\n"), ordersConf);
        assertTrue(sales.read("slackerdb/databases/sales/instance.yaml").contains("metadataSchema: sales"));
        // 单机类型的库不需要（本地元数据文件本来就每个库一个）
        TestRun local = ok(CLUSTER.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: solo
                  type: standalone-lake
                  nodes: [n1]
                  server:
                    port: 14509
                    portX: 14510
                    dataDir: ${root}/data
                  proxy:
                    enabled: false
                """);
        assertFalse(local.read("slackerdb/databases/solo/dbserver.conf").contains("ducklake_metadata_schema"));
    }

    /** 修复前创建的库没有 schema：重复创建、在更多节点上创建都沿用“没有 schema”，不会挂到一个空的新 catalog。 */
    @Test
    void clusterLakeCreatedBeforeTheFixKeepsNoSchema() throws Exception {
        ok(CLUSTER);
        ok(clusterCreate("sales"));
        Path yaml = tester.root().resolve("slackerdb/databases/sales/instance.yaml");
        Path conf = tester.root().resolve("slackerdb/databases/sales/dbserver.conf");
        Files.writeString(yaml, Files.readString(yaml).replace("metadataSchema: sales\n", ""));
        Files.writeString(conf, Files.readString(conf).replace("ducklake_metadata_schema=sales\n", ""));

        int before = privilegedCount("n1");
        ok(clusterCreate("sales"));
        assertTrue(privilegedSince("n1", before).isEmpty(), "定义相同（都没有 schema），跳过");
        assertFalse(Files.readString(conf).contains("ducklake_metadata_schema"));

        ok(CLUSTER.replace("operation: install", "operation: alterDatabase") + """
                database:
                  name: sales
                  params:
                    threads: 4
                """);
        String altered = Files.readString(conf);
        assertTrue(altered.contains("threads=4"), altered);
        assertFalse(altered.contains("ducklake_metadata_schema"), "修改配置也不会加上 schema");
    }

    @Test
    void clusterLakeNameRules() {
        ok(CLUSTER);
        TestRun run = tester.run(clusterCreate("a".repeat(50)));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("最长 49 个字符"), run.output());
        ok(clusterCreate("a".repeat(49)));
        run = tester.run(clusterCreate("slackerdb_sys_x"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("保留"), run.output());
    }

    @Test
    void singleNodeTypeInClusterNeedsOneNode() {
        ok(CLUSTER);
        String create = CLUSTER.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: sales
                  type: standalone
                  server:
                    dataDir: ${root}/data
                """;
        TestRun run = tester.run(create);
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("只能部署在一个节点上"), run.output());
        int n1Before = privilegedCount("n1");
        run = ok(create.replace("  type: standalone", "  type: standalone\n  nodes: [n2]"));
        assertTrue(anyPrivileged(run, "n2", "slackerdb-sales-server"));
        assertTrue(privilegedSince("n1", n1Before).isEmpty(), "只在指定节点上执行");
    }

    @Test
    void addNodesRecreatesClusterDatabasesAndUpdatesResponse() {
        String one = CLUSTER.replace("nodes: [n1, n2]", "nodes: [n1]");
        ok(one);
        ok(one.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: sales
                  type: cluster-lake
                """);
        int n1Before = privilegedCount("n1");
        TestRun run = ok(one.replace("operation: install", "operation: addNodes") + """
                cluster:
                  addNodes: [n2]
                """);
        assertTrue(run.output().contains("将从 n1 复建数据库：sales"), run.output());
        assertTrue(run.nodeSucceeded("n2"));
        assertTrue(anyPrivileged(run, "n2", "slackerdb-desk"), "新节点安装了程序");
        assertTrue(privilegedSince("n1", n1Before).isEmpty(), "已有节点不受影响");
        String updated = run.updatedResponse();
        assertTrue(updated != null && updated.contains("- n1") && updated.contains("- n2"), String.valueOf(updated));
        assertFalse(updated.contains("addNodes:\n    - n2"), "新节点已并入 install.nodes，addNodes 清空");
        assertFalse(updated.contains("pg-secret-1"), updated);
    }

    /** Web 向导里加载完整的响应文件会直接快进到摘要页，结果要与终端执行相同。 */
    @Test
    void addNodesFromWizardRecreatesDatabases() {
        String one = CLUSTER.replace("nodes: [n1, n2]", "nodes:\n    - host: n1\n      dir: ${root}/n1/sdb");
        ok(one);
        ok(one.replace("operation: install", "operation: createDatabase") + "database:\n  name: sales\n  type: cluster-lake\n");
        TestRun run = tester.runFromWizard(one.replace("operation: install", "operation: addNodes")
                + "cluster:\n  addNodes:\n    - host: n2\n      dir: ${root}/n2/sdb\n");
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("n2/sdb/databases/sales/instance.yaml"), run.output());
        assertTrue(anyPrivileged(run, "n2", "systemctl restart slackerdb-sales-server"), run.output());
        assertTrue(run.updatedResponse().contains("host: n2"), run.updatedResponse());
    }

    /** 每个节点有自己的登录和目录：安装、建库、添加节点、移除节点都按各自的目录进行。 */
    @Test
    void everyNodeHasItsOwnDirectory() {
        String own = CLUSTER.replace("  nodes: [n1, n2]\n  dir: ${root}/slackerdb\n", """
                  nodes:
                    - host: n1
                      os: linux
                      user: alice
                      dir: ${root}/one
                    - host: n2
                      user: bob
                      dir: ${root}/two
                """);
        TestRun run = ok(own);
        assertTrue(run.exists("one/bin/dbserver.sh") && run.exists("two/bin/dbserver.sh"), run.output());
        run = ok(own.replace("operation: install", "operation: createDatabase") + "database:\n  name: sales\n  type: cluster-lake\n");
        assertTrue(run.read("one/databases/sales/dbserver.conf").contains("/one/"), run.read("one/databases/sales/dbserver.conf"));
        assertTrue(run.read("two/databases/sales/dbserver.conf").contains("/two/"), run.read("two/databases/sales/dbserver.conf"));

        run = ok(own.replace("operation: install", "operation: addNodes") + """
                cluster:
                  addNodes:
                    - host: n3
                      user: carol
                      password: ${env:META_PW}
                      dir: ${root}/three
                """);
        assertTrue(run.read("three/databases/sales/dbserver.conf").contains("/three/"), run.output());
        assertEquals("carol", tester.login("n3").getUser());
        String updated = run.updatedResponse();
        assertTrue(updated.contains("user: alice") && updated.contains("user: carol") && updated.contains("/three"), updated);

        run = ok(own.replace("operation: install", "operation: removeNodes") + "cluster:\n  removeNodes: [n2]\n");
        assertFalse(run.exists("two/bin"), run.output());
        assertTrue(run.exists("one/bin/dbserver.sh"), run.output());
        assertFalse(run.updatedResponse().contains("user: bob"), run.updatedResponse());
    }

    /** 真实的 dbserver jar 是 Spring Boot 格式，DuckDB 驱动在 BOOT-INF/lib 里的 jar 中：探针要能取出来用。 */
    @Test
    void probeFindsDriverNestedInServerJar() throws Exception {
        Path driver = Path.of(org.duckdb.DuckDBDriver.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path jar = tmp.resolve("server.jar");
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            out.setLevel(0);
            out.putNextEntry(new java.util.zip.ZipEntry("BOOT-INF/lib/duckdb_jdbc-x.jar"));
            Files.copy(driver, out);
            out.closeEntry();
        }
        Path probe = Files.writeString(tmp.resolve("SharedProbe.java"),
                org.slackerdb.dbinstall.actions.SharedProbeAction.resource("probe/SharedProbe.java"));
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", jar.toString(),
                probe.toString(), tmp.resolve("noext").toString(), "-", "duckdb", tmp.toString(), "n1", "t")
                .redirectErrorStream(true).start();
        String text = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        // 没有扩展，停在加载扩展这一步：说明驱动已经加载并连上了 DuckDB
        assertTrue(text.contains("PROBE_FAILED extensions"), text);
    }

    @Test
    void mixedLinuxAndWindowsNodesNeedS3() {
        tester.nodePlatform("n2", "windows-x64");
        TestRun run = tester.run(CLUSTER);
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("请使用 S3"), run.output());
    }

    @Test
    void removeNodesRules() {
        ok(CLUSTER);
        String remove = CLUSTER.replace("operation: install", "operation: removeNodes") + "cluster:\n  removeNodes: [%s]\n";
        TestRun run = tester.run(remove.formatted("n1, n2"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("至少要保留一个节点"), run.output());
        run = tester.run(remove.formatted("n9"));
        assertEquals(1, run.exitCode());

        ok(CLUSTER.replace("operation: install", "operation: createDatabase") + """
                database:
                  name: sales
                  type: standalone
                  nodes: [n2]
                  server:
                    dataDir: ${root}/data
                """);
        run = tester.run(remove.formatted("n2"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("单节点数据库 sales"), run.output());
    }

    @Test
    void removeNodeUpdatesResponse() {
        ok(CLUSTER);
        int n1Before = privilegedCount("n1");
        int n2Before = privilegedCount("n2");
        TestRun run = ok(CLUSTER.replace("operation: install", "operation: removeNodes") + "cluster:\n  removeNodes: [n2]\n");
        assertTrue(privilegedSince("n2", n2Before).stream().anyMatch(c -> c.contains("disable --now slackerdb-desk")),
                "注销了 n2 的服务");
        assertTrue(privilegedSince("n1", n1Before).isEmpty());
        String updated = run.updatedResponse();
        assertTrue(updated != null && updated.contains("- n1") && !updated.contains("- n2"), String.valueOf(updated));
    }

    // ------------------------------------------------------------------ 语言与示例

    /**
     * samples/ 里的响应文件：本机的几个按顺序真实执行一遍，集群的在已有安装上通过校验
     * （路径换到临时目录；测试里任何节点名都连到本机）。
     */
    @Test
    void samplesWork() throws Exception {
        tester.env("S3_ACCESS_KEY", "a").env("S3_SECRET_KEY", "b").env("LAKE_META_PASSWORD", "c");
        java.util.function.Function<String, String> sample = name -> {
            try {
                return Files.readString(Path.of("samples", name))
                        .replace("/opt/slackerdb", "${root}/slackerdb").replace("/data/slackerdb", "${root}/data")
                        .replace("~/.ssh/id_ed25519", "");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        ok(sample.apply("install-standalone.yaml"));
        ok(sample.apply("create-database.yaml"));
        TestRun alter = ok(sample.apply("alter-database.yaml"));
        assertTrue(alter.read("slackerdb/databases/sales/dbserver.conf").contains("threads=16"));
        ok(sample.apply("drop-database.yaml"));
        ok(sample.apply("drop-database.yaml").replace("name: sales", "name: mydb"));
        for (String f : List.of("install-cluster.yaml", "add-nodes.yaml", "remove-nodes.yaml")) {
            assertEquals(List.of(), tester.validate(sample.apply(f)), f);
        }
        tester.env("NODE1_PASSWORD", "d").env("NODE2_PASSWORD", "e").nodePlatform("10.0.0.21", "windows-x64").nodePlatform("10.0.0.22", "windows-x64");
        assertEquals(List.of(), tester.validate(sample.apply("install-cluster-windows.yaml")
                .replace("C:\\slackerdb", "${root}/slackerdb-win")), "install-cluster-windows.yaml");
        try (Stream<Path> files = Files.list(Path.of("samples"))) {
            assertEquals(9, files.count(), "新增示例时把它加进本测试（silo 的在 SiloTest）");
        }
    }

    @Test
    void englishAndMessagesComplete() {
        ok(INSTALL);
        ok(CREATE);
        tester.language(Language.EN);
        TestRun run = tester.run(CREATE.replace("port: 14309", "port: 14399"));
        assertTrue(run.output().contains("use alterDatabase"), run.output());
        ok(CREATE.replace("operation: createDatabase", "operation: alterDatabase").replace("port: 14309", "port: 14309\n    memoryLimit: 4G"));
        ok(CREATE.replace("operation: createDatabase", "operation: dropDatabase"));
        ok(CLUSTER);
        String sample = tester.sample();
        assertTrue(sample.contains("operation: install"), sample);
        assertTrue(sample.contains("threads:"), sample);
        tester.language(Language.ZH);
        ok(CLUSTER.replace("operation: install", "operation: removeNodes") + "cluster:\n  removeNodes: [n2]\n");
        assertEquals(List.of(), tester.missingMessages());
    }
}
