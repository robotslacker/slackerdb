package org.slackerdb.dbserver.service;

import ch.qos.logback.classic.Logger;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.javalin.Javalin;
import io.javalin.http.Context;
import net.jodah.expiringmap.ExpirationPolicy;
import net.jodah.expiringmap.ExpiringMap;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbserver.server.DBDataSourcePool;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.server.QueryConcurrencyGate;
import org.slackerdb.dbserver.service.filter.DataFilter;
import org.slackerdb.dbserver.service.filter.FilterException;
import org.slackerdb.dbserver.service.filter.FilterAst.FilterProgram;
import org.slackerdb.dbserver.sql.SqlTextExecutor;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class APIService {
    static class DBServiceDefinition {
        public String serviceName;
        public String serviceVersion;
        public String category;
        public String serviceType;
        public String searchPath;
        public String sql;
        public String description;
        /**
         * 服务级结果集过滤器：注册/加载时配置，之后每次调用自动应用。
         * {@code null} 表示不过滤。
         */
        public String filter;
        /**
         * 注册/加载时解析好的 filter（列名在运行时才绑定）；运行时直接复用，
         * 避免每次请求重复做语法分析。{@code null} 表示不过滤。
         */
        public FilterProgram filterProgram;
        public Long snapshotLimit = 0L;
        /**
         * 单条查询的最长执行时间（毫秒）；{@code null} = 未设置、继承服务器 GLOBAL，{@code 0} = 该服务显式不限制。
         */
        public Long maxExecutionTime = null;
        public Map<String, String> parameter = new ConcurrentHashMap<>();
        /** description as a JSON literal (quotes included), built once at registration. */
        public String descriptionJson = "\"\"";
        /** True when the SQL template contains ${...} placeholders; skips a full regex scan per request otherwise. */
        public boolean hasParameters = false;
    }
    private final Logger logger;
    private final DBInstance dbInstance;

    private final ConcurrentHashMap<String, DBServiceDefinition> registeredDBService = new ConcurrentHashMap<>();

    /** SQL 模板中的参数占位符：{@code ${name}}。 */
    private static final Pattern SQL_PARAMETER_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    /** category 会作为文件名保存，这些字符不允许出现（允许为空）。 */
    private static final Pattern ILLEGAL_CATEGORY_CHARS = Pattern.compile("[\\\\/:*?\"<>|]");

    /** 无 category 的服务在按 category 落盘时使用的文件名。 */
    private static final String UNCATEGORIZED_CATEGORY = "uncategorized";

    /**
     * 等待同一条缓存刷新结束的上限（毫秒）。
     *
     * <p>缓存过期后由 leader 去刷新，其他请求在这里等待。数据库刷新通常很快，30 秒只是
     * "绝不无限挂住请求线程"的兜底：超时后等待者降级为自己直接查询，宁可多打一次库，
     * 也不能让请求永久卡住。</p>
     */
    private static final long CACHE_REFRESH_WAIT_TIMEOUT_MS = 30_000L;

    /**
     * 一次数据库执行的结果。
     *
     * @param entry        结果集（含 columnNames/columnTypes/dataset/timestamp/affectedRows）；
     *                     非结果集语句（UPDATE/INSERT 等）为 {@code null}，这类语句本来就不进缓存
     * @param affectedRows 非结果集语句的更新行数；有结果集时等于结果行数
     * @param fromDatabase 该结果是否由本次调用真正查询数据库得到；{@code false} 表示复用了同一
     *                     刷新窗口内已经落地的缓存条目
     */
    private record RefreshOutcome(CachedEntry entry, int affectedRows, boolean fromDatabase) {
    }

    /**
     * One cached query result.
     *
     * <p>Both the Java map and the serialized {@code data} bytes are kept. The map is only
     * needed when a service-level filter has to be applied; the bytes let an unfiltered
     * service write the response without running Jackson over the whole dataset again.
     * With 45 concurrent clients and 10k-row results that repeated serialization is the
     * dominant cost of the cache-hit path.</p>
     */
    record CachedEntry(Map<String, Object> data, byte[] dataJson, long queriedAt, String timestampText) {
        static CachedEntry of(Map<String, Object> data) {
            Object ts = data.get("timestamp");
            long queriedAt = ts instanceof Number number ? number.longValue() : System.currentTimeMillis();
            return new CachedEntry(
                    data,
                    JSON.toJSONBytes(data, com.alibaba.fastjson2.JSONWriter.Feature.WriteMapNullValue),
                    queriedAt,
                    formatTimestamp(queriedAt));
        }
    }

    /**
     * API 查询结果缓存。
     *
     * <p>在 Caffeine 存储之上补了两件事：</p>
     * <ol>
     *   <li><b>TTL 判断</b>（{@code snapshotLimit}）：条目按"写入时间 + TTL"判定是否仍然新鲜；</li>
     *   <li><b>刷新合并</b>（{@link SingleFlight}）：条目过期后，同一时刻到达的并发请求里只有
     *       一个线程真正去刷新，其余等待刷新结束再返回，避免集中过期瞬间把压力全打到数据库。</li>
     * </ol>
     */
    static final class QueryResultCache {
        private final Cache<String, CachedEntry> entries;
        private final SingleFlight<String, RefreshOutcome> refreshes = new SingleFlight<>();

        QueryResultCache(Cache<String, CachedEntry> entries) {
            this.entries = entries;
        }

        CachedEntry getFresh(String key, long snapshotLimitMs) {
            CachedEntry entry = entries.getIfPresent(key);
            if (entry == null) {
                return null;
            }
            return System.currentTimeMillis() - entry.queriedAt() <= snapshotLimitMs ? entry : null;
        }

        void put(String key, CachedEntry value) {
            entries.put(key, value);
        }

        /** 合并同一 key 的并发刷新，语义见 {@link SingleFlight#load}。 */
        SingleFlight.Result<RefreshOutcome> refresh(String key, long waitTimeoutMs,
                                                    SingleFlight.Loader<RefreshOutcome> loader) throws Exception {
            return refreshes.load(key, waitTimeoutMs, loader);
        }
    }

    private static int affectedRowsOf(Map<String, Object> data) {
        Object affectedRows = data.get("affectedRows");
        return affectedRows instanceof Number ? ((Number) affectedRows).intValue() : 0;
    }

    private static String formatTimestamp(Object timestamp) {
        long millis = timestamp instanceof Number number ? number.longValue() : System.currentTimeMillis();
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(millis));
    }

    /** 有结果集时的统一响应（缓存命中与刚刷新完走同一条路）。 */
    private static void respondWithDataset(Context ctx, DBServiceDefinition service,
                                           Map<String, Object> data, boolean cached) {
        ctx.attribute("cached", cached);
        ctx.attribute("affectedRows", data.get("affectedRows"));
        ctx.json(
                Map.of(
                        "retCode", 0,
                        "retMsg", "Successful",
                        "description", service.description,
                        "timestamp", formatTimestamp(data.get("timestamp")),
                        "cached", cached,
                        "data", data
                )
        );
    }

    /**
     * Response for a service without a result filter: the cached {@code data} bytes are
     * copied straight into the body instead of being re-serialized by Jackson on every
     * request. The envelope around it only contains constant/cheap fields.
     */
    private static void respondWithCachedEntry(Context ctx, DBServiceDefinition service,
                                               CachedEntry entry, boolean cached) {
        ctx.attribute("cached", cached);
        ctx.attribute("affectedRows", entry.data().get("affectedRows"));
        byte[] prefix = ("{\"retCode\":0,\"retMsg\":\"Successful\",\"description\":"
                + service.descriptionJson
                + ",\"timestamp\":\"" + entry.timestampText() + "\",\"cached\":" + cached + ",\"data\":")
                .getBytes(StandardCharsets.UTF_8);
        byte[] payload = entry.dataJson();
        byte[] body = new byte[prefix.length + payload.length + 1];
        System.arraycopy(prefix, 0, body, 0, prefix.length);
        System.arraycopy(payload, 0, body, prefix.length, payload.length);
        body[body.length - 1] = '}';
        ctx.contentType("application/json; charset=utf-8").result(body);
    }

    /** Thrown when the global admission gate has no free slot within the wait budget. */
    static final class QueryBusyException extends SQLException {
        QueryBusyException(String message) {
            super(message, "53300");
        }
    }

    /** Milliseconds left before the request deadline; {@code null} means no explicit deadline. */
    static Long remainingMillis(Long deadlineNanos) {
        if (deadlineNanos == null) {
            return null;
        }
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    /**
     * How long a cache-refresh follower may wait: never past the request deadline, and never
     * longer than the single-flight cap. This is what keeps "refresh wait + queue + execute"
     * inside one budget.
     */
    static long refreshWaitMs(Long deadlineNanos) {
        Long remaining = remainingMillis(deadlineNanos);
        if (remaining == null) {
            return CACHE_REFRESH_WAIT_TIMEOUT_MS;
        }
        if (remaining <= 0) {
            return 1L;
        }
        return Math.min(CACHE_REFRESH_WAIT_TIMEOUT_MS, remaining);
    }

    private static void respondFailure(Context ctx, DBServiceDefinition service, String message) {
        ctx.attribute("cached", false);
        ctx.attribute("affectedRows", -1);
        ctx.json(
                Map.of(
                        "retCode", -1,
                        "retMsg", message == null || message.isBlank() ? "Query failed." : message,
                        "description", service.description,
                        "cached", false
                )
        );
    }

    /**
     * 执行一次查询，把结果整理成 HTTP 响应需要的结构。
     *
     * <p>连接一定在 {@code finally} 里归还连接池：历史实现在成功路径末尾归还、异常路径再归还一次，
     * 漏掉的异常分支会让连接永远挂在"使用中"。</p>
     *
     * @param maxExecutionTimeMs 本次查询的显式超时（毫秒）；{@code null} 表示没有显式设置，
     *                           不下发 {@code SET SESSION}，连接跟随服务器 GLOBAL 设置
     */
    private static RefreshOutcome executeQuery(DBDataSourcePool dbDataSourcePool,
                                               QueryConcurrencyGate gate,
                                               Long deadlineNanos,
                                               Long maxExecutionTimeMs,
                                               String userSearchPath, String sql)
            throws SQLException, InterruptedException {
        boolean gateHeld = false;
        Connection conn = null;
        try {
            Long beforeGateMs = remainingMillis(deadlineNanos);
            if (beforeGateMs != null && beforeGateMs <= 0) {
                throw new QueryBusyException(
                        "Server busy: request budget exhausted before execution, retry later.");
            }
            long gateWaitMs = beforeGateMs == null
                    ? gate.getWaitMs()
                    : Math.min(gate.getWaitMs(), beforeGateMs);
            gateHeld = gate.tryAcquire(gateWaitMs);
            if (!gateHeld) {
                throw new QueryBusyException("Server busy: too many concurrent queries, retry later.");
            }
            conn = dbDataSourcePool.getConnection();
            // 把查询路径指向默认数据库
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("set search_path = 'memory.duck_catalog," + userSearchPath + "'");
            }
            // 只有用户显式设置了（服务定义或请求头）才下发会话级覆盖：
            // 连接归还时连接池会 RESET，因此未显式设置时它自然跟随 GLOBAL。
            // 预算是端到端的：这里剩下的时间才允许用于执行。
            if (maxExecutionTimeMs != null) {
                long value;
                if (maxExecutionTimeMs > 0) {
                    Long remainingMs = remainingMillis(deadlineNanos);
                    if (remainingMs == null || remainingMs <= 0) {
                        throw new QueryBusyException(
                                "Server busy: request budget exhausted while queued, retry later.");
                    }
                    value = remainingMs;
                } else {
                    // 显式 0 = 本次不限制（覆盖 GLOBAL）；必须下发 0，不能"不设置"
                    value = 0L;
                }
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("SET SESSION max_execution_time=" + value);
                }
            }
            // 统一交给 SqlTextExecutor：
            //   - 单条普通 SQL：沿用 PreparedStatement
            //   - PL/SQL 匿名块：交给 PL/SQL 引擎
            //   - 多语句脚本：逐条执行，只保留最后一条语句的结果集
            // 这样 API 与 PG 协议、SQL REPL 对“一段 SQL 文本”的解释保持一致。
            SqlTextExecutor.Result result = SqlTextExecutor.execute(conn, sql);
            try {
                if (result.hasData()) {
                    // PL/SQL 中不带 INTO 的 EXECUTE IMMEDIATE 查询结果
                    return new RefreshOutcome(CachedEntry.of(result.data()), affectedRowsOf(result.data()), true);
                }
                if (!result.hasResultSet()) {
                    // 非查询语句，或只有 PL/SQL 块：没有结果集
                    return new RefreshOutcome(null, result.affectedRows(), true);
                }
                Map<String, Object> data = SqlTextExecutor.materialize(result.resultSet());
                return new RefreshOutcome(CachedEntry.of(data), affectedRowsOf(data), true);
            } finally {
                SqlTextExecutor.closeQuietly(result.resultSet(), result.statement());
            }
        } finally {
            if (conn != null) {
                dbDataSourcePool.releaseConnection(conn);
            }
            if (gateHeld && gate != null) {
                gate.release();
            }
        }
    }

    private static void handleSqlQuery(
            Context ctx,
            DBServiceDefinition dbServiceDefinition,
            DBDataSourcePool dbDataSourcePool,
            QueryConcurrencyGate apiQueryGate,
            String dbInstanceName,
            QueryResultCache queryResultCache,
            ExpiringMap<String, HashMap<String, String>> expiringMap,
            Logger logger
    ) {
        String sql = dbServiceDefinition.sql;

        // 处理SQL参数，首先复制服务里头配置的默认参数，随后用查询请求的参数来覆盖
        Map<String, String> sqlParameters;
        if (dbServiceDefinition.parameter != null && !dbServiceDefinition.parameter.isEmpty())
        {
            sqlParameters = new HashMap<>(dbServiceDefinition.parameter);
        }
        else
        {
            sqlParameters = new HashMap<>();
        }
        if (dbServiceDefinition.serviceType.equalsIgnoreCase("GET"))
        {
            for (String key : ctx.queryParamMap().keySet())
            {
                sqlParameters.put(key, ctx.queryParam(key));
            }
        }
        else if (dbServiceDefinition.serviceType.equalsIgnoreCase("POST"))
        {
            String bodyText = ctx.body();
            if (bodyText != null && !bodyText.isBlank())
            {
                JSONObject rawPostParameters = JSONObject.parseObject(bodyText);
                if (rawPostParameters != null)
                {
                    for (String key : rawPostParameters.keySet())
                    {
                        sqlParameters.put(key, rawPostParameters.getString(key));
                    }
                }
            }
        }
        long snapshotLimit;

        String snapshotLimitStr = ctx.header("snapshotLimit");
        if (snapshotLimitStr != null) {
            snapshotLimit =  Utils.convertDurationStrToSeconds(snapshotLimitStr) * 1000;
        }
        else
        {
            snapshotLimit = Long.MAX_VALUE;
        }

        // 把Token中的信息也绑定到变量中, 作为可能的查询变量
        String token = ctx.header("Authorization");
        if ((token != null) && expiringMap.containsKey(token))
        {
            sqlParameters.putAll(expiringMap.get(token));
        }

        // 请求级执行超时覆盖：优先级 请求头 > 服务定义 > 服务器 GLOBAL。
        // null 表示"没有显式设置"——此时不下发 SET SESSION，连接自然跟随 GLOBAL。
        Long requestMaxExecutionTime = null;
        String maxExecutionTimeHeader = ctx.header("maxExecutionTime");
        if (maxExecutionTimeHeader != null && !maxExecutionTimeHeader.isBlank()) {
            try {
                long parsed = Long.parseLong(maxExecutionTimeHeader.trim());
                if (parsed < 0) {
                    throw new NumberFormatException("negative");
                }
                requestMaxExecutionTime = parsed;
            } catch (NumberFormatException invalidValue) {
                respondFailure(ctx, dbServiceDefinition,
                        "Invalid maxExecutionTime header: '" + maxExecutionTimeHeader
                                + "' (expected a non-negative integer in milliseconds).");
                return;
            }
        }
        final Long effectiveMaxExecutionTime = requestMaxExecutionTime != null
                ? requestMaxExecutionTime
                : dbServiceDefinition.maxExecutionTime;
        // 端到端预算：从请求进入开始计时，覆盖“缓存刷新等待 + 闸门排队 + 执行”。
        // 0 表示不限制（与 max_execution_time=0 语义一致），null 表示未显式设置。
        final Long requestDeadlineNanos = effectiveMaxExecutionTime != null && effectiveMaxExecutionTime > 0
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveMaxExecutionTime)
                : null;

        // snapshotLimit 取服务定义与请求头中更小的值
        if (snapshotLimit > dbServiceDefinition.snapshotLimit)
        {
            snapshotLimit = dbServiceDefinition.snapshotLimit;
        }

        // 处理传递的SQL语句。
        // 注意：扫描/替换必须**无条件执行**，不能只在"已经有参数"时才做：
        // 否则服务未声明 parameters、请求又没带参数时，SQL 会带着 ${var} 原样执行，
        // DuckDB 把 '${var}' 当作字符串字面量，于是"缺参数"被静默变成"返回占位符文本"。
        if (dbServiceDefinition.hasParameters) {
            Matcher matcher = SQL_PARAMETER_PATTERN.matcher(sql);
            // 首先检查所有变量是否都有值
            Set<String> missingKeys = new LinkedHashSet<>();
            while (matcher.find()) {
                String key = matcher.group(1);
                if (!sqlParameters.containsKey(key) || sqlParameters.get(key) == null) {
                    missingKeys.add(key);
                }
            }
            if (!missingKeys.isEmpty()) {
                ctx.attribute("cached", false);
                ctx.attribute("affectedRows", -1);
                ctx.json(
                        Map.of(
                                "retCode", -1,
                                "retMsg", "Missing required parameters: " + String.join(", ", missingKeys),
                                "description", dbServiceDefinition.description,
                                "cached", false
                        )
                );
                return;
            }
            // 重新匹配进行替换
            matcher.reset();
            StringBuilder sb = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                matcher.appendReplacement(sb, Matcher.quoteReplacement(sqlParameters.get(key)));
            }
            matcher.appendTail(sb);
            sql = sb.toString();
        }

        String userSearchPath;
        if (dbServiceDefinition.searchPath != null && !dbServiceDefinition.searchPath.isEmpty()) {
            userSearchPath = dbServiceDefinition.searchPath;
        }
        else
        {
            userSearchPath = dbInstanceName;
        }

        // 缓存键 = searchPath + 实际执行的 SQL。
        //
        // 刻意不包含服务名/版本/filter：
        //   1) 服务名/版本不影响查询结果；
        //   2) filter 在缓存之外按服务应用，缓存里始终保存**过滤前**的原始结果，
        //      因此只有 filter 不同的多个服务可以共享同一份缓存快照——
        //      这正是"同一份缓存服务更多人"的关键。
        // searchPath 必须保留：不同 schema 上的同一条 SQL 数据不同，不能共用缓存。
        String cacheKey = null;
        if (queryResultCache != null && snapshotLimit > 0) {
            cacheKey = generateCacheKey(userSearchPath, sql);

            CachedEntry cacheResult = queryResultCache.getFresh(cacheKey, snapshotLimit);
            if (cacheResult != null) {
                // 缓存里是过滤前的原始结果；每个服务在返回前套用自己的 filter。
                if (dbServiceDefinition.filterProgram != null) {
                    respondWithFilteredDataset(ctx, dbServiceDefinition, cacheResult.data(), true);
                } else {
                    respondWithCachedEntry(ctx, dbServiceDefinition, cacheResult, true);
                }
                return;
            }
        }

        // 这里的值是 lambda 捕获的，必须显式 final
        final String executedSql = sql;
        final String searchPath = userSearchPath;
        final String key = cacheKey;
        final long ttlMs = snapshotLimit;
        final QueryConcurrencyGate gate = apiQueryGate;

        // 执行数据库查询。
        //
        // 有缓存键时必须经过 SingleFlight：缓存过期（或被淘汰）后，同一份内容的并发请求里
        // 只有一个线程真正查库，其余等待这次刷新结束后直接拿刷新结果返回；否则 N 个请求会在
        // 同一瞬间全部打穿到数据库。
        RefreshOutcome outcome;
        boolean executedByCaller;
        try {
            if (key == null) {
                // 未开启缓存：每个请求各自查询
                outcome = executeQuery(dbDataSourcePool, gate, requestDeadlineNanos, effectiveMaxExecutionTime, searchPath, executedSql);
                executedByCaller = true;
            } else {
                SingleFlight.Result<RefreshOutcome> refreshed = queryResultCache.refresh(
                        key,
                        refreshWaitMs(requestDeadlineNanos),
                        () -> {
                            // 成为 leader 后再确认一次：极小概率下别的线程已经在上面的缓存检查
                            // 与本步之间完成刷新，这时直接复用，不再多打一次库。
                            CachedEntry landed = queryResultCache.getFresh(key, ttlMs);
                            if (landed != null) {
                                return new RefreshOutcome(landed, affectedRowsOf(landed.data()), false);
                            }
                            RefreshOutcome loaded = executeQuery(dbDataSourcePool, gate, requestDeadlineNanos, effectiveMaxExecutionTime, searchPath, executedSql);
                            if (loaded.entry() != null) {
                                queryResultCache.put(key, loaded.entry());
                            }
                            return loaded;
                        });
                outcome = refreshed.value();
                executedByCaller = refreshed.loadedByCaller();
                if (outcome.entry() == null && !executedByCaller) {
                    // 非结果集语句（UPDATE/INSERT 等）本来就不进缓存：等待者不能拿 leader 的
                    // 更新行数当作自己的结果，自己执行一次。
                    outcome = executeQuery(dbDataSourcePool, gate, requestDeadlineNanos, effectiveMaxExecutionTime, searchPath, executedSql);
                    executedByCaller = true;
                }
            }
        } catch (QueryBusyException busy) {
            logger.warn("[SERVER-API] Rejected by admission gate: {}", busy.getMessage());
            ctx.status(503).json(
                    Map.of(
                            "retCode", -1,
                            "retMsg", busy.getMessage(),
                            "description", dbServiceDefinition.description,
                            "cached", false));
            return;
        } catch (TimeoutException timeout) {
            // 刷新者迟迟不结束：降级为自己直接查询，宁可多打一次库，也不能把请求永久挂住
            logger.warn("[SERVER-API] Timed out after {} ms waiting for cache refresh, querying directly. key={}",
                    CACHE_REFRESH_WAIT_TIMEOUT_MS, key);
            try {
                outcome = executeQuery(dbDataSourcePool, gate, requestDeadlineNanos, effectiveMaxExecutionTime, searchPath, executedSql);
                executedByCaller = true;
            } catch (Exception e) {
                logger.trace("[SERVER-API] Query failed: ", e);
                respondFailure(ctx, dbServiceDefinition, e.getMessage());
                return;
            }
        } catch (Exception e) {
            logger.trace("[SERVER-API] Query failed: ", e);
            respondFailure(ctx, dbServiceDefinition, e.getMessage());
            return;
        }

        if (outcome.entry() == null) {
            // 非SQL查询语句（UPDATE/INSERT/DDL…）：服务级 filter 只针对结果集，忽略。
            ctx.attribute("cached", false);
            ctx.attribute("affectedRows", -1);
            ctx.json(
                    Map.of(
                            "retCode", 0,
                            "retMsg", "Successful",
                            "description", dbServiceDefinition.description,
                            "affectedRows", outcome.affectedRows(),
                            "cached", false
                    )
            );
        } else {
            // 只有真正执行了本次刷新的请求才标记 cached=false，等待刷新的请求算缓存返回
            boolean cached = !(executedByCaller && outcome.fromDatabase());
            if (dbServiceDefinition.filterProgram != null) {
                respondWithFilteredDataset(ctx, dbServiceDefinition, outcome.entry().data(), cached);
            } else {
                respondWithCachedEntry(ctx, dbServiceDefinition, outcome.entry(), cached);
            }
        }
    }

    /**
     * 对（缓存或刚查询得到的）原始结果集应用服务级 filter，再写响应。
     *
     * <p>缓存里保存的永远是不带 filter 的原始数据；filter 只影响本次响应，
     * 既不会污染缓存，也不会阻止"只有 filter 不同"的多个服务共享同一份缓存快照。</p>
     */
    private static void respondWithFilteredDataset(Context ctx, DBServiceDefinition service,
                                                   Map<String, Object> data, boolean cached) {
        Map<String, Object> responseData = data;
        if (service.filterProgram != null) {
            try {
                responseData = DataFilter.apply(data, service.filterProgram);
            } catch (FilterException filterError) {
                respondFailure(ctx, service, "Invalid filter: " + filterError.getMessage());
                return;
            }
        }
        respondWithDataset(ctx, service, responseData, cached);
    }

    /**
     * 服务注册表的统一键：{@code 类型大写#名称#版本}（名称与版本保持原样、大小写敏感）。
     *
     * <p>注册、注销、查表、文件加载必须全部走这一个函数。历史实现里查重用的是
     * 整个键 {@code toUpperCase()}，而写入用的是原样键，两者永不相等，
     * 于是"重复注册"检测失效、同名服务被静默覆盖。</p>
     */
    private static String serviceKey(String serviceType, String serviceName, String serviceVersion) {
        return (serviceType == null ? "" : serviceType.toUpperCase()) + "#" + serviceName + "#" + serviceVersion;
    }

    /**
     * 生成缓存键：{@code searchPath + 实际执行的 SQL}。
     *
     * <p>刻意不包含服务名、版本与 filter：</p>
     * <ul>
     *   <li>服务身份不影响数据；</li>
     *   <li>filter 在缓存之外按服务应用，缓存里保存的是过滤前的原始结果，
     *       因此"只有 filter 不同"的多个服务可以共享同一份缓存快照；</li>
     *   <li>searchPath 必须保留：不同 schema 上的同一条 SQL 数据不同，不能共用缓存。</li>
     * </ul>
     *
     * <p>使用参数替换后的"实际执行的 SQL"而不是模板+参数：不同参数只要最终 SQL 相同，
     * 就应该能命中同一份缓存。</p>
     */
    private static String generateCacheKey(String searchPath, String executedSql) {
        // 用长度前缀 + \u0000 分隔 searchPath 与 SQL：即使文本里出现分隔符也不会产生歧义。
        String path = searchPath == null ? "" : searchPath;
        return path.length() + ":" + path + '\u0000' + executedSql;
    }

    // 估计对象的大小
    private static int estimateSize(CachedEntry entry) {
        return entry.dataJson().length;
    }

    /**
     * category 是否含有文件系统非法字符（{@code \ / : * ? " < > |}）。
     *
     * <p>允许为空：API 文档中 category 是可选字段，历史实现把"空"也当成非法，
     * 导致文档里的注册示例直接被拒绝。</p>
     */
    private static boolean hasIllegalCategoryChars(String category) {
        if (category == null || category.trim().isEmpty()) {
            return false;
        }
        return ILLEGAL_CATEGORY_CHARS.matcher(category).find();
    }

    /**
     * 解析服务定义里的 {@code maxExecutionTime}（毫秒；同时接受 {@code max_execution_time} 别名）。
     *
     * @return {@code null} 表示未设置（继承服务器 GLOBAL）；{@code 0} 表示该服务显式不限制
     * @throws IllegalArgumentException 值为负数或不是整数毫秒
     */
    private static Long parseMaxExecutionTime(JSONObject serviceDefinition) {
        if (serviceDefinition == null) {
            return null;
        }
        Object raw = serviceDefinition.containsKey("maxExecutionTime")
                ? serviceDefinition.get("maxExecutionTime")
                : serviceDefinition.get("max_execution_time");
        if (raw == null) {
            return null;
        }
        long value;
        try {
            value = Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("maxExecutionTime must be a non-negative integer (milliseconds).");
        }
        if (value < 0) {
            throw new IllegalArgumentException("maxExecutionTime must be a non-negative integer (milliseconds).");
        }
        return value;
    }

    // 实现会话信息的自动过期处理,
    private final ExpiringMap<String, HashMap<String,String>> sessionContextMap = ExpiringMap.builder()
            .maxSize(1000)
            .expiration(30, TimeUnit.MINUTES)
            .expirationPolicy(ExpirationPolicy.ACCESSED)
            .build();

    // 数据结果缓存：TTL 内不重复查询，过期后同一份内容只有一个线程去刷新
    private QueryResultCache queryResultCache = null;

    // 加载服务定义文件
    /** 从 S3 加载 data_service_schema：单个对象，或前缀下的所有 {@code *.service}（按名字排序）。 */
    private void loadServiceDefinitionsFromS3(String location)
    {
        List<S3ConfigReader.Source> sources;
        try {
            sources = S3ConfigReader.read(location, this.dbInstance.serverConfiguration.getDucklakePath(),
                    name -> name.endsWith(".service"));
        } catch (IOException exception) {
            logger.error("[SERVER][STARTUP    ] API services definition file(s) [{}] cannot be read: {}",
                    location, exception.getMessage());
            return;
        }
        if (sources == null) {
            logger.warn("[SERVER][STARTUP    ] API services definition file(s) [{}] does not exist!", location);
            return;
        }
        for (S3ConfigReader.Source source : sources) {
            try {
                registerServiceDefinitionFromJsonString(source.content(), "file:" + source.location());
                logger.info("[SERVER][STARTUP    ] API services definition file [{}] load successful.",
                        source.location());
            } catch (Exception exception) {
                logger.error("[SERVER][STARTUP    ] API services definition file {} load failed.",
                        source.location(), exception);
            }
        }
    }

    private void registerServiceDefinitionFromFile(String serviceDefinitionFile) throws IOException, JSONException
    {
        // 从文件中读取所有内容到字符串
        String serviceContents = new String(Files.readAllBytes(Path.of(serviceDefinitionFile)));
        registerServiceDefinitionFromJsonString(serviceContents, "file:" + serviceDefinitionFile);
    }

    // 从JSON字符串加载服务定义
    private void registerServiceDefinitionFromJsonString(String serviceContents, String source) throws JSONException
    {
        JSONArray serviceDefinitionList = new JSONArray();
        try {
            JSONObject serviceDefinitionObj = JSONObject.parseObject(serviceContents);
            serviceDefinitionList.add(serviceDefinitionObj);
        }
        catch (JSONException ignored)
        {
            JSONArray serviceDefinitionSubList = JSONArray.parseArray(serviceContents);
            serviceDefinitionList.addAll(serviceDefinitionSubList);
        }
        for (Object serviceDefinition : serviceDefinitionList) {
            JSONObject serviceDefinitionJsonObj = (JSONObject)serviceDefinition;
            DBServiceDefinition dbService = new DBServiceDefinition();
            dbService.serviceName = serviceDefinitionJsonObj.getString("serviceName");
            dbService.serviceVersion = serviceDefinitionJsonObj.getString("serviceVersion");
            dbService.category = serviceDefinitionJsonObj.getString("category");
            dbService.serviceType = serviceDefinitionJsonObj.getString("serviceType");
            dbService.sql = serviceDefinitionJsonObj.getString("sql");
            dbService.description = serviceDefinitionJsonObj.getString("description");
            if (dbService.description == null) {
                dbService.description = "NO DESCRIPTION.";
            }
            dbService.descriptionJson = JSON.toJSONString(dbService.description);
            dbService.hasParameters = dbService.sql != null && dbService.sql.contains("${");
            dbService.searchPath = serviceDefinitionJsonObj.getString("searchPath");
            String filterText = serviceDefinitionJsonObj.getString("filter");
            if (filterText != null && !filterText.isBlank()) {
                try {
                    dbService.filter = filterText;
                    dbService.filterProgram = DataFilter.parse(filterText);
                } catch (FilterException invalidFilter) {
                    logger.warn("[SERVER][LOAD       ] Invalid filter ignored: {} (serviceName={}, serviceVersion={}) from {}",
                            invalidFilter.getMessage(), dbService.serviceName, dbService.serviceVersion, source);
                    // 与非法 category/maxExecutionTime 一致：跳过这一条定义
                    continue;
                }
            }
            if (serviceDefinitionJsonObj.containsKey("snapshotLimit")) {
                dbService.snapshotLimit =
                        Utils.convertDurationStrToSeconds(serviceDefinitionJsonObj.getString("snapshotLimit")) * 1000;
            }
            try {
                dbService.maxExecutionTime = parseMaxExecutionTime(serviceDefinitionJsonObj);
            } catch (IllegalArgumentException invalidMaxExecutionTime) {
                logger.warn("[SERVER][LOAD       ] Invalid maxExecutionTime ignored: {} (serviceName={}, serviceVersion={}) from {}",
                        invalidMaxExecutionTime.getMessage(), dbService.serviceName, dbService.serviceVersion, source);
                // 与非法 category 一致：跳过这一条定义，不影响同文件里的其它服务
                continue;
            }
            String serviceParametersStr = serviceDefinitionJsonObj.getString("parameters");
            JSONArray serviceParameters;
            if (serviceParametersStr != null && !serviceParametersStr.trim().isEmpty()) {
                serviceParameters = JSONArray.parseArray(serviceParametersStr);
                for (Object obj : serviceParameters) {
                    JSONObject serviceParameter = (JSONObject) obj;
                    if (serviceParameter.containsKey("name")) {
                        dbService.parameter.put(
                                serviceParameter.getString("name"),
                                serviceParameter.getString("defaultValue"));
                    }
                }
            }
            // 验证category
            if (hasIllegalCategoryChars(dbService.category)) {
                logger.warn("[SERVER][LOAD       ] Invalid category ignored: {} (serviceName={}, serviceVersion={}, category={}) from {}",
                        dbService.serviceType.toUpperCase() + "#" + dbService.serviceName + "#" + dbService.serviceVersion,
                        dbService.serviceName, dbService.serviceVersion, dbService.category, source);
                // 忽略，不注册
                continue;
            }
            String key = serviceKey(dbService.serviceType, dbService.serviceName, dbService.serviceVersion);
            if (registeredDBService.containsKey(key)) {
                logger.warn("[SERVER][LOAD       ] Duplicate service definition ignored: {} (serviceName={}, serviceVersion={}, serviceType={}) from {}",
                        key, dbService.serviceName, dbService.serviceVersion, dbService.serviceType, source);
                // 忽略，不注册
                continue;
            }
            registeredDBService.put(key, dbService);
        }
    }

    public APIService(
            DBInstance dbInstance,
            Javalin managementApp,
            Logger logger
    )
    {
        this.logger = logger;
        this.dbInstance = dbInstance;

        // 初始化查询结果缓存
        if (this.dbInstance.serverConfiguration.getQuery_result_cache_size() > 0) {
            Cache<String, CachedEntry> caffeineCache = Caffeine.newBuilder()
                    .maximumWeight(this.dbInstance.serverConfiguration.getQuery_result_cache_size())
                    .weigher((String key, CachedEntry value) -> estimateSize(value))
                    .recordStats()
                    .build();
            queryResultCache = new QueryResultCache(caffeineCache);
        }

        // 加载注册服务的预定义文件
        List<String> serviceDefinitionFiles = new ArrayList<>();
        String serviceSchema = this.dbInstance.serverConfiguration.getData_service_schema().trim();
        if (S3ConfigReader.isS3(serviceSchema)) {
            loadServiceDefinitionsFromS3(serviceSchema);
        } else if (!serviceSchema.isEmpty()) {
            File schemaFile = new File(this.dbInstance.serverConfiguration.getData_service_schema());
            if (schemaFile.isFile()) {
                serviceDefinitionFiles.add(schemaFile.getAbsolutePath());
            } else if (schemaFile.isDirectory()) {
                File[] files = schemaFile.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (file.isFile() && file.getName().endsWith(".service")) {
                            serviceDefinitionFiles.add(file.getAbsolutePath());
                        }
                    }
                }
            } else {
                logger.warn("[SERVER][STARTUP    ] API services definition file(s) [{}] does not exist!",
                        this.dbInstance.serverConfiguration.getData_service_schema());
            }
        }
        // 脚本按照名称来排序
        Collections.sort(serviceDefinitionFiles);
        for (String serviceDefinitionFile : serviceDefinitionFiles) {
            try {
                registerServiceDefinitionFromFile(serviceDefinitionFile);
                logger.info("[SERVER][STARTUP    ] API services definition file [{}] load successful.",
                        serviceDefinitionFile);
            } catch (Exception exception)
            {
                logger.error("[SERVER][STARTUP    ] API services definition file {} load failed.",
                        serviceDefinitionFile, exception);
            }
        }

        // 用户登录
        managementApp.unsafe.routes.post("/api/login", ctx -> {
            // 保存用户的Token
            String userToken = UUID.randomUUID().toString();
            userToken = Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(userToken.getBytes());
            sessionContextMap.put(userToken, new HashMap<>());
            ctx.json(Map.of("retCode", 0, "token", userToken, "retMsg", "Login successful."));
        });

        // 用户登出
        managementApp.unsafe.routes.post("/api/logout", ctx -> {
            String token = ctx.header("Authorization");
            if ((token == null) || !sessionContextMap.containsKey(token))
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "User not login or expired."));
                return;
            }
            sessionContextMap.remove(token);
            ctx.json(Map.of("retCode", 0, "retMsg", "Successful"));
        });

        // 设置用户的会话信息
        managementApp.unsafe.routes.post("/api/setContext", ctx -> {
            String token = ctx.header("Authorization");
            if ((token == null) || !sessionContextMap.containsKey(token))
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "User not login or expired."));
                return;
            }
            JSONObject contextObj = JSONObject.parseObject(ctx.body());
            if (!contextObj.isEmpty()) {
                HashMap<String, String> sessionContextVariables = sessionContextMap.get(token);
                for (String key : contextObj.keySet()) {
                    sessionContextVariables.put(key, contextObj.getString(key));
                }
                sessionContextMap.put(token, sessionContextVariables);
            }
            ctx.json(Map.of("retCode", 0, "retMsg", "Successful"));
        });

        // 设置用户的会话信息
        managementApp.unsafe.routes.post("/api/removeContext", ctx -> {
            String token = ctx.header("Authorization");
            if ((token == null) || !sessionContextMap.containsKey(token))
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "User not login or expired."));
                return;
            }
            JSONObject contextObj = JSONObject.parseObject(ctx.body());
            if (contextObj.containsKey("removedKeyList"))
            {
                JSONArray contextRemoveList = contextObj.getJSONArray("removedKeyList");
                if (!contextRemoveList.isEmpty()) {
                    HashMap<String, String> sessionContextVariables = sessionContextMap.get(token);
                    for (Object key : contextRemoveList.toArray()) {
                        sessionContextVariables.remove(key.toString());
                    }
                    sessionContextMap.put(token, sessionContextVariables);
                }
            }
            ctx.json(Map.of("retCode", 0, "retMsg", "Successful"));
        });

        // 注册服务
        managementApp.unsafe.routes.post("/api/registerService", ctx -> {
            JSONObject bodyObject;
            try {
                bodyObject = JSONObject.parseObject(ctx.body());
            } catch (JSONException ignored) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. Incomplete or format error in serviceInfo."));
                return;
            }
            String serviceName = bodyObject.getString("serviceName");
            String serviceVersion = bodyObject.getString("serviceVersion");
            if (serviceName == null || serviceVersion == null || serviceName.trim().isEmpty() || serviceVersion.trim().isEmpty())
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. serviceName or serviceVersion is missed."));
                return;
            }
            String serviceType = bodyObject.getString("serviceType");
            if (serviceType == null || !(serviceType.equalsIgnoreCase("GET") || serviceType.equalsIgnoreCase("POST")))
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. serviceType missed. GET/POST is only two supported serviceType at this time."));
                return;
            }
            String serviceSql = bodyObject.getString("sql");
            if (serviceSql == null || serviceSql.trim().isEmpty())
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. serviceType or sql is missed. SQL is only supported serviceType at this time."));
                return;
            }
            String registryKey = serviceKey(serviceType, serviceName, serviceVersion);
            if (registeredDBService.containsKey(registryKey))
            {
                // 如果已经注册，则不再容许重复注册（要变更定义请先 unRegisterService）
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. [" + serviceName + "#" + serviceVersion + "] is already registered."));
                return;
            }

            DBServiceDefinition dbService = new DBServiceDefinition();
            dbService.serviceName = serviceName;
            dbService.serviceVersion = serviceVersion;
            dbService.category = bodyObject.getString("category");
            dbService.serviceType = serviceType;
            dbService.sql = serviceSql;
            dbService.description = bodyObject.getString("description");
            if (dbService.description == null)
            {
                dbService.description = "NO DESCRIPTION.";
            }
            dbService.descriptionJson = JSON.toJSONString(dbService.description);
            dbService.hasParameters = dbService.sql != null && dbService.sql.contains("${");
            dbService.searchPath = bodyObject.getString("searchPath");
            String filterText = bodyObject.getString("filter");
            if (filterText != null && !filterText.isBlank()) {
                try {
                    dbService.filter = filterText;
                    dbService.filterProgram = DataFilter.parse(filterText);
                } catch (FilterException invalidFilter) {
                    ctx.json(Map.of("retCode", -1,
                            "retMsg", "Rejected. Invalid filter: " + invalidFilter.getMessage()));
                    return;
                }
            }
            if (bodyObject.containsKey("snapshotLimit")) {
                dbService.snapshotLimit =
                        Utils.convertDurationStrToSeconds(bodyObject.getString("snapshotLimit")) * 1000;
            }
            try {
                dbService.maxExecutionTime = parseMaxExecutionTime(bodyObject);
            } catch (IllegalArgumentException invalidMaxExecutionTime) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. " + invalidMaxExecutionTime.getMessage()));
                return;
            }
            String serviceParametersStr = bodyObject.getString("parameters");
            JSONArray serviceParameters;
            if (serviceParametersStr != null && !serviceParametersStr.trim().isEmpty())
            {
                serviceParameters = JSONArray.parseArray(serviceParametersStr);
                for (Object obj : serviceParameters)
                {
                    JSONObject serviceParameter = (JSONObject)obj;
                    if (serviceParameter.containsKey("name"))
                    {
                        dbService.parameter.put(
                                serviceParameter.getString("name"),
                                serviceParameter.getString("defaultValue"));
                    }
                }
            }
            // 验证category（允许为空：文档中 category 是可选字段，仅作为落盘分组名）
            if (hasIllegalCategoryChars(dbService.category)) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. category contains illegal characters (\\ / : * ? \" < > |)."));
                return;
            }
            registeredDBService.put(registryKey, dbService);

            ctx.json(Map.of("retCode", 0, "retMsg", "successful."));
        });

        // 取消服务注册
        managementApp.unsafe.routes.post("/api/unRegisterService", ctx -> {
            JSONObject bodyObject;
            try {
                bodyObject = JSONObject.parseObject(ctx.body());
            } catch (JSONException ignored) {
                ctx.status(502).result("Rejected. Incomplete or format error in serviceInfo.");
                return;
            }
            String serviceName = bodyObject.getString("serviceName");
            String serviceVersion = bodyObject.getString("serviceVersion");
            if (serviceName == null || serviceVersion == null || serviceName.trim().isEmpty() || serviceVersion.trim().isEmpty())
            {
                ctx.status(502).result("Rejected. serviceName or serviceVersion is missed.");
                return;
            }
            String serviceType = bodyObject.getString("serviceType");
            if (serviceType == null || !(serviceType.equalsIgnoreCase("GET") || serviceType.equalsIgnoreCase("POST")))
            {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. serviceType missed. GET/POST is only two supported serviceType at this time."));
                return;
            }
            String registryKey = serviceKey(serviceType, serviceName, serviceVersion);
            // 删除之前的注册（不存在时同样返回成功：注销是幂等的）
            registeredDBService.remove(registryKey);
            ctx.json(Map.of("retCode", 0, "retMsg", "successful."));
        });

        // 导出所有的注册信息, 不包含retCode等信息
        managementApp.unsafe.routes.get("/api/listRegisteredService",
                ctx->{
                    JSONArray ret = new JSONArray();
                    for (DBServiceDefinition dbServiceDefinition : registeredDBService.values())
                    {
                        JSONObject item = new JSONObject();
                        item.put("serviceName", dbServiceDefinition.serviceName);
                        item.put("serviceVersion", dbServiceDefinition.serviceVersion);
                        item.put("category", dbServiceDefinition.category);
                        item.put("searchPath", dbServiceDefinition.searchPath);
                        if (dbServiceDefinition.filter != null) {
                            item.put("filter", dbServiceDefinition.filter);
                        }
                        item.put("sql", dbServiceDefinition.sql);
                        item.put("description", dbServiceDefinition.description);
                        item.put("serviceType", dbServiceDefinition.serviceType);
                        item.put("snapshotLimit", Utils.convertSecondsToHumanTime(dbServiceDefinition.snapshotLimit / 1000));
                        if (dbServiceDefinition.maxExecutionTime != null) {
                            item.put("maxExecutionTime", dbServiceDefinition.maxExecutionTime);
                        }
                        item.put("parameter", dbServiceDefinition.parameter);
                        ret.add(item);
                    }
                    ctx.json(ret);
                }
        );

        // 导出注册服务到文件（直接下载）
        managementApp.unsafe.routes.post("/api/dumpRegisteredService", ctx -> {
            try {
                String json = dumpRegisteredServiceAsJson();
                ctx.header("Content-Type", "application/json");
                ctx.header("Content-Disposition", "attachment; filename=\"services.json\"");
                ctx.result(json);
                logger.info("[SERVER-API] Dumped {} registered services for download", registeredDBService.size());
            } catch (Exception e) {
                logger.error("[SERVER-API] Failed to generate registered services JSON: {}", e.getMessage());
                ctx.json(Map.of("retCode", -1, "retMsg", "Failed to generate JSON: " + e.getMessage()));
            }
        });

        // 下载注册服务文件（作为响应体直接返回；不再走"临时文件 + 文件流"，
        // 那样会在 Jetty 还没把流写出去之前就删掉临时文件，实测固定返回 HTTP 500）
        managementApp.unsafe.routes.post("/api/downloadRegisteredService", ctx -> {
            try {
                byte[] payload = dumpRegisteredServiceAsJson().getBytes(StandardCharsets.UTF_8);
                ctx.header("Content-Type", "application/json");
                ctx.header("Content-Disposition", "attachment; filename=\"services.json\"");
                ctx.result(payload);
                logger.info("[SERVER-API] Downloaded {} registered services ({} bytes)",
                        registeredDBService.size(), payload.length);
            } catch (Exception e) {
                logger.error("[SERVER-API] Failed to generate registered services JSON for download", e);
                ctx.json(Map.of("retCode", -1, "retMsg", "Failed to generate JSON: " + e.getMessage()));
            }
        });

        // 保存注册服务到文件（根据data_service_schema配置）
        managementApp.unsafe.routes.post("/api/saveRegisterService", ctx -> {
            String schemaPath = this.dbInstance.serverConfiguration.getData_service_schema();
            if (schemaPath == null || schemaPath.trim().isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. data_service_schema parameter is not configured."));
                return;
            }
            if (S3ConfigReader.isS3(schemaPath)) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. data_service_schema [" + schemaPath
                        + "] is on S3, which is read-only; saving is not supported."));
                return;
            }
            File schemaFile = new File(schemaPath);
            if (schemaFile.isFile()) {
                // 如果配置的是一个具体文件，将所有服务保存到这个文件
                try {
                    String json = dumpRegisteredServiceAsJson();
                    Files.write(schemaFile.toPath(), json.getBytes());
                    logger.info("[SERVER-API] Saved {} registered services to {}", registeredDBService.size(), schemaFile.getAbsolutePath());
                    ctx.json(Map.of("retCode", 0, "retMsg", "Successful", "savedPath", schemaFile.getAbsolutePath()));
                } catch (Exception e) {
                    logger.error("[SERVER-API] Failed to save registered services to {}: {}", schemaFile.getAbsolutePath(), e.getMessage());
                    ctx.json(Map.of("retCode", -1, "retMsg", "Failed to save: " + e.getMessage()));
                }
            } else if (schemaFile.isDirectory()) {
                // 如果配置的是一个目录，按category分组保存，每个category一个文件，文件名为<category>.service
                try {
                    Map<String, JSONArray> categoryMap = generateRegisteredServiceJsonArrayByCategory();
                    int totalFiles = 0;
                    int totalServices = 0;
                    for (Map.Entry<String, JSONArray> entry : categoryMap.entrySet()) {
                        String category = entry.getKey();
                        JSONArray services = entry.getValue();
                        // category已经通过验证，不包含非法字符，直接作为文件名
                        String fileName = category + ".service";
                        File targetFile = new File(schemaFile, fileName);
                        String json = services.toJSONString();
                        Files.write(targetFile.toPath(), json.getBytes());
                        totalFiles++;
                        totalServices += services.size();
                        logger.debug("[SERVER-API] Saved category '{}' with {} services to {}", category, services.size(), targetFile.getAbsolutePath());
                    }
                    logger.info("[SERVER-API] Saved {} registered services ({} categories) to directory {}", totalServices, totalFiles, schemaFile.getAbsolutePath());
                    ctx.json(Map.of("retCode", 0, "retMsg", "Successful", "savedPath", schemaFile.getAbsolutePath(), "categories", totalFiles, "services", totalServices));
                } catch (IllegalArgumentException e) {
                    // category包含非法字符，返回错误
                    logger.error("[SERVER-API] Invalid category detected while saving: {}", e.getMessage());
                    ctx.json(Map.of("retCode", -1, "retMsg", "Failed to save: " + e.getMessage()));
                } catch (Exception e) {
                    logger.error("[SERVER-API] Failed to save registered services to directory {}: {}", schemaFile.getAbsolutePath(), e.getMessage());
                    ctx.json(Map.of("retCode", -1, "retMsg", "Failed to save: " + e.getMessage()));
                }
            } else {
                // 路径不存在，尝试创建目录（如果是目录）或文件？
                // 根据需求，如果路径不存在，我们可能应该拒绝。
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. data_service_schema path does not exist."));
            }
        });

        // 加载注册服务定义（从JSON内容）
        managementApp.unsafe.routes.post("/api/loadRegisterService", ctx -> {
            String serviceContents = ctx.body();
            if (serviceContents.trim().isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rejected. Request body is empty."));
                return;
            }
            try {
                registerServiceDefinitionFromJsonString(serviceContents, "upload");
                logger.info("[SERVER-API] Loaded service definitions from upload");
                ctx.json(Map.of("retCode", 0, "retMsg", "Successful"));
            } catch (JSONException e) {
                logger.error("[SERVER-API] Failed to parse service definition JSON: {}", e.getMessage());
                ctx.json(Map.of("retCode", -1, "retMsg", "Failed to parse JSON: " + e.getMessage()));
            } catch (Exception e) {
                logger.error("[SERVER-API] Failed to load service definitions: {}", e.getMessage());
                ctx.json(Map.of("retCode", -1, "retMsg", "Failed to load: " + e.getMessage()));
            }
        });

        // API的GET请求
        managementApp.unsafe.routes.get("/api/{apiVersion}/{apiName}", ctx -> {
            String apiName = ctx.pathParam("apiName");
            String apiVersion = ctx.pathParam("apiVersion");
            DBServiceDefinition dbServiceDefinition = registeredDBService.get(serviceKey("GET", apiName, apiVersion));
            if (dbServiceDefinition == null)
            {
                // 键名统一为 retMsg（历史实现写成了 regMsg，客户端按 retMsg 取会拿到 null），
                // HTTP 状态码与 retCode 保持一致
                ctx.status(404).json(
                        Map.of(
                                "retCode",404,
                                "retMsg", "GET " + ctx.path() + " is not registered.")
                );
            }
            else {
                handleSqlQuery(
                        ctx,
                        dbServiceDefinition,
                        this.dbInstance.dbDataSourcePool,
                        this.dbInstance.getApiQueryGate(),
                        this.dbInstance.instanceName,
                        queryResultCache,
                        sessionContextMap,
                        this.logger
                );
            }
        });

        // API的POST请求
        managementApp.unsafe.routes.post("/api/{apiVersion}/{apiName}", ctx -> {
            String apiVersion = ctx.pathParam("apiVersion");
            String apiName = ctx.pathParam("apiName");
            DBServiceDefinition dbServiceDefinition = registeredDBService.get(serviceKey("POST", apiName, apiVersion));
            if (dbServiceDefinition == null)
            {
                ctx.status(404).json(
                        Map.of(
                                "retCode",404,
                                "retMsg", "POST " + ctx.path() + " is not registered."));
            }
            else {
                handleSqlQuery(
                        ctx,
                        dbServiceDefinition,
                        this.dbInstance.dbDataSourcePool,
                        this.dbInstance.getApiQueryGate(),
                        this.dbInstance.instanceName,
                        queryResultCache,
                        sessionContextMap,
                        this.logger
                );
            }
        });

    }

    public void stop()
    {
        // 不再有监控线程需要停止
    }

    /**
     * 已注册数据服务的只读视图（供 MCP 工具面复用）。
     *
     * <p>MCP 侧不再维护第二份服务注册表：语义层只有一份真相，
     * agent 看到的服务清单与 HTTP 数据服务始终一致。</p>
     *
     * <p>刻意<b>不</b>暴露 {@code sql}：模型不需要看到实现，
     * 也就不可能被诱导去改写它。它只需要知道"有哪些服务、要什么参数"。</p>
     *
     * @return 每个服务的名字、版本、方法、描述、参数与分类
     */
    public List<Map<String, Object>> describeRegisteredServices() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (DBServiceDefinition service : registeredDBService.values()) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("name", service.serviceName);
            item.put("version", service.serviceVersion);
            item.put("method", service.serviceType);
            item.put("description", service.description);
            if (service.category != null && !service.category.isBlank()) {
                item.put("category", service.category);
            }
            if (service.searchPath != null && !service.searchPath.isBlank()) {
                item.put("search_path", service.searchPath);
            }
            // 服务级执行超时（毫秒）；未设置表示继承服务器 GLOBAL，0 表示不限制
            if (service.maxExecutionTime != null) {
                item.put("max_execution_time", service.maxExecutionTime);
            }
            if (service.parameter != null && !service.parameter.isEmpty()) {
                List<Map<String, Object>> params = new ArrayList<>();
                for (Map.Entry<String, String> entry : service.parameter.entrySet()) {
                    params.add(Map.of(
                            "name", entry.getKey(),
                            "default", entry.getValue() == null ? "" : entry.getValue()));
                }
                item.put("parameters", params);
            }
            // 调用方式：让模型知道该发哪个 HTTP 请求，而不是猜
            item.put("endpoint", "/api/" + service.serviceVersion + "/" + service.serviceName);
            result.add(item);
        }
        result.sort((a, b) -> String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name"))));
        return result;
    }

    /**
     * 生成当前注册的服务定义的JSON数组。
     * @return JSONArray 包含所有服务定义
     */
    private JSONArray generateRegisteredServiceJsonArray() {
        JSONArray serviceArray = new JSONArray();
        for (DBServiceDefinition dbService : registeredDBService.values()) {
            JSONObject serviceObj = new JSONObject();
            serviceObj.put("serviceName", dbService.serviceName);
            serviceObj.put("serviceVersion", dbService.serviceVersion);
            serviceObj.put("category", dbService.category);
            serviceObj.put("serviceType", dbService.serviceType);
            serviceObj.put("sql", dbService.sql);
            serviceObj.put("description", dbService.description);
            if (dbService.searchPath != null && !dbService.searchPath.isEmpty()) {
                serviceObj.put("searchPath", dbService.searchPath);
            } else {
                serviceObj.put("searchPath", "");
            }
            if (dbService.filter != null && !dbService.filter.isBlank()) {
                serviceObj.put("filter", dbService.filter);
            }
            // 将snapshotLimit从毫秒转换为人类可读字符串
            long seconds = dbService.snapshotLimit / 1000;
            serviceObj.put("snapshotLimit", Utils.convertSecondsToHumanTime(seconds));
            if (dbService.maxExecutionTime != null) {
                serviceObj.put("maxExecutionTime", dbService.maxExecutionTime);
            }
            // 转换parameters Map为JSON数组
            JSONArray paramArray = new JSONArray();
            for (Map.Entry<String, String> entry : dbService.parameter.entrySet()) {
                JSONObject paramObj = new JSONObject();
                paramObj.put("name", entry.getKey());
                paramObj.put("defaultValue", entry.getValue());
                paramArray.add(paramObj);
            }
            if (!paramArray.isEmpty()) {
                serviceObj.put("parameters", paramArray);
            } else {
                serviceObj.put("parameters", new JSONArray());
            }
            serviceArray.add(serviceObj);
        }
        return serviceArray;
    }

    /**
     * 按category分组生成服务定义的JSON数组。
     *
     * <p>无 category 的服务归入 {@value #UNCATEGORIZED_CATEGORY} 分组：
     * category 在 API 文档里是可选字段，历史实现直接抛异常，导致"允许注册但无法保存"。</p>
     *
     * @return Map key为category（文件名前缀），value为该category下的服务JSON数组
     * @throws IllegalArgumentException 如果category包含非法字符（\/:*?"<>|）
     */
    private Map<String, JSONArray> generateRegisteredServiceJsonArrayByCategory() {
        Map<String, List<DBServiceDefinition>> grouped = new HashMap<>();
        for (DBServiceDefinition dbService : registeredDBService.values()) {
            String category = dbService.category;
            if (category == null || category.trim().isEmpty()) {
                category = UNCATEGORIZED_CATEGORY;
            }
            // 验证category合法性（作为文件名使用）
            if (hasIllegalCategoryChars(category)) {
                throw new IllegalArgumentException("Category '" + category + "' contains illegal characters (\\ / : * ? \" < > |).");
            }
            grouped.computeIfAbsent(category, k -> new ArrayList<>()).add(dbService);
        }
        Map<String, JSONArray> result = new HashMap<>();
        for (Map.Entry<String, List<DBServiceDefinition>> entry : grouped.entrySet()) {
            JSONArray serviceArray = new JSONArray();
            for (DBServiceDefinition dbService : entry.getValue()) {
                JSONObject serviceObj = new JSONObject();
                serviceObj.put("serviceName", dbService.serviceName);
                serviceObj.put("serviceVersion", dbService.serviceVersion);
                serviceObj.put("category", dbService.category);
                serviceObj.put("serviceType", dbService.serviceType);
                serviceObj.put("sql", dbService.sql);
                serviceObj.put("description", dbService.description);
                if (dbService.searchPath != null && !dbService.searchPath.isEmpty()) {
                    serviceObj.put("searchPath", dbService.searchPath);
                } else {
                    serviceObj.put("searchPath", "");
                }
                if (dbService.filter != null && !dbService.filter.isBlank()) {
                    serviceObj.put("filter", dbService.filter);
                }
                long seconds = dbService.snapshotLimit / 1000;
                serviceObj.put("snapshotLimit", Utils.convertSecondsToHumanTime(seconds));
                if (dbService.maxExecutionTime != null) {
                    serviceObj.put("maxExecutionTime", dbService.maxExecutionTime);
                }
                JSONArray paramArray = new JSONArray();
                for (Map.Entry<String, String> paramEntry : dbService.parameter.entrySet()) {
                    JSONObject paramObj = new JSONObject();
                    paramObj.put("name", paramEntry.getKey());
                    paramObj.put("defaultValue", paramEntry.getValue());
                    paramArray.add(paramObj);
                }
                if (!paramArray.isEmpty()) {
                    serviceObj.put("parameters", paramArray);
                } else {
                    serviceObj.put("parameters", new JSONArray());
                }
                serviceArray.add(serviceObj);
            }
            result.put(entry.getKey(), serviceArray);
        }
        return result;
    }

    /**
     * 将当前注册的服务定义导出为JSON字符串，用于直接下载。
     * @return JSON字符串
     */
    public String dumpRegisteredServiceAsJson() {
        JSONArray serviceArray = generateRegisteredServiceJsonArray();
        return serviceArray.toJSONString();
    }

}
