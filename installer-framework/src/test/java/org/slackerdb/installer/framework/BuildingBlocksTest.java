package org.slackerdb.installer.framework;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.framework.cli.CliArgs;
import org.slackerdb.installer.framework.component.ComponentManifest;
import org.slackerdb.installer.framework.component.Glob;
import org.slackerdb.installer.framework.config.KvConf;
import org.slackerdb.installer.framework.config.ParameterCatalog;
import org.slackerdb.installer.framework.config.Sizes;
import org.slackerdb.installer.framework.config.Templates;
import org.slackerdb.installer.framework.journal.Journal;
import org.slackerdb.installer.framework.payload.TarEntry;
import org.slackerdb.installer.framework.payload.TarIndex;
import org.slackerdb.installer.framework.payload.TarWriter;
import org.slackerdb.installer.framework.service.ServiceSpec;
import org.slackerdb.installer.framework.service.SystemdServiceManager;
import org.slackerdb.installer.framework.service.WinswServiceManager;
import org.slackerdb.installer.framework.target.LocalTarget;
import org.slackerdb.installer.framework.target.Platform;
import org.slackerdb.installer.framework.target.Shell;
import org.slackerdb.installer.framework.target.TargetPaths;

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
    void parameterCatalog() {
        ParameterCatalog c = ParameterCatalog.parse("""
                parameters:
                  - key: memory_limit
                    type: SIZE
                    mutability: RESTART
                    defaultValue: 4GB
                  - key: threads
                    type: INT
                    min: 1
                    max: 64
                  - key: mode
                    type: ENUM
                    values: [a, b]
                    mutability: READONLY
                """);
        assertTrue(c.validate(Map.of("memory_limit", "2GB", "threads", "8"), "db.params", false).isEmpty());
        assertEquals(1, c.validate(Map.of("threads", "100"), "db.params", false).size());
        assertEquals(1, c.validate(Map.of("mode", "c"), "db.params", true).size());
        assertEquals(1, c.validate(Map.of("mode", "a"), "db.params", false).size(), "只读参数不能修改");
        assertEquals(1, c.validate(Map.of("nope", "1"), "db.params", true).size());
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
        assertEquals("'a b'", Shell.quote("a b"));
        assertEquals("it's", new LocalTarget().execShell("printf %s " + Shell.quote("it's"),
                java.time.Duration.ofSeconds(10)).out());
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
