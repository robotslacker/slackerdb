package org.slackerdb.dbsyncer.engine;

import org.slackerdb.dbsyncer.model.SourceTable;
import org.slackerdb.dbsyncer.model.SyncPauseException;
import org.slackerdb.dbsyncer.model.TableMapping;
import org.slackerdb.dbsyncer.model.TargetTable;
import org.slackerdb.dbsyncer.source.postgres.PgSchemaCheck;
import org.slackerdb.dbsyncer.source.postgres.PostgresSource;
import org.slackerdb.dbsyncer.target.TableRouter;
import org.slackerdb.dbsyncer.util.SqlIdentifiers;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 一张 PostgreSQL 源表结构变化的跟随计划：新的映射、目标表要加/删/改的列、要从源库回填的列。
 *
 * <p>新结构取自源库目录（{@link TableRouter#resolveOne}，类型推导与建表时相同）：</p>
 * <ul>
 *   <li>Relation 路径：只保留流在这个位置看得到的列（Relation 消息里的列，加上生成列）。目录里多出的列是之后才加的，
 *       等它自己的 Relation 消息或周期比对再跟随；消息里有、目录里已经没有的列是之后删掉的，不加；
 *       消息里有、目录里类型不同的列是之后又改过的，跟随不了（之间的行事件是旧类型），暂停；</li>
 *   <li>标记路径：目录必须仍是发现时的样子，否则返回 {@link #RETRY}，重新比对、重写标记。</li>
 * </ul>
 *
 * <p>回填的列（{@link PgSchemaCheck#changedColumns}）要按主键重读：没有主键、或者主键列本身被改写，暂停。
 * 目标类型变了的列：要回填就删掉重建（值全部来自回填，不依赖 DuckDB 能否转换），不回填（只放宽了修饰）就
 * {@code ALTER COLUMN TYPE}。</p>
 */
final class PostgresSchemaPlan {

    /** 源库目录在发现之后又变了：重新比对。 */
    static final PostgresSchemaPlan RETRY = new PostgresSchemaPlan(null, null);

    final TableMapping before;
    final TableMapping after;
    final List<String> dropColumns = new ArrayList<>();
    final List<TargetTable.TargetColumn> addColumns = new ArrayList<>();
    final List<TargetTable.TargetColumn> alterColumns = new ArrayList<>();
    /** 回填读的源列：主键在前。 */
    final List<String> readColumns = new ArrayList<>();
    /** 回填写的目标列（不含主键）。 */
    final List<String> backfillColumns = new ArrayList<>();

    private PostgresSchemaPlan(TableMapping before, TableMapping after) {
        this.before = before;
        this.after = after;
    }

    /** @return 计划；{@link #RETRY}；null 表示结构其实没变（已经跟随过了） */
    static PostgresSchemaPlan plan(TableRouter router, Connection source, TableMapping before,
                                   PostgresSource.SchemaChange change) throws Exception {
        SourceTable known = before.source();
        String table = known.qualifiedName();
        TableMapping fresh = router.resolveOne(source, known.schema, known.table);
        if (fresh == null) {
            throw pause(table, "the table is gone or no longer matches the job's table rules");
        }
        SourceTable catalog = fresh.source();
        SourceTable followed;
        if (change.stream() == null) {
            if (!PgSchemaCheck.differences(change.expected(), catalog).isEmpty()) {
                return RETRY;
            }
            followed = catalog;
        } else {
            followed = streamView(table, change.stream(), catalog);
        }
        String reason = PgSchemaCheck.unfollowable(known, followed);
        if (reason != null) {
            throw pause(table, reason);
        }
        List<String> partitionIssues = PgSchemaCheck.partitionIssues(source, known, followed,
                change.truncateXid());
        if (!partitionIssues.isEmpty()) {
            throw pause(table, String.join("; ", partitionIssues));
        }
        // 标记路径按现在的已知结构重算：发现之后 Relation 路径可能已经跟随过一部分。
        // Relation 路径用读线程攒下的（含目录里看出的"删了再加回"、同一事务里改过几次的列）。
        Set<String> changed = change.stream() == null
                ? PgSchemaCheck.changedColumns(known, followed)
                : new LinkedHashSet<>(change.changed());
        changed.removeIf(name -> followed.column(name) == null || followed.column(name).generated);
        if (PgSchemaCheck.differences(known, followed).isEmpty() && changed.isEmpty()) {
            return null;
        }
        TableMapping after = router.mappingFor(followed);
        if (after == null) {
            throw pause(table, "the table no longer matches the job's table rules");
        }
        PostgresSchemaPlan plan = new PostgresSchemaPlan(before, after);
        TargetTable from = before.target();
        TargetTable to = after.target();
        if (!lower(from.primaryKey).equals(lower(to.primaryKey))) {
            throw pause(table, "target primary key " + from.primaryKey + " -> " + to.primaryKey);
        }
        for (TargetTable.TargetColumn column : to.columns) {
            if (column.sourceName() == null || !contains(changed, column.sourceName())) {
                continue;
            }
            if (contains(to.primaryKey, column.name())) {
                throw pause(table, "primary key column " + column.sourceName()
                        + " was rewritten; rows cannot be matched by their old key");
            }
            plan.backfillColumns.add(column.name());
        }
        // 新加的列在源库里全是 NULL：目标新列也是 NULL，不用回填（之后有了值的行都有行事件）。
        // 以前不能凭"没有默认值"判断：ADD COLUMN ... DEFAULT random() 再 DROP DEFAULT，已有行有值、目录里却没有默认值。
        plan.backfillColumns.removeIf(column -> from.target(column) == null && change.rowsBeforeXid() != 0
                && allNull(source, followed, sourceColumn(to, followed, column), change.rowsBeforeXid()));
        if (!plan.backfillColumns.isEmpty() && to.primaryKey.isEmpty()) {
            throw pause(table, "columns " + plan.backfillColumns + " must be read again from the source, but the"
                    + " table has no primary key to match rows by (set tables.include[].primaryKey or add one)");
        }
        for (TargetTable.TargetColumn column : from.columns) {
            if (to.target(column.name()) == null) {
                plan.dropColumns.add(column.name());
            }
        }
        for (TargetTable.TargetColumn column : to.columns) {
            TargetTable.TargetColumn old = from.target(column.name());
            if (old == null) {
                plan.addColumns.add(column);
            } else if (!old.duckType().equalsIgnoreCase(column.duckType())) {
                if (contains(to.primaryKey, column.name())) {
                    throw pause(table, "the type of primary key column " + column.name() + " changed ("
                            + old.duckType() + " -> " + column.duckType() + "); DuckDB cannot alter it");
                }
                if (plan.backfillColumns.contains(column.name())) {
                    plan.dropColumns.add(column.name());
                    plan.addColumns.add(column);
                } else {
                    plan.alterColumns.add(column);
                }
            }
        }
        if (!plan.backfillColumns.isEmpty()) {
            for (String pk : to.primaryKey) {
                plan.readColumns.add(sourceColumn(to, followed, pk));
            }
            for (String column : plan.backfillColumns) {
                String name = sourceColumn(to, followed, column);
                if (!plan.readColumns.contains(name)) {
                    plan.readColumns.add(name);
                }
            }
        }
        return plan;
    }

    /**
     * 新列在"没有行事件的行"里是否全是 NULL。{@code rowsBeforeXid > 0} 时只看比这个事务老的行
     * （{@code age(xmin)} 更大）：DDL 之后第一个写这张表的事务和之后的事务改过的行，值都随行事件到达；
     * DDL 改写的行（整表重写时 xmin 是 DDL 的事务号）和快速默认值的行（xmin 不变）都比它老，会被看到。
     */
    private static boolean allNull(Connection connection, SourceTable table, String column, long rowsBeforeXid) {
        String sql = "SELECT 1 FROM " + SqlIdentifiers.quote(table.schema) + "." + SqlIdentifiers.quote(table.table)
                + " WHERE " + SqlIdentifiers.quote(column) + " IS NOT NULL"
                + (rowsBeforeXid > 0 ? " AND age(xmin) > age('" + rowsBeforeXid + "'::xid)" : "") + " LIMIT 1";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            return !rs.next();
        } catch (SQLException e) {
            return false; // 查不了就按要回填处理
        }
    }

    /** 流在这个位置看得到的结构：目录里的列，只留 Relation 消息里有的（加上生成列）。 */
    private static SourceTable streamView(String table, SourceTable stream, SourceTable catalog) {
        SourceTable view = new SourceTable(catalog.schema, catalog.table, catalog.dbType);
        view.pgRelid = catalog.pgRelid;
        view.pgPartitions = catalog.pgPartitions;
        view.defaultCharset = catalog.defaultCharset;
        view.primaryKey.addAll(catalog.primaryKey);
        if (!stream.schema.equals(catalog.schema) || !stream.table.equals(catalog.table)) {
            throw pause(table, "table renamed to " + catalog.schema + "." + catalog.table);
        }
        for (SourceTable.SourceColumn column : catalog.columns) {
            SourceTable.SourceColumn seen = stream.column(column.name);
            if (column.generated) {
                view.columns.add(column);
            } else if (seen != null && seen.name.equals(column.name)) {
                if (seen.pgTypeOid != column.pgTypeOid || seen.pgTypmod != column.pgTypmod) {
                    throw pause(table, "column " + column.name + " changed again after this point in the WAL"
                            + " (stream type OID " + Integer.toUnsignedString(seen.pgTypeOid) + "/" + seen.pgTypmod
                            + ", now " + Integer.toUnsignedString(column.pgTypeOid) + "/" + column.pgTypmod + ")");
                }
                view.columns.add(column);
            }
        }
        return view;
    }

    private static String sourceColumn(TargetTable target, SourceTable source, String targetColumn) {
        String name = target.target(targetColumn).sourceName();
        SourceTable.SourceColumn column = source.column(name);
        return column == null ? name : column.name;
    }

    private static boolean contains(Iterable<String> names, String name) {
        for (String candidate : names) {
            if (candidate.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> lower(List<String> names) {
        List<String> result = new ArrayList<>();
        for (String name : names) {
            result.add(name.toLowerCase(Locale.ROOT));
        }
        return result;
    }

    private static SyncPauseException pause(String table, String reason) {
        return new SyncPauseException(PgSchemaCheck.pauseMessage(table, List.of(reason), "in the WAL stream"));
    }

    String describe() {
        List<String> parts = new ArrayList<>();
        if (!dropColumns.isEmpty()) {
            parts.add("drop " + dropColumns);
        }
        if (!addColumns.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (TargetTable.TargetColumn column : addColumns) {
                names.add(column.name() + " " + column.duckType());
            }
            parts.add("add " + names);
        }
        if (!alterColumns.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (TargetTable.TargetColumn column : alterColumns) {
                names.add(column.name() + " " + column.duckType());
            }
            parts.add("alter " + names);
        }
        if (!backfillColumns.isEmpty()) {
            parts.add("backfill " + backfillColumns);
        }
        return parts.isEmpty() ? "layout only" : String.join(", ", parts);
    }
}
