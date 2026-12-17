package org.slackerdb.dbsyncer.model;

import org.junit.jupiter.api.Test;

import java.sql.Types;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TypeMapperTest {

    @Test
    void mapsPostgresTypes() {
        assertEquals("BIGINT", TypeMapper.map("postgres", column("int8", Types.BIGINT, 0, 0)));
        assertEquals("DECIMAL(10,2)", TypeMapper.map("postgres", column("numeric", Types.NUMERIC, 10, 2)));
        assertEquals("TIMESTAMP WITH TIME ZONE", TypeMapper.map("postgres", column("timestamptz", Types.TIMESTAMP, 0, 0)));
        assertEquals("JSON", TypeMapper.map("postgres", column("jsonb", Types.OTHER, 0, 0)));
        assertEquals("BLOB", TypeMapper.map("postgres", column("bytea", Types.BINARY, 0, 0)));
        assertEquals("VARCHAR", TypeMapper.map("postgres", column("text", Types.VARCHAR, 0, 0)));
    }

    @Test
    void mapsMySqlTypes() {
        assertEquals("TINYINT", TypeMapper.map("mysql", column("tinyint", Types.TINYINT, 3, 0)));
        assertEquals("INTEGER", TypeMapper.map("mysql", column("mediumint", Types.INTEGER, 0, 0)));
        SourceTable.SourceColumn unsigned = column("bigint", Types.BIGINT, 0, 0);
        unsigned.typeDefinition = "bigint unsigned";
        assertEquals("DECIMAL(20,0)", TypeMapper.map("mysql", unsigned));
        assertEquals("JSON", TypeMapper.map("mysql", column("json", Types.LONGVARCHAR, 0, 0)));
        assertEquals("VARCHAR", TypeMapper.map("mysql", column("enum", Types.CHAR, 0, 0)));
    }

    /** JDBC 元数据给的 TYPE_NAME 不可靠：以列定义为准（对应类型矩阵 T6/T7）。 */
    @Test
    void mysqlUsesTheColumnDefinitionNotTheJdbcTypeName() {
        assertEquals("INTEGER", TypeMapper.map("mysql", mysql("SMALLINT UNSIGNED", Types.INTEGER, "smallint unsigned")));
        assertEquals("BIGINT", TypeMapper.map("mysql", mysql("INT UNSIGNED", Types.INTEGER, "int unsigned")));
        assertEquals("DECIMAL(20,0)", TypeMapper.map("mysql",
                mysql("BIGINT UNSIGNED", Types.BIGINT, "bigint(20) unsigned zerofill")));
        assertEquals("TINYINT", TypeMapper.map("mysql", mysql("BIT", Types.BIT, "tinyint(1)")));
        assertEquals("SMALLINT", TypeMapper.map("mysql", mysql("YEAR", Types.DATE, "year")));
        assertEquals("TIMESTAMP WITH TIME ZONE", TypeMapper.map("mysql", mysql("TIMESTAMP", Types.TIMESTAMP, "timestamp(3)")));
        assertEquals("TIMESTAMP", TypeMapper.map("mysql", mysql("DATETIME", Types.TIMESTAMP, "datetime(6)")));
        assertEquals("VARCHAR", TypeMapper.map("mysql", mysql("TIME", Types.TIME, "time(3)")));
        assertEquals("BLOB", TypeMapper.map("mysql", mysql("GEOMCOLLECTION", Types.BINARY, "geomcollection")));
        // binlog DDL 路径：typeName 直接是 DDL 里的类型文本
        assertEquals("BIGINT", TypeMapper.map("mysql", mysql("int unsigned", Types.OTHER, "int unsigned")));
    }

    private static SourceTable.SourceColumn mysql(String typeName, int jdbcType, String definition) {
        SourceTable.SourceColumn column = column(typeName, jdbcType, 0, 0);
        column.typeDefinition = definition;
        return column;
    }

    private static SourceTable.SourceColumn column(String type, int jdbcType, int size, int digits) {
        return new SourceTable.SourceColumn("c", type, jdbcType, size, digits);
    }
}
