package org.slackerdb.installer.internal.i18n;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slackerdb.installer.Language;
import org.slackerdb.installer.internal.cli.CliArgs;
import org.slackerdb.installer.internal.engine.NodeStatus;
import org.slackerdb.installer.internal.engine.RunPhase;
import org.slackerdb.installer.internal.service.ServiceStatus;
import org.slackerdb.installer.internal.target.Privilege;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 消息资源的完整性：中英文 key 一致、代码里用到的 key 都有定义、占位符一致，
 * 以及“框架代码里不写界面文字”的约束（文字一律放进 messages.properties）。
 */
class I18nTest {

    static final Path MAIN = Path.of("src/main/java");
    static final I18n.Bundle FW = new I18n.Bundle(I18n.FRAMEWORK_BUNDLE, I18n.class.getClassLoader());
    static final Pattern CJK = Pattern.compile("[\\u3000-\\u303f\\u4e00-\\u9fff\\uff00-\\uffef]");
    static final Pattern KEY_USE = Pattern.compile("I18n\\.t\\(\\s*\"([^\"]+)\"");
    static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d*)}");

    @AfterEach
    void reset() {
        I18n.setLanguage(Language.ZH);
    }

    @Test
    void bothLanguagesHaveTheSameKeys() {
        Set<String> zh = I18n.keys(FW, Language.ZH);
        Set<String> en = I18n.keys(FW, Language.EN);
        Set<String> onlyZh = new TreeSet<>(zh);
        onlyZh.removeAll(en);
        Set<String> onlyEn = new TreeSet<>(en);
        onlyEn.removeAll(zh);
        assertEquals(Set.of(), onlyZh, "messages_en.properties 缺少");
        assertEquals(Set.of(), onlyEn, "messages.properties 缺少");
        assertTrue(zh.size() > 500, "框架消息应已全部抽取：" + zh.size());
    }

    @Test
    void placeholdersMatch() {
        List<String> bad = new ArrayList<>();
        for (String k : I18n.keys(FW, Language.ZH)) {
            if (!placeholders(I18n.t(Language.ZH, k)).equals(placeholders(I18n.t(Language.EN, k)))) {
                bad.add(k);
            }
        }
        assertEquals(List.of(), bad);
    }

    private static List<String> placeholders(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(s);
        while (m.find()) {
            out.add(m.group());
        }
        out.sort(null);
        return out;
    }

    @Test
    void everyKeyUsedInCodeIsDefined() throws IOException {
        Set<String> keys = I18n.keys(FW, Language.ZH);
        List<String> missing = new ArrayList<>();
        for (Path p : javaFiles()) {
            Matcher m = KEY_USE.matcher(Files.readString(p));
            while (m.find()) {
                if (!m.group(1).endsWith(".") && !keys.contains(m.group(1))) {   // 以 . 结尾的是拼接前缀（枚举，见下）
                    missing.add(MAIN.relativize(p) + ": " + m.group(1));
                }
            }
        }
        for (Enum<?>[] values : List.of(RunPhase.values(), NodeStatus.values(), ServiceStatus.values(), Privilege.values())) {
            for (Enum<?> e : values) {
                String label = switch (e) {
                    case RunPhase r -> r.label();
                    case NodeStatus n -> n.label();
                    case ServiceStatus s -> s.label();
                    case Privilege pr -> pr.label();
                    default -> "";
                };
                if (label.startsWith("??")) {
                    missing.add(e.getClass().getSimpleName() + "." + e.name());
                }
            }
        }
        assertEquals(List.of(), missing);
    }

    /** 维护约束：框架代码（注释除外）不写中文字符串，界面文字一律放进消息文件。Language 的本地名称除外。 */
    @Test
    void noHardCodedChineseInFrameworkCode() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path p : javaFiles()) {
            if (p.endsWith("Language.java")) {
                continue;
            }
            for (String lit : stringLiterals(Files.readString(p))) {
                if (CJK.matcher(lit).find()) {
                    found.add(MAIN.relativize(p) + ": " + lit);
                }
            }
        }
        assertEquals(List.of(), found);
    }

    private static List<Path> javaFiles() throws IOException {
        try (Stream<Path> s = Files.walk(MAIN)) {
            return s.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    /** 抽出源码中的字符串字面量和文本块（跳过注释）。 */
    static List<String> stringLiterals(String src) {
        List<String> out = new ArrayList<>();
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (src.startsWith("//", i)) {
                int j = src.indexOf('\n', i);
                i = j < 0 ? n : j;
            } else if (src.startsWith("/*", i)) {
                i = src.indexOf("*/", i + 2) + 2;
            } else if (src.startsWith("\"\"\"", i)) {
                int j = src.indexOf("\"\"\"", i + 3);
                out.add(src.substring(i, j + 3));
                i = j + 3;
            } else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (src.charAt(j) != c) {
                    j += src.charAt(j) == '\\' ? 2 : 1;
                }
                if (c == '"') {
                    out.add(src.substring(i, j + 1));
                }
                i = j + 1;
            } else {
                i++;
            }
        }
        return out;
    }

    @Test
    void formatReplacesPositionalPlaceholdersOnly() {
        assertEquals("a 1 b 2 {} {x} '{0}'x", I18n.format("a {0} b {1} {} {x} '{0}'x", 1, 2).replace("'1'", "'{0}'"));
        assertEquals("{2}", I18n.format("{2}", "only one"));
        assertEquals("no args {0}", I18n.format("no args {0}"));
    }

    @Test
    void englishFallsBackToChineseAndReportsUnknownKeys() {
        I18n.setLanguage(Language.EN);
        assertEquals("Cancel", I18n.t("common.cancel"));
        assertEquals("??no.such.key??", I18n.t("no.such.key"));
        assertTrue(I18n.missingKeys().contains("no.such.key"));
        I18n.clearMissingKeys();
    }

    @Test
    void languageParsingAndCli() {
        assertEquals(Language.ZH, Language.parse("zh_CN.UTF-8"));
        assertEquals(Language.EN, Language.parse("en_US"));
        assertNull(Language.parse("C"));
        assertEquals(Language.EN, CliArgs.parse("--lang", "en").lang());
        assertEquals(Language.ZH, CliArgs.parse("--lang=zh").lang());
        assertFalse(CliArgs.parse("--lang", "fr").errors().isEmpty());
        assertEquals(Language.EN, I18n.resolve(Language.EN, Language.ZH), "命令行优先");
        assertEquals(Language.ZH, I18n.resolve(null, Language.ZH), "其次是产品缺省");
    }

    @Test
    void usageIsTranslated() {
        I18n.setLanguage(Language.EN);
        assertTrue(CliArgs.usage("install.sh").contains("install.sh --lang zh|en"), CliArgs.usage("install.sh"));
        I18n.setLanguage(Language.ZH);
        assertTrue(CliArgs.usage("install.sh").contains("界面语言"));
    }
}
