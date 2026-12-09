package org.slackerdb.dbdesk.access.sql;

import org.slackerdb.dbdesk.access.JdbcDrivers;
import org.slackerdb.dbdesk.i18n.LocalizedException;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SQL 控制台的补全与格式化（D7）：经 pgwire 在当前连接的 slackerdb 上取目录、调 {@code sql_auto_complete}
 * 与 {@code duckdb_format_sql}。dbDesk 不内嵌 DuckDB。
 *
 * <ul>
 *   <li>浏览器拿到的是一个 <b>key</b>（{@link #register}），不是 JDBC URL；REST 接口按 key 找连接。内部工具，不做鉴权。</li>
 *   <li>每个 JDBC URL 保持一条专用连接（补全是高频小查询，不每次建连）；连接断了下次重建。</li>
 *   <li>目录（用户 schema 的表与列、函数名、关键字）缓存 30 秒；{@code autocomplete} 扩展是否可用缓存 60 秒。
 *       扩展不可用时补全退回目录，格式化报"不可用"。</li>
 * </ul>
 */
public final class SqlAssistService {

    private static final long CATALOG_TTL_MS = 30_000;
    private static final long EXTENSION_TTL_MS = 60_000;
    private static final String SYSTEM_SCHEMAS = "'information_schema','pg_catalog','duck_catalog','system','sysaux'";
    private static final String SYSTEM_CATALOG = "sys";

    private static final SqlAssistService INSTANCE = new SqlAssistService();

    private final Map<String, String> urlsByKey = new ConcurrentHashMap<>();
    private final Map<String, String> keysByUrl = new ConcurrentHashMap<>();
    private final Map<String, Target> targets = new ConcurrentHashMap<>();

    public static SqlAssistService instance() {
        return INSTANCE;
    }

    /** 给浏览器用的 key（同一 URL 始终同一个）。 */
    public String register(String jdbcUrl) {
        return keysByUrl.computeIfAbsent(jdbcUrl, url -> {
            String key = UUID.randomUUID().toString();
            urlsByKey.put(key, url);
            return key;
        });
    }

    public SqlAssist.Completion complete(String key, String text, int cursor) {
        Target target = target(key);
        synchronized (target) {
            SqlAssist.Catalog catalog = target.catalog();
            List<SqlAssist.Suggestion> extension = null;
            SqlContext ctx = SqlContext.at(text, cursor);
            if (ctx.qualifier() == null && !ctx.inLiteral() && target.extensionAvailable()) {
                extension = target.autoComplete(ctx.statementPrefix());
            }
            return SqlAssist.complete(text, cursor, catalog, extension);
        }
    }

    /** 格式化；扩展不可用时抛 {@code error.sql.formatUnavailable}。 */
    public String format(String key, String text) {
        Target target = target(key);
        synchronized (target) {
            if (!target.extensionAvailable()) {
                throw new LocalizedException("error.sql.formatUnavailable");
            }
            List<SqlAssist.Segment> plan = SqlAssist.formatPlan(text);
            if (plan.size() == 1 && plan.getFirst().format()) {
                return target.format(plan.getFirst().text());
            }
            List<String> parts = new ArrayList<>();
            for (SqlAssist.Segment segment : plan) {
                parts.add(segment.format() ? target.format(segment.text()) : segment.text());
            }
            return SqlAssist.join(parts);
        }
    }

    /** 格式化是否可用（即服务端有 autocomplete 扩展）。连接失败也算不可用。 */
    public boolean formatAvailable(String key) {
        try {
            Target target = target(key);
            synchronized (target) {
                return target.extensionAvailable();
            }
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 让下一次补全重新读目录（执行了 DDL 之后）。 */
    public void invalidate(String jdbcUrl) {
        Target target = targets.get(jdbcUrl);
        if (target != null) {
            synchronized (target) {
                target.catalogAt = 0;
            }
        }
    }

    private Target target(String key) {
        String url = key == null ? null : urlsByKey.get(key);
        if (url == null) {
            throw new LocalizedException("error.sql.assistUnknownKey");
        }
        return targets.computeIfAbsent(url, Target::new);
    }

    /** 一个 JDBC URL 的连接与缓存。调用方持有对象锁。 */
    private static final class Target {
        private final String url;
        private Connection connection;
        private SqlAssist.Catalog catalog = SqlAssist.Catalog.EMPTY;
        private long catalogAt;
        private Boolean extension;
        private long extensionAt;

        Target(String url) {
            this.url = url;
        }

        private Connection connection() throws SQLException {
            if (connection == null || connection.isClosed()) {
                JdbcDrivers.ensureLoaded();
                connection = DriverManager.getConnection(url, "", "");
                connection.setAutoCommit(true);
            }
            return connection;
        }

        private void drop() {
            try {
                if (connection != null) {
                    connection.close();
                }
            } catch (SQLException ignored) {
                // 已断开
            }
            connection = null;
        }

        SqlAssist.Catalog catalog() {
            if (System.currentTimeMillis() - catalogAt < CATALOG_TTL_MS) {
                return catalog;
            }
            try {
                catalog = load(connection());
                catalogAt = System.currentTimeMillis();
            } catch (SQLException e) {
                drop();
                throw new LocalizedException("error.sql.assistFailed", e.getMessage());
            }
            return catalog;
        }

        boolean extensionAvailable() {
            if (extension != null && System.currentTimeMillis() - extensionAt < EXTENSION_TTL_MS) {
                return extension;
            }
            try (Statement statement = connection().createStatement();
                 ResultSet rs = statement.executeQuery("select duckdb_format_sql('select 1')")) {
                extension = rs.next();
            } catch (SQLException e) {
                extension = false;
                if (!isMissingExtension(e)) {
                    drop(); // 连接问题：下次重建
                }
            }
            extensionAt = System.currentTimeMillis();
            return extension;
        }

        List<SqlAssist.Suggestion> autoComplete(String statementPrefix) {
            List<SqlAssist.Suggestion> rows = new ArrayList<>();
            try (PreparedStatement statement = connection().prepareStatement(
                    "select suggestion from sql_auto_complete(?)")) {
                statement.setString(1, statementPrefix);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new SqlAssist.Suggestion(rs.getString(1)));
                    }
                }
                return rows;
            } catch (SQLException e) {
                if (isMissingExtension(e)) {
                    extension = false;
                    extensionAt = System.currentTimeMillis();
                } else {
                    drop();
                }
                return null; // 退回目录补全
            }
        }

        String format(String sql) {
            try (PreparedStatement statement = connection().prepareStatement("select duckdb_format_sql(?)")) {
                statement.setString(1, sql);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? rs.getString(1) : sql;
                }
            } catch (SQLException e) {
                if (!isMissingExtension(e)) {
                    drop();
                }
                throw new LocalizedException("error.sql.formatFailed", e.getMessage());
            }
        }

        private static boolean isMissingExtension(SQLException e) {
            String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            return message.contains("autocomplete") || message.contains("autoloading");
        }

        private static SqlAssist.Catalog load(Connection connection) throws SQLException {
            Map<String, List<SqlAssist.Catalog.Column>> columns = new LinkedHashMap<>();
            Map<String, String[]> tables = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement()) {
                try (ResultSet rs = statement.executeQuery(
                        "select table_schema, table_name, table_type from information_schema.tables"
                                + " where table_schema not in (" + SYSTEM_SCHEMAS + ") and table_catalog <> '" + SYSTEM_CATALOG + "'"
                                + " order by table_schema, table_name")) {
                    while (rs.next()) {
                        String key = rs.getString(1) + "\u0000" + rs.getString(2);
                        tables.put(key, new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
                        columns.put(key, new ArrayList<>());
                    }
                }
                try (ResultSet rs = statement.executeQuery(
                        "select table_schema, table_name, column_name, data_type from information_schema.columns"
                                + " where table_schema not in (" + SYSTEM_SCHEMAS + ") and table_catalog <> '" + SYSTEM_CATALOG + "'"
                                + " order by table_schema, table_name, ordinal_position")) {
                    while (rs.next()) {
                        List<SqlAssist.Catalog.Column> list = columns.get(rs.getString(1) + "\u0000" + rs.getString(2));
                        if (list != null) {
                            list.add(new SqlAssist.Catalog.Column(rs.getString(3), rs.getString(4)));
                        }
                    }
                }
            }
            List<SqlAssist.Catalog.Table> result = new ArrayList<>();
            tables.forEach((key, t) -> result.add(new SqlAssist.Catalog.Table(t[0], t[1], t[2], List.copyOf(columns.get(key)))));
            return new SqlAssist.Catalog(List.copyOf(result),
                    names(connection, "select distinct function_name from duckdb_functions()"
                            + " where function_type in ('scalar', 'aggregate', 'macro', 'table', 'table_macro')"
                            + " and function_name not like '\\_\\_%' escape '\\'"),
                    names(connection, "select keyword_name from duckdb_keywords()"));
        }

        /** 函数名、关键字是 DuckDB 私有表函数：服务端不是 DuckDB 时为空，不报错。 */
        private static Set<String> names(Connection connection, String sql) {
            Set<String> names = new HashSet<>();
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
                while (rs.next()) {
                    names.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }
            } catch (SQLException ignored) {
                // 非 DuckDB 服务端
            }
            return Set.copyOf(names);
        }
    }
}
