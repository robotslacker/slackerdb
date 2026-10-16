package org.slackerdb.dbcli.engine;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 变量替换层的 hermetic 测试。
 *
 * <p>锁四件事：{@code {{}}}/{@code ${}} 两种外观、来源优先级（脚本变量 → {@code --var} →
 * {@code ARGVn} → map 规则 → 环境变量）、未知名字保持原样、非法替换目标给可读错误。</p>
 */
class VariableResolverTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("两种外观 + --var：{{x}} 与 ${x} 都替换")
    void bothPlaceholderForms() {
        VariableResolver resolver = new VariableResolver(Map.of("who", "world"));

        assertEquals("hello world / world", resolver.resolve("hello {{who}} / ${who}"));
        assertEquals("hello world", resolver.resolve("hello {{ who }}"));
    }

    @Test
    @DisplayName("ARGVn：1 基，越界视为未知名字（保持原样）")
    void argvPlaceholders() {
        VariableResolver resolver = new VariableResolver(Map.of());
        resolver.setArgv(List.of("one", "two"));

        assertEquals("one-two", resolver.resolve("{{ARGV1}}-{{ARGV2}}"));
        assertEquals("{{ARGV3}}", resolver.resolve("{{ARGV3}}"));
        assertEquals("{{ARGV0}}", resolver.resolve("{{ARGV0}}"));
    }

    @Test
    @DisplayName("来源优先级：脚本变量 > --var > ARGV > map 规则 > 环境变量")
    void sourcePriority() throws Exception {
        Files.writeString(tempDir.resolve("rules.map"),
                "#.^who$:\nfrom-map\n#.\n");
        VariableResolver resolver = new VariableResolver(Map.of("who", "from-var"));
        resolver.addCommandMapFile(tempDir.resolve("rules.map"));

        // --var 赢 map 规则（两者都能解析 who）
        assertEquals("from-var", resolver.resolve("{{who}}"));
        // 脚本变量赢 --var
        resolver.setVariable("who", "from-script");
        assertEquals("from-script", resolver.resolve("{{who}}"));

        // ARGV 赢 map 规则；环境变量是最后一道
        VariableResolver second = new VariableResolver(Map.of());
        second.addCommandMapFile(tempDir.resolve("rules.map"));
        second.setArgv(List.of("from-argv"));
        second.setVariable("who2", "x");
        assertEquals("from-map", second.resolve("{{who}}"));
        assertEquals(System.getenv("PATH"), second.resolve("{{PATH}}"));
    }

    @Test
    @DisplayName("环境变量：{{PATH}} 与显式 ${ENV(PATH)} 都取得到；不存在的名字保持原样")
    void environmentVariables() {
        VariableResolver resolver = new VariableResolver(Map.of());
        String path = System.getenv("PATH");

        assertEquals(path, resolver.resolve("${ENV(PATH)}"));
        assertEquals(path, resolver.resolve("{{PATH}}"));
        assertEquals("{{NO_SUCH_VARIABLE_XYZ}}", resolver.resolve("{{NO_SUCH_VARIABLE_XYZ}}"));
        assertEquals("${ENV(NO_SUCH_VARIABLE_XYZ)}", resolver.resolve("${ENV(NO_SUCH_VARIABLE_XYZ)}"));
    }

    @Test
    @DisplayName("map 规则：占位符形态与裸名字形态都认，且反复替换至稳定")
    void mapRulesGoUntilStable() throws Exception {
        Files.writeString(tempDir.resolve("placeholder.map"),
                "#.\\{\\{db\\}\\}:\nmy_database\n#.\n");
        Files.writeString(tempDir.resolve("chain.map"),
                "#.^a$:\nb\n#.\n#.^b$:\nc\n#.\n");

        VariableResolver byPlaceholder = new VariableResolver(Map.of());
        byPlaceholder.addCommandMapFile(tempDir.resolve("placeholder.map"));
        assertEquals("connect my_database", byPlaceholder.resolve("connect {{db}}"));

        VariableResolver byChain = new VariableResolver(Map.of());
        byChain.addCommandMapFile(tempDir.resolve("chain.map"));
        assertEquals("c", byChain.resolve("{{a}}"));
    }

    @Test
    @DisplayName("map 规则文件：不存在与正则非法都给可读错误")
    void mapFileErrors() throws Exception {
        VariableResolver resolver = new VariableResolver(Map.of());

        VariableExpressionException missing = assertThrows(VariableExpressionException.class,
                () -> resolver.addCommandMapFile(tempDir.resolve("nope.map")));
        assertTrue(missing.getMessage().contains("does not exist"), missing.getMessage());

        Files.writeString(tempDir.resolve("bad.map"), "#.[unclosed:\nx\n#.\n");
        VariableExpressionException invalid = assertThrows(VariableExpressionException.class,
                () -> resolver.addCommandMapFile(tempDir.resolve("bad.map")));
        assertTrue(invalid.getMessage().contains("Invalid map pattern"), invalid.getMessage());
    }

    @Test
    @DisplayName("非法替换目标：{{a+b}} / {{f(x)}} / {{}} 都报可读错误（不静默）")
    void illegalExpressions() {
        VariableResolver resolver = new VariableResolver(Map.of());

        VariableExpressionException sum = assertThrows(VariableExpressionException.class,
                () -> resolver.resolve("{{a+b}}"));
        assertTrue(sum.getMessage().startsWith("Unsupported variable expression [{{a+b}}]"),
                sum.getMessage());

        VariableExpressionException call = assertThrows(VariableExpressionException.class,
                () -> resolver.resolve("${f(x)}"));
        assertTrue(call.getMessage().startsWith("Unsupported variable expression [${f(x)}]"),
                call.getMessage());

        VariableExpressionException empty = assertThrows(VariableExpressionException.class,
                () -> resolver.resolve("{{}}"));
        assertTrue(empty.getMessage().startsWith("Empty variable name in [{{}}]"), empty.getMessage());
    }

    @Test
    @DisplayName("单遍替换：值里再出现占位符不会被重新扫描（避免自我递归）")
    void replacementIsNotRescanned() {
        VariableResolver resolver = new VariableResolver(Map.of("a", "{{b}}", "b", "B"));

        assertEquals("{{b}}", resolver.resolve("{{a}}"));
    }

    @Test
    @DisplayName("snapshot：给 _ASSERT 的 VAR.<名> 取用（脚本变量 + --var + ARGVn）")
    void snapshotForAssertions() {
        VariableResolver resolver = new VariableResolver(Map.of("cli", "1"));
        resolver.setVariable("script", "2");
        resolver.setArgv(List.of("first"));

        Map<String, String> snapshot = resolver.snapshot();
        assertEquals("1", snapshot.get("cli"));
        assertEquals("2", snapshot.get("script"));
        assertEquals("first", snapshot.get("ARGV1"));
    }
}
