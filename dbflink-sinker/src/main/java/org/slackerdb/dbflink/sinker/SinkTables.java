package org.slackerdb.dbflink.sinker;

import org.slackerdb.dbflink.sinker.internal.Identifiers;
import org.slackerdb.dbflink.sinker.internal.SqlErrors;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Catalog lookups and DDL shared by the writer and the committer.
 *
 * <p>{@code information_schema} is filtered by {@code table_catalog = current_database()}: that is
 * the SlackerDB database in both single-node and DuckLake mode.</p>
 */
final class SinkTables {

    record Column(String name, String type) {
    }

    private SinkTables() {
    }

    static String targetSchema(Connection c, DbFlinkSinkOptions o) throws SQLException {
        if (o.schema != null) {
            return o.schema;
        }
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT current_schema()")) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** Target columns in record order, with their DuckDB types. */
    static List<Column> targetColumns(Connection c, String schema, String table, List<String> requested)
            throws SQLException {
        Map<String, Column> all = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT column_name, data_type FROM information_schema.columns "
                        + "WHERE table_catalog = current_database() AND lower(table_schema) = lower(?) "
                        + "AND lower(table_name) = lower(?) ORDER BY ordinal_position")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Column col = new Column(rs.getString(1), rs.getString(2));
                    all.put(col.name().toLowerCase(Locale.ROOT), col);
                }
            }
        }
        if (all.isEmpty()) {
            throw new SQLException("Target table " + schema + "." + table + " does not exist (create it before "
                    + "starting the job; dbflink-sinker does not create target tables).", "42P01");
        }
        if (requested == null) {
            return new ArrayList<>(all.values());
        }
        List<Column> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String name : requested) {
            String key = name.toLowerCase(Locale.ROOT);
            Column col = all.get(key);
            if (col == null) {
                throw new SQLException("Column [" + name + "] does not exist in " + schema + "." + table
                        + "; columns are " + all.keySet(), "42703");
            }
            if (!seen.add(key)) {
                throw new SQLException("Column [" + name + "] is listed twice", "42701");
            }
            out.add(col);
        }
        return out;
    }

    /** Primary key columns of the target, empty when it has none (always so on DuckLake). */
    static List<String> primaryKey(Connection c, String schema, String table) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT unnest(constraint_column_names) FROM duckdb_constraints() "
                        + "WHERE database_name = current_database() AND lower(schema_name) = lower(?) "
                        + "AND lower(table_name) = lower(?) AND constraint_type = 'PRIMARY KEY'")) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    /**
     * {@code CREATE SCHEMA IF NOT EXISTS}, retried: several writers may race to create it and in
     * DuckLake the losers get a commit conflict.
     */
    static void ensureSchema(Connection c, String schema) throws SQLException {
        String sql = "CREATE SCHEMA IF NOT EXISTS " + Identifiers.quote(schema);
        for (int attempt = 1; ; attempt++) {
            try (Statement s = c.createStatement()) {
                s.execute(sql);
                return;
            } catch (SQLException e) {
                if (attempt >= 5 || !SqlErrors.isRetryable(e)) {
                    throw e;
                }
                sleep(100L * attempt);
            }
        }
    }

    /**
     * DuckLake only: turns data inlining off for the staging schema, so every staging and state
     * table row is written to Parquet.
     *
     * <p>DuckLake keeps the rows of a small insert ("inlined") in the catalog instead of a data
     * file; a staging table therefore ends with a few inlined rows whenever the last flush before
     * a checkpoint is small. In the cluster test those inlined rows became unreadable
     * ({@code Cannot open file "ducklake_inlined_data_…"}) and a replayed commit then moved the
     * staging table without them. Staging tables live for one checkpoint, so inlining gains
     * nothing there. Set once per schema (a no-op when already set); other schemas keep their
     * setting.</p>
     *
     * @return {@code true} when the schema has inlining off after the call, {@code false} when
     *         the database is not DuckLake
     */
    static boolean disableInlining(Connection c, String schema) throws SQLException {
        String catalog;
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT database_name FROM duckdb_databases() WHERE database_name = current_database() "
                        + "AND type = 'ducklake'")) {
            if (!rs.next()) {
                return false;
            }
            catalog = rs.getString(1);
        }
        String lit = Identifiers.literal(catalog);
        for (int attempt = 1; ; attempt++) {
            try (Statement s = c.createStatement()) {
                try (ResultSet rs = s.executeQuery("SELECT value FROM ducklake_options(" + lit + ") "
                        + "WHERE option_name = 'data_inlining_row_limit' AND scope = 'SCHEMA' AND scope_entry = "
                        + Identifiers.literal(schema))) {
                    if (rs.next() && "0".equals(rs.getString(1))) {
                        return true;
                    }
                }
                s.execute("CALL ducklake_set_option(" + lit + ", 'data_inlining_row_limit', 0, schema => "
                        + Identifiers.literal(schema) + ")");
                return true;
            } catch (SQLException e) {
                // several writers may race to set it; the losers get a commit conflict
                if (attempt >= 5 || !SqlErrors.isRetryable(e)) {
                    throw e;
                }
                sleep(100L * attempt);
            }
        }
    }

    static List<String> stagingTables(Connection c, String stagingSchema, String sinkId) throws SQLException {
        List<String> names = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT table_name FROM information_schema.tables WHERE table_catalog = current_database() "
                        + "AND table_schema = ? AND table_name LIKE ? ESCAPE '\\'")) {
            ps.setString(1, stagingSchema);
            ps.setString(2, org.slackerdb.dbflink.sinker.internal.StagingNames.likePattern(sinkId));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    static Set<String> existingTables(Connection c, String schema, List<String> tables) throws SQLException {
        Set<String> out = new HashSet<>();
        if (tables.isEmpty()) {
            return out;
        }
        StringBuilder in = new StringBuilder();
        for (String t : tables) {
            in.append(in.length() == 0 ? "" : ", ").append(Identifiers.literal(t));
        }
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT table_name FROM information_schema.tables WHERE table_catalog = current_database() "
                        + "AND table_schema = " + Identifiers.literal(schema) + " AND table_name IN (" + in + ")")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
