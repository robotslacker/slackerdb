package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.connector.sink2.Committer;
import org.apache.flink.api.connector.sink2.CommitterInitContext;
import org.apache.flink.api.connector.sink2.StatefulSinkWriter;
import org.apache.flink.api.connector.sink2.Sink;
import org.apache.flink.api.connector.sink2.SupportsCommitter;
import org.apache.flink.api.connector.sink2.SupportsWriterState;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.connector.sink2.WriterInitContext;
import org.apache.flink.core.io.SimpleVersionedSerializer;
import org.apache.flink.streaming.api.connector.sink2.CommittableMessage;
import org.apache.flink.streaming.api.connector.sink2.SupportsPreCommitTopology;
import org.apache.flink.streaming.api.connector.sink2.SupportsPreWriteTopology;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.slackerdb.dbflink.sinker.internal.ConnectionFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Exactly-once Flink sink for a SlackerDB table, on a single node or on DuckLake: appends, or
 * with a primary key applies a changelog (upsert).
 *
 * <pre>{@code
 * stream.sinkTo(DbFlinkSink.<Event>builder()
 *         .url("jdbc:slackerdb://n1:5432,n2:5432/db")
 *         .username("main").password("")
 *         .table("ods.events")
 *         .sinkId("ods_events")
 *         .columns("id", "name", "ts")
 *         .converter(e -> new Object[]{e.id, e.name, e.ts})
 *         .build());
 * }</pre>
 *
 * <p>How it works (docs/DBFLINK-SINKER-DESIGN.md): each writer subtask COPYs its records into
 * its own staging table; when a checkpoint completes, one global committer moves all staging
 * tables of that checkpoint into the target table in one transaction. Rows become visible when
 * the checkpoint that contains them completes, so checkpointing must be enabled (without it,
 * rows are committed only when a bounded job ends).</p>
 *
 * <p>Upsert: set {@link Builder#primaryKey} (and {@link Builder#columns}); the converter's
 * {@link RecordConverter#kind} gives the change kind, e.g. {@link RecordConverter#row()} for
 * {@code Row}s. The sink keys its input by the primary key, so all changes of a key keep their
 * order: keep that order upstream too (one source partition per key).</p>
 */
public final class DbFlinkSink<IN> implements Sink<IN>,
        SupportsWriterState<IN, DbFlinkWriterState>,
        SupportsCommitter<DbFlinkCommittable>,
        SupportsPreCommitTopology<DbFlinkCommittable, DbFlinkCommittable>,
        SupportsPreWriteTopology<IN> {

    private static final long serialVersionUID = 1L;

    private final DbFlinkSinkOptions options;
    private final RecordConverter<IN> converter;

    DbFlinkSink(DbFlinkSinkOptions options, RecordConverter<IN> converter) {
        this.options = options;
        this.converter = converter;
    }

    public static <IN> Builder<IN> builder() {
        return new Builder<>();
    }

    public DbFlinkSinkOptions options() {
        return options;
    }

    @Override
    public StatefulSinkWriter<IN, DbFlinkWriterState> createWriter(WriterInitContext context) throws IOException {
        return new DbFlinkSinkWriter<>(options, converter, context);
    }

    @Override
    public StatefulSinkWriter<IN, DbFlinkWriterState> restoreWriter(
            WriterInitContext context, Collection<DbFlinkWriterState> recoveredState) throws IOException {
        return new DbFlinkSinkWriter<>(options, converter, context);
    }

    @Override
    public SimpleVersionedSerializer<DbFlinkWriterState> getWriterStateSerializer() {
        return new DbFlinkWriterState.Serializer();
    }

    @Override
    public Committer<DbFlinkCommittable> createCommitter(CommitterInitContext context) {
        return new DbFlinkGlobalCommitter(options);
    }

    @Override
    public SimpleVersionedSerializer<DbFlinkCommittable> getCommittableSerializer() {
        return new DbFlinkCommittable.Serializer();
    }

    /** Routes every committable to committer subtask 0: one transaction per checkpoint, one writer of the target. */
    @Override
    public DataStream<CommittableMessage<DbFlinkCommittable>> addPreCommitTopology(
            DataStream<CommittableMessage<DbFlinkCommittable>> committables) {
        return committables.global();
    }

    @Override
    public SimpleVersionedSerializer<DbFlinkCommittable> getWriteResultSerializer() {
        return new DbFlinkCommittable.Serializer();
    }

    /** Upsert: all changes of one key go to one writer subtask, in order. */
    @Override
    public DataStream<IN> addPreWriteTopology(DataStream<IN> input) {
        if (!options.upsert() || !options.shuffleByPrimaryKey) {
            return input;
        }
        return input.keyBy(new PrimaryKeySelector<>(converter, options.keyPositions), Types.STRING);
    }

    /** Builder; {@code url}, {@code table}, {@code sinkId} and {@code converter} are required. */
    public static final class Builder<IN> {
        private String url;
        private String username;
        private String password;
        private final Map<String, String> properties = new HashMap<>();
        private String table;
        private String sinkId;
        private String stagingSchema = DbFlinkSinkOptions.DEFAULT_STAGING_SCHEMA;
        private List<String> columns;
        private long maxRows = DbFlinkSinkOptions.DEFAULT_MAX_ROWS;
        private long maxBytes = DbFlinkSinkOptions.DEFAULT_MAX_BYTES;
        private int commitRetries = DbFlinkSinkOptions.DEFAULT_COMMIT_RETRIES;
        private long retryInitialBackoffMs = 1_000L;
        private long retryMaxBackoffMs = 30_000L;
        private Duration stateRetention = DbFlinkSinkOptions.DEFAULT_STATE_RETENTION;
        private List<String> primaryKey;
        private boolean shuffleByPrimaryKey = true;
        private RecordConverter<IN> converter;

        private Builder() {
        }

        /** {@code jdbc:slackerdb://host:port[,host:port...]/database} */
        public Builder<IN> url(String url) {
            this.url = url;
            return this;
        }

        public Builder<IN> username(String username) {
            this.username = username;
            return this;
        }

        public Builder<IN> password(String password) {
            this.password = password;
            return this;
        }

        /** Extra driver connection properties. */
        public Builder<IN> property(String key, String value) {
            properties.put(key, value);
            return this;
        }

        /** {@code table} or {@code schema.table}; the table must exist. */
        public Builder<IN> table(String table) {
            this.table = table;
            return this;
        }

        /**
         * Required, stable identity of this sink: names its staging and state tables, and keeps
         * commits idempotent across restarts. Keep it unchanged when the job is upgraded from a
         * savepoint; never let two running jobs share one.
         */
        public Builder<IN> sinkId(String sinkId) {
            this.sinkId = sinkId;
            return this;
        }

        /** Schema for staging and state tables, default {@code __dbflink}. */
        public Builder<IN> stagingSchema(String stagingSchema) {
            this.stagingSchema = stagingSchema;
            return this;
        }

        /** Target columns in record order; default: all columns of the table, in table order. */
        public Builder<IN> columns(String... columns) {
            this.columns = Arrays.asList(columns);
            return this;
        }

        public Builder<IN> columns(List<String> columns) {
            this.columns = columns;
            return this;
        }

        /** Rows buffered before a COPY into the staging table, default 500000 (upsert: distinct keys). */
        public Builder<IN> bufferFlushMaxRows(long maxRows) {
            this.maxRows = maxRows;
            return this;
        }

        /** Encoded bytes buffered before a COPY into the staging table, default 64 MB. */
        public Builder<IN> bufferFlushMaxBytes(long maxBytes) {
            this.maxBytes = maxBytes;
            return this;
        }

        /** Retries of a failed commit on a new connection, default 10 (exponential backoff 1 s .. 30 s). */
        public Builder<IN> commitMaxRetries(int retries) {
            this.commitRetries = retries;
            return this;
        }

        public Builder<IN> commitRetryBackoff(Duration initial, Duration max) {
            this.retryInitialBackoffMs = initial.toMillis();
            this.retryMaxBackoffMs = max.toMillis();
            return this;
        }

        /** How long committed staging tables stay recorded in the state table, default 7 days. */
        public Builder<IN> stateRetention(Duration retention) {
            this.stateRetention = retention;
            return this;
        }

        /**
         * Primary key columns, among {@link #columns}: turns the sink into an upsert sink that
         * applies inserts, updates and deletes by this key. On a single node a target table with
         * its own primary key must have exactly this key; DuckLake tables have none.
         */
        public Builder<IN> primaryKey(String... columns) {
            this.primaryKey = Arrays.asList(columns);
            return this;
        }

        public Builder<IN> primaryKey(List<String> columns) {
            this.primaryKey = columns;
            return this;
        }

        /**
         * Upsert only: key the input by the primary key before the writers (default on). Turn it
         * off only when the input is already partitioned by the key, as Flink SQL does.
         */
        public Builder<IN> shuffleByPrimaryKey(boolean shuffle) {
            this.shuffleByPrimaryKey = shuffle;
            return this;
        }

        public Builder<IN> converter(RecordConverter<IN> converter) {
            this.converter = converter;
            return this;
        }

        public DbFlinkSink<IN> build() {
            if (converter == null) {
                throw new IllegalArgumentException("converter is required");
            }
            if (table == null) {
                throw new IllegalArgumentException("table is required");
            }
            String[] parts = DbFlinkSinkOptions.splitTableName(table);
            DbFlinkSinkOptions options = new DbFlinkSinkOptions(
                    new ConnectionFactory(url, username, password, properties), parts[0], parts[1], sinkId,
                    stagingSchema, columns, maxRows, maxBytes, commitRetries, retryInitialBackoffMs,
                    retryMaxBackoffMs, stateRetention, primaryKey, shuffleByPrimaryKey);
            return new DbFlinkSink<>(options, converter);
        }
    }
}
