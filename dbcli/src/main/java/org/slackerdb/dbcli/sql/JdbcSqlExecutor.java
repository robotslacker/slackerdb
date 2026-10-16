package org.slackerdb.dbcli.sql;

import org.slackerdb.common.utils.OSUtil;
import org.slackerdb.dbcli.assertion.ResultModel;
import org.slackerdb.dbcli.common.CommandOutcome;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@link SqlExecutor} 的 JDBC 实现：**只用项目自带的驱动**（决策 1/2）。
 *
 * <h2>IR → JDBC URL（本类唯一的"拼串"逻辑，已单测）</h2>
 * <pre>
 *   _CONNECT jdbc:slackerdb://host:port/service   →  {driverSchema=slackerdb, host, port, service}
 *   _CONNECT user/pass@jdbc:slackerdb://host/service → 多了 {username, password}
 *   _CONNECT /mem                                 →  {localService=mem} → jdbc:slackerdb:///mem（UDS）
 *   …?k=v&amp;k2=v2                                     →  {parameters=[{parameterName,parameterValue}…]}
 * </pre>
 * <ul>
 *   <li>有 {@code host} 时拼 {@code jdbc:slackerdb://<host>:<port>/<service>}；{@code port} 缺失时
 *       不写端口（交给驱动/服务端默认值），{@code service} 缺失时 URL 以 {@code /} 结尾；</li>
 *   <li>{@code localService=mem} 拼 {@code jdbc:slackerdb:///mem}（UDS，仅 Linux/macOS）；</li>
 *   <li>其余情况（没有 host 也没有 local service）给出可读错误；</li>
 *   <li>{@code driverSchema} 必须是 {@code slackerdb}：自带驱动只认 {@code jdbc:slackerdb:} 前缀，
 *       别的 schema 直接报错而不是"连不上"；</li>
 *   <li>{@code parameters} 原样接成 URL 查询参数（不做百分号转义，与脚本里写的字面量一致）。</li>
 * </ul>
 *
 * <h2>会话（{@code _SESSION}）的语义（与 SSH 会话注册表同风格：名字是**引用**）</h2>
 * <ul>
 *   <li>当前会话名默认 {@code NONAME}；{@code _CONNECT} 把新连接登记在当前名字下；</li>
 *   <li>{@code SAVE <名>}：把**当前连接**再挂一个名字（不复制连接）；</li>
 *   <li>{@code RESTORE <名>}：切换当前名字；名字不存在**立刻报错**（决策 20：拼错当场暴露）。
 *       若该名字是 {@code SAVEURL} 存下的（只有 URL 没有活连接），则按 URL 重新连一条；</li>
 *   <li>{@code SAVEURL <名>}：只记下当前连接的 URL，不持有连接；</li>
 *   <li>{@code RELEASE <名>}：删掉这个名字；没有任何名字再引用该连接时才真正关闭它；</li>
 *   <li>{@code SHOW}：用结果集列出名字、URL 与"是否当前"（表头 {@code name/url/current}）。</li>
 * </ul>
 *
 * <p><b>为什么结果集只在 {@code execute} 里读</b>：{@code ResultModel} 已经把"断言要取的值"
 * 与"表格要渲染的素材"装齐（{@code headers}/{@code columnTypes}/{@code rows}），
 * 引擎拿它渲染即可，不需要再碰 {@link ResultSet}。</p>
 */
public final class JdbcSqlExecutor implements SqlExecutor {

    /** 默认当前会话名（与 SSH 会话注册表的 {@code NONAME} 对齐）。 */
    public static final String DEFAULT_SESSION_NAME = "NONAME";

    /** 唯一被支持的驱动类（决策 1/2：项目自带驱动，不内置任何第三方驱动）。 */
    public static final String BUNDLED_DRIVER_CLASS = "org.slackerdb.jdbc.Driver";

    /** 唯一被支持的驱动 schema（决策 2）。 */
    private static final String SUPPORTED_SCHEMA = "slackerdb";

    /** 一个命名会话：{@code url} 一定有（{@code SAVEURL} 就靠它），{@code connection} 可能为 null。 */
    private record SavedSession(String url, Connection connection) {
    }

    private final Map<String, SavedSession> sessions = new LinkedHashMap<>();

    private String currentSessionName = DEFAULT_SESSION_NAME;

    private String lastError;

    /**
     * 当前正在执行的语句（**跨线程可见**）：作业被中止时，请求停止的那条线程要能取消它。
     *
     * <p>只有作业线程写它，取消线程只读，因此 {@code volatile} 足够；不需要额外加锁。</p>
     */
    private volatile Statement runningStatement;

    /** 连接用的用户名（服务端目前无鉴权，仅保留语法形态；{@code SAVEURL} 重新连接时复用）。 */
    private String username = "";

    public JdbcSqlExecutor() {
    }

    /** 当前会话名（供 {@code _SESSION SHOW} 与排错用）。 */
    public String currentSessionName() {
        return currentSessionName;
    }

    @Override
    public boolean isConnected() {
        SavedSession current = sessions.get(currentSessionName);
        if (current == null || current.connection() == null) {
            return false;
        }
        try {
            return !current.connection().isClosed();
        } catch (SQLException closedCheckFailed) {
            return false;
        }
    }

    @Override
    public void connect(Map<String, Object> ir) {
        String url = buildUrl(ir);
        String user = unquote(text(ir.get("username")));
        Connection connection;
        try {
            connection = DriverManager.getConnection(url, user == null ? "" : user, "");
        } catch (SQLException connectFailed) {
            throw new SqlExecutorException("Cannot connect to [" + url + "]: " + connectFailed.getMessage(),
                    connectFailed);
        }
        // 先建好新连接再替换当前槽位：连接失败时旧会话不受影响
        SavedSession previous = sessions.put(currentSessionName, new SavedSession(url, connection));
        this.username = user == null ? "" : user;
        closeQuietly(previous == null ? null : previous.connection());
    }

    @Override
    public void disconnect() {
        SavedSession current = sessions.get(currentSessionName);
        Connection target = current == null ? null : current.connection();
        if (target == null) {
            return;
        }
        // 名字是引用语义：任何名字只要指向这条连接，断开后都失效，因此一并清掉，
        // 避免 isConnected() 对一条已关闭的连接报 true（"状态只反映真相"）。
        for (Map.Entry<String, SavedSession> entry : new ArrayList<>(sessions.entrySet())) {
            if (entry.getValue().connection() == target) {
                sessions.remove(entry.getKey());
            }
        }
        closeQuietly(target);
    }

    @Override
    public List<CommandOutcome> session(String action, String sessionName) {
        List<CommandOutcome> outcomes = new ArrayList<>();
        String name = sessionName == null ? null : sessionName.strip();
        String act = action == null ? "" : action.toUpperCase(Locale.ROOT);
        switch (act) {
            case "SAVE" -> save(name, outcomes);
            case "RESTORE" -> restore(name, outcomes);
            case "RELEASE" -> release(name, outcomes);
            case "SAVEURL" -> saveUrl(name, outcomes);
            case "SHOW" -> show(outcomes);
            default -> outcomes.add(new CommandOutcome.Error("Unsupported session action [" + action + "]"));
        }
        return outcomes;
    }

    private void save(String name, List<CommandOutcome> outcomes) {
        SavedSession current = sessions.get(currentSessionName);
        if (current == null || current.connection() == null) {
            outcomes.add(new CommandOutcome.Error("Session is not connected."));
            return;
        }
        if (name == null || name.isEmpty()) {
            outcomes.add(new CommandOutcome.Error("Session name is missing."));
            return;
        }
        sessions.put(name, current);
        outcomes.add(new CommandOutcome.Status("Session saved."));
    }

    private void restore(String name, List<CommandOutcome> outcomes) {
        SavedSession saved = name == null ? null : sessions.get(name);
        if (saved == null) {
            outcomes.add(new CommandOutcome.Error("Session [" + name + "] not found."));
            return;
        }
        if (saved.connection() != null) {
            currentSessionName = name;
            outcomes.add(new CommandOutcome.Status("Session restored."));
            return;
        }
        // SAVEURL 存下的名字只有 URL：按它重新连一条，再切为当前会话
        try {
            Connection connection = DriverManager.getConnection(saved.url(), username, "");
            sessions.put(name, new SavedSession(saved.url(), connection));
            currentSessionName = name;
            outcomes.add(new CommandOutcome.Status("Session restored."));
        } catch (SQLException restoreFailed) {
            outcomes.add(new CommandOutcome.Error("Cannot restore session [" + name + "]: "
                    + restoreFailed.getMessage()));
        }
    }

    private void release(String name, List<CommandOutcome> outcomes) {
        SavedSession removed = name == null ? null : sessions.get(name);
        if (removed == null) {
            outcomes.add(new CommandOutcome.Error("Session [" + name + "] not found."));
            return;
        }
        sessions.remove(name);
        if (name.equals(currentSessionName)) {
            currentSessionName = DEFAULT_SESSION_NAME;
        }
        if (removed.connection() != null && !referenced(removed.connection())) {
            closeQuietly(removed.connection());
        }
        outcomes.add(new CommandOutcome.Status("Session released."));
    }

    private void saveUrl(String name, List<CommandOutcome> outcomes) {
        SavedSession current = sessions.get(currentSessionName);
        if (current == null) {
            outcomes.add(new CommandOutcome.Error("Session is not connected."));
            return;
        }
        if (name == null || name.isEmpty()) {
            outcomes.add(new CommandOutcome.Error("Session name is missing."));
            return;
        }
        sessions.put(name, new SavedSession(current.url(), null));
        outcomes.add(new CommandOutcome.Status("Session URL saved."));
    }

    private void show(List<CommandOutcome> outcomes) {
        outcomes.add(new CommandOutcome.Status("Current sessions:"));
        List<List<Object>> rows = new ArrayList<>();
        for (Map.Entry<String, SavedSession> entry : sessions.entrySet()) {
            rows.add(List.of(
                    entry.getKey(),
                    entry.getValue().url() == null ? "" : entry.getValue().url(),
                    entry.getKey().equals(currentSessionName) ? "True" : "False"));
        }
        outcomes.add(new CommandOutcome.Table(List.of("name", "url", "current"), rows));
    }

    /** 是否还有别的名字（或当前会话）引用这条连接。 */
    private boolean referenced(Connection connection) {
        for (SavedSession session : sessions.values()) {
            if (session.connection() == connection) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ResultModel execute(String statement) {
        Connection connection = sessions.get(currentSessionName) == null
                ? null : sessions.get(currentSessionName).connection();
        if (connection == null) {
            lastError = "Not connected.";
            return errorModel();
        }
        try (Statement jdbcStatement = connection.createStatement()) {
            // 登记当前语句：作业被中止时，Statement.cancel() 能让一条长语句尽早失败
            runningStatement = jdbcStatement;
            boolean query = jdbcStatement.execute(statement);
            boolean hasWarnings = jdbcStatement.getWarnings() != null;
            if (query) {
                return readResultSet(jdbcStatement, hasWarnings);
            }
            // DDL 语句的 update count 可能是 -1，按 0 处理（否则状态行会打印 -1）
            int affected = Math.max(jdbcStatement.getUpdateCount(), 0);
            lastError = null;
            return new ResultModel(0, affected,
                    SqlTableRenderer.statusLine(false, affected, hasWarnings, true, false),
                    List.of(), List.of(), List.of(), Map.of());
        } catch (SQLException executionFailed) {
            lastError = "ERROR: " + executionFailed.getMessage();
            return errorModel();
        } finally {
            runningStatement = null;
        }
    }

    /**
     * 取消**当前正在执行**的语句（作业被中止时由作业管理器调用；没有在跑的语句时什么都不做）。
     *
     * <p>为什么需要它：JDBC 的 {@code execute()} 是阻塞调用，中断线程并不能让它回来
     * （驱动不响应 {@code interrupt}）；{@code Statement.cancel()} 是 JDBC 给出的唯一标准手段。
     * 取消之后那次 {@code execute} 会以 SQLException 结束，作业的错误路径照常走。</p>
     */
    public void cancelCurrentStatement() {
        Statement statement = runningStatement;
        if (statement == null) {
            return;
        }
        try {
            statement.cancel();
        } catch (SQLException | RuntimeException cancelFailed) {
            // 取消是"尽力"：驱动不支持 / 语句已经结束时静默即可，作业的状态不靠它决定
        }
    }

    private ResultModel readResultSet(Statement jdbcStatement, boolean hasWarnings) throws SQLException {
        try (ResultSet resultSet = jdbcStatement.getResultSet()) {
            ResultSetMetaData metaData = resultSet.getMetaData();
            int columnCount = metaData.getColumnCount();
            List<String> headers = new ArrayList<>(columnCount);
            List<String> columnTypes = new ArrayList<>(columnCount);
            for (int index = 1; index <= columnCount; index++) {
                headers.add(metaData.getColumnLabel(index));
                columnTypes.add(SqlColumnTypes.nameOf(metaData.getColumnType(index),
                        metaData.getColumnTypeName(index)));
            }
            List<List<Object>> rows = new ArrayList<>();
            while (resultSet.next()) {
                List<Object> row = new ArrayList<>(columnCount);
                for (int index = 1; index <= columnCount; index++) {
                    row.add(resultSet.getObject(index));
                }
                rows.add(row);
            }
            lastError = null;
            return new ResultModel(0, rows.size(),
                    SqlTableRenderer.statusLine(true, rows.size(), hasWarnings, true, false),
                    rows, headers, columnTypes, Map.of());
        }
    }

    private ResultModel errorModel() {
        return new ResultModel(1, 0, null, List.of(), List.of(), List.of(), Map.of());
    }

    @Override
    public String lastError() {
        return lastError;
    }

    @Override
    public void setAutoCommit(boolean autoCommit) {
        SavedSession current = sessions.get(currentSessionName);
        if (current == null || current.connection() == null) {
            throw new SqlExecutorException("Not connected.");
        }
        try {
            current.connection().setAutoCommit(autoCommit);
        } catch (SQLException autoCommitFailed) {
            throw new SqlExecutorException("Cannot switch autocommit: " + autoCommitFailed.getMessage(),
                    autoCommitFailed);
        }
    }

    @Override
    public void close() {
        for (SavedSession session : new ArrayList<>(sessions.values())) {
            closeQuietly(session.connection());
        }
        sessions.clear();
        currentSessionName = DEFAULT_SESSION_NAME;
    }

    // ------------------------------------------------------------------ URL 拼接

    /**
     * 按 IR 拼 JDBC URL（包可见，便于直接单测：这是"连不上时到底连的是什么"的唯一依据）。
     *
     * @throws SqlExecutorException 拼不出可读 URL 时（消息直接给用户看）
     */
    static String buildUrl(Map<String, Object> ir) {
        String schema = text(ir.get("driverSchema"));
        if (schema != null && !schema.isBlank() && !SUPPORTED_SCHEMA.equalsIgnoreCase(schema)) {
            throw new SqlExecutorException("Unsupported JDBC driver schema [" + schema
                    + "]: dbcli only speaks [jdbc:slackerdb:] (decision 1).");
        }
        String url;
        String localService = text(ir.get("localService"));
        if (localService != null && !localService.isBlank()) {
            if (!"mem".equalsIgnoreCase(localService)) {
                throw new SqlExecutorException("Unsupported local service [" + localService
                        + "]: only [mem] is supported.");
            }
            if (OSUtil.isWindows()) {
                throw new SqlExecutorException("Local service [mem] needs Unix domain sockets, "
                        + "which Windows does not provide; connect over TCP instead "
                        + "(jdbc:slackerdb://host:port/service).");
            }
            url = "jdbc:slackerdb:///mem";
        } else {
            String host = text(ir.get("host"));
            if (host == null || host.isBlank()) {
                throw new SqlExecutorException("Cannot build a JDBC URL: _CONNECT needs a host "
                        + "(jdbc:slackerdb://host:port/service) or a local service (_CONNECT /mem).");
            }
            String port = text(ir.get("port"));
            String service = text(ir.get("service"));
            url = "jdbc:slackerdb://" + host
                    + (port == null || port.isBlank() ? "" : ":" + port)
                    + "/" + (service == null ? "" : service);
        }
        String parameters = queryParameters(ir);
        return parameters.isEmpty() ? url : url + "?" + parameters;
    }

    /** IR 的 {@code parameters} → 查询串（{@code k=v&k2=v2}，按脚本里给的顺序）。 */
    private static String queryParameters(Map<String, Object> ir) {
        Object raw = ir.get("parameters");
        if (!(raw instanceof List<?> parameters)) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (Object element : parameters) {
            if (!(element instanceof Map<?, ?> parameter)) {
                continue;
            }
            Object name = parameter.get("parameterName");
            Object value = parameter.get("parameterValue");
            if (name == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append('&');
            }
            builder.append(name).append('=').append(value == null ? "" : value);
        }
        return builder.toString();
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 去掉 IR 里保留的成对引号（§4.2 第 7 条：{@code _CONNECT} 的 {@code username} **保留引号**，
     * 因此这里必须自己剥一层）。
     */
    private static String unquote(String value) {
        if (value == null || value.length() < 2) {
            return value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 关闭失败没有补救手段，也不该让脚本失败：连接对象随后被丢弃
        }
    }
}
