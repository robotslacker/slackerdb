package org.slackerdb.dbflink.sinker.table;

import org.apache.flink.configuration.ConfigOption;
import org.apache.flink.configuration.ConfigOptions;
import org.apache.flink.configuration.MemorySize;
import org.apache.flink.configuration.ReadableConfig;
import org.apache.flink.table.catalog.Column;
import org.apache.flink.table.catalog.ResolvedSchema;
import org.apache.flink.table.catalog.UniqueConstraint;
import org.apache.flink.table.connector.sink.DynamicTableSink;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.factories.DynamicTableSinkFactory;
import org.apache.flink.table.factories.FactoryUtil;
import org.slackerdb.dbflink.sinker.DbFlinkSink;
import org.slackerdb.dbflink.sinker.DbFlinkSinkOptions;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code 'connector' = 'slackerdb'}.
 *
 * <pre>{@code
 * CREATE TABLE ods_events (id BIGINT, name STRING, ts TIMESTAMP(3)) WITH (
 *   'connector' = 'slackerdb',
 *   'url' = 'jdbc:slackerdb://n1:5432,n2:5432/db',
 *   'table-name' = 'ods.events',
 *   'sink.id' = 'ods_events'
 * );
 * }</pre>
 *
 * <p>Flink columns are matched to target columns by name; target columns not declared in Flink
 * get their default value. A {@code PRIMARY KEY ... NOT ENFORCED} makes it an upsert sink.</p>
 */
public final class SlackerDbDynamicTableSinkFactory implements DynamicTableSinkFactory {

    public static final String IDENTIFIER = "slackerdb";

    public static final ConfigOption<String> URL = ConfigOptions.key("url").stringType().noDefaultValue()
            .withDescription("jdbc:slackerdb://host:port[,host:port...]/database");
    public static final ConfigOption<String> USERNAME = ConfigOptions.key("username").stringType().noDefaultValue();
    public static final ConfigOption<String> PASSWORD = ConfigOptions.key("password").stringType().noDefaultValue();
    public static final ConfigOption<String> TABLE_NAME = ConfigOptions.key("table-name").stringType()
            .noDefaultValue().withDescription("Target table: <table> or <schema>.<table>; it must exist.");
    public static final ConfigOption<String> SINK_ID = ConfigOptions.key("sink.id").stringType().noDefaultValue()
            .withDescription("Required stable identity of the sink; unique among running jobs.");
    public static final ConfigOption<String> STAGING_SCHEMA = ConfigOptions.key("sink.staging-schema").stringType()
            .defaultValue(DbFlinkSinkOptions.DEFAULT_STAGING_SCHEMA);
    public static final ConfigOption<Long> MAX_ROWS = ConfigOptions.key("sink.buffer-flush.max-rows").longType()
            .defaultValue(DbFlinkSinkOptions.DEFAULT_MAX_ROWS);
    public static final ConfigOption<MemorySize> MAX_BYTES = ConfigOptions.key("sink.buffer-flush.max-bytes")
            .memoryType().defaultValue(new MemorySize(DbFlinkSinkOptions.DEFAULT_MAX_BYTES));
    public static final ConfigOption<Integer> COMMIT_RETRIES = ConfigOptions.key("sink.commit.max-retries")
            .intType().defaultValue(DbFlinkSinkOptions.DEFAULT_COMMIT_RETRIES);
    public static final ConfigOption<Duration> STATE_RETENTION = ConfigOptions.key("sink.state.retention")
            .durationType().defaultValue(DbFlinkSinkOptions.DEFAULT_STATE_RETENTION);

    @Override
    public String factoryIdentifier() {
        return IDENTIFIER;
    }

    @Override
    public Set<ConfigOption<?>> requiredOptions() {
        return Set.of(URL, TABLE_NAME, SINK_ID);
    }

    @Override
    public Set<ConfigOption<?>> optionalOptions() {
        return Set.of(USERNAME, PASSWORD, STAGING_SCHEMA, MAX_ROWS, MAX_BYTES, COMMIT_RETRIES, STATE_RETENTION,
                FactoryUtil.SINK_PARALLELISM);
    }

    @Override
    public DynamicTableSink createDynamicTableSink(Context context) {
        FactoryUtil.TableFactoryHelper helper = FactoryUtil.createTableFactoryHelper(this, context);
        helper.validate();
        ReadableConfig c = helper.getOptions();

        ResolvedSchema schema = context.getCatalogTable().getResolvedSchema();
        List<Column> physical = schema.getColumns().stream().filter(Column::isPhysical).collect(Collectors.toList());
        for (Column col : physical) {
            RowDataConverter.checkSupported(col.getName(), col.getDataType().getLogicalType());
        }
        List<String> names = physical.stream().map(Column::getName).collect(Collectors.toList());
        List<String> primaryKey = schema.getPrimaryKey().map(UniqueConstraint::getColumns).orElse(null);

        String url = c.get(URL);
        String username = c.getOptional(USERNAME).orElse(null);
        String password = c.getOptional(PASSWORD).orElse(null);
        String table = c.get(TABLE_NAME);
        String sinkId = c.get(SINK_ID);
        String stagingSchema = c.get(STAGING_SCHEMA);
        long maxRows = c.get(MAX_ROWS);
        long maxBytes = c.get(MAX_BYTES).getBytes();
        int retries = c.get(COMMIT_RETRIES);
        Duration retention = c.get(STATE_RETENTION);
        // fail at planning time on bad options rather than when the job starts
        DbFlinkSink<RowData> probe = build(url, username, password, table, sinkId, stagingSchema, names, maxRows,
                maxBytes, retries, retention, primaryKey, RowDataConverterHolder.NONE);
        probe.options();

        return new SlackerDbDynamicTableSink(schema.toPhysicalRowDataType(),
                converter -> build(url, username, password, table, sinkId, stagingSchema, names, maxRows, maxBytes,
                        retries, retention, primaryKey, converter),
                c.getOptional(FactoryUtil.SINK_PARALLELISM).orElse(null), primaryKey != null);
    }

    private static DbFlinkSink<RowData> build(String url, String username, String password, String table,
                                              String sinkId, String stagingSchema, List<String> columns,
                                              long maxRows, long maxBytes, int retries, Duration retention,
                                              List<String> primaryKey,
                                              org.slackerdb.dbflink.sinker.RecordConverter<RowData> converter) {
        return DbFlinkSink.<RowData>builder()
                .url(url).username(username).password(password)
                .table(table).sinkId(sinkId).stagingSchema(stagingSchema).columns(columns)
                .bufferFlushMaxRows(maxRows).bufferFlushMaxBytes(maxBytes)
                .commitMaxRetries(retries).stateRetention(retention)
                .primaryKey(primaryKey).shuffleByPrimaryKey(false)
                .converter(converter)
                .build();
    }

    /** Placeholder converter for option validation. */
    private static final class RowDataConverterHolder {
        static final org.slackerdb.dbflink.sinker.RecordConverter<RowData> NONE = r -> new Object[0];
    }
}
