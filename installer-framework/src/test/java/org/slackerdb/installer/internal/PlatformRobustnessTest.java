package org.slackerdb.installer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.LocalTarget;
import org.slackerdb.installer.internal.target.TargetException;
import org.slackerdb.installer.internal.target.TextCodec;
import org.slackerdb.installer.internal.target.WindowsPaths;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 编码、进程树、符号链接/联接点删除、Windows 路径限制。 */
class PlatformRobustnessTest {

    @TempDir
    Path tmp;

    private static final Charset GBK = Charset.forName("GBK");

    @Test
    void decodesUtf8AndFallsBackToNativeCharset() {
        assertEquals("你好", TextCodec.decodeText("你好".getBytes(StandardCharsets.UTF_8)));
        TextCodec.Decoded bom = TextCodec.decode(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a'});
        assertEquals("a", bom.text());
        assertTrue(bom.bom());
        // 不是合法 UTF-8 的字节按本地编码解码，不能产生替换字符
        byte[] bad = {(byte) 0xC4, (byte) 0xE3, (byte) 0xBA, (byte) 0xC3};
        assertEquals(new String(bad, TextCodec.nativeCharset()), TextCodec.decodeText(bad));
    }

    @Test
    void encodeFallsBackToUtf8WhenCharsetCannotRepresent() {
        byte[] out = TextCodec.encode("ü😀", StandardCharsets.US_ASCII, false);
        assertArrayEquals("ü😀".getBytes(StandardCharsets.UTF_8), out);
    }

    @Test
    void rewritingKeepsExistingGbkFile() throws Exception {
        Path f = tmp.resolve("app.conf");
        Files.write(f, "名称=数据库\n端口=1\n".getBytes(GBK));
        LocalTarget t = new LocalTarget();
        String text = t.readText(f.toString());
        // 前提：本机默认编码能解 GBK（中文 Windows）；其他系统上 native.encoding 不是 GBK，只验证不损坏 UTF-8 的情形
        assumeTrue(TextCodec.nativeCharset().equals(GBK), "仅在本地编码为 GBK 的系统上验证");
        assertEquals("名称=数据库\n端口=1\n", text);
        t.writeText(f.toString(), text.replace("端口=1", "端口=2"));
        assertArrayEquals("名称=数据库\n端口=2\n".getBytes(GBK), Files.readAllBytes(f));
    }

    @Test
    void rewritingKeepsUtf8BomAndNewFilesAreUtf8() throws Exception {
        Path f = tmp.resolve("bom.conf");
        Files.write(f, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', '=', '1'});
        LocalTarget t = new LocalTarget();
        t.writeText(f.toString(), t.readText(f.toString()).replace("1", "2"));
        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', '=', '2'}, Files.readAllBytes(f));
        Path n = tmp.resolve("new.conf");
        t.writeText(n.toString(), "中");
        assertArrayEquals("中".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(n));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void timeoutKillsGrandchildren() throws Exception {
        LocalTarget t = new LocalTarget();
        ExecResult r = t.exec(List.of("sh", "-c", "sleep 60 & echo $!; wait"), Duration.ofSeconds(2));
        assertTrue(r.timedOut(), r.toString());
        long pid = Long.parseLong(r.firstLine().trim());
        Optional<ProcessHandle> h = ProcessHandle.of(pid);
        for (int i = 0; i < 50 && h.isPresent() && h.get().isAlive(); i++) {
            Thread.sleep(100);
        }
        assertFalse(h.isPresent() && h.get().isAlive(), "孙进程应随超时一起被结束");
    }

    @Test
    void recursiveDeleteDoesNotFollowLinks() throws Exception {
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "x");
        Path dir = Files.createDirectories(tmp.resolve("app/sub"));
        Files.writeString(dir.resolve("a.txt"), "x");
        try {
            Files.createSymbolicLink(dir.resolve("link"), outside);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException e) {
            assumeTrue(false, "不能创建符号链接：" + e);
        }
        LocalTarget t = new LocalTarget();
        assertTrue(t.isLink(dir.resolve("link").toString()));
        t.deleteRecursive(tmp.resolve("app").toString());
        assertFalse(Files.exists(tmp.resolve("app")));
        assertTrue(Files.exists(outside.resolve("precious.txt")), "链接指向的内容不能被删除");
    }

    @Test
    void recursiveDeleteHandlesReadOnlyFiles() throws Exception {
        Path f = tmp.resolve("ro/x.txt");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "x");
        assertTrue(f.toFile().setReadOnly());
        new LocalTarget().deleteRecursive(tmp.resolve("ro").toString());
        assertFalse(Files.exists(tmp.resolve("ro")));
    }

    @Test
    void windowsPathRules() {
        assertNull(WindowsPaths.segmentProblem("Program Files"));
        assertEquals("reserved", WindowsPaths.segmentProblem("CON"));
        assertEquals("reserved", WindowsPaths.segmentProblem("nul.txt"));
        assertEquals("reserved", WindowsPaths.segmentProblem("com1"));
        assertNull(WindowsPaths.segmentProblem("console"));
        assertEquals("char", WindowsPaths.segmentProblem("a?b"));
        assertEquals("trailing", WindowsPaths.segmentProblem("app."));
        assertEquals(List.of("reserved:aux"), WindowsPaths.problems("C:/apps/aux/x"));
        assertEquals(List.of(), WindowsPaths.problems("C:/apps/demo"));
        assertFalse(WindowsPaths.tooLong("C:/demo", 100));
        assertTrue(WindowsPaths.tooLong("C:/" + "d".repeat(200), 100));
    }

    @Test
    void emptyPlatformPayloadAndRuntimePayloadAreHandled() throws Exception {
        Path payload = Files.createDirectories(tmp.resolve("pkg/payload"));
        for (int size : new int[]{0, 10240}) {
            Path f = payload.resolve("linux-x64.tar.gz");
            try (var out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(f))) {
                out.write(new byte[size]);
            }
            assertEquals(List.of(), org.slackerdb.installer.internal.payload.TarIndex.read(f), "空包 " + size);
        }
        Files.copy(payload.resolve("linux-x64.tar.gz"), payload.resolve("runtime-linux-x64.tar.gz"));
        var store = new org.slackerdb.installer.internal.payload.PayloadStore(tmp.resolve("pkg"));
        assertEquals(List.of("linux-x64"), store.availablePlatforms(), "runtime-* 不是平台");
    }

    /** root 预先建好安装目录再授权给安装用户：内容能删，目录本身删不掉，不算失败。 */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void deleteRecursiveKeepsAnEmptyDirectoryItMayNotRemove() throws Exception {
        assumeTrue(!"root".equals(System.getProperty("user.name")));
        Path parent = Files.createDirectories(tmp.resolve("opt"));
        Path app = Files.createDirectories(parent.resolve("app/lib")).getParent();
        Files.writeString(app.resolve("lib/a.jar"), "x");
        Path locked = Files.createDirectories(app.resolve("locked"));
        Files.writeString(locked.resolve("f"), "x");
        var readOnly = PosixFilePermissions.fromString("r-xr-xr-x");
        var writable = PosixFilePermissions.fromString("rwxr-xr-x");
        Files.setPosixFilePermissions(parent, readOnly);
        Files.setPosixFilePermissions(locked, readOnly);
        try {
            LocalTarget t = new LocalTarget();
            // 里面还有删不掉的内容：仍然报错
            assertThrows(TargetException.class, () -> t.deleteRecursive(app.toString()));
            Files.setPosixFilePermissions(locked, writable);
            t.deleteRecursive(app.toString());
            try (var left = Files.list(app)) {
                assertEquals(0, left.count());
            }
        } finally {
            Files.setPosixFilePermissions(parent, writable);
        }
    }
}
