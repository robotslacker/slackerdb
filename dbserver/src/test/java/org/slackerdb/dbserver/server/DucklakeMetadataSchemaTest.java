package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code ducklake_metadata_schema}：多个库共用一个网络元数据服务时，每个库的业务 lake 和系统 lake
 * 都要落在自己的 schema 里，否则会挂载到同一个 DuckLake catalog。
 */
class DucklakeMetadataSchemaTest {

    private static ServerConfiguration lake(String data, String meta, String schema) throws Exception {
        ServerConfiguration c = new ServerConfiguration();
        c.setData(data);
        c.setData_dir(":ducklake:");
        c.setDucklakeMeta(meta);
        c.setDucklakePath("s3://bucket/" + data + "/");
        c.setDucklakeMetadataSchema(schema);
        return c;
    }

    @Test
    @DisplayName("Not set: no METADATA_SCHEMA on the user lake, system lake keeps slackerdb_sys")
    void defaultUnchanged() throws Exception {
        ServerConfiguration c = lake("sales", "postgres:dbname=lake host=pg?user=u", "");
        assertEquals(List.of("X"), DBInstance.userLakeOptions(c, List.of("X")));
        assertEquals("slackerdb_sys", DBInstance.systemMetadataSchema(c));
        assertTrue(DBInstance.buildSystemAttachSql(c, null).contains("METADATA_SCHEMA 'slackerdb_sys'"));
    }

    @Test
    @DisplayName("Set: user lake and system lake each get their own schema")
    void separateSchemas() throws Exception {
        ServerConfiguration sales = lake("sales", "postgres:dbname=lake host=pg?user=u", "sales");
        ServerConfiguration orders = lake("orders", "postgres:dbname=lake host=pg?user=u", "orders");

        String salesSql = DBInstance.buildDucklakeAttachSql(sales.getDucklakeMeta(), sales.getDucklakePath(),
                "sales", false, DBInstance.userLakeOptions(sales, List.of()));
        assertTrue(salesSql.contains("METADATA_SCHEMA 'sales'"), salesSql);
        assertTrue(DBInstance.buildSystemAttachSql(sales, null).contains("METADATA_SCHEMA 'slackerdb_sys_sales'"));
        assertTrue(DBInstance.buildSystemAttachSql(orders, null).contains("METADATA_SCHEMA 'slackerdb_sys_orders'"));
        // moraine 等其他选项保留，schema 在前
        assertEquals(List.of("METADATA_SCHEMA 'sales'", "OPT 1"), DBInstance.userLakeOptions(sales, List.of("OPT 1")));
    }

    @Test
    @DisplayName("Schema names are validated: identifier, length, reserved prefix")
    void validation() throws Exception {
        ServerConfiguration c = new ServerConfiguration();
        assertThrows(ServerException.class, () -> c.setDucklakeMetadataSchema("Sales"));
        assertThrows(ServerException.class, () -> c.setDucklakeMetadataSchema("1abc"));
        assertThrows(ServerException.class, () -> c.setDucklakeMetadataSchema("a'b"));
        assertThrows(ServerException.class, () -> c.setDucklakeMetadataSchema("slackerdb_sys_x"));
        assertThrows(ServerException.class, () -> c.setDucklakeMetadataSchema("a".repeat(50)));
        c.setDucklakeMetadataSchema("a".repeat(49));
        assertEquals(49, c.getDucklakeMetadataSchema().length());
        // 加上系统 lake 的前缀后仍不超过 PostgreSQL 的 63 字节
        assertEquals(63, DBInstance.systemMetadataSchema(c).length());
        c.setDucklakeMetadataSchema("  ");
        assertEquals("", c.getDucklakeMetadataSchema());
    }

    @Test
    @DisplayName("Only network metadata services accept a schema")
    void networkMetadataOnly() throws Exception {
        DBInstance.validateDucklakeConfiguration(lake("sales", "postgres:dbname=lake host=pg?user=u", "sales"));
        DBInstance.validateDucklakeConfiguration(lake("sales", "quack:meta:4054?token=t", "sales"));
        assertThrows(ServerException.class, () -> DBInstance.validateDucklakeConfiguration(
                lake("sales", "/data/sales.ducklake", "sales")));
    }
}
