package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.connector.sink2.CommittingSinkWriter;
import org.apache.flink.api.connector.sink2.StatefulSinkWriter;
import org.apache.flink.api.connector.sink2.WriterInitContext;
import org.apache.flink.metrics.Counter;
import org.slackerdb.dbflink.sinker.copy.ColumnEncoder;
import org.slackerdb.dbflink.sinker.copy.ColumnEncoders;
import org.slackerdb.dbflink.sinker.copy.CopyBuffer;
import org.slackerdb.dbflink.sinker.internal.Identifiers;
import org.slackerdb.dbflink.sinker.internal.StagingNames;
import org.slackerdb.jdbc.PGConnection;
import org.slackerdb.jdbc.copy.CopyIn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Buffers records and COPYs them into this subtask's staging table for the current checkpoint.
 *
 * <p>Staging writes are not visible to readers of the target table; the global committer moves
 * them into the target once the checkpoint is complete. Any failure while writing the staging
 * table fails the task: Flink then restores from the last checkpoint, and the half-written
 * staging table is dropped as a leftover (see {@link StagingNames}). Retrying a COPY here instead
 * could write the same rows twice.</p>
 */
final class DbFlinkSinkWriter<IN>
        implements StatefulSinkWriter<IN, DbFlinkWriterState>, CommittingSinkWriter<IN, DbFlinkCommittable> {

    private static final Logger LOG = LoggerFactory.getLogger(DbFlinkSinkWriter.class);

    private final DbFlinkSinkOptions options;
    private final RecordConverter<IN> converter;
    private final int subtask;
    private final Counter recordsOut;
    private final Counter bytesOut;

    private Connection connection;
    private String targetSchema;
    private List<String> columnNames;
    private ColumnEncoder[] encoders;
    private final CopyBuffer buffer;

    /** Id of the last checkpoint this writer took part in (or restored from). */
    private long lastCheckpointId;
    /** Staging table of the current checkpoint, {@code null} until the first flush. */
    private String staging;
    private long stagingLabel;
    private long stagingRows;

    DbFlinkSinkWriter(DbFlinkSinkOptions options, RecordConverter<IN> converter, WriterInitContext context)
            throws IOException {
        this.options = options;
        this.converter = converter;
        this.subtask = context.getTaskInfo().getIndexOfThisSubtask();
        this.recordsOut = context.metricGroup().getNumRecordsSendCounter();
        this.bytesOut = context.metricGroup().getNumBytesSendCounter();
        this.lastCheckpointId = context.getRestoredCheckpointId().orElse(0L);
        this.buffer = new CopyBuffer((int) Math.min(options.maxBytes, 1 << 20));
        try {
            open();
            dropLeftovers(context.getTaskInfo().getNumberOfParallelSubtasks());
        } catch (SQLException e) {
            closeQuietly();
            throw new IOException("dbflink-sinker [" + options.sinkId + "] subtask " + subtask
                    + " cannot initialize against " + options.table() + ": " + e.getMessage(), e);
        }
    }

    private void open() throws SQLException {
        connection = options.connections.open();
        targetSchema = SinkTables.targetSchema(connection, options);
        List<SinkTables.Column> columns =
                SinkTables.targetColumns(connection, targetSchema, options.table, options.columns);
        columnNames = columns.stream().map(SinkTables.Column::name).collect(Collectors.toList());
        encoders = new ColumnEncoder[columns.size()];
        for (int i = 0; i < encoders.length; i++) {
            encoders[i] = ColumnEncoders.forType(columns.get(i).name(), columns.get(i).type());
        }
        SinkTables.ensureSchema(connection, options.stagingSchema);
    }

    /**
     * Drops staging tables created after the restored checkpoint by this subtask index (and, on
     * subtask 0, by indexes that no longer exist after scaling down). Those tables belong to no
     * checkpoint up to the restored one, so nothing will ever commit them; tables with a lower
     * label may still be waiting for the committer and are left alone.
     */
    private void dropLeftovers(int parallelism) throws SQLException {
        for (String table : SinkTables.stagingTables(connection, options.stagingSchema, options.sinkId)) {
            StagingNames.Parsed p = StagingNames.parse(options.sinkId, table).orElse(null);
            if (p != null && isLeftover(p, lastCheckpointId, subtask, parallelism)) {
                LOG.info("dbflink-sinker [{}] drops leftover staging table {} (label {} > restored checkpoint {})",
                        options.sinkId, table, p.label, lastCheckpointId);
                try (Statement s = connection.createStatement()) {
                    s.execute("DROP TABLE IF EXISTS " + Identifiers.qualified(options.stagingSchema, table));
                }
            }
        }
    }

    static boolean isLeftover(StagingNames.Parsed table, long restoredCheckpointId, int subtask, int parallelism) {
        return table.label > restoredCheckpointId
                && (table.subtask == subtask || (subtask == 0 && table.subtask >= parallelism));
    }

    @Override
    public void write(IN element, Context context) throws IOException {
        Object[] fields = converter.toFields(element);
        try {
            buffer.addRow(fields, encoders);
        } catch (RuntimeException e) {
            throw new IOException("dbflink-sinker [" + options.sinkId + "] cannot encode record " + element
                    + " for columns " + columnNames + ": " + e.getMessage(), e);
        }
        if (buffer.rows() >= options.maxRows || buffer.size() >= options.maxBytes) {
            flushToStaging();
        }
    }

    @Override
    public void flush(boolean endOfInput) throws IOException {
        flushToStaging();
    }

    private void flushToStaging() throws IOException {
        if (buffer.rows() == 0) {
            return;
        }
        try {
            if (staging == null) {
                stagingLabel = lastCheckpointId + 1;
                String name = StagingNames.newName(options.sinkId, stagingLabel, subtask);
                try (Statement s = connection.createStatement()) {
                    s.execute("CREATE TABLE " + Identifiers.qualified(options.stagingSchema, name) + " AS SELECT "
                            + quotedColumns() + " FROM " + Identifiers.qualified(targetSchema, options.table)
                            + " LIMIT 0");
                }
                staging = name;
                stagingRows = 0;
            }
            CopyIn copy = connection.unwrap(PGConnection.class).getCopyAPI().copyIn(
                    // no column list: the staging table has exactly these columns in this order (CTAS above),
                    // and the server's COPY column list does not take quoted identifiers
                    "COPY " + Identifiers.qualified(options.stagingSchema, staging) + " FROM STDIN (FORMAT binary)");
            try {
                copy.writeToCopy(CopyBuffer.HEADER, 0, CopyBuffer.HEADER.length);
                copy.writeToCopy(buffer.array(), 0, buffer.size());
                copy.writeToCopy(CopyBuffer.TRAILER, 0, CopyBuffer.TRAILER.length);
                long copied = copy.endCopy();
                if (copied != buffer.rows()) {
                    throw new SQLException("COPY into " + staging + " reported " + copied + " rows, expected "
                            + buffer.rows());
                }
            } finally {
                if (copy.isActive()) {
                    copy.cancelCopy();
                }
            }
            stagingRows += buffer.rows();
            recordsOut.inc(buffer.rows());
            bytesOut.inc(buffer.size());
            buffer.reset();
        } catch (SQLException e) {
            throw new IOException("dbflink-sinker [" + options.sinkId + "] subtask " + subtask
                    + " failed to write staging table " + staging + ": " + e.getMessage(), e);
        }
    }

    private String quotedColumns() {
        return columnNames.stream().map(Identifiers::quote).collect(Collectors.joining(", "));
    }

    @Override
    public Collection<DbFlinkCommittable> prepareCommit() {
        if (staging == null) {
            return Collections.emptyList();
        }
        DbFlinkCommittable committable = new DbFlinkCommittable(staging, stagingRows, subtask, stagingLabel);
        staging = null;
        stagingRows = 0;
        return Collections.singletonList(committable);
    }

    @Override
    public List<DbFlinkWriterState> snapshotState(long checkpointId) {
        lastCheckpointId = checkpointId;
        return Collections.emptyList();
    }

    @Override
    public void close() {
        // A staging table not yet handed to the committer can never be committed.
        if (staging != null && connection != null) {
            try (Statement s = connection.createStatement()) {
                s.execute("DROP TABLE IF EXISTS " + Identifiers.qualified(options.stagingSchema, staging));
            } catch (SQLException e) {
                LOG.warn("dbflink-sinker [{}] could not drop unfinished staging table {}: {}",
                        options.sinkId, staging, e.getMessage());
            }
            staging = null;
        }
        closeQuietly();
    }

    private void closeQuietly() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // closing anyway
            }
            connection = null;
        }
    }
}
