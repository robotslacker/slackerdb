package org.slackerdb.dbdesk.access.profile;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DbDeskProfileTest {

    @Test
    @DisplayName("managementUrl: 直连时没有路径，经代理时带 /<别名>")
    void managementUrlIncludesPath() {
        DbDeskProfile direct = new DbDeskProfile("local", "127.0.0.1", 4409, 8409, "m0");
        assertEquals("http://127.0.0.1:8409", direct.managementUrl());
        assertNull(direct.managementPath());

        DbDeskProfile viaProxy = new DbDeskProfile("proxy", "127.0.0.1", 4409, 8409, "sales", "/sales");
        assertEquals("http://127.0.0.1:8409/sales", viaProxy.managementUrl());
    }

    @Test
    @DisplayName("managementPath: 自动补前导斜杠、去掉尾部斜杠")
    void pathIsNormalized() {
        assertEquals("/sales", profile("/sales").managementPath());
        assertEquals("/sales", profile("sales").managementPath());
        assertEquals("/sales", profile("/sales/").managementPath());
        assertEquals("/a/b", profile("/a/b/").managementPath());
        assertNull(profile("/").managementPath());
        assertNull(profile("  ").managementPath());
    }

    @Test
    @DisplayName("managementPath: 拒绝路径穿越、查询串与空白")
    void invalidPathIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> profile("/a/../b"));
        assertThrows(IllegalArgumentException.class, () -> profile("/a?x=1"));
        assertThrows(IllegalArgumentException.class, () -> profile("/a b"));
    }

    @Test
    @DisplayName("managementPath: 有路径必须有管理端口")
    void pathRequiresPort() {
        assertThrows(IllegalArgumentException.class,
                () -> new DbDeskProfile("x", "127.0.0.1", 4409, null, "m0", "/m0"));
    }

    @Test
    @DisplayName("withAlias: 改别名不会丢掉管理口路径")
    void withAliasKeepsPath() {
        DbDeskProfile renamed = profile("/sales").withAlias("报表库");
        assertEquals("报表库", renamed.alias());
        assertEquals("/sales", renamed.managementPath());
        assertEquals("http://127.0.0.1:8409/sales", renamed.managementUrl());
    }

    @Test
    @DisplayName("jdbcUrl: 路径不影响 SQL 连接串")
    void jdbcUrlIsUnchanged() {
        assertEquals("jdbc:postgresql://127.0.0.1:4409/sales", profile("/sales").jdbcUrl());
    }

    private static DbDeskProfile profile(String path) {
        return new DbDeskProfile("p", "127.0.0.1", 4409, 8409, "sales", path);
    }
}
