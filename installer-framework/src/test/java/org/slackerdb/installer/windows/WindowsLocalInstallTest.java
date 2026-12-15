package org.slackerdb.installer.windows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.InstallerApp;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.fulldemo.FullDemoInstaller;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.Launcher;
import org.slackerdb.installer.internal.flow.HeadlessRunner;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.testing.TestPayloads;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Windows 本机安装（不是 TempDirTarget 模拟）：走 {@link org.slackerdb.installer.internal.target.LocalTarget}
 * 和 {@link org.slackerdb.installer.internal.target.WindowsProbe}，验证盘符路径、Windows tar 解压和安装标记。
 *
 * <p>服务注册在本测试里关闭，避免依赖真实的 WinSW 可执行文件；WinSW 的 XML 由
 * {@code BuildingBlocksTest.serviceRendering} 覆盖。</p>
 */
@EnabledOnOs(OS.WINDOWS)
class WindowsLocalInstallTest {

    @TempDir
    Path tmp;

    @Test
    void installsOnRealWindowsTarget() throws Exception {
        I18n.setLanguage(Language.ZH);
        Path pkg = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg")))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .platform("windows-x64", "bin/demo.cmd", "@echo off\r\n")
                .platform("windows-x64", "winsw/WinSW-x64.exe", "stub")
                .build();
        Path root = Files.createDirectories(tmp.resolve("root"));
        Path installDir = root.resolve("demo");
        Path dataDir = root.resolve("data");
        String yaml = """
                license:
                  accepted: true
                install:
                  mode: local
                  dir: %s
                  type: minimal
                data:
                  dir: %s
                admin:
                  password: secret123
                demo:
                  port: %d
                service:
                  register: false
                """.formatted(slash(installDir), slash(dataDir), freePort());

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        InstallerApp app = InstallerApp.create(FullDemoInstaller.class);
        InstallerRuntime runtime = Launcher.runtime(app, pkg)
                .logsDir(root.resolve("logs"))
                .parallelism(1)
                .build();
        int code = new HeadlessRunner(app, runtime, out).runText(yaml, false, true, null);
        String output = buf.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, output);

        assertTrue(Files.exists(installDir.resolve("bin/demo.cmd")), output);
        assertFalse(Files.exists(installDir.resolve("docs")), "minimal 安装不含 docs");
        assertTrue(Files.exists(dataDir.resolve("catalog")));
        String conf = Files.readString(installDir.resolve("conf/demo.conf"), StandardCharsets.UTF_8);
        assertTrue(conf.contains("data_dir=" + slash(dataDir)), conf);
        String marker = Files.readString(installDir.resolve(".installed"), StandardCharsets.UTF_8);
        assertTrue(marker.contains("platform: windows-x64"), marker);
        assertTrue(marker.contains("version: 1.0.0"), marker);
    }

    @Test
    void installsIntoChinesePath() throws Exception {
        I18n.setLanguage(Language.ZH);
        Path pkg = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg2")))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .platform("windows-x64", "bin/demo.cmd", "@echo off\r\n")
                .build();
        Path root = Files.createDirectories(tmp.resolve("root2"));
        Path installDir = root.resolve("安装目录/demo");
        Path dataDir = root.resolve("数据目录");
        String yaml = """
                license:
                  accepted: true
                install:
                  mode: local
                  dir: %s
                  type: minimal
                data:
                  dir: %s
                admin:
                  password: secret123
                demo:
                  port: %d
                service:
                  register: false
                """.formatted(slash(installDir), slash(dataDir), freePort());

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        InstallerApp app = InstallerApp.create(FullDemoInstaller.class);
        InstallerRuntime runtime = Launcher.runtime(app, pkg)
                .logsDir(root.resolve("logs"))
                .parallelism(1)
                .build();
        int code = new HeadlessRunner(app, runtime, out).runText(yaml, false, true, null);
        String output = buf.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, output);

        assertTrue(Files.exists(installDir.resolve("bin/demo.cmd")), output);
        String conf = Files.readString(installDir.resolve("conf/demo.conf"), StandardCharsets.UTF_8);
        assertTrue(conf.contains("data_dir=" + slash(dataDir)), conf);
        assertTrue(Files.readString(installDir.resolve(".installed"), StandardCharsets.UTF_8)
                .contains("platform: windows-x64"));
    }

    @Test
    void rollbackKeepsDataOnRealWindowsTarget() throws Exception {
        I18n.setLanguage(Language.ZH);
        Path pkg = TestPayloads.builder(Files.createDirectories(tmp.resolve("pkg3")))
                .common("lib/demo.jar", "jar")
                .common("docs/readme.txt", "docs")
                .platform("windows-x64", "bin/demo.cmd", "@echo off\r\n")
                .build();
        Path root = Files.createDirectories(tmp.resolve("root3"));
        Path installDir = root.resolve("demo");
        Path dataDir = Files.createDirectories(root.resolve("data"));
        Files.writeString(dataDir.resolve("keep.db"), "x");
        String yaml = """
                license:
                  accepted: true
                install:
                  mode: local
                  dir: %s
                  type: minimal
                data:
                  dir: %s
                admin:
                  password: secret123
                demo:
                  port: %d
                service:
                  register: false
                """.formatted(slash(installDir), slash(dataDir), freePort());

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        InstallerApp app = InstallerApp.create(FullDemoInstaller.class);
        InstallerRuntime runtime = Launcher.runtime(app, pkg)
                .logsDir(root.resolve("logs"))
                .parallelism(1)
                .build();
        int code = new HeadlessRunner(app, runtime, out)
                .runText(yaml, false, true, "InitDataAction");
        String output = buf.toString(StandardCharsets.UTF_8);
        assertEquals(2, code, output);
        assertFalse(Files.exists(installDir), "本次新建的安装目录应被删除");
        assertTrue(Files.exists(dataDir.resolve("keep.db")), "已有数据必须保留");
    }

    private static String slash(Path p) {
        return p.toAbsolutePath().toString().replace('\\', '/');
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
