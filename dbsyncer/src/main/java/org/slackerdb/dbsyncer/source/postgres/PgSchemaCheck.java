package org.slackerdb.dbsyncer.source.postgres;

import org.slackerdb.dbsyncer.model.SourceTable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * PostgreSQL 源表结构比较：已知结构（检查点时刻保存的 {@link SourceTable}）对比 Relation 消息或源库当前目录。
 *
 * <p>pgoutput 不发 DDL，表结构变化只在该表下一次 DML 之前以一条 Relation 消息出现；而且有的 DDL
 * 会改掉已有行的值却不产生行事件（{@code ADD COLUMN ... DEFAULT}、整表重写的 {@code ALTER TYPE ... USING}）。
 * 跟随结构变化时这些列要按主键从源库回填，见 {@code DBSYNCER-PG-PLAN.md} 第 13 节。</p>
 *
 * <p>比较的内容：表 OID 与表名（改表名 OID 不变）、按列号顺序的列名、列号（删一列再加回同名同类型的列时只有它变）、
 * 类型 OID、类型修饰（varchar 长度、numeric 精度）、生成列标记、主键。Relation 消息里没有列号、生成列和主键
 * （pgoutput 默认不发生成列），这几项只在比较目录时检查。</p>
 */
public final class PgSchemaCheck {

    private static final int VARCHAR = 1043;
    private static final int VARBIT = 1562;
    private static final int NUMERIC = 1700;
    private static final int TIME = 1083;
    private static final int TIMESTAMP = 1114;
    private static final int TIMESTAMPTZ = 1184;
    private static final int TIMETZ = 1266;

    private PgSchemaCheck() {
    }

    // ------------------------------------------------------------------ Relation 消息

    /** Relation 消息与已知结构的差异；空表示一致。 */
    public static List<String> relationDifferences(SourceTable known, PgOutputDecoder.RelationInfo relation) {
        return differences(known, relationShape(known, relation));
    }

    /**
     * Relation 消息描述的结构：列取自消息（名字、类型 OID、类型修饰），表 OID 与主键沿用已知结构（消息里没有主键），
     * 列号未知（0，不比较）。生成列不在消息里，沿用已知结构的生成列。
     */
    public static SourceTable relationShape(SourceTable known, PgOutputDecoder.RelationInfo relation) {
        SourceTable shape = new SourceTable(relation.schema, relation.table, "postgres");
        shape.pgRelid = known.pgRelid;
        shape.pgPartitions = known.pgPartitions; // 流里看不出分区
        shape.primaryKey.addAll(known.primaryKey);
        for (PgOutputDecoder.ColumnInfo info : relation.columns) {
            SourceTable.SourceColumn column = new SourceTable.SourceColumn(info.name(), "", 0, 0, 0);
            column.pgTypeOid = info.typeOid();
            column.pgTypmod = info.typmod();
            shape.columns.add(column);
        }
        for (SourceTable.SourceColumn column : known.columns) {
            if (column.generated && shape.column(column.name) == null) {
                shape.columns.add(column);
            }
        }
        return shape;
    }

    // ------------------------------------------------------------------ 目录

    /**
     * 源库目录里这张表现在的结构（只有比较用到的字段）；表已删除返回 null。按表 OID 查（改表名后仍找得到；
     * 删表再建同名表时 OID 变了，算删除）。已知结构没有 OID（不是本版本保存的）时按表名查。
     */
    public static SourceTable catalogShape(Connection connection, SourceTable known) throws SQLException {
        String where = known.pgRelid != 0 ? "c.oid = ?" : "n.nspname = ? AND c.relname = ?";
        SourceTable shape;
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
                    return null;
                }
                shape = new SourceTable(rs.getString(1), rs.getString(2), "postgres");
                shape.pgRelid = rs.getLong(3);
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT attname, atttypid, atttypmod, attnum, attgenerated <> '' FROM pg_attribute"
                        + " WHERE attrelid = ? AND attnum > 0 AND NOT attisdropped ORDER BY attnum")) {
            statement.setLong(1, shape.pgRelid);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    SourceTable.SourceColumn column = new SourceTable.SourceColumn(rs.getString(1), "", 0, 0, 0);
                    column.pgTypeOid = (int) rs.getLong(2);
                    column.pgTypmod = rs.getInt(3);
                    column.pgAttnum = rs.getInt(4);
                    column.generated = rs.getBoolean(5);
                    shape.columns.add(column);
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT a.attname FROM pg_index i"
                        + " CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord)"
                        + " JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum"
                        + " WHERE i.indrelid = ? AND i.indisprimary ORDER BY k.ord")) {
            statement.setLong(1, shape.pgRelid);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    shape.primaryKey.add(rs.getString(1));
                }
            }
        }
        shape.pgPartitions = loadPartitions(connection, shape.pgRelid);
        return shape;
    }

    /** 分区表的叶子分区（按 OID 排序）；不是分区表返回 null。 */
    public static Map<Long, SourceTable.PgPartition> loadPartitions(Connection connection, long relid)
            throws SQLException {
        if (relid == 0) {
            return null;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT relkind = 'p' FROM pg_class WHERE oid = ?")) {
            statement.setLong(1, relid);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(1)) {
                    return null;
                }
            }
        }
        Map<Long, SourceTable.PgPartition> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT c.oid, n.nspname || '.' || c.relname, c.relfilenode, c.relkind = 'f'"
                        + " FROM pg_partition_tree(?::oid) t JOIN pg_class c ON c.oid = t.relid"
                        + " JOIN pg_namespace n ON n.oid = c.relnamespace WHERE t.isleaf ORDER BY c.oid")) {
            statement.setLong(1, relid);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getLong(1), new SourceTable.PgPartition(rs.getString(2), rs.getLong(3),
                            rs.getBoolean(4)));
                }
            }
        }
        return result;
    }

    /**
     * 分区变化里会让目标和源库不一致的（在逻辑复制流里都没有行事件，按分区根表发布时 TRUNCATE 单个分区也不发）：
     * <ul>
     *   <li>新分区里有比它挂上来更早的行（ATTACH 了有数据的表）：这些行从没进过流；</li>
     *   <li>分区没了：删了，或 DETACH 后还有数据——这些行目标里还在；</li>
     *   <li>分区的 {@code relfilenode} 变了、里面没有比这次变化更早的行：TRUNCATE 了这个分区（或用新事务号重写了它，
     *       如 pg_repack）。同时有列类型变化时（ALTER TABLE 重写整表）不算，那由结构跟随回填；</li>
     *   <li>外部表分区：变更不在 WAL 里。</li>
     * </ul>
     * "更早"按行的 {@code xmin} 与分区（及中间层）{@code pg_class} 行的 {@code xmin} 比：ATTACH、CREATE ... PARTITION OF、
     * TRUNCATE 都会写这一行。返回原因，空表示没有风险（新的空分区、VACUUM FULL 等照常跟随）。
     * {@code known} 没有分区信息（不是分区表、旧版本保存的结构）时不比较。
     * {@code streamedTruncateXid}：流里 TRUNCATE 了根表的事务，它换掉的 relfilenode（分区的 {@code pg_class} 行是这个
     * 事务写的）不算；0 表示没有；{@link #STREAM_NOT_READ} 表示比对的是流还没读到的目录状态（续传前、连上时、
     * 周期比对），这时不判断 relfilenode 的变化：流里随后可能有一个 TRUNCATE 根表的事务，正是它换的。
     * 这种变化走标记消息，流读到标记时（之前的 TRUNCATE 都已跟随、保存了新的 relfilenode）再判断。
     */
    /** {@link #partitionIssues} 的 {@code streamedTruncateXid}：目录状态比流超前，不判断 relfilenode 的变化。 */
    public static final long STREAM_NOT_READ = -1;

    public static List<String> partitionIssues(Connection connection, SourceTable known, SourceTable now,
                                               long streamedTruncateXid) throws SQLException {
        List<String> issues = new ArrayList<>();
        if (now == null || now.pgPartitions == null) {
            return issues;
        }
        for (Map.Entry<Long, SourceTable.PgPartition> entry : now.pgPartitions.entrySet()) {
            if (entry.getValue().foreign()) {
                issues.add("partition " + entry.getValue().name() + " is a foreign table; its changes are not"
                        + " in the WAL");
            }
        }
        if (known == null || known.pgPartitions == null) {
            return issues;
        }
        boolean rewritten = !changedColumns(known, now).isEmpty();
        for (Map.Entry<Long, SourceTable.PgPartition> entry : now.pgPartitions.entrySet()) {
            SourceTable.PgPartition before = known.pgPartitions.get(entry.getKey());
            SourceTable.PgPartition partition = entry.getValue();
            if (partition.foreign()) {
                continue;
            }
            if (before == null) {
                if (hasRowsOlderThanAttachment(connection, entry.getKey(), now.pgRelid)) {
                    issues.add("partition " + partition.name() + " was attached with rows that were never in the"
                            + " WAL stream");
                }
            } else if (streamedTruncateXid != STREAM_NOT_READ
                    && before.relfilenode() != partition.relfilenode() && !rewritten
                    && !truncatedBy(connection, entry.getKey(), streamedTruncateXid)
                    && !hasRowsOlderThanAttachment(connection, entry.getKey(), 0)) {
                issues.add("partition " + partition.name() + " was truncated (or rewritten); PostgreSQL does not"
                        + " publish a TRUNCATE of a single partition");
            }
        }
        for (Map.Entry<Long, SourceTable.PgPartition> entry : known.pgPartitions.entrySet()) {
            if (now.pgPartitions.containsKey(entry.getKey())) {
                continue;
            }
            String name = entry.getValue().name();
            Boolean empty = isEmpty(connection, entry.getKey());
            if (empty == null) {
                issues.add("partition " + name + " was dropped; its rows remain in the target");
            } else if (!empty) {
                issues.add("partition " + name + " was detached; its rows remain in the target");
            }
        }
        return issues;
    }

    /**
     * 分区里有没有比它（以及根表之下的各层上级，{@code root} 为 0 时只看它自己）的 {@code pg_class} 行更早的行。
     * 不在乎回卷：{@code age()} 比较的是离现在多远。
     */
    private static boolean hasRowsOlderThanAttachment(Connection connection, long partition, long root)
            throws SQLException {
        // pg_partition_ancestors 含分区自己；挂上的是中间层时，叶子自己的 pg_class 行没变，看中间层的
        String sql = "SELECT EXISTS (SELECT 1 FROM %s WHERE age(xmin) > (SELECT min(age(c.xmin)) FROM pg_class c"
                + " WHERE c.oid IN (SELECT relid FROM pg_partition_ancestors(?::oid) WHERE relid <> ?::oid"
                + " AND (? OR relid = ?::oid))))";
        String table;
        try (PreparedStatement statement = connection.prepareStatement("SELECT ?::oid::regclass::text")) {
            statement.setLong(1, partition);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                table = rs.getString(1);
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(String.format(sql, table))) {
            statement.setLong(1, partition);
            statement.setLong(2, root);
            statement.setBoolean(3, root != 0);
            statement.setLong(4, partition);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** 分区的 {@code pg_class} 行是不是这个事务写的。 */
    private static boolean truncatedBy(Connection connection, long partition, long xid) throws SQLException {
        if (xid == 0) {
            return false;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT xmin::text::bigint FROM pg_class WHERE oid = ?")) {
            statement.setLong(1, partition);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getLong(1) == xid;
            }
        }
    }

    /** 表是否为空；表已不存在返回 null。 */
    private static Boolean isEmpty(Connection connection, long oid) throws SQLException {
        String table;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT oid::regclass::text FROM pg_class WHERE oid = ?")) {
            statement.setLong(1, oid);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                table = rs.getString(1);
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT NOT EXISTS (SELECT 1 FROM " + table + ")")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    /** 源库目录与已知结构的差异；空表示一致。 */
    public static List<String> catalogDifferences(Connection connection, SourceTable known) throws SQLException {
        return differences(known, catalogShape(connection, known));
    }

    // ------------------------------------------------------------------ 比较

    /**
     * 两个结构的差异；空表示一致。{@code now} 为 null 表示表已删除。一边未知（OID 0、类型修饰未知、列号 0）的项不比较。
     */
    public static List<String> differences(SourceTable known, SourceTable now) {
        List<String> differences = new ArrayList<>();
        if (now == null) {
            differences.add("table dropped (or dropped and created again)");
            return differences;
        }
        if (!known.schema.equals(now.schema) || !known.table.equals(now.table)) {
            differences.add("table renamed to " + now.schema + "." + now.table);
        }
        // 普通列按列号顺序逐个比；生成列不在 Relation 消息里，只比名单
        List<SourceTable.SourceColumn> beforeColumns = stored(known);
        List<SourceTable.SourceColumn> afterColumns = stored(now);
        int count = Math.max(beforeColumns.size(), afterColumns.size());
        for (int i = 0; i < count; i++) {
            SourceTable.SourceColumn before = i < beforeColumns.size() ? beforeColumns.get(i) : null;
            SourceTable.SourceColumn after = i < afterColumns.size() ? afterColumns.get(i) : null;
            if (after == null) {
                differences.add("column " + before.name + " removed");
            } else if (before == null) {
                differences.add("column " + after.name + " added");
            } else if (!before.name.equals(after.name)) {
                differences.add("column " + (i + 1) + " is " + after.name + ", was " + before.name);
            } else if (before.pgAttnum != 0 && after.pgAttnum != 0 && before.pgAttnum != after.pgAttnum) {
                differences.add("column " + before.name + " dropped and added again (attnum "
                        + before.pgAttnum + " -> " + after.pgAttnum + ")");
            } else if (before.pgTypeOid != 0 && before.pgTypeOid != after.pgTypeOid) {
                differences.add("column " + before.name + " type OID " + Integer.toUnsignedString(before.pgTypeOid)
                        + " -> " + Integer.toUnsignedString(after.pgTypeOid));
            } else if (known(before.pgTypmod) && known(after.pgTypmod) && before.pgTypmod != after.pgTypmod) {
                differences.add("column " + before.name + " type modifier " + before.pgTypmod + " -> " + after.pgTypmod);
            }
        }
        List<String> beforeGenerated = generated(known);
        List<String> afterGenerated = generated(now);
        if (!beforeGenerated.equals(afterGenerated)) {
            differences.add("generated columns " + beforeGenerated + " -> " + afterGenerated);
        }
        if (!Objects.equals(known.primaryKey, now.primaryKey)) {
            differences.add("primary key " + known.primaryKey + " -> " + now.primaryKey);
        }
        if (now.pgPartitions != null && !Objects.equals(known.pgPartitions, now.pgPartitions)) {
            differences.add("partitions changed");
        }
        return differences;
    }

    private static List<SourceTable.SourceColumn> stored(SourceTable table) {
        List<SourceTable.SourceColumn> result = new ArrayList<>();
        for (SourceTable.SourceColumn column : table.columns) {
            if (!column.generated) {
                result.add(column);
            }
        }
        return result;
    }

    private static List<String> generated(SourceTable table) {
        List<String> result = new ArrayList<>();
        for (SourceTable.SourceColumn column : table.columns) {
            if (column.generated) {
                result.add(column.name);
            }
        }
        return result;
    }

    /**
     * 跟随不了的变化（只能暂停、resync）：表删除、改表名、主键变化。返回原因，null 表示可以跟随。
     * 改表名不跟随：目标表名按模板生成，自动改名容易与别的目标表撞名。
     */
    public static String unfollowable(SourceTable known, SourceTable now) {
        if (now == null) {
            return "table dropped (or dropped and created again)";
        }
        if (!known.schema.equals(now.schema) || !known.table.equals(now.table)) {
            return "table renamed to " + now.schema + "." + now.table;
        }
        if (!Objects.equals(known.primaryKey, now.primaryKey)) {
            return "primary key " + known.primaryKey + " -> " + now.primaryKey;
        }
        return null;
    }

    /**
     * 值可能被 DDL 改掉、要从源库回填的列（源列名）：新增的列、删了再加回的列（列号变）、类型或类型修饰变了的列。
     * 不会改写已有值的放宽（varchar/varbit 变长、numeric 同 scale 加精度、时间类型加精度、去掉修饰）不算。
     */
    public static Set<String> changedColumns(SourceTable known, SourceTable now) {
        Set<String> result = new LinkedHashSet<>();
        for (SourceTable.SourceColumn after : now.columns) {
            if (after.generated) {
                continue;
            }
            SourceTable.SourceColumn before = known.column(after.name);
            if (before == null || !before.name.equals(after.name) || before.generated) {
                result.add(after.name);
            } else if (before.pgAttnum != 0 && after.pgAttnum != 0 && before.pgAttnum != after.pgAttnum) {
                result.add(after.name);
            } else if (before.pgTypeOid != 0 && before.pgTypeOid != after.pgTypeOid) {
                result.add(after.name);
            } else if (known(before.pgTypmod) && known(after.pgTypmod) && before.pgTypmod != after.pgTypmod
                    && rewrites(after.pgTypeOid, before.pgTypmod, after.pgTypmod)) {
                result.add(after.name);
            }
        }
        return result;
    }

    /** 同一类型只改类型修饰时，已有值会不会变（截断、舍入、补空格）。不确定时按会变处理。 */
    static boolean rewrites(int typeOid, int before, int after) {
        if (after == -1) {
            // 去掉修饰（varchar(20) -> varchar、numeric(10,2) -> numeric）不改值
            return typeOid != VARCHAR && typeOid != VARBIT && typeOid != NUMERIC && !temporal(typeOid);
        }
        if (before == -1) {
            return true;
        }
        if (typeOid == VARCHAR || typeOid == VARBIT || temporal(typeOid)) {
            return after < before;
        }
        if (typeOid == NUMERIC) {
            int beforeScale = (before - 4) & 0xFFFF;
            int afterScale = (after - 4) & 0xFFFF;
            int beforePrecision = ((before - 4) >> 16) & 0xFFFF;
            int afterPrecision = ((after - 4) >> 16) & 0xFFFF;
            return beforeScale != afterScale || afterPrecision < beforePrecision;
        }
        return true;
    }

    private static boolean temporal(int typeOid) {
        return typeOid == TIME || typeOid == TIMETZ || typeOid == TIMESTAMP || typeOid == TIMESTAMPTZ;
    }

    private static boolean known(int typmod) {
        return typmod != SourceTable.UNKNOWN_TYPMOD;
    }

    /** 暂停原因：这张表的变化跟随不了，之后的变更不能再按旧结构应用，只能整作业 resync。 */
    public static String pauseMessage(String table, List<String> differences, String when) {
        return "source schema of " + table + " changed " + when + ": " + String.join("; ", differences)
                + ". This change cannot be followed automatically, and changes from here cannot be applied"
                + " with the old structure (PostgreSQL logical replication carries no DDL, and some DDL rewrites"
                + " existing rows without row events). The checkpoint stays before this change; fixing the target"
                + " by hand and restarting does not recover the skipped values. Run resync for the job.";
    }
}
