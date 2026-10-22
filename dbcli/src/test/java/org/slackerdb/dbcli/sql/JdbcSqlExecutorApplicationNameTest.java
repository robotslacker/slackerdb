package org.slackerdb.dbcli.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约 L-1：连接时带上 {@code application_name=slackerdb-dbcli/<ver>}，
 * 服务端的会话面板才能认出"这条连接来自 dbcli"。
 */
class JdbcSqlExecutorApplicationNameTest {

    @Test
    @DisplayName("pgwire URL 自动追加 ApplicationName")
    void appendsApplicationNameForPgwire() {
        String url = JdbcSqlExecutor.withApplicationName("jdbc:postgresql://127.0.0.1:4409/m0");
        assertTrue(url.startsWith("jdbc:postgresql://127.0.0.1:4409/m0?ApplicationName=slackerdb-dbcli/"),
                "应追加 ApplicationName，实际：" + url);
    }

    @Test
    @DisplayName("已有查询串时用 & 连接")
    void appendsWithAmpersandWhenQueryPresent() {
        String url = JdbcSqlExecutor.withApplicationName("jdbc:postgresql://h:5432/db?sslmode=disable");
        assertTrue(url.contains("sslmode=disable&ApplicationName="), "应用 & 拼接，实际：" + url);
    }

    @Test
    @DisplayName("用户自己指定过就不覆盖（大小写不敏感）")
    void keepsUserProvidedApplicationName() {
        String original = "jdbc:postgresql://h:5432/db?applicationname=mine";
        assertEquals(original, JdbcSqlExecutor.withApplicationName(original));
    }

    @Test
    @DisplayName("jdbc:slackerdb://（dbcli 自己的默认形态）同样追加 ApplicationName")
    void appendsApplicationNameForSlackerdbUrl() {
        String url = JdbcSqlExecutor.withApplicationName("jdbc:slackerdb://127.0.0.1:4409/m0");
        assertTrue(url.startsWith("jdbc:slackerdb://127.0.0.1:4409/m0?ApplicationName=slackerdb-dbcli/"),
                "dbcli 默认就走 jdbc:slackerdb://，不追加的话 L-1 对 dbcli 等于没做，实际：" + url);
    }

    @Test
    @DisplayName("slackerdb 形态下用户自己指定过也不覆盖")
    void keepsUserProvidedApplicationNameForSlackerdbUrl() {
        String original = "jdbc:slackerdb://h:5432/db?ApplicationName=mine";
        assertEquals(original, JdbcSqlExecutor.withApplicationName(original));
        String lowerCaseProvided = "jdbc:slackerdb://h:5432/db?applicationname=mine";
        assertEquals(lowerCaseProvided, JdbcSqlExecutor.withApplicationName(lowerCaseProvided));
    }

    @Test
    @DisplayName("非 pgwire URL 不追加（别的驱动不认识这个参数）")
    void ignoresNonPgwireUrls() {
        assertEquals("jdbc:duckdb:", JdbcSqlExecutor.withApplicationName("jdbc:duckdb:"));
        assertEquals(null, JdbcSqlExecutor.withApplicationName(null));
    }
}
