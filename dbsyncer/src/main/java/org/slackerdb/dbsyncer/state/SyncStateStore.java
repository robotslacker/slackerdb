package org.slackerdb.dbsyncer.state;

import org.slackerdb.dbsyncer.engine.TxPosition;
import org.slackerdb.dbsyncer.util.SqlIdentifiers;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * sysaux.v$dbsync_* 的读写。
 *
 * <p>检查点写入方法接收一个外部 {@link Connection}：它必须与目标数据写入处于同一个
 * DuckDB 事务，才能保证"整批数据 + 位点"原子提交。</p>
 */
public final class SyncStateStore {

    private final Connection connection;
    private final String catalog;

    public SyncStateStore(Connection connection, String catalog) {
        this.connection = connection;
        this.catalog = catalog;
    }

    public String catalog() {
        return catalog;
    }

    private String sysaux() {
        return SqlIdentifiers.qualifiedSchema(catalog, "sysaux");
    }

    private String table(String name) {
        return sysaux() + "." + name;
    }

    public synchronized void initialize() throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + sysaux());
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s (
                      job_name VARCHAR PRIMARY KEY,
                      config_hash VARCHAR,
                      state VARCHAR,
                      phase VARCHAR,
                      source_type VARCHAR,
                      target_catalog VARCHAR,
                      target_schema VARCHAR,
                      started_at TIMESTAMP,
                      stopped_at TIMESTAMP,
                      last_error VARCHAR,
                      updated_at TIMESTAMP
                    )
                    """.formatted(table("v$dbsync_job")));
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s (
                      job_name VARCHAR PRIMARY KEY,
                      source_type VARCHAR,
                      lsn BIGINT,
                      binlog_file VARCHAR,
                      binlog_pos BIGINT,
                      gtid_set VARCHAR,
                      rows_applied BIGINT,
                      updated_at TIMESTAMP
                    )
                    """.formatted(table("v$dbsync_checkpoint")));
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s (
                      job_name VARCHAR,
                      source_schema VARCHAR,
                      source_table VARCHAR,
                      target_schema VARCHAR,
                      target_table VARCHAR,
                      snapshot_done BOOLEAN,
                      snapshot_rows BIGINT,
                      last_op VARCHAR,
                      last_event_at TIMESTAMP,
                      PRIMARY KEY (job_name, source_schema, source_table)
                    )
                    """.formatted(table("v$dbsync_table")));
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS %s (
                      run_id VARCHAR PRIMARY KEY,
                      job_name VARCHAR,
                      started_at TIMESTAMP,
                      ended_at TIMESTAMP,
                      state VARCHAR,
                      error VARCHAR,
                      rows_read BIGINT,
                      rows_applied BIGINT
                    )
                    """.formatted(table("v$dbsync_run")));

        }
    }

    /** 服务重启后，把上次残留的运行态统一标为 FAILED。 */
    public synchronized void recoverInterruptedJobs() throws SQLException {
        String sql = "UPDATE " + table("v$dbsync_job")
                + " SET state = 'FAILED', phase = 'STOPPED', last_error = 'server restart', updated_at = ?"
                + " WHERE state IN ('STARTING','RETRYING','SNAPSHOT','STREAMING','STOPPING')";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.from(Instant.now()));
            statement.executeUpdate();
        }
    }

    public synchronized void upsertJob(String jobName, String configHash, String state, String phase,
                                       String sourceType, String targetCatalog, String targetSchema)
            throws SQLException {
        String sql = "INSERT INTO " + table("v$dbsync_job")
                + " (job_name, config_hash, state, phase, source_type, target_catalog, target_schema,"
                + "  started_at, stopped_at, last_error, updated_at)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?)"
                + " ON CONFLICT (job_name) DO UPDATE SET"
                + "  config_hash=excluded.config_hash, state=excluded.state, phase=excluded.phase,"
                + "  source_type=excluded.source_type, target_catalog=excluded.target_catalog,"
                + "  target_schema=excluded.target_schema, updated_at=excluded.updated_at";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            Timestamp now = Timestamp.from(Instant.now());
            statement.setString(1, jobName);
            statement.setString(2, configHash);
            statement.setString(3, state);
            statement.setString(4, phase);
            statement.setString(5, sourceType);
            statement.setString(6, targetCatalog);
            statement.setString(7, targetSchema);
            statement.setTimestamp(8, now);
            statement.setTimestamp(9, null);
            statement.setString(10, null);
            statement.setTimestamp(11, now);
            statement.executeUpdate();
        }
    }

    public synchronized void updateJobState(String jobName, String state, String phase, String error)
            throws SQLException {
        String sql = "UPDATE " + table("v$dbsync_job")
                + " SET state=?, phase=?, last_error=?, updated_at=? WHERE job_name=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, state);
            statement.setString(2, phase);
            statement.setString(3, truncate(error, 4000));
            statement.setTimestamp(4, Timestamp.from(Instant.now()));
            statement.setString(5, jobName);
            statement.executeUpdate();
        }
    }

    public synchronized void markStopped(String jobName, String state) throws SQLException {
        String sql = "UPDATE " + table("v$dbsync_job")
                + " SET state=?, phase='STOPPED', stopped_at=?, updated_at=? WHERE job_name=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            Timestamp now = Timestamp.from(Instant.now());
            statement.setString(1, state);
            statement.setTimestamp(2, now);
            statement.setTimestamp(3, now);
            statement.setString(4, jobName);
            statement.executeUpdate();
        }
    }

    public synchronized String loadJobState(String jobName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT state FROM " + table("v$dbsync_job") + " WHERE job_name=?")) {
            statement.setString(1, jobName);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized String loadConfigHash(String jobName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT config_hash FROM " + table("v$dbsync_job") + " WHERE job_name=?")) {
            statement.setString(1, jobName);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized Checkpoint loadCheckpoint(String jobName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT source_type, lsn, binlog_file, binlog_pos, gtid_set, rows_applied, updated_at"
                        + " FROM " + table("v$dbsync_checkpoint") + " WHERE job_name=?")) {
            statement.setString(1, jobName);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Checkpoint(
                        rs.getString(1),
                        rs.getLong(2),
                        rs.getString(3),
                        rs.getLong(4),
                        rs.getString(5),
                        rs.getLong(6),
                        rs.getTimestamp(7)
                );
            }
        }
    }

    /** 必须在目标写入事务内调用。 */
    public void saveCheckpoint(Connection tx, String jobName, TxPosition position, long rowsApplied)
            throws SQLException {
        String sql = "INSERT INTO " + table("v$dbsync_checkpoint")
                + " (job_name, source_type, lsn, binlog_file, binlog_pos, gtid_set, rows_applied, updated_at)"
                + " VALUES (?,?,?,?,?,?,?,?)"
                + " ON CONFLICT (job_name) DO UPDATE SET"
                + "  source_type=excluded.source_type, lsn=excluded.lsn, binlog_file=excluded.binlog_file,"
                + "  binlog_pos=excluded.binlog_pos, gtid_set=excluded.gtid_set,"
                + "  rows_applied=excluded.rows_applied, updated_at=excluded.updated_at";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setString(1, jobName);
            statement.setString(2, position.typeName());
            statement.setLong(3, position.lsn);
            statement.setString(4, position.binlogFile);
            statement.setLong(5, position.binlogPosition);
            statement.setString(6, position.gtidSet);
            statement.setLong(7, rowsApplied);
            statement.setTimestamp(8, Timestamp.from(Instant.now()));
            statement.executeUpdate();
        }
    }

    public synchronized void clearCheckpoint(String jobName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM " + table("v$dbsync_checkpoint") + " WHERE job_name=?")) {
            statement.setString(1, jobName);
            statement.executeUpdate();
        }
    }

    public synchronized void clearTableStates(String jobName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM " + table("v$dbsync_table") + " WHERE job_name=?")) {
            statement.setString(1, jobName);
            statement.executeUpdate();
        }
    }

    public synchronized Map<String, TableState> loadTableStates(String jobName) throws SQLException {
        Map<String, TableState> result = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT source_schema, source_table, target_schema, target_table, snapshot_done,"
                        + " snapshot_rows, last_op, last_event_at FROM " + table("v$dbsync_table")
                        + " WHERE job_name=?")) {
            statement.setString(1, jobName);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    TableState state = new TableState(
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getBoolean(5), rs.getLong(6), rs.getString(7), rs.getTimestamp(8));
                    result.put(key(state.sourceSchema, state.sourceTable), state);
                }
            }
        }
        return result;
    }

    /** 必须在目标写入事务内调用。 */
    public void upsertTableState(Connection tx, String jobName, String sourceSchema, String sourceTable,
                                 String targetSchema, String targetTable, boolean snapshotDone,
                                 long snapshotRows, String lastOp, Timestamp lastEventAt)
            throws SQLException {
        String sql = "INSERT INTO " + table("v$dbsync_table")
                + " (job_name, source_schema, source_table, target_schema, target_table,"
                + "  snapshot_done, snapshot_rows, last_op, last_event_at)"
                + " VALUES (?,?,?,?,?,?,?,?,?)"
                + " ON CONFLICT (job_name, source_schema, source_table) DO UPDATE SET"
                + "  target_schema=excluded.target_schema, target_table=excluded.target_table,"
                + "  snapshot_done=excluded.snapshot_done, snapshot_rows=excluded.snapshot_rows,"
                + "  last_op=excluded.last_op, last_event_at=excluded.last_event_at";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setString(1, jobName);
            statement.setString(2, sourceSchema);
            statement.setString(3, sourceTable);
            statement.setString(4, targetSchema);
            statement.setString(5, targetTable);
            statement.setBoolean(6, snapshotDone);
            statement.setLong(7, snapshotRows);
            statement.setString(8, lastOp);
            statement.setTimestamp(9, lastEventAt);
            statement.executeUpdate();
        }
    }

    /** 增量批提交时更新表级最近操作；必须在目标事务内调用。 */
    public void touchTableState(Connection tx, String jobName, String sourceSchema, String sourceTable,
                                String lastOp, Timestamp lastEventAt) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE " + table("v$dbsync_table")
                        + " SET last_op=?, last_event_at=? WHERE job_name=? AND source_schema=? AND source_table=?")) {
            statement.setString(1, lastOp);
            statement.setTimestamp(2, lastEventAt);
            statement.setString(3, jobName);
            statement.setString(4, sourceSchema);
            statement.setString(5, sourceTable);
            statement.executeUpdate();
        }
    }

    public synchronized void insertRun(String runId, String jobName, String state) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO " + table("v$dbsync_run")
                        + " (run_id, job_name, started_at, ended_at, state, error, rows_read, rows_applied)"
                        + " VALUES (?,?,?,?,?,?,?,?)")) {
            statement.setString(1, runId);
            statement.setString(2, jobName);
            statement.setTimestamp(3, Timestamp.from(Instant.now()));
            statement.setTimestamp(4, null);
            statement.setString(5, state);
            statement.setString(6, null);
            statement.setLong(7, 0);
            statement.setLong(8, 0);
            statement.executeUpdate();
        }
    }

    public synchronized void finishRun(String runId, String state, String error,
                                       long rowsRead, long rowsApplied) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table("v$dbsync_run")
                        + " SET ended_at=?, state=?, error=?, rows_read=?, rows_applied=? WHERE run_id=?")) {
            statement.setTimestamp(1, Timestamp.from(Instant.now()));
            statement.setString(2, state);
            statement.setString(3, truncate(error, 4000));
            statement.setLong(4, rowsRead);
            statement.setLong(5, rowsApplied);
            statement.setString(6, runId);
            statement.executeUpdate();
        }
    }

    private static String key(String schema, String table) {
        return (schema + "." + table).toLowerCase(Locale.ROOT);
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    public static final class Checkpoint {
        public final String sourceType;
        public final long lsn;
        public final String binlogFile;
        public final long binlogPosition;
        public final String gtidSet;
        public final long rowsApplied;
        public final Timestamp updatedAt;

        Checkpoint(String sourceType, long lsn, String binlogFile, long binlogPosition,
                   String gtidSet, long rowsApplied, Timestamp updatedAt) {
            this.sourceType = sourceType;
            this.lsn = lsn;
            this.binlogFile = binlogFile;
            this.binlogPosition = binlogPosition;
            this.gtidSet = gtidSet;
            this.rowsApplied = rowsApplied;
            this.updatedAt = updatedAt;
        }

        public TxPosition toPosition() {
            if ("pg_lsn".equalsIgnoreCase(sourceType)) {
                return TxPosition.pg(lsn);
            }
            return TxPosition.mysql(binlogFile, binlogPosition, gtidSet);
        }
    }

    public static final class TableState {
        public final String sourceSchema;
        public final String sourceTable;
        public final String targetSchema;
        public final String targetTable;
        public final boolean snapshotDone;
        public final long snapshotRows;
        public final String lastOp;
        public final Timestamp lastEventAt;

        TableState(String sourceSchema, String sourceTable, String targetSchema, String targetTable,
                   boolean snapshotDone, long snapshotRows, String lastOp, Timestamp lastEventAt) {
            this.sourceSchema = sourceSchema;
            this.sourceTable = sourceTable;
            this.targetSchema = targetSchema;
            this.targetTable = targetTable;
            this.snapshotDone = snapshotDone;
            this.snapshotRows = snapshotRows;
            this.lastOp = lastOp;
            this.lastEventAt = lastEventAt;
        }
    }
}
