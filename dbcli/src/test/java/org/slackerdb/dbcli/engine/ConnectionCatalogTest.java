package org.slackerdb.dbcli.engine;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConnectionCatalog}：把 Hop {@code metadata/rdbms/*.json} 的字段变成 {@code _CONNECT} IR。
 *
 * <p>重点是两块：{@code manualUrl} 优先（Hop 已经拼好就照用）；没有时按 {@code pluginId}
 * 选 JDBC scheme（SDC 是 MYSQL，不能拼成 slackerdb）。{@code ${...}} 用调用时的变量解析，
 * 解析不掉的占位符要报错，而不是拿去连库。</p>
 */
class ConnectionCatalogTest {

    private static ConnectionCatalog.Definition definition(String name, String... keyValues) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (int index = 0; index < keyValues.length; index += 2) {
            fields.put(keyValues[index], keyValues[index + 1]);
        }
        return new ConnectionCatalog.Definition(name, fields);
    }

    @Test
    @DisplayName("manualUrl 优先：字段里的 ${...} 在 connectIr 时解析")
    void manualUrlWinsAndIsResolved() {
        ConnectionCatalog catalog = new ConnectionCatalog();
        catalog.add(definition("ODS数据库",
                "manualUrl", "jdbc:slackerdb://${ODS_HOST}:${ODS_PORT}/${ODS_DATABASE}",
                "hostname", "ignored",
                "port", "ignored",
                "pluginId", "GENERIC",
                "username", "${ODS_USER}",
                "password", "${ODS_PASSWORD}"));

        Map<String, Object> ir = catalog.connectIr("ODS数据库", new VariableResolver(Map.of(
                "ODS_HOST", "10.0.0.5", "ODS_PORT", "3175", "ODS_DATABASE", "db1",
                "ODS_USER", "u", "ODS_PASSWORD", "p")));

        assertEquals("jdbc:slackerdb://10.0.0.5:3175/db1", ir.get("jdbcUrl"));
        assertEquals("u", ir.get("username"));
        assertEquals("p", ir.get("password"));
    }

    @Test
    @DisplayName("没有 manualUrl：MYSQL 拼 jdbc:mysql://，GENERIC/空 拼 jdbc:slackerdb://")
    void urlIsBuiltFromPluginId() {
        ConnectionCatalog catalog = new ConnectionCatalog();
        catalog.add(definition("SDC数据库",
                "manualUrl", "",
                "hostname", "${SDC_HOST}",
                "port", "${SDC_PORT}",
                "databaseName", "${SDC_DATABASE}",
                "username", "${SDC_USER}",
                "password", "${SDC_PASSWORD}",
                "pluginId", "MYSQL"));
        catalog.add(definition("GENERIC_ONE",
                "manualUrl", "",
                "hostname", "h",
                "port", "1",
                "databaseName", "d",
                "pluginId", "GENERIC"));

        VariableResolver variables = new VariableResolver(Map.of(
                "SDC_HOST", "10.0.0.9", "SDC_PORT", "3306", "SDC_DATABASE", "sdc",
                "SDC_USER", "root", "SDC_PASSWORD", "secret"));

        Map<String, Object> mysql = catalog.connectIr("SDC数据库", variables);
        assertEquals("jdbc:mysql://10.0.0.9:3306/sdc", mysql.get("jdbcUrl"));
        assertEquals("root", mysql.get("username"));
        assertEquals("secret", mysql.get("password"));

        assertEquals("jdbc:slackerdb://h:1/d",
                catalog.connectIr("GENERIC_ONE", variables).get("jdbcUrl"));
    }

    @Test
    @DisplayName("解析不掉的 ${...} / 缺 host+port / 未知 pluginId：可读错误")
    void invalidDefinitionsAreReadable() {
        ConnectionCatalog catalog = new ConnectionCatalog();
        catalog.add(definition("UNRESOLVED", "manualUrl", "jdbc:sqlite:${NO_SUCH_VAR}"));
        catalog.add(definition("NO_TARGET", "manualUrl", "", "pluginId", "MYSQL"));
        catalog.add(definition("UNKNOWN_PLUGIN",
                "manualUrl", "", "hostname", "h", "port", "1", "pluginId", "DM"));

        VariableResolver variables = new VariableResolver(Map.of());

        IllegalArgumentException unresolved = assertThrows(IllegalArgumentException.class,
                () -> catalog.connectIr("UNRESOLVED", variables));
        assertTrue(unresolved.getMessage().contains("Unresolved variable"), unresolved.getMessage());

        IllegalArgumentException noTarget = assertThrows(IllegalArgumentException.class,
                () -> catalog.connectIr("NO_TARGET", variables));
        assertTrue(noTarget.getMessage().contains("hostname/port"), noTarget.getMessage());

        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> catalog.connectIr("UNKNOWN_PLUGIN", variables));
        assertTrue(unknown.getMessage().contains("cannot be turned into a JDBC URL"), unknown.getMessage());

        assertFalse(catalog.contains("NOPE"));
        assertThrows(IllegalArgumentException.class, () -> catalog.connectIr("NOPE", variables));
    }
}
