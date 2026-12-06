package org.slackerdb.installer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.internal.cli.CliArgs;
import org.slackerdb.installer.internal.component.ComponentManifest;
import org.slackerdb.installer.internal.component.Glob;
import org.slackerdb.installer.internal.config.KvConf;
import org.slackerdb.installer.internal.config.Sizes;
import org.slackerdb.installer.internal.config.Templates;
import org.slackerdb.installer.internal.journal.Journal;
import org.slackerdb.installer.internal.payload.TarEntry;
import org.slackerdb.installer.internal.payload.TarIndex;
import org.slackerdb.installer.internal.payload.TarWriter;
import org.slackerdb.installer.internal.service.ServiceSpec;
import org.slackerdb.installer.internal.service.SystemdServiceManager;
import org.slackerdb.installer.internal.service.WinswServiceManager;
import org.slackerdb.installer.internal.target.LocalTarget;
import org.slackerdb.installer.internal.target.Platform;
import org.slackerdb.installer.internal.target.Shell;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildingBlocksTest {

    @TempDir
    Path tmp;

    @Test
    void globs() {
        assertTrue(Glob.of("bin/**").matches("bin/a/b.sh"));
        assertTrue(Glob.of("**/*.jar").matches("lib/x.jar"));
        assertTrue(Glob.of("**/*.jar").matches("x.jar"));
        assertFalse(Glob.of("lib/*.jar").matches("lib/sub/x.jar"));
        assertTrue(Glob.of("conf/?.conf").matches("conf/a.conf"));
    }

    static final String COMPONENTS = """
            components:
              - id: core
                required: true
                payload: ["lib/**"]
              - id: group
                children:
                  - id: a
                    dependsOn: [b]
                    payload: ["a/**"]
                  - id: b
                    payload: ["b/**"]
                  - id: win
                    platforms: [windows-x64]
                    payload: ["win/**"]
            """;

    @Test
    void componentManifest() {
        ComponentManifest m = ComponentManifest.parse(COMPONENTS);
        assertEquals(Set.of("core", "a", "b"), m.closure(List.of("a"), "linux-x64"));
        assertNotNull(m.deselectBlocker("b", List.of("core", "a", "b")));
        assertNotNull(m.deselectBlocker("core", List.of("core")));
        assertNull(m.deselectBlocker("a", List.of("core", "a", "b")));
        assertFalse(m.validateSelection(List.of("a"), "linux-x64").isEmpty(), "缺必选项和依赖");
        assertFalse(m.validateSelection(List.of("core", "win"), "linux-x64").isEmpty(), "平台不适用");
        assertTrue(m.validateSelection(List.of("core", "a", "b"), "linux-x64").isEmpty());
        assertEquals(List.of("a/x", "win/y"), m.filesToPrune(List.of("lib/l", "a/x", "b/z", "win/y", "README"),
                List.of("core", "b")));
        assertEquals(30L, m.sizeOf(List.of("core", "b"), Map.of("lib/l", 10L, "b/z", 20L, "a/x", 5L)));
        assertThrows(RuntimeException.class, () -> ComponentManifest.parse("""
                components:
                  - id: x
                    dependsOn: [y]
                  - id: y
                    dependsOn: [x]
                """), "循环依赖");
    }

    @Test
    void componentRoles() {
        ComponentManifest m = ComponentManifest.parse("""
                components:
                  - id: core
                    required: true
                  - id: gateway
                    roles: [edge]
                  - id: worker
                    roles: [compute, edge]
                """);
        assertEquals(List.of("core", "gateway", "worker"), m.forNode(List.of("core", "gateway", "worker"), List.of("edge")));
        assertEquals(List.of("core", "worker"), m.forNode(List.of("core", "gateway", "worker"), List.of("compute")));
        assertEquals(List.of("core"), m.forNode(List.of("core", "gateway", "worker"), List.of()));
    }

    @Test
    void templates() {
        assertEquals("a=1 ${keep}", Templates.render("a=${x} $${keep}", Map.of("x", 1)));
        assertThrows(RuntimeException.class, () -> Templates.render("${missing}", Map.of()));
    }

    @Test
    void kvConfKeepsCommentsAndOrder() {
        KvConf c = KvConf.parse("# comment\nport=1\n\nname=a\n");
        c.set("port", "2").set("new", "x");
        assertEquals("# comment\nport=2\n\nname=a\nnew=x\n", c.render());
        assertEquals("2", c.get("port").orElseThrow());
    }

    @Test
    void sizes() {
        assertEquals(4L << 30, Sizes.parse("4GB"));
        assertEquals(512L << 20, Sizes.parse("512m"));
        assertEquals("1.5 GB", Sizes.human(3L << 29));
        assertEquals(-1, Sizes.parse("lots"));
    }

    @Test
    void tarRoundTrip() throws Exception {
        Path a = tmp.resolve("x.tar.gz");
        String longName = "d/" + "n".repeat(120) + "/f.txt";
        try (TarWriter w = new TarWriter(a)) {
            w.directory("d");
            w.file("d/a.txt", "hello");
            w.file(longName, "long");
        }
        List<TarEntry> entries = TarIndex.read(a);
        assertEquals(3, entries.size());
        assertEquals(5, entries.get(1).size());
        assertEquals(longName, entries.get(2).path());
        // 与系统 tar 兼容
        Path out = Files.createDirectories(tmp.resolve("out"));
        assertTrue(new LocalTarget().exec(List.of("tar", "-xzf", a.toString(), "-C", out.toString()),
                java.time.Duration.ofSeconds(30)).ok());
        assertEquals("long", Files.readString(out.resolve(longName)));
    }

    @Test
    void deletesReadOnlyFiles() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Platform.local().isWindows());
        LocalTarget t = new LocalTarget();
        Path dir = Files.createDirectories(tmp.resolve("ro"));
        Path f = Files.writeString(dir.resolve("a.txt"), "x");
        Files.setAttribute(f, "dos:readonly", true);
        t.delete(dir.resolve("missing.txt").toString());
        t.deleteRecursive(dir.toString());
        assertFalse(Files.exists(dir), "只读文件也要能删掉（回滚/卸载）");
    }

    @Test
    void journalNeverDeletesData() throws Exception {
        LocalTarget t = new LocalTarget();
        String dir = tmp.resolve("app").toString();
        String data = tmp.resolve("app/data").toString();
        Files.createDirectories(Path.of(data));
        Files.writeString(Path.of(data, "x.db"), "x");
        Files.writeString(Path.of(dir, "bin.sh"), "x");
        Journal j = new Journal();
        j.createdDir(dir);
        j.protect(data);
        List<String> log = new ArrayList<>();
        j.rollback(t, (n, m) -> { }, log::add);
        assertTrue(Files.exists(Path.of(data, "x.db")));
        assertFalse(Files.exists(Path.of(dir, "bin.sh")));
    }

    @Test
    void paths() {
        assertEquals("/opt/a", TargetPaths.normalize("/opt//a/"));
        assertTrue(TargetPaths.isSameOrUnder("/opt/a/b", "/opt/a"));
        assertFalse(TargetPaths.isSameOrUnder("/opt/ab", "/opt/a"));
        assertTrue(TargetPaths.isAbsolute("C:\\x"));
        assertTrue(TargetPaths.isRoot("/"));
        // Windows 不区分大小写：数据红线与“安装目录不能放在数据目录里”必须按同一规则比较
        assertTrue(TargetPaths.isSameOrUnder("C:/Data/App", "c:/data"));
        assertTrue(TargetPaths.isSameOrUnder("c:/data", "C:/Data"));
        assertFalse(TargetPaths.isSameOrUnder("C:/data2", "c:/data"));
        assertFalse(TargetPaths.isSameOrUnder("/opt/Data", "/opt/data"), "POSIX 仍然区分大小写");
        assertTrue(TargetPaths.isRoot("C:/"));
        assertNull(TargetPaths.parent("C:/"), "盘符根没有上级，否则向上找目录会死循环");
        assertEquals("C:/", TargetPaths.parent("C:/demo"));
        assertEquals("//server/share", TargetPaths.normalize("\\\\server\\share\\"));
        assertEquals("//server/share/dir", TargetPaths.join("//server/share", "dir"));
        assertNull(TargetPaths.parent("//server/share"));
        assertEquals("//server/share", TargetPaths.parent("//server/share/dir"));
        assertTrue(TargetPaths.isRoot("//server/share"));
        assertFalse(TargetPaths.isRoot("//server/share/dir"));
        assertEquals("'a b'", Shell.quote("a b"));
        assertEquals("\"100%%\"", Shell.quoteCmd("100%"), ".bat 里 % 要写成 %%");
        assertEquals("\"a b\"", Shell.quoteCmd("a b"));
    }

    @Test
    void posixShellQuoting() {
        // Shell.quote 生成 POSIX 引号，Windows 的 cmd.exe 不支持 printf/单引号
        org.junit.jupiter.api.Assumptions.assumeFalse(Platform.local().isWindows());
        assertEquals("it's", new LocalTarget().execShell("printf %s " + Shell.quote("it's"),
                java.time.Duration.ofSeconds(10)).out());
    }

    @Test
    void privilegedScriptUsesUtf8OnWindows() {
        org.slackerdb.installer.internal.engine.PrivilegedScript s =
                new org.slackerdb.installer.internal.engine.PrivilegedScript();
        s.add("更新服务", "C:\\中文 目录\\service.exe refresh");
        String bat = s.render(Platform.WINDOWS_X64, "demo", "local");
        assertTrue(bat.startsWith("@echo off\r\nchcp 65001 >NUL\r\n"), bat);
        assertTrue(bat.contains("C:\\中文 目录\\service.exe refresh"), bat);
        String sh = s.render(Platform.LINUX_X64, "demo", "local");
        assertTrue(sh.startsWith("#!/bin/sh\n"), sh);
    }

    @Test
    void platformDetection() {
        assertEquals(Platform.LINUX_X64, Platform.detect("Linux", "amd64"));
        assertEquals(Platform.LINUX_AARCH64, Platform.detect("Linux", "aarch64"));
        assertEquals(Platform.WINDOWS_X64, Platform.detect("Windows 11", "amd64"));
    }

    @Test
    void serviceRendering() {
        ServiceSpec s = ServiceSpec.builder("demo-server")
                .command("/opt/demo/jdk/bin/java", "$JAVA_OPTS", "-jar", "/opt/demo/a b.jar", "--x=100%")
                .env("JAVA_OPTS", "-Xmx1g").after("other").build();
        String unit = SystemdServiceManager.renderUnit(s, "deploy", "/opt/demo/service/demo-server.env");
        assertTrue(unit.contains("Type=simple"));
        assertTrue(unit.contains("User=deploy"));
        assertTrue(unit.contains("ExecStart=/opt/demo/jdk/bin/java $JAVA_OPTS -jar \"/opt/demo/a b.jar\" --x=100%%"), unit);
        assertTrue(unit.contains("After=network-online.target other.service"));
        String xml = WinswServiceManager.renderXml(s, "C:/demo/logs");
        assertTrue(xml.contains("<arguments>%JAVA_OPTS% -jar \"/opt/demo/a b.jar\" \"--x=100%\"</arguments>"), xml);
        assertTrue(xml.contains("<depend>other</depend>"));
        // .cmd/.bat 不能直接交给 WinSW 的 CreateProcess，要用 cmd.exe /c
        String batch = WinswServiceManager.renderXml(ServiceSpec.builder("demo-batch")
                .command("C:\\demo\\bin\\start server.cmd", "--port", "7000")
                .build(), "C:/demo/logs");
        assertTrue(batch.contains("<executable>cmd.exe</executable>"), batch);
        assertTrue(batch.contains("<arguments>/c \"C:\\demo\\bin\\start server.cmd\" --port 7000</arguments>"), batch);
        assertThrows(IllegalArgumentException.class, () -> ServiceSpec.builder("bad name").command("x").build());
    }

    @Test
    void cliArgs() {
        CliArgs a = CliArgs.parse("-f", "x.yaml", "--dry-run");
        assertTrue(a.headless());
        assertTrue(a.dryRun());
        assertEquals(9000, CliArgs.parse("--port=9000").port());
        assertFalse(CliArgs.parse("--dry-run").errors().isEmpty());
        assertFalse(CliArgs.parse("--port", "99999").errors().isEmpty());
        assertFalse(CliArgs.parse("--what").errors().isEmpty());
    }
}
