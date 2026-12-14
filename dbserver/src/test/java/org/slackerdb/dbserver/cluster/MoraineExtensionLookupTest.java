package org.slackerdb.dbserver.cluster;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.common.exceptions.ServerException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/** 集群模式只加载 extension_dir 下已有的 moraine，不安装。 */
class MoraineExtensionLookupTest {

    @Test
    void a_missing_extension_names_where_it_is_expected(@TempDir Path dir) {
        ServerException e = assertThrows(ServerException.class, () -> MoraineCluster.moraineExtension(dir.toString()));
        assertTrue(e.getMessage().contains(dir.toString()), e.getMessage());
        assertTrue(e.getMessage().contains("moraine.duckdb_extension does not exist"), e.getMessage());
    }

    @Test
    void the_extension_is_found_in_the_duckdb_layout(@TempDir Path dir) throws Exception {
        String version;
        String platform;
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT version(), (SELECT platform FROM pragma_platform())")) {
            rs.next();
            version = rs.getString(1);
            platform = rs.getString(2);
        }
        Path file = dir.resolve(version).resolve(platform).resolve("moraine.duckdb_extension");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "not a real extension");
        assertEquals(file.toString(), MoraineCluster.moraineExtension(dir.toString()));
    }
}
