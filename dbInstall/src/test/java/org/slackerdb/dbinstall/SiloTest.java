package org.slackerdb.dbinstall;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.NodeDirs;
import org.slackerdb.installer.testing.InstallerTester;
import org.slackerdb.installer.testing.TestPayloads;
import org.slackerdb.installer.testing.TestRun;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 部署 silo：每个节点用自己的安装目录，所以各节点的文件是独立的。silo 本身和 java 是代替的脚本。 */
class SiloTest {

    /** 代替 java：SiloSetup 记下参数和凭据后成功（有 SILO_FAIL 时失败），其余照 {@link DbInstallTest#FAKE_JAVA}。 */
    private static final String FAKE_JAVA = DbInstallTest.FAKE_JAVA.replaceFirst("root=\"\\$5\"\n", """
            case "\\$1" in *SiloSetup.java)
              here="\\$(dirname "\\$0")/../.."
              echo "\\$2 \\$4 \\$SILO_USER \\$SILO_PASSWORD" > "\\$here/silo-setup.txt"
              if [ -f "\\$here/../SILO_FAIL" ]; then echo "SILO_FAILED cluster: not ready"; exit 1; fi
              echo SILO_OK; exit 0 ;;
            esac
            root="\\$5"
            """);

    @TempDir
    Path tmp;
    InstallerTester tester;

    @BeforeEach
    void setUp() throws Exception {
        tester = tester(true);
    }

    private InstallerTester tester(boolean silo) throws IOException {
        var b = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg" + silo)))
                .common("jlib/slackerdb-dbserver-0.9-standalone.jar", "server")
                .common("jlib/slackerdb-dbproxy-0.9-standalone.jar", "proxy")
                .common("jlib/slackerdb-dbdesk-0.9-standalone.jar", "desk")
                .common("jlib/slackerdb-dbcli-0.9-standalone.jar", "cli")
                .common("bin/dbserver.sh", "#!/bin/sh\n")
                .common("conf/dbserver.conf", "port=4309\n")
                .platform("linux-x64", "jdk/bin/java", FAKE_JAVA)
                .platform("windows-x64", "jdk/bin/java.exe", "stub")
                .platform("windows-x64", "winsw/WinSW-x64.exe", "stub");
        for (String e : List.of("httpfs", "ducklake", "postgres_scanner", "moraine")) {
            b.platform("linux-x64", "extensions/v1.4.0/linux_amd64/" + e + ".duckdb_extension", "ext");
            b.platform("windows-x64", "extensions/v1.4.0/windows_amd64/" + e + ".duckdb_extension", "ext");
        }
        if (silo) {
            b.platform("linux-x64", "silo/silo", "#!/bin/sh\n").platform("linux-x64", "silo/LICENSE", "AGPL");
        }
        return InstallerTester.of(DbInstallApp.class, Files.createDirectories(tmp.resolve("root" + silo)))
                .packageHome(b.build()).env("SK", "silo-secret-9");
    }

    private static final String NODES = """
            - host: n1
              dirs: [${root}/n1/d1, ${root}/n1/d2]
            - host: n2
              address: 10.0.0.2
              dirs: [${root}/n2/x]
            """;

    /** 节点 n1..n&lt;count&gt;，程序目录 ${root}/&lt;节点&gt;/sdb。 */
    private static String yaml(int count, String siloNodes) {
        StringBuilder s = new StringBuilder("operation: install\ninstall:\n  mode: cluster\n  nodes:\n");
        for (int i = 1; i <= count; i++) {
            s.append("    - host: n%d\n      dir: ${root}/n%d/sdb\n".formatted(i, i));
        }
        return s + """
                shared:
                  storage:
                    type: silo
                    accessKey: admin
                    secretKey: ${env:SK}
                    silo:
                      port: 19000
                      consolePort: 19001
                """ + (siloNodes == null ? "" : "      nodes:\n" + siloNodes.indent(8)) + "console:\n  port: 18080\n";
    }

    private TestRun ok(String yaml) {
        TestRun run = tester.run(yaml);
        assertEquals(0, run.exitCode(), run::toString);
        return run;
    }

    private void refused(String yaml, String text) {
        TestRun run = tester.run(yaml);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains(text), text + " <- " + run.output());
    }

    private String root() {
        return tester.root().toAbsolutePath().toString().replace('\\', '/');
    }

    @Test
    void deploysOnSelectedNodes() throws Exception {
        TestRun run = ok(yaml(3, NODES));
        String volumes = "http://n1:19000" + root() + "/n1/d1 http://n1:19000" + root() + "/n1/d2 http://10.0.0.2:19000" + root() + "/n2/x";
        for (String n : List.of("n1", "n2")) {
            assertTrue(run.exists(n + "/sdb/silo/silo") && run.exists(n + "/sdb/silo/LICENSE"), n);
            String unit = run.read(n + "/sdb/service/slackerdb-silo.service");
            assertTrue(unit.contains("server --address :19000 --console-address :19001"), unit);
            assertTrue(unit.contains(volumes), unit);
            assertFalse(unit.contains("silo-secret-9"), unit);
            Path env = tester.root().resolve(n + "/sdb/service/slackerdb-silo.env");
            String envText = Files.readString(env);
            assertTrue(envText.contains("MINIO_ROOT_USER=admin") && envText.contains("MINIO_ROOT_PASSWORD=silo-secret-9")
                    && envText.contains("MINIO_ROOTDRIVE_THRESHOLD_SIZE=1"), envText);
            DbInstallTest.assertPrivate(env);
            assertTrue(run.privilegedCommands(n).stream().anyMatch(c -> c.contains("systemctl restart slackerdb-silo")), n);
        }
        assertTrue(run.exists("n1/d1") && run.exists("n1/d2") && run.exists("n2/x"));
        assertFalse(run.exists("n3/sdb/silo") || run.exists("n3/sdb/service/slackerdb-silo.service") || run.exists("n3/sdb/node/silo.conf"));
        assertEquals("http://n1:19000 slackerdb admin silo-secret-9", run.read("n1/sdb/silo-setup.txt").strip());
        assertEquals("http://10.0.0.2:19000 slackerdb admin silo-secret-9", run.read("n2/sdb/silo-setup.txt").strip());
        assertTrue(run.read("n3/sdb/silo-setup.txt").startsWith("http://"));
        assertFalse(run.output().contains("silo-secret-9"), run.output());
        assertTrue(run.output().contains("http://n1:19001") && run.output().contains("http://10.0.0.2:19001"), "每个 silo 节点的控制台" + run.output());
        assertTrue(run.output().contains("http://n3:18080") && !run.output().contains("n3:19001"), run.output());

        // 建库：每个节点访问自己的 silo；有 silo 的节点先启动 silo
        run = ok(yaml(3, NODES).replace("operation: install", "operation: createDatabase") + """
                database:
                  name: sales
                  type: cluster-lake
                  server:
                    port: 14309
                    portX: 14310
                    restPort: 14311
                """);
        assertTrue(run.read("n1/sdb/service/slackerdb-sales-server.env").contains("DUCKDB_S3_ENDPOINT=n1:19000"));
        assertTrue(run.read("n2/sdb/service/slackerdb-sales-server.env").contains("DUCKDB_S3_ENDPOINT=10.0.0.2:19000"));
        assertTrue(run.read("n1/sdb/databases/sales/dbserver.conf").contains("http://n1:19000/slackerdb/sales/"),
                run.read("n1/sdb/databases/sales/dbserver.conf"));
        assertTrue(run.read("n1/sdb/service/slackerdb-sales-server.service").contains("slackerdb-silo.service"));
        assertFalse(run.read("n3/sdb/service/slackerdb-sales-server.service").contains("slackerdb-silo.service"));

        // 重复安装可以；改变布局不行；去掉 silo 也不行
        ok(yaml(3, NODES));
        refused(yaml(3, NODES.replace("/n1/d2", "/n1/d3")), "已经部署了 silo");
        refused(yaml(3, NODES.replace("- host: n1\n  dirs: [${root}/n1/d1, ${root}/n1/d2]\n", "")), "已经部署了 silo");

        // silo 节点不能移除，其他节点可以；新节点使用已有的 silo
        String remove = yaml(3, NODES).replace("operation: install", "operation: removeNodes") + "cluster:\n  removeNodes: [%s]\n";
        refused(remove.formatted("n2"), "节点 n2 上有 silo 的数据");
        run = ok(yaml(3, NODES).replace("operation: install", "operation: addNodes")
                + "cluster:\n  addNodes:\n    - host: n4\n      dir: ${root}/n4/sdb\n");
        assertTrue(run.exists("n4/sdb/databases/sales/dbserver.conf") && !run.exists("n4/sdb/silo"), run.output());

        // 卸载保留 silo 的数据，数据库先停、silo 后停
        Files.writeString(tester.root().resolve("n1/d1/object"), "data");
        run = tester.uninstall(yaml(3, NODES), false, false);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("n1/d1/object") && !run.exists("n1/sdb/silo"), run.output());
        List<String> stops = run.privilegedCommands("n1").stream().filter(c -> c.contains("disable --now")).toList();
        assertTrue(stops.getLast().contains("slackerdb-silo"), stops.toString());
    }

    @Test
    void defaultKeysNeedConfirmation() throws Exception {
        String yaml = yaml(2, NODES).replace("    accessKey: admin\n    secretKey: ${env:SK}\n", "");
        tester.answerYes(false);
        refused(yaml, "请加 --yes");
        refused(yaml.replace("type: silo", "type: silo\n    secretKey: \"12345678\""), "缺省值 12345678");
        ok(yaml.replace("type: silo", "type: silo\n    secretKey: my-own-secret"));
        assertTrue(tester.run(yaml).output().contains("请填写"), "已经部署后不再用缺省值");

        tester = InstallerTester.of(DbInstallApp.class, Files.createDirectories(tmp.resolve("root2"))).packageHome(tmp.resolve("pkgtrue"));
        TestRun run = ok(yaml);
        String env = run.read("n1/sdb/service/slackerdb-silo.env");
        assertTrue(env.contains("MINIO_ROOT_USER=admin") && env.contains("MINIO_ROOT_PASSWORD=12345678"), env);
        // 其他操作不用缺省值；已有的 S3 也没有
        assertFalse(tester.validate(yaml.replace("operation: install", "operation: createDatabase") + "database:\n  name: x\n").isEmpty());
    }

    @Test
    void siloStartsEvenIfServicesAreNotStarted() {
        TestRun run = ok(yaml(2, NODES) + "database:\n  create: true\n  name: sales\nservice:\n  start: false\n");
        List<String> restarts = run.privilegedCommands("n1").stream().filter(c -> c.contains("systemctl restart")).toList();
        assertTrue(!restarts.isEmpty() && restarts.stream().allMatch(c -> c.contains("slackerdb-silo")), restarts.toString());
        assertTrue(run.read("n2/sdb/databases/sales/instance.yaml").contains("cluster-lake"), "集群缺省 cluster-lake");
    }

    @Test
    void busyPorts() {
        tester.target("n2").fakeProbe().listeningPorts.addAll(List.of(19000, 19001));
        refused(yaml(2, NODES), "端口 19000（silo）已被其他程序占用");
        refused(yaml(2, NODES), "端口 19001（silo 控制台）已被其他程序占用");
    }

    @Test
    void failedNodeIsRolledBackButKeepsDirectories() throws Exception {
        Files.createDirectories(tester.root().resolve("n1"));
        Files.writeString(tester.root().resolve("n1/SILO_FAIL"), "");
        TestRun run = tester.run(yaml(2, NODES));
        assertEquals(3, run.exitCode(), run::toString);
        assertTrue(run.output().contains("not ready") && run.output().contains("journalctl -u slackerdb-silo"), run.output());
        assertFalse(run.exists("n1/sdb/silo"));
        assertTrue(run.nodeSucceeded("n2"));
        assertTrue(run.exists("n1/d1"), "silo 的目录不删除");
    }

    @Test
    void settingsAreValidated() throws Exception {
        refused(yaml(2, NODES).replace("accessKey: admin", "accessKey: ab"), "至少 3 个字符");
        refused(yaml(2, NODES).replace("secretKey: ${env:SK}", "secretKey: short"), "至少 8 个字符");
        refused(yaml(2, NODES).replace("consolePort: 19001", "consolePort: 19000"), "不能相同");
        refused(yaml(2, NODES).replace("port: 18080", "port: 19001"), "已经用于 silo");
        refused(yaml(2, NODES).replace("type: silo", "type: silo\n    path: s3://Bad_Bucket/"), "Bad_Bucket");
        refused(yaml(2, NODES.replace("n2/x]", "n2/x y]")), "不能用于 silo");
        refused(yaml(2, NODES.replace("address: 10.0.0.2", "address: n1")), "地址相同");
        refused(yaml(2, null), "n1, n2");
        StringBuilder many = new StringBuilder("- host: n1\n  dirs: [");
        for (int i = 0; i < 17; i++) {
            many.append(i == 0 ? "" : ", ").append("/d").append(i);
        }
        refused(yaml(2, many + "]\n"), "17 个目录");
        tester.nodePlatform("n2", "windows-x64");
        String metadata = "  metadata:\n    type: postgres\n    url: postgres:dbname=lake host=pg.local?user=slacker\nconsole:";
        refused(yaml(2, NODES).replace("console:", metadata), "同一平台");
        refused(yaml(2, "- host: n2\n  dirs: [${root}/n2/x]\n").replace("console:", metadata), "没有 windows-x64 平台的 silo");
    }

    @Test
    void usedDirectoryIsRefused() throws Exception {
        Files.createDirectories(tester.root().resolve("n1/d1/lost+found"));
        Files.createDirectories(tester.root().resolve("n1/d2"));
        Files.writeString(tester.root().resolve("n1/d2/mine.txt"), "x");
        refused(yaml(2, NODES), "/n1/d2 不是空的");
    }

    @Test
    void packageWithoutSilo() throws Exception {
        tester = tester(false);
        refused(yaml(2, NODES), "安装包里没有 silo");
        // 使用已有的 S3 不受影响
        assertEquals(List.of(), tester.validate(yaml(2, null).replace("type: silo", "type: s3\n    path: s3://lake/\n    endpoint: http://s3.local:9000")));
    }

    @Test
    void sample() throws Exception {
        tester.env("S3_ACCESS_KEY", "admin").env("S3_SECRET_KEY", "silo-secret-9");
        String yaml = Files.readString(Path.of("samples/install-cluster-silo.yaml")).replace("/opt/slackerdb", "${root}/sdb")
                .replace("~/.ssh/id_ed25519", "");
        assertEquals(List.of(), tester.validate(yaml));
    }

    @Test
    void englishMessages() {
        tester.language(Language.EN);
        ok(yaml(2, NODES));
        refused(yaml(2, NODES.replace("/n1/d2", "/n1/d3")), "already deployed");
        assertEquals(List.of(), tester.missingMessages());
        tester.language(Language.ZH);
    }

    /** 用真正的 JDK 执行节点上的 SiloSetup.java：等集群可用、建存储桶、已有的存储桶、口令不对。 */
    @Test
    void siloSetupProgram() throws Exception {
        var health = new java.util.concurrent.atomic.AtomicInteger(503);
        List<String> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            requests.add(x.getRequestMethod() + " " + path + " " + x.getRequestHeaders().getFirst("Authorization"));
            int code = path.startsWith("/minio/health/") ? health.getAndSet(200) : path.equals("/new") ? 200 : path.equals("/old") ? 409 : 403;
            byte[] body = (code == 409 ? "<Code>BucketAlreadyOwnedByYou</Code>" : code == 403 ? "SignatureDoesNotMatch" : "").getBytes();
            x.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals("SILO_OK", siloSetup(url, "new,old"));
            assertTrue(requests.stream().filter(r -> r.startsWith("GET /minio/health/cluster")).count() == 2, requests.toString());
            assertTrue(requests.stream().anyMatch(r -> r.startsWith("PUT /new AWS4-HMAC-SHA256 Credential=admin/")), requests.toString());
            String denied = siloSetup(url, "denied");
            assertTrue(denied.contains("SILO_FAILED bucket denied: HTTP 403 SignatureDoesNotMatch"), denied);
        } finally {
            server.stop(0);
        }
    }

    private static String siloSetup(String url, String buckets) throws Exception {
        ProcessBuilder b = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                Path.of("src/main/resources/probe/SiloSetup.java").toString(), url, "20", buckets).redirectErrorStream(true);
        b.environment().put("SILO_USER", "admin");
        b.environment().put("SILO_PASSWORD", "silo-secret-9");
        Process p = b.start();
        return new String(p.getInputStream().readAllBytes()).strip();
    }

    @Test
    void layoutRules() {
        assertEquals(List.of("/a", "/b"), silo("/a,/b/").volumes(), "一个节点直接列目录");
        assertEquals(List.of("http://h0:9000/D:/a", "http://h1:9000/D:/a"), silo("D:\\a", "D:/a").volumes());
        assertEquals(List.of(), silo("/a", "/a", "/a").criticalNodes());
        assertEquals(List.of("h0", "h1"), silo("/a", "/a").criticalNodes());
        assertEquals(List.of("h0"), silo("/a,/b,/c", "/a", "/a", "/a").criticalNodes().stream().limit(1).toList());
        assertEquals(List.of(), silo("/a,/b,/c,/d", "/a,/b,/c,/d", "/a,/b,/c,/d", "/a,/b,/c,/d").criticalNodes());
        assertTrue(silo("/a").validDirCount());
        SiloSettings s = silo("/a", "/a");
        assertEquals("http://h1:9000", s.endpoint("h1"));
        assertEquals(s.endpoint("other"), s.endpoint("other"));
    }

    private static SiloSettings silo(String... dirsOfNodes) {
        List<NodeDirs> nodes = new ArrayList<>();
        for (String d : dirsOfNodes) {
            nodes.add(new NodeDirs("h" + nodes.size(), null, List.of(d.split(","))));
        }
        return new SiloSettings(nodes, 9000, 9001);
    }
}
