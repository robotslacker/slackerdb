package org.slackerdb.dbsyncer.model;


import java.sql.Types;
import java.util.Locale;

/**
 * 源类型 → DuckDB 类型。只输出受控的白名单类型，绝不直接拼接源库类型字符串。
 */
public final class TypeMapper {

    private TypeMapper() {
    }

    public static String map(String dbType, SourceTable.SourceColumn column) {
        boolean mysql = "mysql".equalsIgnoreCase(dbType);
        String base = mysql ? mysqlBaseType(column) : baseType(column.typeName);
        boolean unsigned = column.typeDefinition != null
                && column.typeDefinition.toLowerCase(Locale.ROOT).contains("unsigned");

        if (unsigned) {
            return switch (base) {
                case "tinyint" -> "SMALLINT";
                case "smallint", "mediumint" -> "INTEGER";
                case "int", "integer" -> "BIGINT";
                case "bigint" -> "DECIMAL(20,0)";
                default -> fallback(column.jdbcType);
            };
        }

        return switch (base) {
            case "bool", "boolean" -> "BOOLEAN";
            case "bit" -> bitType(column);
            case "tinyint" -> "TINYINT";
            case "int2", "smallint", "smallserial", "year" -> "SMALLINT";
            case "int4", "integer", "int", "serial", "mediumint" -> "INTEGER";
            case "int8", "bigint", "bigserial" -> "BIGINT";
            case "numeric", "decimal", "number" -> decimal(column);
            case "float4", "real", "float" -> "FLOAT";
            case "float8", "double", "double precision" -> "DOUBLE";
            case "money" -> "DECIMAL(19,2)";
            case "char", "bpchar", "character", "varchar", "character varying", "text", "tinytext",
                 "mediumtext", "longtext", "name", "citext", "enum", "set", "xml", "inet", "cidr",
                 "macaddr", "macaddr8", "tsvector", "tsquery", "hstore", "ltree", "unknown", "timetz",
                 "time with time zone", "interval" -> "VARCHAR";
            case "date" -> "DATE";
            case "time" -> mysql ? "VARCHAR" : "TIME";
            // MySQL TIMESTAMP 是绝对时刻（按 UTC 存储），DATETIME 才是墙钟时间。
            case "timestamp" -> mysql ? "TIMESTAMP WITH TIME ZONE" : "TIMESTAMP";
            case "datetime" -> "TIMESTAMP";
            case "timestamptz", "timestamp with time zone" -> "TIMESTAMP WITH TIME ZONE";
            // PostgreSQL 的几何类型（point、polygon …）是文本；MySQL 的空间类型是 WKB 二进制
            case "point", "polygon" -> mysql ? "BLOB" : "VARCHAR";
            case "line", "lseg", "box", "path", "circle" -> "VARCHAR";
            case "bytea", "binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob", "geometry", "geography",
                 "linestring", "multipoint", "multilinestring", "multipolygon",
                 "geometrycollection", "geomcollection" -> "BLOB";
            case "json", "jsonb" -> "JSON";
            case "uuid", "uniqueidentifier" -> "UUID";
            default -> {
                if (base.startsWith("_") || base.endsWith("[]") || base.contains("array")) {
                    yield "VARCHAR";
                }
                yield fallback(column.jdbcType);
            }
        };
    }

    /**
     * MySQL 列的基础类型（小写、不带长度和修饰）：取列定义 {@code information_schema.columns.column_type}
     * （或 binlog DDL 里的类型文本）的第一个词。
     *
     * <p>不用 JDBC 的 {@code TYPE_NAME}：驱动会返回 {@code SMALLINT UNSIGNED} 这样带后缀的名字，
     * 并且默认（{@code tinyInt1isBit=true}）把 {@code TINYINT(1)} 报成 {@code BIT}。</p>
     */
    public static String mysqlBaseType(SourceTable.SourceColumn column) {
        String definition = column.typeDefinition;
        if (definition == null || definition.isBlank()) {
            return baseType(column.typeName);
        }
        return baseType(definition.trim().split("[\\s(]", 2)[0]);
    }

    private static String baseType(String typeName) {
        String base = typeName == null ? "" : typeName.trim().toLowerCase(Locale.ROOT);
        int paren = base.indexOf('(');
        if (paren > 0) {
            base = base.substring(0, paren).trim();
        }
        return base;
    }

    private static String decimal(SourceTable.SourceColumn column) {
        int precision = column.size;
        int scale = Math.max(column.decimalDigits, 0);
        if (precision <= 0) {
            return "DECIMAL(38,9)";
        }
        if (precision > 38) {
            // DuckDB 的 DECIMAL 最多 38 位：截成 DECIMAL(38,s) 会让放不下的值写失败或变成 NULL。
            // 按精确文本保存；需要数值类型时用 columns.types 指定（DOUBLE 或 DECIMAL(38,x)）。
            return "VARCHAR";
        }
        if (scale > precision) {
            scale = precision;
        }
        return "DECIMAL(" + precision + "," + scale + ")";
    }

    private static String bitType(SourceTable.SourceColumn column) {
        if (column.size <= 1) {
            return "BOOLEAN";
        }
        return "VARCHAR";
    }

    private static String fallback(int jdbcType) {
        return switch (jdbcType) {
            case Types.BOOLEAN, Types.BIT -> "BOOLEAN";
            case Types.TINYINT, Types.SMALLINT -> "SMALLINT";
            case Types.INTEGER -> "INTEGER";
            case Types.BIGINT -> "BIGINT";
            case Types.REAL, Types.FLOAT -> "FLOAT";
            case Types.DOUBLE -> "DOUBLE";
            case Types.NUMERIC, Types.DECIMAL -> "DECIMAL(38,9)";
            case Types.DATE -> "DATE";
            case Types.TIME -> "TIME";
            case Types.TIMESTAMP -> "TIMESTAMP";
            case Types.TIMESTAMP_WITH_TIMEZONE -> "TIMESTAMP WITH TIME ZONE";
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> "BLOB";
            default -> "VARCHAR";
        };
    }
}
