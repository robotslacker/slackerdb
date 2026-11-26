package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbproxy.instance.InstanceException;
import org.slackerdb.dbproxy.instance.JvmOptions;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 实例级 JVM 参数：解析、落盘格式、优先级。
 *
 * <p>核心语义（都有意做成"可预测"而非"聪明"）：</p>
 * <ul>
 *   <li>显式指定 = <b>整体替换</b>默认值，不逐项合并；</li>
 *   <li>{@code jvm.options} 不存在 = 继续继承；存在但为空 = 显式不传任何参数；</li>
 *   <li>一行就是一个 argv，所以参数里的空格不需要再转义。</li>
 * </ul>
 */
class JvmOptionsTest {

    @TempDir
    Path root;

    @Test
    @DisplayName("parse: spaces and commas both separate arguments")
    void parseSeparators() {
        assertEquals(List.of("-Xms4g", "-Xmx4g"),
                JvmOptions.parse("-Xms4g -Xmx4g"));
        assertEquals(List.of("-Xms4g", "-Xmx4g"),
                JvmOptions.parse("-Xms4g,-Xmx4g"));
        assertEquals(List.of("-Dfoo=a b"),
                JvmOptions.parse("-Dfoo=\"a b\""));
        assertEquals(List.of("-Dfoo=a,b"),
                JvmOptions.parse("-Dfoo=a\\,b"));
    }

    @Test
    @DisplayName("parse: null/blank means explicitly no JVM options")
    void parseBlank() {
        assertEquals(List.of(), JvmOptions.parse(null));
        assertEquals(List.of(), JvmOptions.parse(""));
        assertEquals(List.of(), JvmOptions.parse("   "));
    }

    @Test
    @DisplayName("parse: a multi-line or badly quoted value is rejected with 400")
    void parseRejectsMalformedInput() {
        assertEquals(400, assertThrows(InstanceException.class,
                () -> JvmOptions.parse("-Xmx1g\n-Xms1g")).status());
        assertEquals(400, assertThrows(InstanceException.class,
                () -> JvmOptions.parse("-Dfoo=\"a b")).status());
    }

    @Test
    @DisplayName("parse: options that would change the launched program are rejected")
    void parseRejectsLauncherHijack() {
        for (String forbidden : List.of("-jar", "-cp", "-classpath", "--class-path",
                "-p", "--module-path", "-m", "--module", "--source", "@args.txt")) {
            InstanceException failure = assertThrows(InstanceException.class,
                    () -> JvmOptions.parse(forbidden + " evil"),
                    "must reject: " + forbidden);
            assertEquals(400, failure.status(), forbidden);
        }
        assertEquals(400, assertThrows(InstanceException.class,
                () -> JvmOptions.parse("--module=evil")).status());
        assertEquals(400, assertThrows(InstanceException.class,
                () -> JvmOptions.parse("not-an-option")).status());
    }

    @Test
    @DisplayName("store: render then load round-trips arguments that contain spaces")
    void renderAndLoadRoundTrip() throws Exception {
        List<String> options = List.of("-Xms1g", "-Xmx2g", "-Dfoo=a b", "-XX:+UseG1GC");
        Path file = root.resolve(JvmOptions.FILE_NAME);

        Files.writeString(file, JvmOptions.render(options), StandardCharsets.UTF_8);

        assertEquals(options, JvmOptions.loadIfPresent(file));
    }

    @Test
    @DisplayName("store: missing file returns null, empty file returns an explicit empty list")
    void loadMissingAndEmpty() throws Exception {
        Path file = root.resolve(JvmOptions.FILE_NAME);

        assertNull(JvmOptions.loadIfPresent(file));

        Files.writeString(file, "", StandardCharsets.UTF_8);
        assertEquals(List.of(), JvmOptions.loadIfPresent(file));

        Files.writeString(file, "# only a comment\n\n", StandardCharsets.UTF_8);
        assertEquals(List.of(), JvmOptions.loadIfPresent(file));
    }

    @Test
    @DisplayName("store: a hand-edited illegal line is reported with its line number")
    void loadRejectsIllegalLine() throws Exception {
        Path file = root.resolve(JvmOptions.FILE_NAME);
        Files.writeString(file, "-Xmx1g\n-jar evil.jar\n", StandardCharsets.UTF_8);

        InstanceException failure = assertThrows(InstanceException.class,
                () -> JvmOptions.loadIfPresent(file));

        assertEquals(400, failure.status());
        assertTrue(failure.getMessage().contains(":2"), failure.getMessage());
    }

    @Test
    @DisplayName("resolve: instance file wins over proxy default and inheritance (even when empty)")
    void instanceFileWins() throws Exception {
        Path file = root.resolve(JvmOptions.FILE_NAME);
        Files.writeString(file, "-Xmx128m\n", StandardCharsets.UTF_8);

        JvmOptions.Resolved resolved = JvmOptions.resolve(file, "-Xmx999m");

        assertEquals(JvmOptions.Source.INSTANCE, resolved.source());
        assertEquals(List.of("-Xmx128m"), resolved.options());

        Files.writeString(file, "", StandardCharsets.UTF_8);
        JvmOptions.Resolved empty = JvmOptions.resolve(file, "-Xmx999m");
        assertEquals(JvmOptions.Source.INSTANCE, empty.source());
        assertEquals(List.of(), empty.options(), "an empty file must opt out of inheritance");
    }

    @Test
    @DisplayName("resolve: proxy default applies only when the instance has no file")
    void proxyDefaultWinsOverInheritance() {
        JvmOptions.Resolved resolved = JvmOptions.resolve(
                root.resolve(JvmOptions.FILE_NAME), "-Xms2g -Xmx2g");

        assertEquals(JvmOptions.Source.PROXY, resolved.source());
        assertEquals(List.of("-Xms2g", "-Xmx2g"), resolved.options());
    }

    @Test
    @DisplayName("resolve: without instance file or proxy default the proxy's own flags are inherited")
    void inheritanceIsTheFallback() {
        JvmOptions.Resolved resolved = JvmOptions.resolve(
                root.resolve(JvmOptions.FILE_NAME), "");

        assertEquals(JvmOptions.Source.INHERIT, resolved.source());
        assertEquals(JvmOptions.Source.INHERIT.wireName(), "inherit");
    }
}
