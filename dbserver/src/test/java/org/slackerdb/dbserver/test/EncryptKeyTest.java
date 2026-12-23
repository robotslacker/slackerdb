package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.sql.EncryptKeySql;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 加密密钥含特殊字符：语句方式与系统属性方式得到的必须是同一把密钥。 */
class EncryptKeyTest {

    private static final String PROPERTY = "SLACKERDB_ENCKEYDB_KEY";

    @TempDir
    Path dir;

    private DBInstance start() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("enckeydb");
        cfg.setData_dir(dir.toString());
        cfg.setDataEncrypt(true);
        cfg.setLog_level("WARN");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        return instance;
    }

    private static Connection connect(DBInstance instance) throws SQLException {
        return DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + instance.serverConfiguration.getPort() + "/enckeydb", "", "");
    }

    @Test
    void parse() {
        assertEquals("abc_1", EncryptKeySql.parse("alter database mem set encrypt key abc_1").key());
        assertEquals("abc", EncryptKeySql.parse("ALTER DATABASE mem SET Encrypt Key abc ;\n").key());
        assertEquals("k'e;y -1", EncryptKeySql.parse("alter database mem set encrypt key 'k''e;y -1';").key());
        assertEquals("mem", EncryptKeySql.parse("alter database mem set encrypt key 'x'").database());
        for (String bad : new String[]{"my-key", "k'ey", "'k'ey'", "'abc", "''", "a b", ""}) {
            assertNull(EncryptKeySql.parse("alter database mem set encrypt key " + bad), bad);
        }
    }

    @Test
    void quotedKeyFromStatementMatchesProperty() throws Exception {
        DBInstance instance = start();
        try {
            try (Connection connection = connect(instance); Statement statement = connection.createStatement()) {
                assertThrows(SQLException.class,
                        () -> statement.execute("alter database enckeydb set encrypt key my-key"));
                assertTrue(instance.instanceSuspendForSecretKey, "a malformed key must not be truncated and used");
            }
            try (Connection connection = connect(instance); Statement statement = connection.createStatement()) {
                statement.execute("alter database enckeydb set encrypt key 'my-k''ey'");
            }
            try (Connection connection = connect(instance); Statement statement = connection.createStatement()) {
                statement.execute("create table t as select 42 as v");
            }
        } finally {
            instance.stop();
        }

        System.setProperty(PROPERTY, "my-k'ey");
        try {
            instance = start();
            try (Connection connection = connect(instance); Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("select v from t")) {
                assertTrue(rs.next());
                assertEquals(42, rs.getInt(1));
            } finally {
                instance.stop();
            }
        } finally {
            System.clearProperty(PROPERTY);
        }
    }
}
