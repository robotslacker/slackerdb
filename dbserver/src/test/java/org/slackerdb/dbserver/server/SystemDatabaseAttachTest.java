package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import java.io.File;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 系统库（catalog {@code sys}）的挂载 SQL：存放位置随实例模式变化，且总是读写挂载。
 */
class SystemDatabaseAttachTest {

    private static ServerConfiguration config(String data, String dataDir) throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setData(data);
        configuration.setData_dir(dataDir);
        return configuration;
    }

    @Test
    @DisplayName("No data or :memory: data_dir → in-memory system database")
    void memoryInstances() throws Exception {
        assertEquals("ATTACH ':memory:' AS \"sys\"",
                DBInstance.buildSystemAttachSql(config("", "/tmp"), null));
        assertEquals("ATTACH ':memory:' AS \"sys\"",
                DBInstance.buildSystemAttachSql(config("demo", ":memory:"), null));
    }

    @Test
    @DisplayName("Local instance → <data_dir>/<data>.sysaux.db, read-write even when the instance is read-only")
    void localFile(@TempDir Path dir) throws Exception {
        ServerConfiguration configuration = config("demo", dir.toString());
        configuration.setAccess_mode("READ_ONLY");
        String expectedFile = new File(dir.toFile(), "demo.sysaux.db").getAbsolutePath();
        String sql = DBInstance.buildSystemAttachSql(configuration, null);
        assertEquals("ATTACH '" + expectedFile + "' AS \"sys\"", sql);
        assertFalse(sql.contains("READ_ONLY"));
    }

    @Test
    @DisplayName("Encrypted local instance → system database uses the same key")
    void encryptedLocalFile(@TempDir Path dir) throws Exception {
        ServerConfiguration configuration = config("demo", dir.toString());
        configuration.setDataEncrypt(true);
        String sql = DBInstance.buildSystemAttachSql(configuration, "k'ey");
        assertTrue(sql.endsWith("(ENCRYPTION_KEY 'k''ey')"), sql);
    }

    @Test
    @DisplayName("Local DuckLake metadata file → sibling *_sys file and _sys/ data path")
    void ducklakeLocalMetadata() throws Exception {
        ServerConfiguration configuration = config("lake", ":ducklake:");
        configuration.setDucklakeMeta("/data/meta.ducklake");
        configuration.setDucklakePath("/data/lake");
        configuration.setAccess_mode("READ_ONLY");
        assertEquals("ATTACH 'ducklake:/data/meta_sys.ducklake' AS \"sys\" (DATA_PATH '/data/lake/_sys/')",
                DBInstance.buildSystemAttachSql(configuration, null));
    }

    @Test
    @DisplayName("Network DuckLake metadata → same service, separate METADATA_SCHEMA")
    void ducklakeNetworkMetadata() throws Exception {
        ServerConfiguration configuration = config("lake", ":ducklake:");
        configuration.setDucklakeMeta("quack:meta-host:4054?token=abc");
        configuration.setDucklakePath("s3://bucket/lake/");
        String sql = DBInstance.buildSystemAttachSql(configuration, null);
        assertTrue(sql.startsWith("ATTACH 'ducklake:quack:meta-host:4054' AS \"sys\" ("), sql);
        assertTrue(sql.contains("DATA_PATH 's3://bucket/lake/_sys/'"), sql);
        assertTrue(sql.contains("METADATA_SCHEMA 'slackerdb_sys'"), sql);
        assertFalse(sql.contains("READ_ONLY"), sql);
    }

    @Test
    @DisplayName("Only local files can be deferred: memory, network and prefixed metadata have no file to check")
    void systemLocalFile() throws Exception {
        assertNull(DBInstance.systemLocalFile(config("demo", ":memory:")));
        assertEquals(new File("/d", "demo.sysaux.db"), DBInstance.systemLocalFile(config("demo", "/d")));
        ServerConfiguration lake = config("lake", ":ducklake:");
        lake.setDucklakeMeta("/data/meta.ducklake");
        assertEquals(new File("/data/meta_sys.ducklake"), DBInstance.systemLocalFile(lake));
        lake.setDucklakeMeta("C:/data/meta.ducklake");
        assertEquals(new File("C:/data/meta_sys.ducklake"), DBInstance.systemLocalFile(lake));
        for (String meta : new String[]{"quack:h:4054", "postgres:dbname=x", "sqlite:/a/meta.db", "moraine:s3://b/c"}) {
            lake.setDucklakeMeta(meta);
            assertNull(DBInstance.systemLocalFile(lake), meta);
        }
    }

    @Test
    @DisplayName("Deriving the system lake metadata path")
    void systemDucklakeMeta() {
        assertEquals("/a/meta_sys.ducklake", DBInstance.systemDucklakeMeta("/a/meta.ducklake"));
        assertEquals("/a/meta_sys.ducklake", DBInstance.systemDucklakeMeta("ducklake:/a/meta.ducklake"));
        assertEquals("/a.dir/meta_sys", DBInstance.systemDucklakeMeta("/a.dir/meta"));
        assertEquals("sqlite:/a/meta_sys.db", DBInstance.systemDucklakeMeta("sqlite:/a/meta.db"));
        assertEquals("postgres:dbname=lake?user=u", DBInstance.systemDucklakeMeta("postgres:dbname=lake?user=u"));
    }

    @Test
    @DisplayName("Deriving the system lake data path")
    void systemDucklakePath() {
        assertEquals("", DBInstance.systemDucklakePath(""));
        assertEquals("/lake/_sys/", DBInstance.systemDucklakePath("/lake"));
        assertEquals("/lake/_sys/", DBInstance.systemDucklakePath("/lake/"));
    }
}
