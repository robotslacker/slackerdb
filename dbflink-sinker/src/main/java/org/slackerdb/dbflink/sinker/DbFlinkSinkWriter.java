package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.connector.sink2.CommittingSinkWriter;
import org.apache.flink.api.connector.sink2.StatefulSinkWriter;
import org.apache.flink.api.connector.sink2.WriterInitContext;
import org.apache.flink.metrics.Counter;
import org.apache.flink.types.RowKind;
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
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Buffers records and COPYs them into this subtask's staging table for the current checkpoint.
 *
 * <p>Staging writes are not visible to readers of the target table; the global committer moves
 * them into the target once the checkpoint is complete. Any failure while writing the staging
 * table fails the task: Flink then restores from the last checkpoint, and the half-written
 * staging table is dropped as a leftover (see {@link StagingNames}). Retrying a COPY here instead
 * could write the same rows twice.</p>
 *
 * <p>With a primary key (upsert), each staging row also carries a sequence number in writer
 * order and a delete flag; the committer keeps the last change per key. {@code UPDATE_BEFORE}
 * records are dropped. All changes of one key must reach the same writer subtask: the sink keys
 * its input by the primary key (DataStream), or the Flink SQL planner does.</p>
 *
 * <p>Upsert buffers are folded: a buffer keeps only the latest change of each key, so a key
 * updated many times between two flushes (an aggregation, say) costs one staging row.</p>
 */
final class DbFlinkSinkWriter<IN>
        implements StatefulSinkWriter<IN, DbFlinkWriterState>, CommittingSinkWriter<IN, DbFlinkCommittable> {

    private static final Logger LOG = LoggerFactory.getLogger(DbFlinkSinkWriter.class);
    /** Approximate heap per fold-map key beyond its characters: entry, String and array headers. */
    private static final int FOLD_ENTRY_OVERHEAD = 96;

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
    /** Upsert: sequence number of the next change, increasing in write order. */
    private long seq;
    /** Upsert: the latest encoded change of each key since the last flush, in first-seen order. */
    private final Map<String, byte[]> folded;
    private long foldedBytes;
    private final CopyBuffer scratch;
    private long changesIn;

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
        this.folded = options.upsert() ? new LinkedHashMap<>() : null;
        this.scratch = options.upsert() ? new CopyBuffer(256) : null;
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
        encoders = new ColumnEncoder[columns.size() + (options.upsert() ? 2 : 0)];
        for (int i = 0; i < columns.size(); i++) {
            encoders[i] = ColumnEncoders.forType(columns.get(i).name(), columns.get(i).type());
        }
        if (options.upsert()) {
            encoders[columns.size()] = ColumnEncoders.forType(DbFlinkSinkOptions.SEQ_COLUMN, "BIGINT");
            encoders[columns.size() + 1] = ColumnEncoders.forType(DbFlinkSinkOptions.DELETE_COLUMN, "BOOLEAN");
            checkTargetKey();
        }
        SinkTables.ensureSchema(connection, options.stagingSchema);
        SinkTables.disableInlining(connection, options.stagingSchema);
    }

    /**
     * A target table with a primary key (single node) must have the sink's key: the committer
     * deletes and re-inserts by the sink's key, which would break any other key at commit time.
     */
    private void checkTargetKey() throws SQLException {
        List<String> targetKey = SinkTables.primaryKey(connection, targetSchema, options.table);
        if (targetKey.isEmpty()) {
            return;
        }
        Set<String> a = new HashSet<>();
        targetKey.forEach(k -> a.add(k.toLowerCase(Locale.ROOT)));
        Set<String> b = new HashSet<>();
        options.primaryKey.forEach(k -> b.add(k.toLowerCase(Locale.ROOT)));
        if (!a.equals(b)) {
            throw new SQLException("The sink's primary key " + options.primaryKey + " differs from the primary key "
                    + targetKey + " of " + options.table() + "; declare the same key in Flink", "42P10");
        }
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
        RowKind kind = converter.kind(element);
        if (kind != RowKind.INSERT && !options.upsert()) {
            throw new IOException("dbflink-sinker [" + options.sinkId + "] got a " + kind + " record but the sink "
                    + "has no primary key; declare one to write a changelog: " + element);
        }
        if (kind == RowKind.UPDATE_BEFORE) {
            return;
        }
        Object[] fields = converter.toFields(element);
        if (options.upsert()) {
            if (fields.length != columnNames.size()) {
                throw new IOException("dbflink-sinker [" + options.sinkId + "] record " + element + " has "
                        + fields.length + " fields, the sink's columns are " + columnNames);
            }
            for (int p : options.keyPositions) {
                if (fields[p] == null) {
                    throw new IOException("dbflink-sinker [" + options.sinkId + "] primary key column ["
                            + columnNames.get(p) + "] is NULL in " + element);
                }
            }
            fields = Arrays.copyOf(fields, fields.length + 2);
            fields[fields.length - 2] = seq++;
            fields[fields.length - 1] = kind == RowKind.DELETE;
            byte[] tuple;
            try {
                scratch.reset();
                scratch.addRow(fields, encoders);
                tuple = scratch.copyOfContent();
            } catch (RuntimeException e) {
                throw new IOException("dbflink-sinker [" + options.sinkId + "] cannot encode record " + element
                        + " for columns " + columnNames + ": " + e.getMessage(), e);
            }
            String key = PrimaryKeySelector.key(fields, options.keyPositions);
            byte[] previous = folded.put(key, tuple);
            // max-bytes bounds the heap the fold map takes: tuples plus, per key, the key string and the map entry
            foldedBytes += tuple.length - (previous == null ? -(2L * key.length() + FOLD_ENTRY_OVERHEAD) : previous.length);
            changesIn++;
            if (folded.size() >= options.maxRows || foldedBytes >= options.maxBytes) {
                flushToStaging();
            }
            return;
        }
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
        if (folded != null && !folded.isEmpty()) {
            buffer.reset();
            for (byte[] tuple : folded.values()) {
                buffer.addEncodedRow(tuple);
            }
            if (LOG.isDebugEnabled()) {
                LOG.debug("dbflink-sinker [{}] subtask {} folded {} changes into {} rows", options.sinkId, subtask,
                        changesIn, folded.size());
            }
            folded.clear();
            foldedBytes = 0;
            changesIn = 0;
        }
        if (buffer.rows() == 0) {
            return;
        }
        try {
            if (staging == null) {
                stagingLabel = lastCheckpointId + 1;
                String name = StagingNames.newName(options.sinkId, stagingLabel, subtask);
                try (Statement s = connection.createStatement()) {
                    s.execute("CREATE TABLE " + Identifiers.qualified(options.stagingSchema, name) + " AS SELECT "
                            + quotedColumns() + bookkeepingColumns() + " FROM "
                            + Identifiers.qualified(targetSchema, options.table)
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

    private String bookkeepingColumns() {
        return options.upsert()
                ? ", 0::BIGINT AS " + Identifiers.quote(DbFlinkSinkOptions.SEQ_COLUMN) + ", false AS "
                + Identifiers.quote(DbFlinkSinkOptions.DELETE_COLUMN)
                : "";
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
