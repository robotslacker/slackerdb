package org.slackerdb.installer.demoapp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.framework.engine.NodeStatus;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.response.FieldError;
import org.slackerdb.installer.framework.response.LoadResult;
import org.slackerdb.installer.framework.target.Privilege;
import org.slackerdb.installer.framework.testing.ActionTester;
import org.slackerdb.installer.framework.testing.TestPayloads;
import org.slackerdb.installer.framework.testing.TestRun;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用真实引擎在临时目录里跑 demo 安装：成功、无权限、故障回滚、数据红线、检查阻断、集群。 */
@DisabledOnOs(OS.WINDOWS)
class DemoInstallTest {

    static final String LOCAL = """
            apiVersion: demo/v1
            action: install
            deployment:
              mode: local
              platform: linux-x64
              installDir: ${root}/demo
              components: [server, docs]
            demo:
              port: 7000
              dataDir: ${root}/data
              adminPassword: secret123
            """;

    @TempDir
    Path tmp;
    ActionTester tester;

    @BeforeEach
    void setUp() throws Exception {
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .common("tools/demo-cli", "#!/bin/sh\n")
                .platform("linux-x64", "bin/demo", "#!/bin/sh\necho demo\n")
                .build();
        tester = ActionTester.of(new DemoInstaller(), Files.createDirectories(tmp.resolve("root")))
                .packageHome(home);
    }

    @Test
    void installsWithRoot() {
        TestRun run = tester.run(LOCAL);
        assertEquals(RunReport.OK, run.exitCode(), run::toString);
        assertTrue(run.exists("demo/bin/demo"));
        assertTrue(run.exists("demo/lib/demo.jar"));
        assertTrue(run.exists("demo/docs/readme.txt"));
        assertFalse(run.exists("demo/tools/demo-cli"), "未选组件的文件应被裁剪");
        assertFalse(run.exists("demo/tools"), "裁剪后变空的目录应被删除");
        assertTrue(run.exists("data"));
        String conf = run.read("demo/conf/demo.conf");
        assertTrue(conf.contains("port=7000"));
        assertTrue(conf.contains("admin_password=secret123"));
        assertTrue(run.read("demo/.installed").contains("version: 1.0.0"));
        assertTrue(run.read("demo/.install/data-paths").contains(tester.root().resolve("data").toString()));
        assertTrue(run.read("demo/service/demo-server.service").contains("Type=simple"));
        assertTrue(run.privilegedCommands("local").stream().anyMatch(c -> c.contains("systemctl restart demo-server")));
        assertTrue(run.node("local").remoteLogPath() != null);
        String log = run.read(tester.root().relativize(Path.of(run.node("local").remoteLogPath())).toString());
        assertFalse(log.contains("secret123"), "日志中的敏感值应打码");
    }

    @Test
    void withoutRootWritesScript() throws Exception {
        tester.privilege(Privilege.USER);
        TestRun run = tester.run(LOCAL);
        assertEquals(RunReport.OK, run.exitCode(), run::toString);
        assertTrue(run.rootScript("local").stream().anyMatch(c -> c.contains("systemctl")));
        String script = run.node("local").privilegedScriptPath();
        assertTrue(script.endsWith(".sh"));
        assertTrue(Files.readString(Path.of(script)).contains("systemctl daemon-reload"));
    }

    @Test
    void repeatInstallIsIdempotent() {
        assertEquals(RunReport.OK, tester.run(LOCAL).exitCode());
        TestRun again = tester.run(LOCAL);
        assertEquals(RunReport.OK, again.exitCode(), again::toString);
    }

    @Test
    void failureRollsBackButKeepsData() throws Exception {
        Files.createDirectories(tester.root().resolve("data"));
        Files.writeString(tester.root().resolve("data/keep.db"), "x");
        TestRun run = tester.runFailingAt(LOCAL, "template.render");
        assertEquals(RunReport.FAILED, run.exitCode());
        assertEquals(NodeStatus.FAILED, run.node("local").status());
        assertFalse(run.exists("demo"), "本次新建的安装目录应被删除");
        assertTrue(run.exists("data/keep.db"), "已有数据不能删除");
    }

    @Test
    void dataDirInsideInstallDirSurvivesRollback() {
        String yaml = LOCAL.replace("dataDir: ${root}/data", "dataDir: ${root}/demo/data");
        TestRun run = tester.runFailingAt(yaml, "service.start");
        assertEquals(RunReport.FAILED, run.exitCode());
        assertTrue(run.exists("demo/data"), "安装目录下的数据目录必须保留");
        assertFalse(run.exists("demo/bin"));
        assertFalse(run.exists("demo/conf"));
    }

    @Test
    void failedServiceRegistrationIsUndone() {
        TestRun run = tester.runFailingAt(LOCAL, "service.start");
        assertEquals(RunReport.FAILED, run.exitCode());
        assertTrue(run.privilegedCommands("local").stream().anyMatch(c -> c.contains("rm -f /etc/systemd/system/demo-server.service")),
                () -> String.join("\n", run.privilegedCommands("local")));
    }

    @Test
    void busyPortBlocksBeforeAnyChange() {
        tester.target("local").fakeProbe().listeningPorts.add(7000);
        TestRun run = tester.run(LOCAL);
        assertEquals(RunReport.NOT_STARTED, run.exitCode());
        assertTrue(run.checkFailed("port.free"));
        assertFalse(run.exists("demo"));
    }

    @Test
    void foreignNonEmptyDirIsRefused() throws Exception {
        Files.createDirectories(tester.root().resolve("demo"));
        Files.writeString(tester.root().resolve("demo/other.txt"), "not ours");
        TestRun run = tester.run(LOCAL);
        assertEquals(RunReport.NOT_STARTED, run.exitCode());
        assertTrue(run.checkFailed("dir.install"));
        assertTrue(run.exists("demo/other.txt"));
    }

    @Test
    void warnCanBeIgnoredButErrorCannot() {
        tester.target("local").fakeProbe().totalMemory = 1L << 30;
        TestRun warned = tester.dryRun(LOCAL);
        assertEquals(RunReport.OK, warned.exitCode(), "WARN 不阻断");
        assertTrue(warned.checkFailed("mem.total"));

        TestRun ignored = tester.dryRun(LOCAL + "checks:\n  override:\n    mem.total: ignore\n");
        assertFalse(ignored.checkFailed("mem.total"));

        TestRun refused = tester.dryRun(LOCAL + "checks:\n  override:\n    port.free: ignore\n");
        assertEquals(RunReport.NOT_STARTED, refused.exitCode());
        assertTrue(refused.report().validation().all().stream().anyMatch(e -> e.path().equals("checks.override.port.free")));
    }

    @Test
    void dryRunChangesNothing() {
        TestRun run = tester.dryRun(LOCAL);
        assertEquals(RunReport.OK, run.exitCode(), run::toString);
        assertFalse(run.exists("demo"));
        assertFalse(run.exists("data"));
    }

    @Test
    void secretFromEnvironment() {
        tester.env("DEMO_PW", "fromenv99");
        TestRun run = tester.run(LOCAL.replace("adminPassword: secret123", "adminPassword: ${env:DEMO_PW}"));
        assertEquals(RunReport.OK, run.exitCode(), run::toString);
        assertTrue(run.read("demo/conf/demo.conf").contains("admin_password=fromenv99"));
    }

    @Test
    void incompleteFileLoadsForWebButNotHeadless() {
        LoadResult r = tester.load(LOCAL.replace("  adminPassword: secret123\n", ""));
        assertTrue(r.canLoadInWeb());
        assertFalse(r.canRunHeadless());
        assertEquals("demo.adminPassword", r.missing().getFirst().path());
        assertEquals(FieldError.Kind.MISSING, r.missing().getFirst().kind());
    }

    static final String CLUSTER = """
            apiVersion: demo/v1
            action: install
            deployment:
              mode: cluster
              platform: linux-x64
              installDir: ${root}/demo
              components: [server]
              ssh:
                user: deploy
              nodes: [n1, n2]
            demo:
              port: 7000
              dataDir: ${root}/data
              adminPassword: secret123
            """;

    @Test
    void unreachableNodeStopsEverything() {
        tester.unreachable("n2");
        TestRun run = tester.run(CLUSTER);
        assertEquals(RunReport.NOT_STARTED, run.exitCode());
        assertEquals(NodeStatus.CONNECT_FAILED, run.node("n2").status());
        assertEquals(NodeStatus.SKIPPED, run.node("n1").status());
        assertFalse(run.exists("demo"));
    }

    @Test
    void partialFailureOnOneNode() {
        TestRun run = tester.runFailingAt(CLUSTER, "n2:service.register");
        assertEquals(RunReport.PARTIAL, run.exitCode(), run::toString);
        assertEquals(NodeStatus.SUCCEEDED, run.node("n1").status());
        assertEquals(NodeStatus.FAILED, run.node("n2").status());
    }

    @Test
    void rolesMustNameKnownNodes() {
        LoadResult r = tester.load(CLUSTER.replace("  nodes: [n1, n2]\n", "  nodes: [n1, n2]\n  roles:\n    n3: [edge]\n"));
        assertTrue(r.format().stream().anyMatch(e -> e.path().equals("deployment.roles.n3")), r.problems().render(""));
    }

    @Test
    void clusterRejectsWindows() {
        LoadResult r = tester.load(CLUSTER.replace("platform: linux-x64", "platform: windows-x64"));
        assertFalse(r.canLoadInWeb());
        assertTrue(r.format().stream().anyMatch(e -> e.path().equals("deployment.platform")));
    }
}
