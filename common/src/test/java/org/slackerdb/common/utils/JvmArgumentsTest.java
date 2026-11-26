package org.slackerdb.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JvmArguments}：JVM 参数继承策略 + 单行参数串分词。
 *
 * <p>这两个能力同时服务 daemon 副本与 dbproxy 托管的实例，所以行为要能被精确断言，
 * 不能只靠"真的起一个进程看看"来验证。</p>
 */
class JvmArgumentsTest {

    @Test
    @DisplayName("tokenize: spaces and commas are separators")
    void tokenizeSeparators() {
        assertEquals(List.of("-Xms4g", "-Xmx4g"), JvmArguments.tokenize("-Xms4g -Xmx4g"));
        assertEquals(List.of("-Xms4g", "-Xmx4g"), JvmArguments.tokenize("-Xms4g,-Xmx4g"));
        assertEquals(List.of("-A", "-B"), JvmArguments.tokenize("  -A ,  -B  "));
        assertEquals(List.of(), JvmArguments.tokenize(""));
        assertEquals(List.of(), JvmArguments.tokenize("   "));
    }

    @Test
    @DisplayName("tokenize: quotes keep spaces inside one argument")
    void tokenizeQuotedSpaces() {
        assertEquals(List.of("-Dfoo=a b"),
                JvmArguments.tokenize("-Dfoo=\"a b\""));
        assertEquals(List.of("-Dfoo=a b", "-Xmx1g"),
                JvmArguments.tokenize("'-Dfoo=a b' -Xmx1g"));
        assertEquals(List.of("-Dfoo=bar"),
                JvmArguments.tokenize("-D\"foo\"=bar"));
    }

    @Test
    @DisplayName("tokenize: Windows paths are not mangled")
    void tokenizeKeepsWindowsPaths() {
        assertEquals(List.of("-Dhome=C:\\data\\db"),
                JvmArguments.tokenize("-Dhome=C:\\data\\db"));
        assertEquals(List.of("-Dhome=C:\\Program Files\\db"),
                JvmArguments.tokenize("-Dhome=\"C:\\Program Files\\db\""));
    }

    @Test
    @DisplayName("tokenize: escaped separators stay inside the argument")
    void tokenizeEscapes() {
        assertEquals(List.of("-Dfoo=a,b"), JvmArguments.tokenize("-Dfoo=a\\,b"));
        assertEquals(List.of("-Dfoo=a b"), JvmArguments.tokenize("-Dfoo=a\\ b"));
        assertEquals(List.of("-Dfoo=\"x\""), JvmArguments.tokenize("-Dfoo=\\\"x\\\""));
    }

    @Test
    @DisplayName("tokenize: an unterminated quote is rejected instead of silently swallowed")
    void tokenizeRejectsUnterminatedQuote() {
        assertThrows(IllegalArgumentException.class, () -> JvmArguments.tokenize("-Dfoo=\"a b"));
        assertThrows(IllegalArgumentException.class, () -> JvmArguments.tokenize("-Dfoo='a b"));
    }

    @Test
    @DisplayName("inheritable: debug agents are dropped, everything else keeps its order")
    void inheritableDropsDebugAgents() {
        List<String> raw = List.of(
                "-Xmx8g",
                "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n",
                "-XX:+UseG1GC",
                "-Xrunjdwp:transport=dt_socket");
        assertEquals(List.of("-Xmx8g", "-XX:+UseG1GC"), JvmArguments.inheritable(raw, Map.of()));
    }

    @Test
    @DisplayName("inheritable: flags re-applied from JAVA_TOOL_OPTIONS are not passed twice")
    void inheritableDropsEnvironmentDuplicates() {
        Map<String, String> environment = Map.of(
                "JAVA_TOOL_OPTIONS", "-Xmx333m -Dfoo=\"a b\"",
                "JDK_JAVA_OPTIONS", "-XX:+UseG1GC");
        List<String> raw = List.of("-Xmx333m", "-Dfoo=a b", "-XX:+UseG1GC", "-Xmx1g");

        assertEquals(List.of("-Xmx1g"), JvmArguments.inheritable(raw, environment));
    }

    @Test
    @DisplayName("inheritable: agents given explicitly on the command line are kept")
    void inheritableKeepsAgents() {
        List<String> raw = List.of("-javaagent:/opt/agent.jar", "-javaagent:/opt/agent.jar");
        List<String> inherited = JvmArguments.inheritable(raw, Map.of());
        assertEquals(2, inherited.size());
        assertTrue(inherited.contains("-javaagent:/opt/agent.jar"));
    }
}
