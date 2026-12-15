import org.apache.flink.api.common.functions.MapFunction;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.slackerdb.dbflink.sinker.DbFlinkSink;

import java.util.Map;

/**
 * The Flink job of the dbflink-sinker cluster test. Its source is the ids 1..rows
 * ({@code fromSequence}, exactly-once on restore), optionally throttled, so ClusterCheck can tell
 * exactly what the target must hold.
 *
 * <pre>
 * flink run -c ClusterJob cluster-test.jar --url ... --mode append --table t1 --sink-id t1 --rows 20000000 \
 *     [--parallelism 4] [--writers 4] [--rate 0] [--checkpoint 10000] [--keys 1000] [--max-rows N] [--max-bytes N]
 * </pre>
 *
 * Modes: {@code append} (DataStream API), {@code sql-append} (Flink SQL, connector 'slackerdb'),
 * {@code upsert} (Flink SQL {@code GROUP BY id % keys} into a table with a primary key).
 */
public class ClusterJob {

    public static void main(String[] a) throws Exception {
        Map<String, String> o = ClusterCheck.options(a, 0);
        String url = ClusterCheck.need(o, "url");
        String mode = ClusterCheck.need(o, "mode");
        String table = ClusterCheck.SCHEMA + "." + ClusterCheck.need(o, "table");
        String sinkId = ClusterCheck.need(o, "sink-id");
        long rows = Long.parseLong(ClusterCheck.need(o, "rows"));
        int parallelism = Integer.parseInt(o.getOrDefault("parallelism", "4"));
        int writers = Integer.parseInt(o.getOrDefault("writers", String.valueOf(parallelism)));
        double rate = Double.parseDouble(o.getOrDefault("rate", "0"));
        long checkpoint = Long.parseLong(o.getOrDefault("checkpoint", "10000"));
        long keys = Long.parseLong(o.getOrDefault("keys", "1000"));
        String user = o.getOrDefault("user", "main");
        String password = o.getOrDefault("password", "");
        String maxRows = o.get("max-rows");
        String maxBytes = o.get("max-bytes");

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(parallelism);
        env.enableCheckpointing(checkpoint);
        // fixed uids: a savepoint restore with other --writers (B6) must still map the source state
        DataStream<Long> ids = env.fromSequence(1, rows).name("ids").uid("ids")
                .map(new Throttle(rate / parallelism)).returns(Types.LONG).name("throttle").uid("throttle");
        String name = "dbflink-cluster-test " + mode + " " + sinkId;

        if (mode.equals("append")) {
            DbFlinkSink.Builder<Long> b = DbFlinkSink.<Long>builder()
                    .url(url).username(user).password(password)
                    .table(table).sinkId(sinkId)
                    .columns(ClusterCheck.APPEND_COLUMNS)
                    .converter(i -> ClusterCheck.row(i));
            if (maxRows != null) {
                b.bufferFlushMaxRows(Long.parseLong(maxRows));
            }
            if (maxBytes != null) {
                b.bufferFlushMaxBytes(Long.parseLong(maxBytes));
            }
            ids.sinkTo(b.build()).name("slackerdb").uid("slackerdb").setParallelism(writers);
            env.execute(name);
            return;
        }

        StreamTableEnvironment t = StreamTableEnvironment.create(env);
        t.getConfig().set("pipeline.name", name);
        t.createTemporaryView("ids", ids);   // one column, f0
        String with = " WITH ('connector' = 'slackerdb', 'url' = '" + url + "', 'username' = '" + user
                + "', 'password' = '" + password + "', 'table-name' = '" + table + "', 'sink.id' = '" + sinkId
                + "', 'sink.parallelism' = '" + writers + "'"
                + (maxRows == null ? "" : ", 'sink.buffer-flush.max-rows' = '" + maxRows + "'")
                + (maxBytes == null ? "" : ", 'sink.buffer-flush.max-bytes' = '" + maxBytes + "'") + ")";
        if (mode.equals("sql-append")) {
            t.executeSql("CREATE TABLE snk (id BIGINT, user_id BIGINT, name STRING, amount DECIMAL(18, 2), "
                    + "qty INT, ts TIMESTAMP(6), flag BOOLEAN, note STRING)" + with);
            // the same values as ClusterCheck.row(id)
            t.executeSql("INSERT INTO snk SELECT f0, f0 % 100000, CONCAT('user-', CAST(f0 % 100000 AS STRING)), "
                    + "CAST(CAST(f0 % 1000000 AS DECIMAL(20, 0)) / 100 AS DECIMAL(18, 2)), CAST(f0 % 1000 AS INT), "
                    + "TIMESTAMPADD(SECOND, CAST(f0 AS INT), TIMESTAMP '2026-12-01 00:00:00'), f0 % 2 = 0, "
                    + "CONCAT('" + ClusterCheck.NOTE_HEAD + "', CAST(f0 AS STRING), '" + ClusterCheck.NOTE_TAIL
                    + "') FROM ids");
        } else if (mode.equals("upsert")) {
            t.executeSql("CREATE TABLE snk (k BIGINT, cnt BIGINT, total BIGINT, PRIMARY KEY (k) NOT ENFORCED)" + with);
            t.executeSql("INSERT INTO snk SELECT f0 % " + keys + ", count(*), sum(f0) FROM ids GROUP BY f0 % " + keys);
        } else {
            throw new IllegalArgumentException("--mode must be append, sql-append or upsert");
        }
    }

    /** Holds each subtask to {@code perSecond} rows a second; 0 means no limit. */
    static final class Throttle implements MapFunction<Long, Long> {
        private static final long serialVersionUID = 1L;
        private final double perSecond;
        private transient long start;
        private transient long count;

        Throttle(double perSecond) {
            this.perSecond = perSecond;
        }

        @Override
        public Long map(Long id) throws Exception {
            if (perSecond > 0) {
                if (count == 0) {
                    start = System.nanoTime();
                }
                if (++count % 1000 == 0) {
                    long wait = start + (long) (count / perSecond * 1e9) - System.nanoTime();
                    if (wait > 0) {
                        Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                    }
                }
            }
            return id;
        }
    }
}
