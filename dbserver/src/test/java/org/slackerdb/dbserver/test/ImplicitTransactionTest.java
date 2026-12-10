package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.server.DBSession;
import org.slackerdb.dbserver.sql.ImplicitTransaction;
import org.slackerdb.dbserver.test.support.PgWireClient;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动提交下普通查询的隐式事务（{@link ImplicitTransaction}）。
 *
 * <p>目的：prepare 与 execute 共用一个 DuckDB 事务，DuckLake 的快照与文件列表只取一次。
 * 这里锁定的是"不改变任何可见行为"：事务状态字节、显式事务、DML、COPY 之外的语句、出错后的会话状态，
 * 以及隐式事务确实在 Parse 时开启、在 Sync 时结束。</p>
 */
public class ImplicitTransactionTest {

    private static DBInstance dbInstance;
    private static int dbPort;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("implicittx");
        cfg.setSqlHistory("OFF");
        cfg.setLog_level("INFO");
        dbInstance = new DBInstance(cfg);
        dbInstance.start();
        dbPort = cfg.getPort();
    }

    @AfterAll
    static void tearDownAll() {
        dbInstance.stop();
    }

    @BeforeEach
    void resetTable() throws Exception {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            st.execute("CREATE OR REPLACE TABLE itx(id INT)");
            st.execute("INSERT INTO itx VALUES (1), (2), (3)");
        }
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + dbPort + "/implicittx", "", "");
    }

    private static PgWireClient newClient() throws Exception {
        return new PgWireClient("127.0.0.1", dbPort, "implicittx", 10_000);
    }

    private static DBSession sessionOf(PgWireClient client) {
        DBSession session = dbInstance.getSession(client.backendPid());
        assertNotNull(session);
        return session;
    }

    private static long count(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM itx")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ---------------------------------------------------------------- 判定

    @Test
    void onlySinglePlainQueriesQualify() {
        assertTrue(ImplicitTransaction.isPlainQuery("SELECT 1"));
        assertTrue(ImplicitTransaction.isPlainQuery("  -- c\n select * from t where id = 1;"));
        assertTrue(ImplicitTransaction.isPlainQuery("/* x */ WITH a AS (SELECT 1) SELECT * FROM a"));
        assertTrue(ImplicitTransaction.isPlainQuery("(SELECT 1) UNION ALL (SELECT 2)"));
        assertTrue(ImplicitTransaction.isPlainQuery("FROM t"));
        assertTrue(ImplicitTransaction.isPlainQuery("VALUES (1)"));
        assertTrue(ImplicitTransaction.isPlainQuery("SELECT ';'"), "分号在字符串里不算多语句");
        assertTrue(ImplicitTransaction.isPlainQuery("SELECT * FROM t WHERE id = $1 AND d > $2"), "参数占位符");

        assertFalse(ImplicitTransaction.isPlainQuery(null));
        assertFalse(ImplicitTransaction.isPlainQuery(""));
        assertFalse(ImplicitTransaction.isPlainQuery("BEGIN"));
        assertFalse(ImplicitTransaction.isPlainQuery("COMMIT"));
        assertFalse(ImplicitTransaction.isPlainQuery("INSERT INTO t SELECT 1"));
        assertFalse(ImplicitTransaction.isPlainQuery("UPDATE t SET a = 1"));
        assertFalse(ImplicitTransaction.isPlainQuery("CREATE TABLE t AS SELECT 1"));
        assertFalse(ImplicitTransaction.isPlainQuery("COPY t FROM STDIN"));
        assertFalse(ImplicitTransaction.isPlainQuery("CALL ducklake_expire_snapshots('lake', older_than => now())"));
        assertFalse(ImplicitTransaction.isPlainQuery("SELECT * FROM ducklake_cleanup_old_files('lake')"));
        assertFalse(ImplicitTransaction.isPlainQuery("SELECT moraine_compact('lake')"));
        assertFalse(ImplicitTransaction.isPlainQuery("SELECT 1; SELECT 2"));
        assertFalse(ImplicitTransaction.isPlainQuery("SELECT 1; INSERT INTO t VALUES (1)"));
        assertFalse(ImplicitTransaction.isPlainQuery("DO $$ BEGIN NULL; END $$"));
    }

    // ---------------------------------------------------------------- 扩展协议

    @Test
    void extendedQueryOpensAtParseAndEndsAtSync() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendParse("", "SELECT id FROM itx ORDER BY id");
            client.sendFlush();
            assertEquals('1', client.readFrame().type);
            assertTrue(session.inImplicitTransaction(), "Parse 一条普通查询之后应当处于隐式事务");
            assertFalse(session.inTransaction(), "隐式事务不是事务块");

            client.sendBind("", "");
            client.sendExecute("", 0);
            client.sendSync();
            var frames = client.readUntilReadyForQuery();
            assertEquals("2DDDCZ", PgWireClient.types(frames));
            assertEquals('I', PgWireClient.readyStatus(frames), "客户端看到的仍是空闲状态");
            assertFalse(session.inImplicitTransaction(), "Sync 之后隐式事务应当结束");
        }
    }

    @Test
    void anOtherStatementInTheSamePipelineCommitsFirst() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendParse("q", "SELECT count(*) FROM itx");
            client.sendParse("w", "INSERT INTO itx VALUES (4)");
            client.sendFlush();
            assertEquals('1', client.readFrame().type);
            assertEquals('1', client.readFrame().type);
            assertFalse(session.inImplicitTransaction(), "INSERT 的 Parse 之前应当已经提交了隐式事务");

            client.sendBind("", "w");
            client.sendExecute("", 0);
            client.sendSync();
            var frames = client.readUntilReadyForQuery();
            assertEquals('I', PgWireClient.readyStatus(frames), PgWireClient.types(frames));
        }
        try (Connection conn = connect()) {
            assertEquals(4, count(conn), "INSERT 照旧自动提交");
        }
    }

    @Test
    void beginAfterAQueryInTheSamePipelineStillWorks() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendParse("q", "SELECT 1");
            client.sendParse("b", "BEGIN");
            client.sendBind("", "b");
            client.sendExecute("", 0);
            client.sendSync();
            var frames = client.readUntilReadyForQuery();
            assertEquals('T', PgWireClient.readyStatus(frames), "BEGIN 应当照常开启事务块：" + PgWireClient.types(frames));
            assertTrue(session.inTransaction());
            assertFalse(session.inImplicitTransaction());

            client.sendQuery("ROLLBACK");
            assertEquals('I', PgWireClient.readyStatus(client.readUntilReadyForQuery()));
        }
    }

    @Test
    void anExecutionErrorRollsBackAndLeavesTheSessionUsable() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendParse("", "SELECT error('boom')");
            client.sendBind("", "");
            client.sendExecute("", 0);
            client.sendSync();
            var frames = client.readUntilReadyForQuery();
            assertTrue(PgWireClient.types(frames).contains("E"), PgWireClient.types(frames));
            assertEquals('I', PgWireClient.readyStatus(frames), "自动提交下的出错不应留下失败的事务块");
            assertFalse(session.inImplicitTransaction());

            client.sendQuery("BEGIN");
            assertEquals('T', PgWireClient.readyStatus(client.readUntilReadyForQuery()), "出错之后应当还能开启事务");
            client.sendQuery("ROLLBACK");
            assertEquals('I', PgWireClient.readyStatus(client.readUntilReadyForQuery()));
        }
    }

    @Test
    void aParseErrorRollsBack() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendParse("", "SELECT * FROM no_such_table");
            client.sendSync();
            var frames = client.readUntilReadyForQuery();
            assertTrue(PgWireClient.types(frames).contains("E"));
            assertEquals('I', PgWireClient.readyStatus(frames));
            assertFalse(session.inImplicitTransaction());
        }
    }

    // ---------------------------------------------------------------- 简单协议

    @Test
    void simpleQueryEndsItsImplicitTransaction() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendQuery("SELECT count(*) FROM itx");
            var frames = client.readUntilReadyForQuery();
            assertEquals("TDCZ", PgWireClient.types(frames));
            assertEquals('I', PgWireClient.readyStatus(frames));
            assertFalse(session.inImplicitTransaction());

            client.sendQuery("SELECT error('boom')");
            frames = client.readUntilReadyForQuery();
            assertTrue(PgWireClient.types(frames).contains("E"));
            assertEquals('I', PgWireClient.readyStatus(frames));
            assertFalse(session.inImplicitTransaction());
        }
    }

    @Test
    void aSimpleQueryAfterAnUnsyncedParseCommitsIt() throws Exception {
        try (PgWireClient client = newClient()) {
            DBSession session = sessionOf(client);
            client.sendParse("", "SELECT 1");
            client.sendFlush();
            assertEquals('1', client.readFrame().type);
            assertTrue(session.inImplicitTransaction());
            client.sendQuery("BEGIN");
            assertEquals('T', PgWireClient.readyStatus(client.readUntilReadyForQuery()));
            client.sendQuery("ROLLBACK");
            assertEquals('I', PgWireClient.readyStatus(client.readUntilReadyForQuery()));
        }
    }

    // ---------------------------------------------------------------- 驱动视角

    @Test
    void jdbcTransactionsAndBatchesBehaveAsBefore() throws Exception {
        try (Connection conn = connect()) {
            // 自动提交：查询、写入
            assertEquals(3, count(conn));
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO itx VALUES (?)")) {
                for (int i = 10; i < 20; i++) {
                    ps.setInt(1, i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            assertEquals(13, count(conn));

            // 显式事务：查询之后写入，回滚后写入不生效
            conn.setAutoCommit(false);
            assertEquals(13, count(conn));
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT INTO itx VALUES (99)");
            }
            assertEquals(14, count(conn));
            conn.rollback();
            assertEquals(13, count(conn));
            conn.commit();
            conn.setAutoCommit(true);

            // 同一条语句反复执行（pgjdbc 第 5 次起改用服务端预备语句，只发 Bind/Execute）
            try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM itx WHERE id >= ?")) {
                for (int i = 0; i < 8; i++) {
                    ps.setInt(1, 10);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        assertEquals(10, rs.getLong(1));
                    }
                }
            }
            // 失败的查询之后，自动提交的写入照常生效
            try (Statement st = conn.createStatement()) {
                assertThrows(SQLException.class, () -> st.executeQuery("SELECT error('boom')"));
                st.execute("INSERT INTO itx VALUES (100)");
            }
        }
        try (Connection other = connect()) {
            assertEquals(14, count(other), "其他会话应当看到已提交的写入");
        }
    }
}
