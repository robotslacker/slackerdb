package org.slackerdb.dbsyncer.source;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 源表结构（由 JDBC 元数据/系统表读取）。 */
public final class SourceTable {

    public final String schema;
    public final String table;
    public final String dbType;
    public final List<SourceColumn> columns = new ArrayList<>();
    public final List<String> primaryKey = new ArrayList<>();

    public SourceTable(String schema, String table, String dbType) {
        this.schema = schema;
        this.table = table;
        this.dbType = dbType;
    }

    public SourceColumn column(String name) {
        for (SourceColumn column : columns) {
            if (column.name.equalsIgnoreCase(name)) {
                return column;
            }
        }
        return null;
    }

    public SourceColumn requiredColumn(String name) {
        SourceColumn column = column(name);
        if (column == null) {
            throw new IllegalArgumentException("column [" + name + "] not found in " + schema + "." + table);
        }
        return column;
    }

    public boolean hasPrimaryKey() {
        return !primaryKey.isEmpty();
    }

    public String qualifiedName() {
        return schema + "." + table;
    }

    public static final class SourceColumn {
        public final String name;
        public final String typeName;
        public final int jdbcType;
        public final int size;
        public final int decimalDigits;
        public final boolean nullable;
        public boolean generated;
        public String typeDefinition;
        public String characterSet;
        /** PostgreSQL pg_type OID；运行期由 Relation 消息补齐。 */
        public int pgTypeOid;

        public SourceColumn(String name, String typeName, int jdbcType, int size, int decimalDigits,
                            boolean nullable) {
            this.name = name;
            this.typeName = typeName == null ? "" : typeName;
            this.jdbcType = jdbcType;
            this.size = size;
            this.decimalDigits = decimalDigits;
            this.nullable = nullable;
        }

        public static List<SourceColumn> from(ResultSet rs) throws SQLException {
            List<SourceColumn> columns = new ArrayList<>();
            while (rs.next()) {
                columns.add(new SourceColumn(
                        rs.getString("COLUMN_NAME"),
                        rs.getString("TYPE_NAME"),
                        rs.getInt("DATA_TYPE"),
                        rs.getInt("COLUMN_SIZE"),
                        rs.getInt("DECIMAL_DIGITS"),
                        rs.getInt("NULLABLE") != java.sql.DatabaseMetaData.columnNoNulls
                ));
            }
            return columns;
        }
    }

    public Map<String, Object> mapByName(Map<String, Object> sourceRow) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : sourceRow.entrySet()) {
            SourceColumn column = column(entry.getKey());
            if (column != null) {
                result.put(column.name, entry.getValue());
            }
        }
        return result;
    }
}
