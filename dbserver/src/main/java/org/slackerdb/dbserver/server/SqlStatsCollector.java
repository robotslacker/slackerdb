package org.slackerdb.dbserver.server;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.duckdb.DuckDBConnection;
import org.duckdb.ProfilerPrintFormat;
import org.slackerdb.dbserver.entity.SqlStats;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * {@code sql_history_stats=ON} 时为 SQL 历史收集执行统计：用 DuckDB 自带的查询级 profiling，不自己采样。
 *
 * <ul>
 *   <li>会话建立时 {@link #enable} 在会话自己的连接上打开 profiling：不输出（{@code no_output}），
 *       覆盖所有语句（{@code profiling_coverage=ALL}），只收 {@code query.*}、{@code io.*}、{@code system.*}
 *       三组查询级指标，不收每个算子的明细。实测 1 ms 以上的查询看不出额外开销，
 *       {@code SELECT 1} 量级的语句每条多 0.02 ms 左右（主要是生成约 1 KB 的 JSON）。</li>
 *   <li>语句执行完后 {@link #collect} 从同一条连接取这次的指标。每个会话独占一条连接，所以取到的就是这条语句的。</li>
 *   <li>DuckDB 只保留连接上<b>最后一次</b>被 profiling 的语句。为了不把上一条语句的统计记到这一条上，
 *       {@link #collect} 先核对指标里记录的 SQL 是否就是刚执行的那条，对不上就返回 {@code null}。</li>
 * </ul>
 *
 * <p>连接归还连接池时这些设置不会被重置；下一个会话建立时会按同样的配置再设一次，所以结果一致，
 * 池里其他用途的连接只多一点可以忽略的 profiling 开销。</p>
 */
public final class SqlStatsCollector {

    private SqlStatsCollector() {
    }

    /** 在会话连接上打开查询级 profiling。 */
    public static void enable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET enable_profiling = 'no_output'");
            statement.execute("SET profiling_coverage = 'ALL'");
            statement.execute("SET tracked_metrics = ['query.*', 'io.*', 'system.*']");
        }
    }

    /**
     * 刚在 {@code connection} 上执行完的语句 {@code executedSql} 的统计；拿不到（没开 profiling、
     * 最后一次 profiling 的不是这条语句、取指标失败）时返回 {@code null}，不影响语句本身。
     */
    public static SqlStats collect(Connection connection, String executedSql) {
        if (connection == null || executedSql == null) {
            return null;
        }
        try {
            String json = connection.unwrap(DuckDBConnection.class).getProfilingInformation(ProfilerPrintFormat.JSON);
            return parse(json, executedSql);
        } catch (SQLException | RuntimeException e) {
            return null;
        }
    }

    /** 解析 profiling 的 JSON；其中记录的 SQL 与 {@code executedSql} 不同时返回 {@code null}。 */
    static SqlStats parse(String json, String executedSql) {
        if (json == null || json.isBlank()) {
            return null;
        }
        JSONObject root = JSON.parseObject(json);
        JSONObject query = root.getJSONObject("query");
        if (query == null || !sameSql(query.getString("sql"), executedSql)) {
            return null;
        }
        JSONObject io = root.getJSONObject("io");
        JSONObject system = root.getJSONObject("system");
        return new SqlStats(
                query.getDouble("total_time"),
                query.getDouble("cpu_time"),
                query.getLong("total_rows_scanned"),
                query.getLong("total_bytes_scanned"),
                query.getLong("total_row_groups_scanned"),
                query.getLong("total_row_groups_to_scan"),
                io == null ? null : io.getLong("total_bytes_read"),
                io == null ? null : io.getLong("total_bytes_written"),
                system == null ? null : system.getLong("total_memory_allocated"),
                system == null ? null : system.getLong("peak_buffer_memory"),
                system == null ? null : system.getLong("total_bytes_spilled"));
    }

    private static boolean sameSql(String profiled, String executed) {
        return profiled != null && profiled.strip().equals(executed.strip());
    }
}
