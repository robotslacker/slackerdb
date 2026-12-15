package org.slackerdb.dbflink.sinker.table;

import org.apache.flink.table.connector.ChangelogMode;
import org.apache.flink.table.connector.sink.DynamicTableSink;
import org.apache.flink.table.connector.sink.SinkV2Provider;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.types.DataType;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.RowType;
import org.slackerdb.dbflink.sinker.DbFlinkSink;

import java.util.List;
import java.util.function.Function;

/**
 * Without a primary key an append-only sink (the planner rejects queries that produce updates or
 * deletes); with one an upsert sink. The planner partitions the input by the key, so the sink
 * does not shuffle again.
 */
final class SlackerDbDynamicTableSink implements DynamicTableSink {

    private final DataType physicalRowType;
    private final Function<RowDataConverter, DbFlinkSink<RowData>> sinkFactory;
    private final Integer parallelism;
    private final boolean upsert;

    SlackerDbDynamicTableSink(DataType physicalRowType,
                              Function<RowDataConverter, DbFlinkSink<RowData>> sinkFactory,
                              Integer parallelism, boolean upsert) {
        this.physicalRowType = physicalRowType;
        this.sinkFactory = sinkFactory;
        this.parallelism = parallelism;
        this.upsert = upsert;
    }

    @Override
    public ChangelogMode getChangelogMode(ChangelogMode requestedMode) {
        // deletes need the key only
        return upsert ? ChangelogMode.upsert(true) : ChangelogMode.insertOnly();
    }

    @Override
    public SinkRuntimeProvider getSinkRuntimeProvider(Context context) {
        List<LogicalType> types = ((RowType) physicalRowType.getLogicalType()).getChildren();
        return SinkV2Provider.of(sinkFactory.apply(new RowDataConverter(types)), parallelism);
    }

    @Override
    public DynamicTableSink copy() {
        return new SlackerDbDynamicTableSink(physicalRowType, sinkFactory, parallelism, upsert);
    }

    @Override
    public String asSummaryString() {
        return "SlackerDB";
    }
}
