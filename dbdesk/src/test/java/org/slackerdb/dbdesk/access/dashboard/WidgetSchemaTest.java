package org.slackerdb.dbdesk.access.dashboard;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 设计器的组件声明与前端运行时、资源文件保持一致。 */
class WidgetSchemaTest {

    private static final Path FRONTEND = Path.of("src", "main", "frontend", "src", "desk");
    private static final Path I18N = Path.of("src", "main", "resources", "i18n");

    @Test
    void typesMatchFrontend() throws IOException {
        String types = Files.readString(FRONTEND.resolve("types.ts"), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("WIDGET_TYPES: WidgetType\\[] = \\[([^]]*)]").matcher(types);
        assertTrue(m.find());
        List<String> frontend = Arrays.stream(m.group(1).split(",")).map(s -> s.strip().replace("'", "")).toList();
        assertEquals(frontend, WidgetSchema.types());
    }

    /** 声明的每个选项，widgets.ts 或 desk-dashboard.ts 都确实读取（防拼写错误）。 */
    @Test
    void optionsAreReadByFrontend() throws IOException {
        String code = Files.readString(FRONTEND.resolve("widgets.ts"), StandardCharsets.UTF_8)
                + Files.readString(FRONTEND.getParent().resolve("desk-dashboard.ts"), StandardCharsets.UTF_8);
        List<String> unread = new ArrayList<>();
        for (String type : WidgetSchema.types()) {
            for (WidgetSchema.Option option : WidgetSchema.require(type).options()) {
                if (!code.contains("'" + option.key() + "'") && !code.contains("options?." + option.key())) {
                    unread.add(type + "." + option.key());
                }
            }
            for (WidgetSchema.Role role : WidgetSchema.require(type).roles()) {
                if (!code.contains("mapping?." + role.key()) && !code.contains("mapping." + role.key())) {
                    unread.add(type + ".mapping." + role.key());
                }
            }
        }
        assertTrue(unread.isEmpty(), "frontend never reads: " + unread);
    }

    /** 设计器按前缀拼出的文案键，两份资源文件都要有。 */
    @Test
    void dynamicLabelsExistInBothBundles() throws IOException {
        Set<String> keys = new LinkedHashSet<>();
        for (String type : WidgetSchema.types()) {
            WidgetSchema.Type schema = WidgetSchema.require(type);
            keys.add("widget.type." + type);
            schema.roles().forEach(r -> keys.add("widget.role." + r.key()));
            for (WidgetSchema.Option o : schema.options()) {
                keys.add("widget.option." + o.key());
                o.choices().forEach(c -> keys.add("widget.choice." + o.key() + "." + (c.isEmpty() ? "none" : c)));
            }
        }
        for (String s : List.of("basic", "data", "mapping", "style", "refresh", "linkage", "advanced")) {
            keys.add("widget.section." + s);
        }
        keys.add("widget.tree.shape.parent");
        keys.add("widget.tree.shape.path");
        for (String bundle : List.of("messages.properties", "messages_zh.properties")) {
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(I18N.resolve(bundle), StandardCharsets.UTF_8)) {
                p.load(r);
            }
            List<String> missing = keys.stream().filter(k -> !p.containsKey(k)).toList();
            assertTrue(missing.isEmpty(), bundle + " misses " + missing);
        }
    }

    @Test
    void choiceDefaultsAreAmongChoices() {
        for (String type : WidgetSchema.types()) {
            for (WidgetSchema.Option o : WidgetSchema.require(type).options()) {
                if (o.kind() == WidgetSchema.OptionKind.CHOICE) {
                    assertTrue(o.choices().contains(String.valueOf(o.defaultValue())), type + "." + o.key());
                }
            }
        }
    }
}
