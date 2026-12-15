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

/** Append-only table sink; the planner rejects queries that produce updates or deletes. */
final class SlackerDbDynamicTableSink implements DynamicTableSink {

    private final DataType physicalRowType;
    private final Function<RowDataConverter, DbFlinkSink<RowData>> sinkFactory;
    private final Integer parallelism;

    SlackerDbDynamicTableSink(DataType physicalRowType,
                              Function<RowDataConverter, DbFlinkSink<RowData>> sinkFactory,
                              Integer parallelism) {
        this.physicalRowType = physicalRowType;
        this.sinkFactory = sinkFactory;
        this.parallelism = parallelism;
    }

    @Override
    public ChangelogMode getChangelogMode(ChangelogMode requestedMode) {
        return ChangelogMode.insertOnly();
    }

    @Override
    public SinkRuntimeProvider getSinkRuntimeProvider(Context context) {
        List<LogicalType> types = ((RowType) physicalRowType.getLogicalType()).getChildren();
        return SinkV2Provider.of(sinkFactory.apply(new RowDataConverter(types)), parallelism);
    }

    @Override
    public DynamicTableSink copy() {
        return new SlackerDbDynamicTableSink(physicalRowType, sinkFactory, parallelism);
    }

    @Override
    public String asSummaryString() {
        return "SlackerDB";
    }
}
