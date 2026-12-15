package org.slackerdb.dbflink.sinker;

import org.slackerdb.dbflink.sinker.internal.ConnectionFactory;
import org.slackerdb.dbflink.sinker.internal.Identifiers;

import java.io.Serializable;
import java.time.Duration;
import java.util.List;

/** Immutable sink settings, shipped to every writer and to the global committer. */
public final class DbFlinkSinkOptions implements Serializable {
    private static final long serialVersionUID = 1L;

    public static final String DEFAULT_STAGING_SCHEMA = "__dbflink";
    public static final long DEFAULT_MAX_ROWS = 100_000L;
    public static final long DEFAULT_MAX_BYTES = 64L << 20;
    public static final int DEFAULT_COMMIT_RETRIES = 10;
    public static final Duration DEFAULT_STATE_RETENTION = Duration.ofDays(7);

    final ConnectionFactory connections;
    /** Target schema; {@code null} means the connection's current schema. */
    final String schema;
    final String table;
    final String sinkId;
    final String stagingSchema;
    /** Target columns in record order; {@code null} means all columns of the target table. */
    final List<String> columns;
    final long maxRows;
    final long maxBytes;
    final int commitRetries;
    final long retryInitialBackoffMs;
    final long retryMaxBackoffMs;
    final Duration stateRetention;

    DbFlinkSinkOptions(ConnectionFactory connections, String schema, String table, String sinkId,
                       String stagingSchema, List<String> columns, long maxRows, long maxBytes,
                       int commitRetries, long retryInitialBackoffMs, long retryMaxBackoffMs,
                       Duration stateRetention) {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("table-name is required");
        }
        if (maxRows < 1 || maxBytes < 1024) {
            throw new IllegalArgumentException("sink.buffer-flush.max-rows must be >= 1 and max-bytes >= 1kb");
        }
        if (commitRetries < 0) {
            throw new IllegalArgumentException("sink.commit.max-retries must be >= 0");
        }
        this.connections = connections;
        this.schema = schema;
        this.table = table;
        this.sinkId = Identifiers.checkSinkId(sinkId);
        this.stagingSchema = stagingSchema == null ? DEFAULT_STAGING_SCHEMA : stagingSchema;
        this.columns = columns == null ? null : List.copyOf(columns);
        this.maxRows = maxRows;
        this.maxBytes = maxBytes;
        this.commitRetries = commitRetries;
        this.retryInitialBackoffMs = retryInitialBackoffMs;
        this.retryMaxBackoffMs = retryMaxBackoffMs;
        this.stateRetention = stateRetention;
    }

    /** Parses {@code table} or {@code schema.table} (no quoting). */
    static String[] splitTableName(String name) {
        int dot = name.indexOf('.');
        if (dot < 0) {
            return new String[]{null, name.trim()};
        }
        if (name.indexOf('.', dot + 1) >= 0) {
            throw new IllegalArgumentException("table-name must be <table> or <schema>.<table>: " + name);
        }
        return new String[]{name.substring(0, dot).trim(), name.substring(dot + 1).trim()};
    }

    public String sinkId() {
        return sinkId;
    }

    public String table() {
        return schema == null ? table : schema + "." + table;
    }

    @Override
    public String toString() {
        return "DbFlinkSinkOptions{url=" + connections.url() + ", table=" + table() + ", sinkId=" + sinkId
                + ", stagingSchema=" + stagingSchema + ", columns=" + columns + ", maxRows=" + maxRows
                + ", maxBytes=" + maxBytes + ", commitRetries=" + commitRetries + '}';
    }
}
