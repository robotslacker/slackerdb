package org.slackerdb.installer.fulldemo;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.testing.InstallerTester;
import org.slackerdb.installer.testing.TestPayloads;
import org.slackerdb.installer.testing.TestRun;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用全部默认页面跑终端安装：页面校验、回调、动作、回滚、数据红线、集群、无 root。 */
class FullDemoTest {

    static final String LOCAL = """
            license:
              accepted: true
            install:
              mode: local
              dir: ${root}/demo
              type: typical
            data:
              dir: ${root}/data
            admin:
              password: secret123
            demo:
              port: 7000
            """;

    @TempDir
    Path tmp;
    InstallerTester t;

    @BeforeEach
    void setUp() throws Exception {
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .common("tools/demo-cli", "#!/bin/sh\n")
                .platform("linux-x64", "bin/demo", "#!/bin/sh\necho demo\n")
                .build();
        t = InstallerTester.of(FullDemoInstaller.class, Files.createDirectories(tmp.resolve("root"))).packageHome(home);
    }

    @AfterEach
    void resetLanguage() {
        t.language(Language.ZH).sample();
    }

    @Test
    void englishRun() {
        TestRun run = t.language(Language.EN).run(LOCAL);
        assertEquals(0, run.exitCode(), run::toString);
        String out = run.output();
        assertTrue(out.contains("== Pre-installation checks"), out);
        assertTrue(out.contains("Free disk space"), out);
        assertTrue(out.contains("Copy program files … done"), out);
        assertFalse(out.contains("??"), out);
        assertFalse(out.contains("安装前检查"), out);
    }

    @Test
    void englishValidationSampleAndProductMessages() {
        t.language(Language.EN);
        String all = String.join("\n", t.validate("install:\n  dir: ${root}/demo\n"));
        assertTrue(all.contains("Please fill in Password"), all);
        assertTrue(t.run(LOCAL.replace("port: 7000", "port: 22")).output().contains("The SSH port cannot be used"));
        String sample = t.sample();
        assertTrue(sample.contains("installation response file"), sample);
        assertTrue(sample.contains("port: 7000   # Service port (required). The port clients connect to"), sample);
    }

    @Test
    void messagesAreComplete() {
        t.run(LOCAL);
        t.language(Language.EN).run(LOCAL);
        assertEquals(List.of(), t.missingMessages());
    }

    @Test
    void installsLocally() {
        TestRun run = t.run(LOCAL);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("demo/bin/demo"));
        assertTrue(run.exists("demo/docs/readme.txt"));
        assertFalse(run.exists("demo/tools"), "典型安装不含 tools 组件");
        String conf = run.read("demo/conf/demo.conf");
        assertTrue(conf.contains("port=7000"), conf);
        assertTrue(conf.contains("admin_user=admin"), conf);
        assertTrue(conf.replace('\\', '/').contains("data_dir=" + t.root().resolve("data").toString().replace('\\', '/')), conf);
        assertTrue(run.exists("data/catalog"));
        assertTrue(run.read("demo/.installed").contains("version: 1.0.0"));
        assertTrue(run.privilegedCommands("local").stream().anyMatch(c -> c.contains("systemctl restart demo-server")),
                () -> String.join("\n", run.privilegedCommands("local")));
        assertTrue(run.read("demo/service/demo-server.service").contains("--port 7000"));
        assertTrue(run.output().contains("以 root 运行"), "checkUid 的警告应打印出来");
        assertTrue(run.output().contains("安装完成，服务端口 7000。"), run.output());
    }

    @Test
    void secretIsRedactedInLogs() throws Exception {
        TestRun run = t.run(LOCAL);
        assertEquals(0, run.exitCode(), run::toString);
        try (var files = Files.walk(t.root().resolve("demo/.install"))) {
            for (Path p : files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".log")).toList()) {
                assertFalse(Files.readString(p).contains("secret123"), p.toString());
            }
        }
        assertFalse(run.output().contains("secret123"));
    }

    @Test
    void repeatInstallAsksBeforeOverwriting() {
        assertEquals(0, t.run(LOCAL).exitCode());
        t.answerYes(false);
        TestRun no = t.run(LOCAL);
        assertEquals(1, no.exitCode(), no::toString);
        assertTrue(no.output().contains("已安装过"), no.output());
        t.answerYes(true);
        assertEquals(0, t.run(LOCAL).exitCode());
    }

    @Test
    void missingValuesAreAllListed() {
        List<String> problems = t.validate("""
                install:
                  dir: ${root}/demo
                """);
        String all = String.join("\n", problems);
        assertTrue(all.contains("license.accepted"), all);
        assertTrue(all.contains("admin.password"), all);
        assertFalse(all.contains("demo.port"), "有默认值的字段不算缺");
    }

    @Test
    void unknownKeyIsRejected() {
        TestRun run = t.run(LOCAL + "  prot: 1\n");
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("demo.prot"), run.output());
    }

    @Test
    void businessRuleFromValidate() {
        TestRun run = t.run(LOCAL.replace("port: 7000", "port: 22"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("不能使用 SSH 端口"), run.output());
    }

    @Test
    void conditionalFieldOnlyRequiredWhenVisible() {
        assertTrue(t.validate(LOCAL).isEmpty());
        List<String> p = t.validate(LOCAL + "  tls: true\n");
        assertTrue(String.join("\n", p).contains("demo.certFile"), p.toString());
    }

    @Test
    void failureRollsBackButKeepsData() throws Exception {
        Files.createDirectories(t.root().resolve("data"));
        Files.writeString(t.root().resolve("data/keep.db"), "x");
        TestRun run = t.runFailingAt(LOCAL, "DemoService");
        assertEquals(2, run.exitCode(), run::toString);
        assertFalse(run.exists("demo"), "本次新建的安装目录应被删除");
        assertTrue(run.exists("data/keep.db"), "已有数据不能删除");
        assertTrue(run.exists("data/catalog"), "数据目录里写的东西也不能删");
    }

    @Test
    void withoutRootWritesScript() {
        t.root(false);
        TestRun run = t.run(LOCAL);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.rootScript("local").stream().anyMatch(c -> c.contains("systemctl")), run.output());
        assertTrue(run.rootScriptPath("local").endsWith(".sh"));
        assertTrue(run.output().contains("注册服务的命令会写入脚本"), "服务选项页的提示");
    }

    @Test
    void platformWithoutServiceManagerIsBlockedBeforeAnyChange() throws Exception {
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg2")))
                .common("lib/demo.jar", "jar").platform("macos-aarch64").build();
        t.packageHome(home).platform("macos-aarch64");
        TestRun run = t.run(LOCAL);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.checkFailed("service.manager"), run.output());
        assertFalse(run.exists("demo"));
        assertEquals(0, t.run(LOCAL + "service:\n  register: false\n").exitCode(), "不注册服务时不需要服务托管");
    }

    @Test
    void serviceNotRegisteredWhenUserSaysNo() {
        TestRun run = t.run(LOCAL + "service:\n  register: false\n");
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.privilegedCommands("local").stream().noneMatch(c -> c.contains("systemctl")));
    }

    @Test
    void busyPortBlocksBeforeAnyChange() {
        t.target("local").fakeProbe().listeningPorts.add(7000);
        TestRun run = t.run(LOCAL);
        assertEquals(1, run.exitCode());
        assertTrue(run.checkFailed("port.free"));
        assertFalse(run.exists("demo"));
    }

    @Test
    void warnCheckCanBeIgnored() {
        t.target("local").fakeProbe().totalMemory = 1L << 30;
        TestRun warned = t.dryRun(LOCAL);
        assertEquals(0, warned.exitCode(), warned::toString);
        assertTrue(warned.checkFailed("mem.total"));
        TestRun ignored = t.dryRun(LOCAL + "checks:\n  override:\n    mem.total: ignore\n");
        assertEquals(0, ignored.exitCode(), ignored::toString);
    }

    @Test
    void customTypeUsesComponentsPage() {
        TestRun run = t.run(LOCAL.replace("type: typical", "type: custom\n  components: [tools]"));
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("demo/tools/demo-cli"));
        assertTrue(run.exists("demo/bin/demo"), "tools 依赖 server，server 自动选中");
        assertFalse(run.exists("demo/docs"));
    }

    @Test
    void minimalTypeSkipsDocs() {
        TestRun run = t.run(LOCAL.replace("type: typical", "type: minimal"));
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.exists("demo/docs"));
    }

    static final String CLUSTER = LOCAL.replace("mode: local", """
            mode: cluster
              nodes: [n1, n2]
              ssh:
                user: deploy""");

    @Test
    void clusterInstall() {
        TestRun run = t.run(CLUSTER);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.nodeSucceeded("n1"));
        assertTrue(run.nodeSucceeded("n2"));
    }

    static final String STANDALONE_NODES = CLUSTER.replace("mode: cluster", "mode: standalone");

    @Test
    void standaloneOnOtherNodes() {
        TestRun run = t.run(STANDALONE_NODES);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.nodeSucceeded("n1") && run.nodeSucceeded("n2"), run.output());
    }

    @Test
    void standaloneOnThisMachineAndAnotherNode() {
        TestRun run = t.run(STANDALONE_NODES.replace("[n1, n2]", "[local, n1]"));
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.nodeSucceeded("local") && run.nodeSucceeded("n1"), run.output());
        TestRun un = t.uninstall(STANDALONE_NODES.replace("[n1, n2]", "[local, n1]"), false, false);
        assertEquals(0, un.exitCode(), un::toString);
        assertFalse(un.exists("demo"), un.output());
    }

    /** 每个节点有自己的登录和程序目录。 */
    static final String OWN_SETTINGS = LOCAL.replace("mode: local", """
            mode: standalone
              nodes:
                - host: n1
                  os: linux
                  port: 2201
                  user: alice
                  password: ${env:N1_PW}
                  dir: ${root}/one
                - host: n2
                  user: bob
                  keyFile: ~/.ssh/bob
                  keyPassphrase: plain-pass-77
                  dir: ${root}/two
                - n3""");

    @Test
    void everyNodeHasItsOwnLoginAndDirectory() {
        t.env("N1_PW", "pw-of-n1-55");
        TestRun run = t.run(OWN_SETTINGS);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("one/bin/demo") && run.exists("two/bin/demo") && run.exists("demo/bin/demo"), run.output());
        assertTrue(run.read("one/service/demo-server.service").contains("/one/")
                && run.read("two/service/demo-server.service").contains("/two/"), "服务按各自的目录生成");
        assertFalse(run.output().contains("pw-of-n1-55") || run.output().contains("plain-pass-77"), run.output());

        var n1 = t.login("n1");
        assertEquals("alice/2201/pw-of-n1-55", n1.getUser() + "/" + n1.getPort() + "/" + n1.getPassword());
        var n2 = t.login("n2");
        assertEquals("bob/22/~/.ssh/bob/plain-pass-77",
                n2.getUser() + "/" + n2.getPort() + "/" + n2.getPrivateKey() + "/" + n2.getPassphrase());
        assertEquals(System.getProperty("user.name"), t.login("n3").getUser());

        TestRun un = t.uninstall(OWN_SETTINGS, false, false);
        assertEquals(0, un.exitCode(), un::toString);
        assertFalse(un.exists("one") || un.exists("two") || un.exists("demo"), un.output());
    }

    @Test
    void savedNodesKeepSettingsButNoPlainSecrets() {
        String saved = t.saved(OWN_SETTINGS);
        assertTrue(saved.contains("password: ${env:N1_PW}") || saved.contains("password: \"${env:N1_PW}\""), saved);
        assertTrue(saved.contains("- n3\n") && saved.contains("user: bob") && saved.contains("port: 2201"), saved);
        assertFalse(saved.contains("plain-pass-77"), saved);
        assertTrue(t.validate(saved).stream().noneMatch(p -> p.contains("host")), saved);
    }

    @Test
    void wrongNodeSettingsAreReported() {
        t.env("N1_PW", "x1234");
        TestRun os = t.run(OWN_SETTINGS.replace("os: linux", "os: windows"));
        assertEquals(1, os.exitCode(), os::toString);
        assertTrue(os.output().contains("操作系统是 Windows，连接后识别为 linux-x64"), os.output());
        TestRun key = t.run(OWN_SETTINGS.replace("port: 2201", "prot: 2201"));
        assertTrue(key.exitCode() == 1 && key.output().contains("prot"), key.output());
        TestRun port = t.run(OWN_SETTINGS.replace("port: 2201", "port: abc"));
        assertTrue(port.exitCode() == 1 && port.output().contains("abc"), port.output());
        TestRun dir = t.run(OWN_SETTINGS.replace("dir: ${root}/two", "dir: relative/two"));
        assertTrue(dir.exitCode() == 1 && dir.output().contains("relative/two"), dir.output());
        assertFalse(dir.exists("one"));
    }

    @Test
    void missingEnvironmentVariableOfNodeIsReported() {
        TestRun run = t.run(OWN_SETTINGS);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("N1_PW"), run.output());
    }

    @Test
    void clusterNeedsNodes() {
        TestRun run = t.run(LOCAL.replace("mode: local", "mode: cluster"));
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("install.nodes"), run.output());
    }

    @Test
    void unreachableNodeIsReportedByNodesPage() {
        t.unreachable("n2");
        TestRun run = t.run(CLUSTER);
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("n2"), run.output());
        assertFalse(run.exists("demo"));
    }

    @Test
    void mixedPlatformClusterIsRejectedByDefault() {
        t.nodePlatform("n2", "linux-aarch64");
        TestRun run = t.run(CLUSTER);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("linux-aarch64"), run.output());
        assertFalse(run.exists("demo"));
    }

    @Test
    void mixedPlatformClusterWhenProductAllowsIt() throws Exception {
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg-mixed")))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .common("tools/demo-cli", "#!/bin/sh\n")
                .platform("linux-x64", "bin/demo", "#!/bin/sh\necho x64\n")
                .platform("linux-aarch64", "bin/demo", "#!/bin/sh\necho aarch64\n")
                .build();
        InstallerTester mixed = InstallerTester.of(MixedPlatformDemoInstaller.class,
                        Files.createDirectories(tmp.resolve("root-mixed")))
                .packageHome(home)
                .nodePlatform("n2", "linux-aarch64");
        // 预演：页面检查和每个节点的平台 / payload 检查都要通过。
        // （InstallerTester 的所有节点共用一个临时目录，真正执行时第二个节点会看到第一个节点的安装标记，
        //  所以这里不做真实安装；真实集群里每个节点是各自的机器。）
        TestRun run = mixed.dryRun(CLUSTER);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.output().contains("linux-aarch64"), run.output());
        assertFalse(run.exists("demo"));
    }

    @Test
    void secretFromEnvironment() {
        t.env("DEMO_PW", "fromenv99");
        TestRun run = t.run(LOCAL.replace("password: secret123", "password: ${env:DEMO_PW}"));
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.read("demo/conf/demo.conf").contains("admin_password=fromenv99"));
    }

    @Test
    void savedResponseFileOmitsPlainSecret() {
        String saved = t.saved(LOCAL);
        assertFalse(saved.contains("secret123"), saved);
        assertTrue(saved.contains("敏感值未保存"), saved);
        assertTrue(saved.contains("port: 7000"), saved);
        assertFalse(saved.contains("passwordConfirm"), "确认密码不保存");
        assertTrue(saved.contains("mode: standalone"), "旧写法 local 保存为 standalone\n" + saved);
        assertFalse(saved.contains("ssh"), "只有本机时不写 SSH 登录\n" + saved);
    }

    @Test
    void sampleListsEveryField() {
        String s = t.sample();
        assertTrue(s.contains("accepted: false"), s);
        assertTrue(s.contains("port: 7000"), s);
        assertTrue(s.contains("password:"), s);
        assertTrue(s.contains("（必填）"), s);
    }

    @Test
    void pageHooksCanBeUnitTested() {
        FullDemoInstaller.DemoTargetPage page = t.page(FullDemoInstaller.DemoTargetPage.class, LOCAL);
        Result bad = page.checkAccess(t.host("local"), t.root().resolve("a b").toString());
        assertTrue(bad.isError());
        assertEquals("路径不能包含空格", bad.message());
        assertTrue(page.checkUid(t.host("local")).isWarn());
        t.root(false);
        assertTrue(t.page(FullDemoInstaller.DemoTargetPage.class, LOCAL).checkUid(t.host("local")).isOk());
    }

    @Test
    void installDirOfAnotherProductIsRefused() throws Exception {
        Path dir = Files.createDirectories(t.root().resolve("demo"));
        Files.writeString(dir.resolve(".installed"), """
                product: other-product
                version: 9.9.9
                platform: linux-x64
                """);
        TestRun run = t.run(LOCAL);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("其他产品"), run.output());
        assertFalse(run.exists("demo/conf/demo.conf"), "拒绝后不能写入任何文件");
    }

    @Test
    void corruptedMarkerIsNotTreatedAsOwnInstallation() throws Exception {
        Path dir = Files.createDirectories(t.root().resolve("demo"));
        Files.writeString(dir.resolve(".installed"), "product: [unclosed\n");
        TestRun run = t.run(LOCAL);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("不是本程序的安装目录"), run.output());
    }

    @Test
    void emptyMarkerIsNotTreatedAsOwnInstallation() throws Exception {
        Path dir = Files.createDirectories(t.root().resolve("demo"));
        Files.writeString(dir.resolve(".installed"), "");
        TestRun run = t.run(LOCAL);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("不是本程序的安装目录"), run.output());
    }

    @Test
    void overwrittenConfigIsRestoredOnRollback() throws Exception {
        Path dir = Files.createDirectories(t.root().resolve("demo"));
        Files.writeString(dir.resolve(".installed"), """
                product: demo
                version: 0.1
                platform: linux-x64
                """);
        Path conf = Files.createDirectories(dir.resolve("conf")).resolve("demo.conf");
        String old = "# old config\nport=1\n";
        Files.writeString(conf, old);

        TestRun run = t.runFailingAt(LOCAL, "InitDataAction");
        assertEquals(2, run.exitCode(), run::toString);
        assertEquals(old, run.read("demo/conf/demo.conf"), "覆盖已有配置后失败，必须恢复原内容");
    }

    @Test
    void installDirInsideDataDirIsCaseInsensitiveOnWindows() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                org.slackerdb.installer.internal.target.Platform.local().isWindows());
        String base = t.root().toAbsolutePath().toString().replace('\\', '/');
        TestRun run = t.run(LOCAL
                .replace("dir: ${root}/demo", "dir: " + base + "/DATA/demo")
                .replace("dir: ${root}/data", "dir: " + base + "/data"));
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("不能放在数据目录"), run.output());
    }

    @Test
    void installDirInsideDataDirIsRefused() {
        TestRun run = t.run(LOCAL.replace("dir: ${root}/demo", "dir: ${root}/data/demo"));
        assertEquals(1, run.exitCode());
        assertTrue(run.output().contains("不能放在数据目录"), run.output());
    }

    @Test
    void windowsControlNodeCanChooseCluster() {
        t.platform("windows-x64");
        List<String> p = t.validate(CLUSTER);
        assertTrue(p.stream().noneMatch(x -> x.contains("部署方式") || x.contains("install.mode")), p.toString());
    }

    // ------------------------------------------------------------------ Windows 节点

    private InstallerTester windowsCluster(String name) throws Exception {
        Path home = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg-" + name)))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .common("tools/demo-cli", "#!/bin/sh\n")
                .platform("windows-x64", "bin/demo.bat", "@echo demo\r\n")
                .build();
        return InstallerTester.of(FullDemoInstaller.class, Files.createDirectories(tmp.resolve("root-" + name)))
                .packageHome(home)
                .platform("linux-x64")
                .nodePlatform("n1", "windows-x64")
                .nodePlatform("n2", "windows-x64");
    }

    @Test
    void linuxControlNodeInstallsWindowsCluster() throws Exception {
        InstallerTester w = windowsCluster("win");
        // 预演：节点页（版本、tar.exe、同平台）、每个节点的平台 / payload 检查都要通过
        TestRun run = w.dryRun(CLUSTER);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.output().contains("windows-x64"), run.output());
    }

    @Test
    void windowsNodeOlderThan10IsRejected() throws Exception {
        InstallerTester w = windowsCluster("old");
        w.target("n2").osVersion("6.3.9600");
        TestRun run = w.dryRun(CLUSTER);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("n2") && run.output().contains("Windows 10"), run.output());
    }

    @Test
    void windowsNodeWithoutTarIsRejected() throws Exception {
        InstallerTester w = windowsCluster("notar");
        w.target("n1").fakeProbe().missingCommands.add("tar.exe");
        TestRun run = w.dryRun(CLUSTER);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("tar.exe"), run.output());
    }

    @Test
    void linuxAndWindowsNodesNeedProductConsent() throws Exception {
        InstallerTester w = windowsCluster("mixed").nodePlatform("n1", "linux-x64");
        TestRun run = w.dryRun(CLUSTER);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("windows-x64"), run.output());
    }

    @Test
    void sshPasswordIsNeverSavedInPlainText() {
        String yaml = CLUSTER.replace("user: deploy", "user: deploy\n    password: s3cret-pw\n    keyPassphrase: k3y-pw");
        String saved = t.saved(yaml);
        assertFalse(saved.contains("s3cret-pw"), saved);
        assertFalse(saved.contains("k3y-pw"), saved);
        t.env("NODE_PW", "fromenv");
        TestRun run = t.run(yaml.replace("s3cret-pw", "${env:NODE_PW}"));
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.output().contains("fromenv"), run.output());
    }

    // ------------------------------------------------------------------ 文件分发

    private InstallerTester distributeTester(String name) throws Exception {
        Path pkg = Files.createDirectories(tmp.resolve("pkg-" + name));
        Path home = TestPayloads.builder(pkg)
                .common("lib/demo.jar", "jar")
                .platform("linux-x64", "bin/demo", "#!/bin/sh\n")
                .build();
        Files.createDirectories(home.resolve("extra/drivers"));
        Files.writeString(home.resolve("extra/drivers/a.jar"), "A");
        Files.writeString(home.resolve("extra/readme.txt"), "R");
        Files.writeString(home.resolve("extra-note.txt"), "note");
        return InstallerTester.of(DistributeDemoInstaller.class, Files.createDirectories(tmp.resolve("root-" + name)))
                .packageHome(home);
    }

    @Test
    void distributeFilesAndDirectories() throws Exception {
        InstallerTester d = distributeTester("dist");
        TestRun run = d.run(LOCAL);
        assertEquals(0, run.exitCode(), run::toString);
        assertEquals("A", run.read("demo/plugins/drivers/a.jar"));
        assertEquals("R", run.read("demo/plugins/readme.txt"));
        assertEquals("note", run.read("demo/conf/note-local.txt"));
    }

    @Test
    void distributedFilesAreRolledBack() throws Exception {
        InstallerTester d = distributeTester("distrb");
        TestRun run = d.runFailingAt(LOCAL, "DemoConfig");
        assertTrue(run.exitCode() != 0, run::toString);
        assertFalse(run.exists("demo/plugins"), run.output());
        assertFalse(run.exists("demo/conf/note-local.txt"), run.output());
    }

    // ------------------------------------------------------------------ 卸载

    private int uninstall(String... extra) {
        List<String> args = new java.util.ArrayList<>(List.of("--uninstall", "--install-dir",
                t.root().resolve("demo").toString(), "--lang", "zh"));
        args.addAll(List.of(extra));
        return org.slackerdb.installer.InstallerApp.run(FullDemoInstaller.class, args.toArray(String[]::new));
    }

    private static final String NO_SERVICE = LOCAL + "service:\n  register: false\n";

    @Test
    void uninstallKeepsDataByDefault() throws Exception {
        assertEquals(0, t.run(NO_SERVICE).exitCode());
        Files.writeString(t.root().resolve("data/keep.db"), "x");
        assertEquals(0, uninstall("--yes"));
        assertFalse(Files.exists(t.root().resolve("demo/bin")), "程序文件应删除");
        assertFalse(Files.exists(t.root().resolve("demo/.installed")));
        assertTrue(Files.exists(t.root().resolve("data/keep.db")), "数据默认保留");
    }

    /** 程序目录由 root 预先建好、上级目录不可写：删光内容，留下空目录，算成功；之后还能再装。 */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void uninstallKeepsAnEmptyDirectoryItMayNotRemove() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
        assertEquals(0, t.run(NO_SERVICE).exitCode());
        java.io.File parent = t.root().toFile();
        assertTrue(parent.setWritable(false));
        try {
            assertEquals(0, uninstall("--yes"));
            assertEquals(0, t.root().resolve("demo").toFile().list().length);
        } finally {
            parent.setWritable(true);
        }
        assertEquals(0, t.run(NO_SERVICE).exitCode());
    }

    @Test
    void uninstallRemovesDataOnlyWhenAsked() throws Exception {
        assertEquals(0, t.run(NO_SERVICE).exitCode());
        Files.writeString(t.root().resolve("data/keep.db"), "x");
        assertEquals(0, uninstall("--yes", "--remove-data"));
        assertFalse(Files.exists(t.root().resolve("demo")));
        assertFalse(Files.exists(t.root().resolve("data")));
    }

    @Test
    void uninstallWithoutYesOnlyPrintsPlan() {
        assertEquals(0, t.run(NO_SERVICE).exitCode());
        java.io.PrintStream console = System.out;
        java.io.ByteArrayOutputStream shown = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(shown, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            assertEquals(1, uninstall());
        } finally {
            System.setOut(console);
        }
        assertTrue(shown.toString(java.nio.charset.StandardCharsets.UTF_8).contains("删除程序目录"), shown::toString);
        assertTrue(Files.exists(t.root().resolve("demo/.installed")));
        assertEquals(0, uninstall("--dry-run"));
        assertTrue(Files.exists(t.root().resolve("demo/.installed")));
    }

    @Test
    void uninstallRefusesForeignDirectory() throws Exception {
        Files.createDirectories(t.root().resolve("demo"));
        Files.writeString(t.root().resolve("demo/mine.txt"), "x");
        assertEquals(2, uninstall("--yes"));
        assertTrue(Files.exists(t.root().resolve("demo/mine.txt")));
    }

    // ------------------------------------------------------------------ 集群卸载

    @Test
    void clusterUninstallRunsOnEveryNode() throws Exception {
        assertEquals(0, t.run(CLUSTER).exitCode());
        Files.writeString(t.root().resolve("data/keep.db"), "x");
        TestRun run = t.uninstall(CLUSTER, false, false);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.output().contains("n1") && run.output().contains("n2"), run.output());
        // 测试里的节点共用本机文件系统：n1 注销服务并删除目录，n2 看到目录已不在而跳过
        assertTrue(t.target("n1").privilegedCommands().stream().anyMatch(c -> c.contains("demo-server")),
                t.target("n1").privilegedCommands().toString());
        assertFalse(run.exists("demo"), run.output());
        assertTrue(run.exists("data/keep.db"), "数据默认保留");
        // 重复执行：目录都已不在，照样成功
        assertEquals(0, t.uninstall(CLUSTER, false, false).exitCode());
    }

    @Test
    void clusterUninstallRemovesDataOnlyWhenAsked() throws Exception {
        assertEquals(0, t.run(CLUSTER).exitCode());
        TestRun run = t.uninstall(CLUSTER, true, false);
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.exists("demo"));
        assertFalse(run.exists("data"));
    }

    @Test
    void clusterUninstallDryRunChangesNothing() {
        assertEquals(0, t.run(CLUSTER).exitCode());
        TestRun run = t.uninstall(CLUSTER, false, true);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.exists("demo/.installed"));
    }

    @Test
    void clusterUninstallStopsWhenANodeIsUnreachable() {
        assertEquals(0, t.run(CLUSTER).exitCode());
        t.unreachable("n2");
        TestRun run = t.uninstall(CLUSTER, false, false);
        assertEquals(1, run.exitCode(), run::toString);
        assertTrue(run.output().contains("n2"), run.output());
        assertTrue(run.exists("demo/.installed"), "有节点连不上时任何节点都不改动");
    }

    @Test
    void clusterUninstallHidesSshPassword() {
        String yaml = CLUSTER.replace("user: deploy", "user: deploy\n    password: ${env:NODE_PW}");
        t.env("NODE_PW", "pw-in-env-77");
        assertEquals(0, t.run(yaml).exitCode());
        TestRun run = t.uninstall(yaml, false, false);
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.output().contains("pw-in-env-77"), run.output());
    }

    // Web 向导的卸载页（UninstallForm + PageFlow.startUninstall，界面只是把它们接到表单上）

    @Test
    void wizardUninstallUsesTheLoadedResponseFile() {
        assertEquals(0, t.run(CLUSTER).exitCode());
        TestRun dry = t.uninstallFromWizard(CLUSTER, null, true);
        assertEquals(0, dry.exitCode(), dry::toString);
        assertTrue(dry.report().dryRun());
        assertTrue(dry.exists("demo/.installed"), "预演不改动");
        TestRun run = t.uninstallFromWizard(CLUSTER, null, false);
        assertEquals(0, run.exitCode(), run::toString);
        assertTrue(run.nodeSucceeded("n1") && run.nodeSucceeded("n2"), run.output());
        assertFalse(run.exists("demo"), run.output());
        assertTrue(run.exists("data"), "数据默认保留");
    }

    @Test
    void wizardUninstallFormCanBeFilledByHand() {
        assertEquals(0, t.run(LOCAL).exitCode());
        String dir = t.root().resolve("demo").toString();
        TestRun run = t.uninstallFromWizard(null, f -> f.cluster(false).dir(dir).removeData(true), false);
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.exists("demo"));
        assertFalse(run.exists("data"));
    }

    @Test
    void wizardUninstallReportsMissingValues() {
        TestRun noDir = t.uninstallFromWizard(null, f -> f.dir(""), false);
        assertEquals(1, noDir.exitCode());
        assertTrue(noDir.output().contains("安装目录"), noDir.output());
        TestRun noNodes = t.uninstallFromWizard(CLUSTER, f -> f.nodes(List.of()), false);
        assertEquals(1, noNodes.exitCode());
        assertTrue(noNodes.output().contains("install.nodes"), noNodes.output());
    }

    @Test
    void wizardUninstallKeepsEnvReferencesUntilRun() {
        String yaml = CLUSTER.replace("user: deploy", "user: deploy\n    password: ${env:NODE_PW}");
        t.env("NODE_PW", "pw-in-env-88");
        assertEquals(0, t.run(yaml).exitCode());
        String[] shown = new String[1];
        TestRun run = t.uninstallFromWizard(yaml, f -> shown[0] = f.nodes().getFirst().password(), false);
        assertEquals("${env:NODE_PW}", shown[0], "表单上显示引用，不显示展开后的口令");
        assertEquals(0, run.exitCode(), run::toString);
        assertFalse(run.output().contains("pw-in-env-88"), run.output());
    }

    @Test
    void uninstallRejectsBrokenResponseFile() {
        TestRun run = t.uninstall("install: [", false, false);
        assertEquals(1, run.exitCode(), run::toString);
    }

    @Test
    void uninstallAcceptsResponseFile() {
        org.slackerdb.installer.internal.cli.CliArgs a =
                org.slackerdb.installer.internal.cli.CliArgs.parse("--uninstall", "-f", "x.yaml", "--yes");
        assertTrue(a.errors().isEmpty(), a.errors().toString());
        assertFalse(org.slackerdb.installer.internal.cli.CliArgs.parse("--uninstall", "--yes").errors().isEmpty());
    }

    @Test
    void installRecordsRegisteredServices() {
        assertEquals(0, t.run(LOCAL).exitCode());
        assertTrue(t.read("demo/.install/services").contains("demo-server systemd"), t.read("demo/.install/services"));
    }

    @Test
    void windowsReservedNameAndLongPathAreRejected() {
        t.platform("windows-x64");
        String base = t.root().toAbsolutePath().toString().replace('\\', '/');
        // 放在临时目录下：父目录一定可写，才能真正走到引擎的 WindowsPaths 检查
        TestRun reserved = t.run(LOCAL.replace("dir: ${root}/demo", "dir: " + base + "/CON/demo"));
        assertTrue(reserved.checkFailed("dir.install"), reserved.output());
        TestRun tooLong = t.run(LOCAL.replace("dir: ${root}/demo", "dir: " + base + "/" + "d".repeat(250)));
        assertTrue(tooLong.checkFailed("dir.install"), tooLong.output());
    }
}
