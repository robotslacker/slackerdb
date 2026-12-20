package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.connector.sink2.Committer;
import org.slackerdb.dbflink.sinker.internal.Identifiers;
import org.slackerdb.dbflink.sinker.internal.SqlErrors;
import org.slackerdb.dbflink.sinker.internal.StagingNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The only writer of the target table: moves every staging table of one checkpoint into the
 * target in one transaction.
 *
 * <p>Every committable is routed to committer subtask 0 ({@link DbFlinkSink#addPreCommitTopology}),
 * so one committer commits all writer subtasks' staging tables of a checkpoint together, after
 * that checkpoint completed and in checkpoint order; the other committer subtasks never receive
 * anything and never connect. One writer per target table is also what DuckLake needs: there, any
 * concurrent transaction that deletes from a table makes the other writers of that table fail to
 * commit. (Flink's post-commit global committer is not used: it loses the committables of the
 * final checkpoint of a bounded streaming job.)</p>
 *
 * <p>Idempotent: the transaction records each staging table in {@code ckpt_<sinkId>} and drops it.
 * A replayed committable (after a failover, or a COMMIT whose result was lost) whose table is
 * recorded there is skipped. A staging table that is neither present nor recorded is an error:
 * its rows would be lost silently otherwise. For the same reason the transaction checks that it
 * read back exactly the rows each writer copied in ({@link DbFlinkCommittable#rows()}): the
 * update count of each INSERT (append), or a count of the staging tables (upsert). A mismatch
 * rolls the commit back and fails the job instead of recording the checkpoint as committed.</p>
 *
 * <p>Upsert (a primary key is set): the transaction deletes every key the checkpoint touches from
 * the target, then inserts the last change of each key unless that change is a delete. Flink
 * commits checkpoints one by one in checkpoint order, also the ones restored after a failover
 * (before any new checkpoint can complete), so a later change of a key always wins. Target
 * columns the sink does not write get their default value on every update: a row is replaced as
 * a whole.</p>
 */
final class DbFlinkGlobalCommitter implements Committer<DbFlinkCommittable> {

    private static final Logger LOG = LoggerFactory.getLogger(DbFlinkGlobalCommitter.class);
    private static final long TRIM_INTERVAL_MS = 3_600_000L;

    private final DbFlinkSinkOptions options;
    private final String stateTable;
    private Connection connection;
    private String targetSchema;
    private long lastTrimMs;

    DbFlinkGlobalCommitter(DbFlinkSinkOptions options) {
        this.options = options;
        this.stateTable = Identifiers.qualified(options.stagingSchema, StagingNames.stateTable(options.sinkId));
    }

    @Override
    public void commit(Collection<CommitRequest<DbFlinkCommittable>> requests) throws IOException {
        if (requests.isEmpty()) {
            return;
        }
        Map<String, DbFlinkCommittable> byTable = new LinkedHashMap<>();
        for (CommitRequest<DbFlinkCommittable> r : requests) {
            byTable.put(r.getCommittable().stagingTable(), r.getCommittable());
        }
        List<DbFlinkCommittable> committables = new ArrayList<>(byTable.values());

        long backoff = options.retryInitialBackoffMs;
        for (int attempt = 0; ; attempt++) {
            try {
                Set<String> already = commitOnce(committables);
                for (CommitRequest<DbFlinkCommittable> r : requests) {
                    if (already.contains(r.getCommittable().stagingTable())) {
                        r.signalAlreadyCommitted();
                    }
                }
                return;
            } catch (SQLException | RuntimeException e) {
                closeQuietly();
                if (!SqlErrors.isRetryable(e) && !stateTableMissing(e) || attempt >= options.commitRetries) {
                    throw new IOException("dbflink-sinker [" + options.sinkId + "] failed to commit "
                            + committables + " into " + options.table() + " after " + (attempt + 1)
                            + " attempt(s): " + e.getMessage(), e);
                }
                LOG.warn("dbflink-sinker [{}] commit attempt {} failed, retrying in {} ms on a new connection: {}",
                        options.sinkId, attempt + 1, backoff, e.getMessage());
                SinkTables.sleep(backoff);
                backoff = Math.min(backoff * 2, options.retryMaxBackoffMs);
            }
        }
    }

    /**
     * The commit's connection could not see the state table it had just created with
     * {@code CREATE TABLE IF NOT EXISTS} ("Catalog Error: Table with name ckpt_… does not exist!",
     * seen once on DuckLake in UpsertJobTest on Windows, not reproduced). A new connection creates
     * it again if it is really gone, so the commit is retried there like a connection failure.
     * Safe for the same reason as every other retry: a committed staging table is dropped in the
     * commit's transaction, so with an empty state table a replay fails as "missing" instead of
     * writing its rows twice.
     */
    private boolean stateTableMissing(Throwable error) {
        String name = StagingNames.stateTable(options.sinkId).toLowerCase(java.util.Locale.ROOT);
        for (Throwable t = error; t != null; t = t.getCause()) {
            String m = t.getMessage() == null ? "" : t.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (m.contains("catalog error") && m.contains("table with name " + name + " does not exist")) {
                return true;
            }
        }
        return false;
    }

    /** @return the staging tables that had already been committed */
    private Set<String> commitOnce(List<DbFlinkCommittable> committables) throws SQLException {
        long started = System.nanoTime();
        Connection c = connection();
        List<String> tables = new ArrayList<>();
        for (DbFlinkCommittable committable : committables) {
            tables.add(committable.stagingTable());
        }
        c.setAutoCommit(false);
        boolean done = false;
        try {
            Set<String> already = recorded(c, tables);
            List<DbFlinkCommittable> todo = new ArrayList<>();
            for (DbFlinkCommittable committable : committables) {
                if (!already.contains(committable.stagingTable())) {
                    todo.add(committable);
                }
            }
            if (!todo.isEmpty()) {
                List<String> todoTables = new ArrayList<>();
                todo.forEach(t -> todoTables.add(t.stagingTable()));
                Set<String> present = SinkTables.existingTables(c, options.stagingSchema, todoTables);
                for (String table : todoTables) {
                    if (!present.contains(table)) {
                        throw new IllegalStateException("Staging table " + options.stagingSchema + "." + table
                                + " is missing and was never committed: its rows are lost. Was it dropped by "
                                + "hand, or does another running job use sink.id [" + options.sinkId + "]?");
                    }
                }
                String target = Identifiers.qualified(targetSchema, options.table);
                StringBuilder record = new StringBuilder("INSERT INTO " + stateTable
                        + " (staging_table, label, subtask, row_count, committed_at) VALUES ");
                try (Statement s = c.createStatement()) {
                    if (options.upsert()) {
                        checkStagedRows(s, todo);
                        upsert(s, target, todo);
                    }
                    for (int i = 0; i < todo.size(); i++) {
                        DbFlinkCommittable t = todo.get(i);
                        String staging = Identifiers.qualified(options.stagingSchema, t.stagingTable());
                        if (!options.upsert()) {
                            long inserted = s.executeLargeUpdate("INSERT INTO " + target + " BY NAME SELECT * FROM "
                                    + staging);
                            if (inserted != t.rows()) {
                                throw rowsMismatch(List.of(t), inserted);
                            }
                        }
                        record.append(i == 0 ? "" : ", ").append('(').append(Identifiers.literal(t.stagingTable()))
                                .append(", ").append(t.label()).append(", ").append(t.subtask()).append(", ")
                                .append(t.rows()).append(", now())");
                    }
                    s.execute(record.toString());
                    for (DbFlinkCommittable t : todo) {
                        s.execute("DROP TABLE " + Identifiers.qualified(options.stagingSchema, t.stagingTable()));
                    }
                    trimState(s);
                }
            }
            c.commit();
            done = true;
            if (!todo.isEmpty()) {
                long rows = todo.stream().mapToLong(DbFlinkCommittable::rows).sum();
                LOG.info("dbflink-sinker [{}] committed {} staging table(s), {} rows into {} in {} ms",
                        options.sinkId, todo.size(), rows, options.table(),
                        (System.nanoTime() - started) / 1_000_000);
            }
            if (!already.isEmpty()) {
                LOG.info("dbflink-sinker [{}] skipped {} staging table(s) committed before: {}",
                        options.sinkId, already.size(), already);
                dropIfExists(c, already);
            }
            return already;
        } finally {
            if (!done) {
                try {
                    c.rollback();
                } catch (SQLException ignored) {
                    // connection is discarded by the caller
                }
            }
        }
    }

    /**
     * Upsert: the staging tables must hold exactly the rows their writers copied in. (Append
     * checks the update count of each INSERT instead; an upsert inserts fewer rows than it reads.)
     */
    private void checkStagedRows(Statement s, List<DbFlinkCommittable> todo) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT count(*) FROM (");
        for (int i = 0; i < todo.size(); i++) {
            sql.append(i == 0 ? "" : " UNION ALL ").append("SELECT 1 FROM ")
                    .append(Identifiers.qualified(options.stagingSchema, todo.get(i).stagingTable()));
        }
        sql.append(")");
        long expected = todo.stream().mapToLong(DbFlinkCommittable::rows).sum();
        try (ResultSet rs = s.executeQuery(sql.toString())) {
            rs.next();
            long found = rs.getLong(1);
            if (found != expected) {
                throw rowsMismatch(todo, found);
            }
        }
    }

    /**
     * The staging data read back does not match what the writers copied in: committing would
     * lose rows (or add some) silently. Not retryable in place: the job fails, restores the
     * checkpoint and replays the commit, and keeps failing while the staging data stays wrong;
     * the staging tables are kept for inspection.
     */
    private IllegalStateException rowsMismatch(List<DbFlinkCommittable> tables, long found) {
        long expected = tables.stream().mapToLong(DbFlinkCommittable::rows).sum();
        return new IllegalStateException("Row count mismatch: " + options.stagingSchema + "." + tables
                + " should hold " + expected + " row(s) as written, but " + found + " were read back. The commit "
                + "was rolled back so no rows are lost silently; the staging tables are kept. The database "
                + "lost or could not read part of the staged data.");
    }

    /** Applies the changes of one checkpoint's staging tables: delete every touched key, insert the survivors. */
    private void upsert(Statement s, String target, List<DbFlinkCommittable> todo) throws SQLException {
        StringBuilder changes = new StringBuilder("(");
        for (int i = 0; i < todo.size(); i++) {
            changes.append(i == 0 ? "" : " UNION ALL ").append("SELECT * FROM ")
                    .append(Identifiers.qualified(options.stagingSchema, todo.get(i).stagingTable()));
        }
        changes.append(")");
        List<String> keys = new ArrayList<>();
        options.primaryKey.forEach(k -> keys.add(Identifiers.quote(k)));
        String keyList = String.join(", ", keys);
        StringBuilder match = new StringBuilder();
        for (String k : keys) {
            match.append(match.length() == 0 ? "" : " AND ").append(Identifiers.quote(options.table)).append('.')
                    .append(k).append(" = __dbflink_k.").append(k);
        }
        String seq = Identifiers.quote(DbFlinkSinkOptions.SEQ_COLUMN);
        String del = Identifiers.quote(DbFlinkSinkOptions.DELETE_COLUMN);
        s.execute("DELETE FROM " + target + " USING (SELECT DISTINCT " + keyList + " FROM " + changes
                + " AS __dbflink_c) AS __dbflink_k WHERE " + match);
        s.execute("INSERT INTO " + target + " BY NAME SELECT * EXCLUDE (" + seq + ", " + del + ") FROM " + changes
                + " AS __dbflink_c QUALIFY row_number() OVER (PARTITION BY " + keyList + " ORDER BY " + seq
                + " DESC) = 1 AND NOT " + del);
    }

    private Set<String> recorded(Connection c, List<String> tables) throws SQLException {
        StringBuilder in = new StringBuilder();
        for (String t : tables) {
            in.append(in.length() == 0 ? "" : ", ").append(Identifiers.literal(t));
        }
        Set<String> out = new HashSet<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT staging_table FROM " + stateTable + " WHERE staging_table IN (" + in + ")")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** Recorded tables are dropped in the same transaction; this only cleans up after manual meddling. */
    private void dropIfExists(Connection c, Set<String> tables) {
        try {
            c.setAutoCommit(true);
            try (Statement s = c.createStatement()) {
                for (String t : tables) {
                    s.execute("DROP TABLE IF EXISTS " + Identifiers.qualified(options.stagingSchema, t));
                }
            }
        } catch (SQLException e) {
            LOG.warn("dbflink-sinker [{}] could not drop committed staging tables {}: {}",
                    options.sinkId, tables, e.getMessage());
        }
    }

    /** Keeps the state table small; rows only matter while their committable can still be replayed. */
    private void trimState(Statement s) throws SQLException {
        long now = System.currentTimeMillis();
        if (now - lastTrimMs < TRIM_INTERVAL_MS) {
            return;
        }
        s.execute("DELETE FROM " + stateTable + " WHERE committed_at < now() - INTERVAL '"
                + options.stateRetention.toSeconds() + " seconds'");
        lastTrimMs = now;
    }

    private Connection connection() throws SQLException {
        if (connection == null) {
            Connection c = options.connections.open();
            try {
                targetSchema = SinkTables.targetSchema(c, options);
                SinkTables.ensureSchema(c, options.stagingSchema);
                SinkTables.disableInlining(c, options.stagingSchema);
                try (Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS " + stateTable + " (staging_table VARCHAR, label BIGINT, "
                            + "subtask INTEGER, row_count BIGINT, committed_at TIMESTAMP WITH TIME ZONE)");
                }
            } catch (SQLException e) {
                c.close();
                throw e;
            }
            connection = c;
        }
        connection.setAutoCommit(true);
        return connection;
    }

    private void closeQuietly() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // discarded
            }
            connection = null;
        }
    }

    @Override
    public void close() {
        closeQuietly();
    }
}
