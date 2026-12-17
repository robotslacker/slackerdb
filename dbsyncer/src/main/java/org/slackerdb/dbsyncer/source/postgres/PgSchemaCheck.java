package org.slackerdb.dbsyncer.source.postgres;

import org.slackerdb.dbsyncer.model.SourceTable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * PostgreSQL 源表结构比较：已知结构（检查点时刻保存的 {@link SourceTable}）对比 Relation 消息或源库当前目录。
 *
 * <p>pgoutput 不发 DDL，表结构变化只在该表下一次 DML 之前以一条 Relation 消息出现；而且有的 DDL
 * 会改掉已有行的值却不产生行事件（{@code ADD COLUMN ... DEFAULT}、整表重写的 {@code ALTER TYPE ... USING}）。
 * 所以发现任何结构变化都不能继续应用这张表的变更，见 {@code DBSYNCER-PG-PLAN.md} 第 13 节。</p>
 *
 * <p>比较的内容：表 OID 与表名（改表名 OID 不变）、按列号顺序的列名、列号（删一列再加回同名同类型的列时只有它变）、
 * 类型 OID、类型修饰（varchar 长度、numeric 精度）、生成列标记、主键。Relation 消息里没有列号、生成列和主键
 * （pgoutput 默认不发生成列），这几项只在比较目录时检查。</p>
 */
public final class PgSchemaCheck {

    private PgSchemaCheck() {
    }

    /** Relation 消息与已知结构的差异；空表示一致。 */
    public static List<String> relationDifferences(SourceTable known, PgOutputDecoder.RelationInfo relation) {
        List<String> differences = new ArrayList<>();
        if (!known.schema.equals(relation.schema) || !known.table.equals(relation.table)) {
            differences.add("table renamed to " + relation.schema + "." + relation.table);
        }
        List<SourceTable.SourceColumn> published = new ArrayList<>();
        for (SourceTable.SourceColumn column : known.columns) {
            if (!column.generated) {
                published.add(column);
            }
        }
        compareColumns(published, relation.columns, differences);
        return differences;
    }

    private static void compareColumns(List<SourceTable.SourceColumn> known,
                                       List<PgOutputDecoder.ColumnInfo> now, List<String> differences) {
        int count = Math.max(known.size(), now.size());
        for (int i = 0; i < count; i++) {
            SourceTable.SourceColumn before = i < known.size() ? known.get(i) : null;
            PgOutputDecoder.ColumnInfo after = i < now.size() ? now.get(i) : null;
            if (after == null) {
                differences.add("column " + before.name + " removed");
            } else if (before == null) {
                differences.add("column " + after.name() + " added");
            } else if (!before.name.equals(after.name())) {
                differences.add("column " + (i + 1) + " is " + after.name() + ", was " + before.name);
            } else {
                typeDifference(before, after.typeOid(), after.typmod(), differences);
            }
        }
    }

    private static void typeDifference(SourceTable.SourceColumn before, int typeOid, int typmod,
                                       List<String> differences) {
        if (before.pgTypeOid != 0 && before.pgTypeOid != typeOid) {
            differences.add("column " + before.name + " type OID " + Integer.toUnsignedString(before.pgTypeOid)
                    + " -> " + Integer.toUnsignedString(typeOid));
        } else if (before.pgTypmod != SourceTable.UNKNOWN_TYPMOD && before.pgTypmod != typmod) {
            differences.add("column " + before.name + " type modifier " + before.pgTypmod + " -> " + typmod);
        }
    }

    /**
     * 源库当前目录与已知结构的差异；空表示一致。按表 OID 查（改表名后仍找得到；删表再建同名表时 OID 变了，报"已删除"）。
     * 已知结构没有 OID（不是本版本保存的）时按表名查。
     */
    public static List<String> catalogDifferences(Connection connection, SourceTable known) throws SQLException {
        List<String> differences = new ArrayList<>();
        String schema;
        String table;
        long relid;
        String where = known.pgRelid != 0 ? "c.oid = ?" : "n.nspname = ? AND c.relname = ?";
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT n.nspname, c.relname, c.oid FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                        + " WHERE " + where)) {
            if (known.pgRelid != 0) {
                statement.setLong(1, known.pgRelid);
            } else {
                statement.setString(1, known.schema);
                statement.setString(2, known.table);
            }
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    differences.add("table dropped (or dropped and created again)");
                    return differences;
                }
                schema = rs.getString(1);
                table = rs.getString(2);
                relid = rs.getLong(3);
            }
        }
        if (!known.schema.equals(schema) || !known.table.equals(table)) {
            differences.add("table renamed to " + schema + "." + table);
        }
        List<SourceTable.SourceColumn> now = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT attname, atttypid, atttypmod, attnum, attgenerated <> '' FROM pg_attribute"
                        + " WHERE attrelid = ? AND attnum > 0 AND NOT attisdropped ORDER BY attnum")) {
            statement.setLong(1, relid);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    SourceTable.SourceColumn column = new SourceTable.SourceColumn(rs.getString(1), "", 0, 0, 0);
                    column.pgTypeOid = (int) rs.getLong(2);
                    column.pgTypmod = rs.getInt(3);
                    column.pgAttnum = rs.getInt(4);
                    column.generated = rs.getBoolean(5);
                    now.add(column);
                }
            }
        }
        int count = Math.max(known.columns.size(), now.size());
        for (int i = 0; i < count; i++) {
            SourceTable.SourceColumn before = i < known.columns.size() ? known.columns.get(i) : null;
            SourceTable.SourceColumn after = i < now.size() ? now.get(i) : null;
            if (after == null) {
                differences.add("column " + before.name + " removed");
            } else if (before == null) {
                differences.add("column " + after.name + " added");
            } else if (!before.name.equals(after.name)) {
                differences.add("column " + (i + 1) + " is " + after.name + ", was " + before.name);
            } else if (before.pgAttnum != 0 && before.pgAttnum != after.pgAttnum) {
                differences.add("column " + before.name + " dropped and added again (attnum "
                        + before.pgAttnum + " -> " + after.pgAttnum + ")");
            } else if (before.generated != after.generated) {
                differences.add("column " + before.name + (after.generated ? " became" : " is no longer")
                        + " a generated column");
            } else {
                typeDifference(before, after.pgTypeOid, after.pgTypmod, differences);
            }
        }
        List<String> primaryKey = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT a.attname FROM pg_index i"
                        + " CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord)"
                        + " JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum"
                        + " WHERE i.indrelid = ? AND i.indisprimary ORDER BY k.ord")) {
            statement.setLong(1, relid);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    primaryKey.add(rs.getString(1));
                }
            }
        }
        if (!Objects.equals(known.primaryKey, primaryKey)) {
            differences.add("primary key " + known.primaryKey + " -> " + primaryKey);
        }
        return differences;
    }

    /** 暂停原因：结构变化之后这张表的变更都不能再按旧结构应用，PG 只能整作业 resync。 */
    public static String pauseMessage(String table, List<String> differences, String when) {
        return "source schema of " + table + " changed " + when + ": " + String.join("; ", differences)
                + ". PostgreSQL logical replication carries no DDL, and some DDL (ADD COLUMN ... DEFAULT,"
                + " ALTER COLUMN TYPE ... USING) rewrites existing rows without row events, so changes from here"
                + " cannot be applied safely. The checkpoint stays before this change; fixing the target by hand"
                + " and restarting does not recover the skipped values. Run resync for the job.";
    }
}
