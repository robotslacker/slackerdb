package org.slackerdb.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * POSIX 进程列表解析测试。
 *
 * <p>重点覆盖 macOS 与 Linux 的 {@code ps} 输出差异：macOS 的 {@code comm}
 * 通常是完整路径、{@code args} 可能被截断、且没有可依赖的表头行为。</p>
 */
class ProcessUtilTest {

    @Test
    @DisplayName("macOS ps -o pid=,comm=：comm 是完整路径时按 basename 匹配")
    void parsesMacOsPsNameOutput() {
        List<String> lines = List.of(
                "    1 /sbin/launchd",
                "  432 /usr/bin/java",
                "  987 /Applications/My App.app/Contents/MacOS/MyApp");

        assertEquals(List.of(432L), ProcessUtil.parsePsNameLines(lines, "java"));
        assertEquals(List.of(987L), ProcessUtil.parsePsNameLines(lines, "MyApp"));
        assertTrue(ProcessUtil.parsePsNameLines(lines, "launchd").contains(1L));
    }

    @Test
    @DisplayName("兼容带表头的 ps 输出（老实现会跳过固定第一行）")
    void ignoresHeaderLine() {
        List<String> lines = List.of(
                "  PID COMMAND",
                "   42 /usr/bin/java");

        assertEquals(List.of(42L), ProcessUtil.parsePsNameLines(lines, "java"));
    }

    @Test
    @DisplayName("命令行匹配保留参数里的空格（split limit=2）")
    void parsesCommandLineWithSpaces() {
        List<String> lines = List.of(
                "  432 /usr/bin/java -jar /Users/alice/My Apps/app.jar --conf /tmp/a b.conf",
                "  500 /bin/sh -c echo hello");

        assertEquals(List.of(432L), ProcessUtil.parsePsCommandLineLines(
                lines, "--conf /tmp/a b.conf"));
        assertEquals(List.of(500L), ProcessUtil.parsePsCommandLineLines(lines, "echo hello"));
        assertEquals(List.of(), ProcessUtil.parsePsCommandLineLines(lines, "does-not-exist"));
    }

    @Test
    @DisplayName("malformed / 空行不会抛异常")
    void toleratesMalformedLines() {
        List<String> lines = List.of("", "   ", "not-a-pid /usr/bin/java", "   7", "  8 /usr/bin/java");

        assertEquals(List.of(8L), ProcessUtil.parsePsNameLines(lines, "java"));
        assertEquals(List.of(8L), ProcessUtil.parsePsCommandLineLines(lines, "java"));
    }
}
