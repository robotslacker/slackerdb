package org.slackerdb.dbsyncer.model;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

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
    /** MySQL 表的默认字符集：binlog DDL 新增/修改的字符列没写字符集时继承它；PG 不用。 */
    public String defaultCharset;
    /** PostgreSQL 表的 OID（{@code pg_class.oid}）；改表名后不变，用来认出改名。0 表示未知。 */
    public long pgRelid;
    /**
     * PostgreSQL 分区表（按分区根表同步）的叶子分区：OID → 分区。不是分区表时为 null（旧版本保存的结构也是 null）。
     * ATTACH/DETACH/删分区、TRUNCATE 单个分区在逻辑复制流里没有行事件，只能比对它看出来。
     */
    public Map<Long, PgPartition> pgPartitions;

    /** 叶子分区：限定名、{@code relfilenode}（TRUNCATE 和整表重写会换新的）、是不是外部表（变更不在 WAL 里）。 */
    public record PgPartition(String name, long relfilenode, boolean foreign) {
    }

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

    public String qualifiedName() {
        return schema + "." + table;
    }

    /** 持久化用（{@code sysaux.v$dbsync_schema}）：检查点时刻的源表结构。 */
    public String toJson() {
        JSONObject json = new JSONObject();
        json.put("schema", schema);
        json.put("table", table);
        json.put("dbType", dbType);
        json.put("defaultCharset", defaultCharset);
        json.put("pgRelid", pgRelid);
        json.put("primaryKey", new JSONArray(primaryKey));
        JSONArray array = new JSONArray();
        for (SourceColumn column : columns) {
            JSONObject c = new JSONObject();
            c.put("name", column.name);
            c.put("typeName", column.typeName);
            c.put("jdbcType", column.jdbcType);
            c.put("size", column.size);
            c.put("decimalDigits", column.decimalDigits);
            c.put("generated", column.generated);
            c.put("typeDefinition", column.typeDefinition);
            c.put("characterSet", column.characterSet);
            c.put("pgTypeOid", column.pgTypeOid);
            c.put("pgBaseTypeOid", column.pgBaseTypeOid);
            c.put("pgTypmod", column.pgTypmod);
            c.put("pgAttnum", column.pgAttnum);
            array.add(c);
        }
        json.put("columns", array);
        if (pgPartitions != null) {
            JSONArray partitions = new JSONArray();
            for (Map.Entry<Long, PgPartition> entry : pgPartitions.entrySet()) {
                JSONObject p = new JSONObject();
                p.put("oid", entry.getKey());
                p.put("name", entry.getValue().name());
                p.put("relfilenode", entry.getValue().relfilenode());
                p.put("foreign", entry.getValue().foreign());
                partitions.add(p);
            }
            json.put("pgPartitions", partitions);
        }
        return json.toJSONString();
    }

    public static SourceTable fromJson(String text) {
        JSONObject json = JSONObject.parseObject(text);
        SourceTable table = new SourceTable(json.getString("schema"), json.getString("table"),
                json.getString("dbType"));
        table.defaultCharset = json.getString("defaultCharset");
        table.pgRelid = json.getLongValue("pgRelid");
        JSONArray pk = json.getJSONArray("primaryKey");
        if (pk != null) {
            for (int i = 0; i < pk.size(); i++) {
                table.primaryKey.add(pk.getString(i));
            }
        }
        JSONArray array = json.getJSONArray("columns");
        for (int i = 0; i < array.size(); i++) {
            JSONObject c = array.getJSONObject(i);
            SourceColumn column = new SourceColumn(c.getString("name"), c.getString("typeName"),
                    c.getIntValue("jdbcType"), c.getIntValue("size"), c.getIntValue("decimalDigits"));
            column.generated = c.getBooleanValue("generated");
            column.typeDefinition = c.getString("typeDefinition");
            column.characterSet = c.getString("characterSet");
            column.pgTypeOid = c.getIntValue("pgTypeOid");
            column.pgBaseTypeOid = c.getIntValue("pgBaseTypeOid");
            column.pgTypmod = c.containsKey("pgTypmod") ? c.getIntValue("pgTypmod") : UNKNOWN_TYPMOD;
            column.pgAttnum = c.getIntValue("pgAttnum");
            table.columns.add(column);
        }
        JSONArray partitions = json.getJSONArray("pgPartitions");
        if (partitions != null) {
            table.pgPartitions = new LinkedHashMap<>();
            for (int i = 0; i < partitions.size(); i++) {
                JSONObject p = partitions.getJSONObject(i);
                table.pgPartitions.put(p.getLongValue("oid"), new PgPartition(p.getString("name"),
                        p.getLongValue("relfilenode"), p.getBooleanValue("foreign")));
            }
        }
        return table;
    }

    /** {@link SourceColumn#pgTypmod} 未知（不是 PostgreSQL 列，或旧版本保存的结构）。 */
    public static final int UNKNOWN_TYPMOD = Integer.MIN_VALUE;

    public static final class SourceColumn {
        public final String name;
        public final String typeName;
        public final int jdbcType;
        public final int size;
        public final int decimalDigits;
        public boolean generated;
        public String typeDefinition;
        public String characterSet;
        /** PostgreSQL 列的类型 OID（{@code pg_attribute.atttypid}，域类型时是域本身）；与 Relation 消息比较。 */
        public int pgTypeOid;
        /** PostgreSQL 列的基础类型 OID：域类型换成它最终的基础类型，其余与 {@link #pgTypeOid} 相同；值按它转换。 */
        public int pgBaseTypeOid;
        /** PostgreSQL 列的类型修饰（{@code pg_attribute.atttypmod}，如 varchar 长度、numeric 精度）；与 Relation 消息比较。 */
        public int pgTypmod = UNKNOWN_TYPMOD;
        /** PostgreSQL 列号（{@code pg_attribute.attnum}）；删一列再加回同名同类型的列时只有它会变。0 表示未知。 */
        public int pgAttnum;

        public SourceColumn(String name, String typeName, int jdbcType, int size, int decimalDigits) {
            this.name = name;
            this.typeName = typeName == null ? "" : typeName;
            this.jdbcType = jdbcType;
            this.size = size;
            this.decimalDigits = decimalDigits;
        }

    }
}

