package org.slackerdb.dbserver.server;

import ch.qos.logback.classic.Logger;
import org.duckdb.DuckDBConnection;
import org.slackerdb.common.utils.BoundedQueue;
import org.slackerdb.dbserver.entity.APIHistoryRecord;
import org.slackerdb.dbserver.entity.SQLHistoryRecord;
import org.slackerdb.dbserver.entity.SqlStats;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 审计记录（{@code SQL_HISTORY} / {@code API_HISTORY}）的落库线程。两类审计共用这一份实现。
 *
 * <h2>存放位置</h2>
 * <p>两张表都建在<b>系统库</b>里（{@link DBInstance#systemSchema()}，挂载见
 * {@link DBInstance#attachSystemDatabase}），与业务实例库分开：</p>
 * <ul>
 *   <li>磁盘实例：写进 {@code <data_dir>/<data>.sysaux.db}，重启后仍在；</li>
 *   <li>纯内存实例：写进内存系统库，随实例消失；</li>
 *   <li>DuckLake：写进独立的系统 lake；</li>
 *   <li>只读实例：系统库以读写方式挂载，审计照常启用。</li>
 * </ul>
 *
 * <h2>不丢记录</h2>
 * <ul>
 *   <li>已出队但未提交成功的记录留在 {@link #pending}，失败后重连按原顺序重放
 *       （INSERT 在回滚后重放安全；UPDATE 按 ID 覆盖，天然幂等）；</li>
 *   <li>停机时由 {@link #stopGracefully} 先让线程写完队列再退出；超时被强制中断时，
 *       剩余记录逐条以 ERROR 写入日志（{@code [UNPERSISTED]}），可事后补录；</li>
 *   <li>队列满时生产者阻塞而不是丢弃（见 {@link BoundedQueue#offer}），由背压告警暴露。</li>
 * </ul>
 *
 * <h2>表结构</h2>
 * <p>{@code Elapsed} 是普通列、写入时计算（语义与原来的生成列 {@code DATEDIFF('SECOND', StartTime, EndTime)} 相同），
 * 主键只在非 DuckLake 模式下声明：DuckLake 既不支持 {@code PRIMARY KEY} 也不支持生成列，
 * 照搬原来的 DDL 会让 DuckLake 实例在开启审计时直接启动失败。ID 由服务端单调分配，没有主键也不会重复。</p>
 *
 * @param <T> 审计记录类型
 */
final class AuditHistoryWriter<T> extends Thread {

    /** 把一条记录写进库：按记录类型执行 insert 或 update。 */
    interface RecordWriter<T> {
        void write(T record, PreparedStatement insert, PreparedStatement update) throws SQLException;
    }

    /** 每个事务最多写多少条：既摊薄提交开销，又限制失败重放的规模。 */
    private static final int BATCH_SIZE = 1000;

    private final String logTag;
    private final String qualifiedTable;
    private final Logger logger;
    private final BoundedQueue<T> queue;
    private final Connection source;
    private final String insertSql;
    private final String updateSql;
    private final RecordWriter<T> recordWriter;

    /** 已从队列取出、但还没有提交成功的记录。 */
    private final List<T> pending = new ArrayList<>();

    /** 停机时置位：把队列和 pending 全部写完后自行退出。 */
    private volatile boolean draining = false;

    /** 上一次告警时记录的"生产者被阻塞"次数，避免重复刷屏。 */
    private long lastReportedBlocked = 0;

    private AuditHistoryWriter(String threadName, String logTag, String qualifiedTable, Logger logger,
                               BoundedQueue<T> queue, Connection source,
                               String insertSql, String updateSql, RecordWriter<T> recordWriter) {
        super(threadName);
        this.logTag = logTag;
        this.qualifiedTable = qualifiedTable;
        this.logger = logger;
        this.queue = queue;
        this.source = source;
        this.insertSql = insertSql;
        this.updateSql = updateSql;
        this.recordWriter = recordWriter;
        // 守护线程：消费端即使卡住也不能阻止 JVM 退出
        setDaemon(true);
    }

    // ------------------------------------------------------------------ 建表

    private static String primaryKey(boolean ducklake) {
        return ducklake ? "" : " PRIMARY KEY";
    }

    static String sqlHistoryDdl(String schema, boolean ducklake) {
        return "CREATE TABLE IF NOT EXISTS " + schema + ".SQL_HISTORY\n"
                + "(\n"
                + "    ID             BIGINT" + primaryKey(ducklake) + ",\n"
                + "    ServerID       INT,\n"
                + "    SessionID      INT,\n"
                + "    ClientIP       TEXT,\n"
                + "    StartTime      TIMESTAMP,\n"
                + "    EndTime        TIMESTAMP,\n"
                + "    Elapsed        INT,\n"
                + "    SqlID          INT,\n"
                + "    SQL            TEXT,\n"
                + "    SqlCode        INT,\n"
                + "    AffectedRows   BIGINT,\n"
                + "    ErrorMsg       TEXT,\n"
                // 以下是执行统计，只在 sql_history_stats=ON 时填写（见 SqlStats）
                + "    ExecTime         DOUBLE,\n"
                + "    CpuTime          DOUBLE,\n"
                + "    RowsScanned      BIGINT,\n"
                + "    BytesScanned     BIGINT,\n"
                + "    RowGroupsScanned BIGINT,\n"
                + "    RowGroupsTotal   BIGINT,\n"
                + "    BytesRead        BIGINT,\n"
                + "    BytesWritten     BIGINT,\n"
                + "    MemoryAllocated  BIGINT,\n"
                + "    PeakBufferMemory BIGINT,\n"
                + "    BytesSpilled     BIGINT\n"
                + ")";
    }

    static String apiHistoryDdl(String schema, boolean ducklake) {
        return "CREATE TABLE IF NOT EXISTS " + schema + ".API_HISTORY\n"
                + "(\n"
                + "    ID             BIGINT" + primaryKey(ducklake) + ",\n"
                + "    ServerID       INT,\n"
                + "    ClientIP       VARCHAR,\n"
                + "    StartTime      TIMESTAMP,\n"
                + "    EndTime        TIMESTAMP,\n"
                + "    Elapsed        INT,\n"
                + "    Method         VARCHAR,\n"
                + "    Path           VARCHAR,\n"
                + "    RequestHeader  VARCHAR,\n"
                + "    RequestBody    VARCHAR,\n"
                + "    AffectedRows   BIGINT,\n"
                + "    Cached         INT,\n"
                + "    RetCode        INT,\n"
                + "    ErrorMsg       VARCHAR\n"
                + ")";
    }

    /**
     * 在系统库里准备好审计表，返回表里已有的最大 ID（空表为 0），调用方据此续号：
     * 表随系统库持久化，重启后必须接着编号，否则会产生重复 ID。
     */
    static long prepareTable(Connection connection, String schema, String ddl, String table)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
            statement.execute(ddl);
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT COALESCE(MAX(ID), 0) FROM " + schema + "." + table)) {
                return resultSet.next() ? resultSet.getLong(1) : 0L;
            }
        }
    }

    // ------------------------------------------------------------------ 两类审计的写入器

    static AuditHistoryWriter<SQLHistoryRecord> forSqlHistory(DBInstance dbInstance, Connection source) {
        String table = dbInstance.systemSchema() + ".SQL_HISTORY";
        String insert = "INSERT INTO " + table + "(\n"
                + "    ID, ServerID, SessionId, ClientIP, SQL, SqlId, StartTime, EndTime, Elapsed,\n"
                + "    SQLCode, AffectedRows, ErrorMsg)\n"
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, " + ELAPSED_EXPR + ", ?, ?, ?)";
        // 不记录统计时 UPDATE 不碰统计列，与原来完全相同
        boolean stats = dbInstance.serverConfiguration.isSqlHistoryStatsEnabled();
        String update = "UPDATE " + table + "\n"
                + "SET EndTime = ?, Elapsed = DATEDIFF('SECOND', StartTime, CAST(? AS TIMESTAMP)),\n"
                + "    SqlCode = ?, AffectedRows = ?, ErrorMsg = ?"
                + (stats ? ",\n    ExecTime = ?, CpuTime = ?, RowsScanned = ?, BytesScanned = ?, RowGroupsScanned = ?,\n"
                        + "    RowGroupsTotal = ?, BytesRead = ?, BytesWritten = ?, MemoryAllocated = ?,\n"
                        + "    PeakBufferMemory = ?, BytesSpilled = ?" : "")
                + "\nWHERE ID = ?";
        return new AuditHistoryWriter<>("Session-SQLHistory", "[SQLHistory]", table, dbInstance.logger,
                dbInstance.sqlHistoryList, source, insert, update,
                (r, ins, upd) -> {
                    if ("INSERT".equalsIgnoreCase(r.type())) {
                        ins.setLong(1, r.ID());
                        ins.setLong(2, r.ServerID());
                        ins.setLong(3, r.SessionId());
                        ins.setString(4, r.ClientIP());
                        ins.setString(5, r.SQL());
                        ins.setLong(6, r.SqlId());
                        setTimestamp(ins, 7, r.StartTime());
                        setTimestamp(ins, 8, r.EndTime());
                        setTimestamp(ins, 9, r.StartTime());
                        setTimestamp(ins, 10, r.EndTime());
                        ins.setInt(11, r.SQLCode());
                        ins.setLong(12, r.AffectedRows());
                        ins.setString(13, r.ErrorMsg());
                        ins.execute();
                    } else if ("UPDATE".equalsIgnoreCase(r.type())) {
                        setTimestamp(upd, 1, r.EndTime());
                        setTimestamp(upd, 2, r.EndTime());
                        upd.setInt(3, r.SQLCode());
                        upd.setLong(4, r.AffectedRows());
                        upd.setString(5, r.ErrorMsg());
                        int next = 6;
                        if (stats) {
                            SqlStats s = r.Stats();
                            setDouble(upd, next++, s == null ? null : s.execTime());
                            setDouble(upd, next++, s == null ? null : s.cpuTime());
                            setLong(upd, next++, s == null ? null : s.rowsScanned());
                            setLong(upd, next++, s == null ? null : s.bytesScanned());
                            setLong(upd, next++, s == null ? null : s.rowGroupsScanned());
                            setLong(upd, next++, s == null ? null : s.rowGroupsTotal());
                            setLong(upd, next++, s == null ? null : s.bytesRead());
                            setLong(upd, next++, s == null ? null : s.bytesWritten());
                            setLong(upd, next++, s == null ? null : s.memoryAllocated());
                            setLong(upd, next++, s == null ? null : s.peakBufferMemory());
                            setLong(upd, next++, s == null ? null : s.bytesSpilled());
                        }
                        upd.setLong(next, r.ID());
                        upd.execute();
                    }
                });
    }

    private static void setLong(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    private static void setDouble(PreparedStatement statement, int index, Double value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.DOUBLE);
        } else {
            statement.setDouble(index, value);
        }
    }

    static AuditHistoryWriter<APIHistoryRecord> forApiHistory(DBInstance dbInstance, Connection source,
                                                              BoundedQueue<APIHistoryRecord> queue) {
        String table = dbInstance.systemSchema() + ".API_HISTORY";
        String insert = "INSERT INTO " + table + "(\n"
                + "    ID, ServerID, ClientIP, Method, Path, RequestHeader, RequestBody,\n"
                + "    StartTime, EndTime, Elapsed, AffectedRows, Cached, RetCode, ErrorMsg)\n"
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, " + ELAPSED_EXPR + ", ?, ?, ?, ?)";
        String update = "UPDATE " + table + "\n"
                + "SET EndTime = ?, Elapsed = DATEDIFF('SECOND', StartTime, CAST(? AS TIMESTAMP)),\n"
                + "    RetCode = ?, AffectedRows = ?, Cached = ?, ErrorMsg = ?\n"
                + "WHERE ID = ?";
        return new AuditHistoryWriter<>("Session-APIHistory", "[APIHistory]", table, dbInstance.logger,
                queue, source, insert, update,
                (r, ins, upd) -> {
                    if ("INSERT".equalsIgnoreCase(r.type())) {
                        ins.setLong(1, r.ID());
                        ins.setLong(2, r.ServerID());
                        ins.setString(3, r.ClientIP());
                        ins.setString(4, r.Method());
                        ins.setString(5, r.Path());
                        ins.setString(6, r.RequestHeader());
                        ins.setString(7, r.RequestBody());
                        setTimestamp(ins, 8, r.StartTime());
                        setTimestamp(ins, 9, r.EndTime());
                        setTimestamp(ins, 10, r.StartTime());
                        setTimestamp(ins, 11, r.EndTime());
                        ins.setLong(12, r.AffectedRows());
                        setCached(ins, 13, r.Cached());
                        ins.setInt(14, r.RetCode());
                        ins.setString(15, r.ErrorMsg());
                        ins.execute();
                    } else if ("UPDATE".equalsIgnoreCase(r.type())) {
                        setTimestamp(upd, 1, r.EndTime());
                        setTimestamp(upd, 2, r.EndTime());
                        upd.setInt(3, r.RetCode());
                        upd.setLong(4, r.AffectedRows());
                        setCached(upd, 5, r.Cached());
                        upd.setString(6, r.ErrorMsg());
                        upd.setLong(7, r.ID());
                        upd.execute();
                    }
                });
    }

    /** 插入时的耗时：与原来生成列 {@code DATEDIFF('SECOND', StartTime, EndTime)} 语义一致。 */
    private static final String ELAPSED_EXPR =
            "DATEDIFF('SECOND', CAST(? AS TIMESTAMP), CAST(? AS TIMESTAMP))";

    private static void setTimestamp(PreparedStatement statement, int index, LocalDateTime value)
            throws SQLException {
        statement.setTimestamp(index, value == null ? null : Timestamp.valueOf(value));
    }

    /** {@code Cached} 是 Boolean，可能为 null：原来直接 setBoolean 拆箱会抛 NPE，并让整批写入失败。 */
    private static void setCached(PreparedStatement statement, int index, Boolean cached) throws SQLException {
        if (cached == null) {
            statement.setNull(index, Types.INTEGER);
        } else {
            statement.setInt(index, cached ? 1 : 0);
        }
    }

    // ------------------------------------------------------------------ 消费循环

    @Override
    public void run() {
        // 外层循环：任何一次写入异常都不允许让消费线程退出，也不允许丢弃记录。
        try {
            while (!isInterrupted()) {
                if (draining && pending.isEmpty() && queue.isEmpty()) {
                    return;
                }
                Connection connection = null;
                PreparedStatement insertStmt = null;
                PreparedStatement updateStmt = null;
                try {
                    connection = ((DuckDBConnection) source).duplicate();
                    try (Statement setup = connection.createStatement()) {
                        // 内部执行豁免：审计写入不能被全局查询超时打断
                        setup.execute("SET SESSION max_execution_time=0");
                    }
                    connection.setAutoCommit(false);
                    insertStmt = connection.prepareStatement(insertSql);
                    updateStmt = connection.prepareStatement(updateSql);

                    while (!isInterrupted()) {
                        if (pending.isEmpty()) {
                            // 有数据立刻处理；空闲时最多等 200ms（顺便检查停机与中断）
                            T first = queue.poll(200, TimeUnit.MILLISECONDS);
                            if (first == null) {
                                reportQueuePressure();
                                if (draining && queue.isEmpty()) {
                                    return;
                                }
                                continue;
                            }
                            pending.add(first);
                            queue.drainTo(pending, BATCH_SIZE - 1);
                        }
                        for (T record : pending) {
                            recordWriter.write(record, insertStmt, updateStmt);
                        }
                        connection.commit();
                        pending.clear();
                    }
                }
                catch (SQLException | RuntimeException writeException) {
                    logger.error("{} Save history into {} failed; {} record(s) kept for retry (queue size = {}). "
                                    + "Will reconnect and retry.",
                            logTag, qualifiedTable, pending.size(), queue.size(), writeException);
                    rollbackQuietly(connection);
                }
                finally {
                    closeQuietly(insertStmt);
                    closeQuietly(updateStmt);
                    closeQuietly(connection);
                }

                if (isInterrupted()) {
                    return;
                }
                reportQueuePressure();
                // 退避，避免后端持续失败时空转刷日志
                TimeUnit.SECONDS.sleep(draining ? 1 : 5);
            }
        }
        catch (InterruptedException ignored) {
            // 停机超时后的强制中断：落到下面的兜底
        }
        finally {
            logUnpersistedRecords();
        }
    }

    /**
     * 停机：请求写完剩余记录后退出，最多等 {@code drainSeconds} 秒；超时则强制中断
     * （未落库的记录会写进 ERROR 日志）。必须在所有生产者停止之后调用。
     */
    void stopGracefully(long drainSeconds) {
        draining = true;
        try {
            join(TimeUnit.SECONDS.toMillis(drainSeconds));
            if (isAlive()) {
                logger.warn("{} History writer did not finish within {} seconds; forcing stop "
                        + "(unwritten records will be logged).", logTag, drainSeconds);
                interrupt();
                join(TimeUnit.SECONDS.toMillis(10));
            }
        } catch (InterruptedException interrupted) {
            interrupt();
            Thread.currentThread().interrupt();
        }
        if (isAlive()) {
            logger.warn("{} History writer is still running after forced stop.", logTag);
        }
    }

    private void logUnpersistedRecords() {
        List<T> leftover = new ArrayList<>(pending);
        pending.clear();
        queue.drainTo(leftover, Integer.MAX_VALUE);
        if (leftover.isEmpty()) {
            return;
        }
        logger.error("{} {} audit record(s) could not be written to {} before shutdown. "
                + "They are logged below for manual recovery.", logTag, leftover.size(), qualifiedTable);
        for (T record : leftover) {
            logger.error("{}[UNPERSISTED] {}", logTag, record);
        }
    }

    /** 背压信号：生产者被迫等待说明消费端跟不上（数据没丢，但业务被拖慢）。 */
    private void reportQueuePressure() {
        long blocked = queue.getBlockedTotal();
        if (blocked > lastReportedBlocked) {
            logger.warn("{} History queue is full. Producers blocked {} time(s), {} ms in total "
                            + "(queue capacity = {}, current size = {}). The consumer is slower than the producers; "
                            + "audit records are NOT dropped, the producers wait instead.",
                    logTag, blocked, queue.getBlockedMillis(), queue.getCapacity(), queue.size());
            lastReportedBlocked = blocked;
        }
    }

    private static void rollbackQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.rollback();
        }
        catch (SQLException ignored) {
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        }
        catch (Exception ignored) {
        }
    }
}
