package org.slackerdb.dbsyncer.target;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DuckDbDdlGeneratorTest {

    @Test
    void comparesTargetSchemaColumnsAndTypes() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA sync");
                statement.execute("CREATE TABLE sync.t (id BIGINT, name VARCHAR)");
            }
            TargetTable expected = new TargetTable("memory", "sync", "t");
            expected.add(new TargetTable.TargetColumn("id", "BIGINT", "id", null));
            expected.add(new TargetTable.TargetColumn("name", "VARCHAR", "name", null));
            assertTrue(DuckDbDdlGenerator.schemaMismatch(connection, expected).isEmpty());

            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE sync.t ADD COLUMN extra INTEGER");
            }
            List<String> extra = DuckDbDdlGenerator.schemaMismatch(connection, expected);
            assertEquals(1, extra.size());
            assertTrue(extra.get(0).contains("extra column"), extra.toString());

            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE sync.t DROP COLUMN name");
            }
            List<String> missing = DuckDbDdlGenerator.schemaMismatch(connection, expected);
            assertTrue(missing.stream().anyMatch(value -> value.contains("missing column name")),
                    missing.toString());

            TargetTable absent = new TargetTable("memory", "sync", "absent");
            assertEquals(List.of("table missing"), DuckDbDdlGenerator.schemaMismatch(connection, absent));
        }
    }
}
