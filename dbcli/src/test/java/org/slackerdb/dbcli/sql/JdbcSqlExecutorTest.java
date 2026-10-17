package org.slackerdb.dbcli.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbcli.assertion.ResultModel;
import org.slackerdb.dbcli.common.CommandOutcome;
import org.slackerdb.dbcli.script.SqlAnalyzer;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JDBC 执行层的 hermetic 测试：**不连数据库**，只锁"IR → URL"的拼法、会话动作的文案、
 * 以及"没连上时的契约"（{@code execute} 给 {@code errorCode=1} 而不是抛异常）。
 *
 * <p>真实的往返行为由 {@code JdbcChannelIntegrationTest} 与
 * {@code ScriptEngineIntegrationTest}（gated）覆盖。</p>
 */
class JdbcSqlExecutorTest {

    @Test
    @DisplayName("IR → URL：host/port/service 拼成 jdbc:slackerdb://host:port/service")
    void urlFromHostPortService() {
        assertEquals("jdbc:slackerdb://127.0.0.1:43175/db1",
                JdbcSqlExecutor.buildUrl(Map.of("driver", "jdbc",
                        "host", "127.0.0.1", "port", "43175", "service", "db1")));
    }

    @Test
    @DisplayName("IR → URL：缺 port / 缺 service 的形态")
    void urlWithoutPortOrService() {
        assertEquals("jdbc:slackerdb://dbhost/db1",
                JdbcSqlExecutor.buildUrl(Map.of("host", "dbhost", "service", "db1")));
        assertEquals("jdbc:slackerdb://dbhost:5432/",
                JdbcSqlExecutor.buildUrl(Map.of("host", "dbhost", "port", "5432")));
    }

    @Test
    @DisplayName("IR → URL：parameters 接成查询参数（保持脚本里的顺序）")
    void urlWithParameters() {
        assertEquals("jdbc:slackerdb://dbhost:1/db1?timeout=30&mode=read",
                JdbcSqlExecutor.buildUrl(Map.of(
                        "host", "dbhost", "port", "1", "service", "db1",
                        "parameters", List.of(
                                Map.of("parameterName", "timeout", "parameterValue", "30"),
                                Map.of("parameterName", "mode", "parameterValue", "read")))));
    }

    @Test
    @DisplayName("IR → URL：带 jdbc:slackerdb: 前缀的 IR 被明确拒绝（给出该写什么）")
    void jdbcPrefixIsRejected() {
        SqlExecutorException failure = assertThrows(SqlExecutorException.class,
                () -> JdbcSqlExecutor.buildUrl(Map.of("driver", "jdbc", "driverSchema", "slackerdb",
                        "host", "127.0.0.1", "port", "43175", "service", "db1")));

        assertEquals("Do not use the jdbc:slackerdb: prefix in _connect; "
                + "write <host>[:<port>][/<service>].", failure.getMessage());
    }

    @Test
    @DisplayName("IR → URL：不支持的 schema / 没有 host 都给可读错误（含 _connect /mem 的现状）")
    void urlErrors() {
        SqlExecutorException schema = assertThrows(SqlExecutorException.class,
                () -> JdbcSqlExecutor.buildUrl(Map.of("driverSchema", "postgresql", "host", "h")));
        assertTrue(schema.getMessage().contains("Unsupported JDBC driver schema"), schema.getMessage());
        assertTrue(schema.getMessage().contains("<host>[:<port>][/<service>]"), schema.getMessage());

        SqlExecutorException noHost = assertThrows(SqlExecutorException.class,
                () -> JdbcSqlExecutor.buildUrl(Map.of()));
        assertTrue(noHost.getMessage().contains("needs a host"), noHost.getMessage());
    }

    @Test
    @DisplayName("_connect /mem：语法里不再有本地内存库分支——解析即失败，IR 里也没有 localService")
    void localMemoryIsGone() {
        SqlAnalyzer.Result result = SqlAnalyzer.analyze("_connect /mem");

        assertEquals(1, result.errorCode(), "/mem 这种写法已从语法删除，应当报错: " + result.errorMsg());
        assertEquals("CONNECT", result.parsedObject().get("name"));
        assertFalse(result.parsedObject().containsKey("localService"),
                "IR 里不该再有 localService: " + result.parsedObject());
        assertFalse(result.parsedObject().containsKey("host"),
                "也不该凭空认出一个 host: " + result.parsedObject());
        // 引擎侧同样没有"本地服务"这条路径：没有 host 就是可读错误
        SqlExecutorException failure = assertThrows(SqlExecutorException.class,
                () -> JdbcSqlExecutor.buildUrl(result.parsedObject()));
        assertTrue(failure.getMessage().contains("_connect needs a host"), failure.getMessage());
    }

    @Test
    @DisplayName("_CONNECT 的 IR 直接喂给 buildUrl（无 scheme 写法；username 保留引号的约定）")
    void urlFromRealIr() {
        SqlAnalyzer.Result result = SqlAnalyzer.analyze("_connect main@127.0.0.1:43175/db1");

        assertEquals(0, result.errorCode());
        assertFalse(result.parsedObject().containsKey("driverSchema"),
                "无 scheme 的写法不该有 driverSchema: " + result.parsedObject());
        assertEquals("jdbc:slackerdb://127.0.0.1:43175/db1", JdbcSqlExecutor.buildUrl(result.parsedObject()));
        // §4.2 第 7 条：username **保留引号**（这里没写引号，所以就是 main）
        assertEquals("main", result.parsedObject().get("username"));
    }

    @Test
    @DisplayName("没连上：execute 返回 errorCode=1 + lastError='Not connected.'（不抛异常）")
    void executeWithoutConnection() {
        JdbcSqlExecutor executor = new JdbcSqlExecutor();

        assertFalse(executor.isConnected());
        ResultModel model = executor.execute("select 1");

        assertEquals(1, model.errorCode());
        assertNull(model.status());
        assertEquals("Not connected.", executor.lastError());
        assertTrue(model.rows().isEmpty());
    }

    @Test
    @DisplayName("_SESSION：未连接时的 save/saveurl、未知名字的 restore/release 都给错误而不是异常")
    void sessionErrors() {
        JdbcSqlExecutor executor = new JdbcSqlExecutor();

        List<CommandOutcome> save = executor.session("SAVE", "main");
        assertInstanceOf(CommandOutcome.Error.class, save.get(0));
        assertEquals("Session is not connected.", ((CommandOutcome.Error) save.get(0)).message());

        List<CommandOutcome> restore = executor.session("RESTORE", "nope");
        assertInstanceOf(CommandOutcome.Error.class, restore.get(0));
        assertEquals("Session [nope] not found.", ((CommandOutcome.Error) restore.get(0)).message());

        List<CommandOutcome> release = executor.session("RELEASE", "nope");
        assertInstanceOf(CommandOutcome.Error.class, release.get(0));

        List<CommandOutcome> unknown = executor.session("WHAT", "x");
        assertInstanceOf(CommandOutcome.Error.class, unknown.get(0));
    }

    @Test
    @DisplayName("_SESSION SHOW：标题状态行 + name/url/current 结果集（未连接时为空表）")
    void sessionShowShape() {
        JdbcSqlExecutor executor = new JdbcSqlExecutor();

        List<CommandOutcome> outcomes = executor.session("SHOW", null);

        assertEquals(2, outcomes.size());
        assertEquals("Current sessions:", ((CommandOutcome.Status) outcomes.get(0)).text());
        CommandOutcome.Table table = assertInstanceOf(CommandOutcome.Table.class, outcomes.get(1));
        assertEquals(List.of("name", "url", "current"), table.headers());
        assertTrue(table.rows().isEmpty());
    }

    @Test
    @DisplayName("连接失败（schema 不认识）在碰网络之前就抛可读异常")
    void connectFailsBeforeTouchingTheNetwork() {
        JdbcSqlExecutor executor = new JdbcSqlExecutor();

        SqlExecutorException failure = assertThrows(SqlExecutorException.class,
                () -> executor.connect(Map.of("driverSchema", "postgresql", "host", "127.0.0.1")));

        assertTrue(failure.getMessage().contains("Unsupported JDBC driver schema"), failure.getMessage());
        assertFalse(executor.isConnected());
    }

    @Test
    @DisplayName("驱动类常量就是项目自带驱动（客户端只用它）")
    void bundledDriverConstant() {
        assertEquals("org.slackerdb.jdbc.Driver", JdbcSqlExecutor.BUNDLED_DRIVER_CLASS);
    }
}
