package org.slackerdb.dbserver.server;

import org.slackerdb.dbmoraine.Moraine;
import org.slackerdb.dbmoraine.MoraineLakeOptions;
import org.slackerdb.dbmoraine.S3DataPath;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.duckdb.DuckDBConnection;
import org.pf4j.PluginManager;
import org.pf4j.PluginState;
import org.pf4j.PluginWrapper;
import org.slackerdb.common.discovery.MulticastAddress;
import org.slackerdb.common.discovery.MulticastAdvertiser;
import org.slackerdb.common.discovery.NetworkAddressUtil;
import org.slackerdb.common.utils.BoundedQueue;
import org.slackerdb.common.utils.OSUtil;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.common.logger.AppLogger;
import org.slackerdb.common.utils.Sleeper;
import org.slackerdb.common.utils.SessionId;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbserver.BuildInfo;
import org.slackerdb.dbserver.entity.SQLHistoryRecord;
import org.slackerdb.dbserver.sql.SQLReplacer;
import org.slackerdb.dbserver.sql.SqlCommentStripper;
import org.slackerdb.plugin.DBPluginContext;
import org.slackerdb.plugin.DBPluginManager;
import org.slackerdb.plsql.spi.DuckDbTransactionCompat;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.text.MessageFormat;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * 数据库实例管理类，负责管理数据库实例的生命周期。
 * 每个数据库实例对应一个物理或内存数据库，支持多客户端并发访问。
 *
 */
public class DBInstance {
    // 服务器启动模式
    // 是否为独占模式，默认否
    // 当程序为独占模式的时候，退出端口的同时程序也将退出
    private boolean exclusiveMode = false;

    // ---- moraine 集群模式，见 org.slackerdb.dbmoraine.cluster.ClusterNode；其他元数据方式下全部为默认值 ----
    /**
     * 集群写入闸门：非空时，PG 端口上每条前端报文处理前都要求它返回 true，
     * 否则以 FATAL 57P03 断开连接。为 null 表示非集群模式。
     */
    private volatile java.util.function.BooleanSupplier clusterGate;
    /** 挂载 DuckLake 之前执行的语句（加载扩展、创建 secret）。含凭据，不得记日志。 */
    private List<String> clusterPreAttachSql = List.of();
    /**
     * 集群的成员实例：实例库与系统库都经 DuckLake REST 挂载，地址为
     * {@code <restBaseUrl>/<catalog>}。为 null 时按 {@code ducklake_meta} 直接挂载。
     */
    private ClusterRest clusterRestMember;
    /** 集群的主节点：挂载后以 DuckLake REST 服务提供实例库与系统库。 */
    private ClusterRest clusterRestServe;
    /** 正在运行的 REST 服务地址（不含 catalog 路径），停机时用来停止服务。 */
    private String clusterRestListen;
    /** 集群节点视图，见 {@link ClusterNodeView}；单机为 null。 */
    private ClusterNodeView clusterNodeView;

    /**
     * REST 挂载或服务的参数。
     *
     * @param url   成员：挂载地址（不含 catalog 路径）；主节点：监听主机
     * @param port  主节点：监听端口；成员不用
     * @param token 空串表示不用 token；不得记日志
     */
    public record ClusterRest(String url, int port, String token) {
        @Override
        public String toString() {
            return "ClusterRest[url=" + url + ", port=" + port + "]";
        }
    }
    /** 正在因失去租约而关闭：跳过检查点等一切可能写 catalog 的收尾动作。 */
    private volatile boolean clusterDemoting;
    /**
     * 集群模式下组播通告由 {@code ClusterNode} 负责（节点在 StandBy 与主节点期间一直通告），
     * 实例自己不再通告：否则每次换主都会先发 BYE 再发 HELLO，dbproxy 在两者之间找不到这个节点。
     */
    private boolean clusterAdvertisedByNode;
    /** 集群模式下挂载期间临时开启了自动提交，见 attachDatabase。 */
    private boolean clusterAttachAutoCommit;

    // 记录服务器启动的时间，用作日志显示
    public LocalDateTime bootTime = null;

    // 服务器配置参数
    public final ServerConfiguration serverConfiguration;

    // 服务器对应的PG协议转发器
    private PostgresServer protocolServer;

    // 实例对应的日志句柄
    public Logger logger;

    // 实例的名称
    public String instanceName;

    /**
     * 系统库的 catalog 名。系统库存放服务端自己的元数据（SQL_HISTORY、API_HISTORY、definitions），
     * 与业务实例库分开，见 {@link #attachSystemDatabase}。
     *
     * <p>{@code SYS} 早已是保留的实例名（{@link #attachDatabase} 的校验），不会与实例库重名。</p>
     */
    public static final String SYSTEM_CATALOG = "sys";

    /**
     * 系统库里放元数据的 schema 的全限定写法：{@code "sys".main}。
     *
     * <p>必须全限定：连接池里的连接默认 catalog 是 {@code memory}，不限定就会落到 memory 目录。</p>
     */
    public String systemSchema()
    {
        return "\"" + SYSTEM_CATALOG + "\".main";
    }

    /** 系统库是否已经挂载；等待密钥时 {@link #attachDatabase} 会被调用两次，系统库只挂一次。 */
    private volatile boolean systemDatabaseAttached = false;

    /** 系统库文件还不存在，推迟到第一次写入时才创建并挂载，见 {@link #ensureSystemDatabase()}。 */
    private boolean systemDatabaseDeferred = false;

    /** 推迟挂载期间保留的实例库密钥（系统库用同一把），挂载后清空。 */
    private String systemDatabaseEncryptKey;

    private final Object systemDatabaseLock = new Object();

    /** DuckDB 内存主 catalog 的名字，也是 fake catalog 的唯一归属地。 */
    private static final String MEMORY_CATALOG = ServerConfiguration.MEMORY_DATABASE;

    /**
     * 承载 fake catalog（{@code duck_catalog}）的 catalog 名，也是 SQL 改写与会话
     * {@code search_path} 使用的限定前缀。
     *
     * <p><b>为什么必须有唯一来源</b>：客户端 SQL 里的 {@code pg_catalog.X} 会被
     * {@link SQLReplacer} 改写成 {@code <本字段>.duck_catalog.X}，而会话的
     * {@code search_path}（见 {@code StartupRequest}）也要指向同一个位置。
     * 两处必须逐字一致，否则改写出的表名解析不到。</p>
     *
     * <p><b>为什么恒为 {@code memory}</b>：{@link SlackerCatalog#createFakeCatalog}
     * 的第一条语句就是 {@code use memory}，之后才建 {@code duck_catalog}；而它在
     * {@link #attachDatabase} 里是在 {@code ATTACH} <b>之前</b>被调用的。因此无论
     * {@code data_dir} 是 {@code :memory:} 还是磁盘目录、无论实例库叫什么名字，
     * fake catalog 都只存在于内存主 catalog（DuckDB 默认的 {@code memory}）里。</p>
     *
     * <p><b>踩过的坑（不要重犯）</b>：这里曾经按配置推导成"文件模式 + 指定 data → 用实例库名"。
     * 但磁盘模式（{@code data_dir=<目录>} + {@code data=<库名>}，也就是真实部署形态）下
     * DuckDB 里根本没有 {@code <库名>.duck_catalog} 这个 schema，于是：
     * <ul>
     *   <li>会话下发 {@code SET search_path = '<库名>.duck_catalog,...'}——DuckDB 对 search_path 中
     *       不存在的 catalog+schema 是<b>直接报错</b>而非忽略：
     *       {@code Catalog Error: SET search_path: No catalog + schema named "xxx.duck_catalog" found.}
     *       于是每个新建连接都在握手期失败，服务端等于拒收全部客户端；</li>
     *   <li>{@code pg_catalog.X} 被改写成指向不存在的 {@code <库名>.duck_catalog.X}，
     *       客户端元数据查询同样失败
     *       （{@code Catalog Error: Table with name "duck_catalog.pg_type" does not exist}）。</li>
     * </ul>
     * 两条都由 {@code memory} 前缀解决（实测 {@code SET search_path='memory.duck_catalog,<库名>'}
     * 可正常解析、{@code pg_catalog.pg_type} 改写后也能查到）。</p>
     *
     * <p>如果将来真要把 fake catalog 建到实例库里，必须<b>同一次改动</b>先改
     * {@link SlackerCatalog#createFakeCatalog}（去掉 {@code use memory}，或改到 ATTACH 之后再建），
     * 再改 {@link #refreshCatalogName()}——两处必须一起改，否则又会分叉。</p>
     */
    public String catalogName = MEMORY_CATALOG;

    /**
     * 重算 {@link #catalogName}。
     *
     * <p>当前实现恒取 {@code memory}，原因见字段说明。保留这个方法的目的是让
     * "fake catalog 在哪个 catalog" 只有一个决定点：{@link #attachDatabase} 收尾会调用它，
     * 测试与嵌入场景也可以显式调用它把改写前缀对齐到实际位置。</p>
     */
    public void refreshCatalogName() {
        this.catalogName = MEMORY_CATALOG;
    }

    // DuckDB的数据库连接池
    public DBDataSourcePool dbDataSourcePool = null;

    // Admission gate for data-service API queries (0 = unlimited).
    private final QueryConcurrencyGate apiQueryGate;
    // Admission gate for SQL REPL statements (0 = unlimited); independent of the API gate.
    private final QueryConcurrencyGate replQueryGate;

    // SQL/API 历史记录队列的容量
    public static final int HISTORY_QUEUE_CAPACITY = 10 * 1000;

    /**
     * 对外声明的 PostgreSQL 兼容版本号。
     *
     * <p><b>只能有这一个来源。</b>同一个版本号会从两个地方报给客户端，两者必须一致：</p>
     * <ul>
     *   <li>{@code ParameterStatus.server_version}（握手期下发）—— libpq 的 {@code PQserverVersion}、
     *       pgjdbc 的 {@code getServerVersion} 都用它做整数化的特性判定；</li>
     *   <li>{@code select pg_catalog.version()}（由 {@code SQLReplacer} 改写后返回）——
     *       SQLAlchemy 用 {@code ^(?:PostgreSQL|EnterpriseDB) (\d+)\.?(\d+)?} 解析它，
     *       并据此决定反射 SQL 的形态（例如是否使用 {@code pg_index.indnullsnotdistinct}）。</li>
     * </ul>
     *
     * <p>写成 {@code 15.0} 而不是 {@code 15}：libpq 解析 {@code server_version} 时要求至少
     * "主版本.次版本" 两段，PG 自身也下发 {@code 15.4} 这种形式。</p>
     */
    public static final String PG_COMPAT_VERSION = "15.0";

    // SQL历史记录并不会直接操作，而是会放到队列中，由其他线程来完成处理
    public BoundedQueue<SQLHistoryRecord>  sqlHistoryList
            = new BoundedQueue<>(HISTORY_QUEUE_CAPACITY);

    // 资源文件，记录各种消息，以及日后可能的翻译信息
    public final ResourceBundle resourceBundle;

    // 实例的状态
    // volatile：启动/停止线程写，监控、管理口与调用方轮询它（while (!"RUNNING".equals(...))）
    public volatile String instanceState = "IDLE";

    /**
     * Quack 服务实际生效的认证令牌。
     *
     * <p>未配置 {@code quack_token} 时由 DuckDB 随机生成，启动时从
     * {@code quack_serve} 的返回结果中取得；Quack 未启用时为 {@code null}。
     * 这里保存的是"实际生效"的值，status 命令直接回显它。</p>
     */
    public String quackAuthToken = null;

    // 标记数据库是否正在等待输入密钥
    public boolean instanceSuspendForSecretKey = false;

    // DuckDB对应的后端长数据库连接
    public Connection backendSysConnection;

    // DuckDB对应的后端数据库连接参数
    private final Properties backendConnectProperties = new Properties();

    // SqlHistoryId 当前SQL历史的主键ID
    public final AtomicLong backendSqlHistoryId = new AtomicLong(1);

    // 系统活动的会话数，指保持在DB侧正在执行语句的会话数
    public final  AtomicInteger  activeSessions = new AtomicInteger(0);

    // 磁盘检查相关字段
    private volatile long lastDiskCheckTime = 0;
    private volatile boolean diskSpaceValid = true; // true表示空间足够
    private static final long DISK_CHECK_INTERVAL = 120000; // 2分钟，单位毫秒

    // 监听器（Netty）启动的最长等待时间。正常情况下 1 秒内就绪；60 秒是给
    // "起不来但也没立刻报错"的情况兜底，保证 start() 最终一定会返回而不是永久挂住。
    private static final long LISTENER_STARTUP_TIMEOUT_MILLIS = 60 * 1000;

    // 管理端口服务
    public DBInstanceX dbInstanceX = null;

    // 标记数据库是否为第一次打开
    private boolean databaseFirstOpened = false;

    // 插件管理器
    private PluginManager dbPluginManager = null;

    // 从资源文件中获取消息，为未来的多语言做准备
    private String getMessage(String code, Object... contents) {
        StringBuilder content;
        String pattern;
        try {
            pattern = this.resourceBundle.getString(code);
            content = new StringBuilder(MessageFormat.format(pattern, contents));
        } catch (MissingResourceException me)
        {
            content = new StringBuilder("MSG-" + code + ":");
            for (Object object : contents) {
                if (object != null) {
                    content.append(object).append("|");
                }
                else {
                    content.append("null|");
                }
            }
        }
        return content.toString();
    }

    // 会话号不再是"每进程从 100000 递增"：它会作为 PG 的 BackendKeyData.pid 发给客户端，
    // 而 dbproxy 用 pid 索引取消路由。多个同 data 的 dbserver 若都从同一个基数递增，
    // 同一别名下的两台后端会同时出现 100001、100002……，取消报文必然被送到错误的后端。
    // 改成随机正数后，跨进程/跨主机的会话号碰撞概率降到可忽略（见 newSession）。
    // 记录连接会话列表
    public final ConcurrentHashMap<Integer, DBSession> dbSessions = new ConcurrentHashMap<>();

    // PID进程锁信息
    private RandomAccessFile pidRandomAccessFile;
    private FileLock pidFileLockHandler;

    // 监控线程
    class DBInstanceMonitorThread extends Thread
    {
        @Override
        public void run()
        {
            // 设置线程名称
            setName("Session-Mon");

            // 每10秒钟检测一下当前负载状况
            while (!isInterrupted())
            {
                // 检查服务器是否过载
                if (getRegisteredConnectionsCount() > serverConfiguration.getMax_Workers()) {
                    logger.warn(
                            "[SERVER] The system is overloaded. " +
                                    "The current number of connection requests is {} " +
                                    "and the current maximum worker setting of the system is {}.",
                            getRegisteredConnectionsCount(), serverConfiguration.getMax_Workers());
                }

                // 检查磁盘空间剩余情况
                checkDiskSpace();

                // 每10秒钟循环一次
                try {
                    Sleeper.sleep(10 * 1000);
                }
                catch (InterruptedException interruptedException)
                {
                    this.interrupt();
                }
            }
        }
    }
    private DBInstanceMonitorThread dbInstanceMonitorThread = null;

    /**
     * 组播通告器。{@code advertise_address} 为空时始终为 {@code null}——
     * "不配置就是不启用"：不建 socket、不起线程、不产生任何周期性动作。
     */
    private MulticastAdvertiser advertiser = null;

    /** SQL 审计落库线程（写进实例库的 sysaux.SQL_HISTORY，见 {@link AuditHistoryWriter}）。 */
    private AuditHistoryWriter<SQLHistoryRecord> dbInstanceSQLHistoryThread = null;

    /**
     * 解析并启动组播通告。
     *
     * <p>这条路径替代了原来"周期性向 remote_listener 发 TCP REGISTER"的做法。区别在于：
     * 不再需要预先知道代理的地址、不再维护一条注册连接；并且进程被强杀时，代理侧能靠租约超时
     * 自动摘除条目，而不是留下一个永远指向死进程的目标。</p>
     *
     * <p>{@code advertise_address} 为空时<b>什么都不做</b>：不解析网卡、不建 socket、不起线程。</p>
     *
     * @throws ServerException 取值指向不存在的网卡、本机没有可用网卡、或 socket 建不起来
     */
    private void startAdvertise() throws ServerException
    {
        if (clusterAdvertisedByNode) {
            logger.info("[SERVER][DISCOVERY  ] Service discovery is handled by the cluster node.");
            return;
        }
        if (!serverConfiguration.isAdvertiseEnabled()) {
            logger.info("[SERVER][DISCOVERY  ] Service discovery is disabled (advertise_address is not set).");
            return;
        }

        MulticastAddress multicastAddress = serverConfiguration.getAdvertiseAddress();
        try {
            // 选本机地址的优先级：advertise_nic 显式指定 > bind 是具体地址 > 自动选一块可用网卡
            NetworkAddressUtil.Candidate candidate = NetworkAddressUtil.resolveForAdvertise(
                    serverConfiguration.getAdvertiseNic(), serverConfiguration.getBindHost());
            // 记下实际生效的地址，供 status 查询与排障使用
            serverConfiguration.setAdvertiseHost(candidate.getAddress().getHostAddress());

            MulticastAdvertiser.Options options = new MulticastAdvertiser.Options(
                    multicastAddress,
                    candidate.getNic(),
                    candidate.getAddress(),
                    instanceName,
                    serverConfiguration.getPort(),
                    serverConfiguration.getPortX())
                    // 别名沿用库名，与旧 REGISTER 的 "AS <data>" 完全一致：客户端连接串不用改
                    .version(readVersion());

            advertiser = new MulticastAdvertiser(logger, options);
            advertiser.start();
        }
        catch (IllegalArgumentException | IOException e) {
            throw new ServerException("SLACKERDB-00021", Utils.getMessage("SLACKERDB-00021",
                    serverConfiguration.getAdvertiseNic().isEmpty()
                            ? "auto" : serverConfiguration.getAdvertiseNic(),
                    e.getMessage()));
        }
    }

    /**
     * 停止组播通告。
     *
     * <p>{@link MulticastAdvertiser#close()} 会先停周期线程、再连发两条 BYE，最后关 socket。
     * 代理收到 BYE 会立即摘除条目，不必等租约超时——否则停机窗口内客户端还会被路由到一个
     * 已经关闭的地址上。</p>
     */
    private void stopAdvertise()
    {
        if (advertiser != null) {
            advertiser.close();
            advertiser = null;
        }
    }

    /** 读取版本号，仅用于通告报文里的排障字段；读不到时是 {@code unknown}，不影响功能。 */
    private static String readVersion()
    {
        return BuildInfo.version();
    }

    // 终止会话
    // 默认回滚所有会话
    // 幂等：会话不存在时静默返回（取消连接、重复断开等场景下会被调用到）
    public void abortSession(int sessionId) throws SQLException {
        // 销毁会话保持的数据库信息
        DBSession dbSession = dbSessions.get(sessionId);
        if (dbSession != null) {
            // 首先移除会话信息
            dbSessions.remove(sessionId);
            // 放弃会话
            dbSession.abortSession();
        }
    }

    // 关闭会话
    // closeSession默认提交所有未提交内容
    // 幂等：会话不存在时静默返回
    public void closeSession(int sessionId) throws SQLException {
        // 销毁会话保持的数据库信息
        DBSession dbSession = dbSessions.get(sessionId);
        if (dbSession != null) {
            // 移除会话信息
            dbSessions.remove(sessionId);
            // 关闭会话
            dbSession.closeSession();
        }
    }

    /**
     * 把用户输入的会话号文本解析成当前存在的会话。
     *
     * <p>对外展示统一是十六进制短写（见 {@link SessionId}），所以这里<b>先按十六进制</b>解析；
     * 纯数字输入如果按十六进制找不到会话，再回退按十进制解析——这样既支持复制日志里的
     * {@code 1a2b3c4d}，也不至于让习惯十进制的人直接失败。显式 {@code 0x} 前缀只按十六进制。</p>
     *
     * @return 会话号；格式不对或会话不存在时返回 {@code null}
     */
    public Integer resolveSessionId(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String value = text.trim();
        boolean explicitHex = value.startsWith("0x") || value.startsWith("0X");

        Integer hex = SessionId.parseHex(value);
        if (hex != null && dbSessions.containsKey(hex)) {
            return hex;
        }
        if (!explicitHex) {
            Integer decimal = SessionId.parseDecimal(value);
            if (decimal != null && dbSessions.containsKey(decimal)) {
                return decimal;
            }
        }
        return null;
    }

    /**
     * 终止指定会话（供管理端 KILL SESSION 使用），可从任意线程调用。
     *
     * <p>这里刻意<b>不</b>直接调用目标会话的 {@code abortSession()}——那会从当前线程去改另一个会话的
     * 连接、语句以及 {@code parsedStatements}，与目标会话自己的线程竞争；而且它既不会把会话从
     * {@code dbSessions} 中摘除，也不会断开客户端，会留下一个"僵尸会话"：它的物理连接已被归还
     * 连接池，但会话仍在册，后续查询会用到已被别的会话占用的连接。</p>
     *
     * <p>正确做法分两步：先取消它正在执行的语句（打断阻塞中的查询），再关闭它的连接。
     * 关闭会在目标会话自己的线程上触发 {@code channelInactive -> abortSession()}，
     * 由那条线程完成"摘除注册 + 回滚 + 释放连接"。</p>
     *
     * @return {@code true} 表示会话存在且已发出终止请求
     */
    public boolean killSession(int sessionId) {
        DBSession dbSession = dbSessions.get(sessionId);
        if (dbSession == null) {
            return false;
        }
        dbSession.cancelRunningStatements();
        dbSession.closeChannel();
        return true;
    }

    // 执行指定的脚本
    private void executeScript(String scriptFileName) throws IOException, SQLException {
        logger.info("[SERVER][STARTUP    ] Executing script {} ...", scriptFileName);

        // 从文件中读取所有内容到字符串
        String sqlFileContents = new String(Files.readAllBytes(Path.of(scriptFileName)));

        // 按分号分隔语句
        Statement stmt = backendSysConnection.createStatement();
        List<String> sqlItems = SQLReplacer.splitSQLWithSemicolon(sqlFileContents);
        for (String sqlItem : sqlItems) {
            String sql = SqlCommentStripper.stripComments(sqlItem);
            if (!sql.trim().isEmpty()) {
                try {
                    logger.debug("[SERVER][STARTUP    ]   Executing sql: {} ;", sql);
                    stmt.execute(sql);
                } catch (SQLException e) {
                    logger.error("  SQL Error: {}", sql, e);
                    throw e;
                }
            }
        }
        stmt.close();
    }

    // 挂载数据库， 如果数据库的密钥为空，则不对数据库进行加密
    public void attachDatabase(String databaseEncryptKey)
    {
        // DuckLake 模式的必填项校验必须发生在任何 ATTACH 之前：data_dir=:ducklake:
        // 但缺少 ducklake_meta 时，程序不能悄悄退回内存模式继续启动。
        validateDucklakeConfiguration(serverConfiguration);

        // 如果数据库开启了加密，但是没有设置环境变量，则不要进行Attach
        // 如果指定了Data，则需要Attach到指定的数据库上
        Statement stmt = null;
        ResultSet rs = null;
        String httpfsError = null;
        try {
            // 虚构一些PG的数据字典，以满足后续各种工具对数据字典的查找
            SlackerCatalog.createFakeCatalog(this, backendSysConnection);

            // 校验数据库参数
            // 注意：SQLReplacer 的改写规则是按 catalogName 生成的静态规则表，而 catalogName
            // 由 refreshCatalogName() 决定；规则表因此统一放到本方法的 finally 里加载一次，
            // 保证无论走哪条分支（data 为空 / 等密钥挂起 / 正常挂载）规则都与最终前缀一致。
            // 这里故意读原始 getData()：空值表示"不 ATTACH 任何实例库"，与 getInstanceName()
            // 回落到 memory 是两件事，不要合并。
            String instanceName = this.serverConfiguration.getData();
            if (instanceName.isEmpty())
            {
                // 没有数据库名，则不需要Attach操作，直接跳过；系统库仍然需要（放在内存里）
                attachSystemDatabase(null);
                return;
            }
            if (!Character.isLetter(instanceName.charAt(0)))
            {
                // 数据库名首字母必须为字母
                throw new ServerException("Instance name [" + instanceName + "] must start with a letter!");
            }
            for (int i = 0; i < instanceName.length(); i++) {
                char c = instanceName.charAt(i);
                if (!Character.isLetterOrDigit(c) && c != '_' && c != '-') {
                    // 数据库名必须是数字或者字母包括，也包括_和-
                    throw new ServerException("Instance name [" + instanceName + "] can't not include special character!");
                }
            }
            if (List.of("MEMORY","SYS").contains(instanceName.toUpperCase()))
            {
                // 数据库名必须是数字或者字母包括，也包括_和-
                throw new ServerException("Instance name [" + instanceName + "] is not valid. It is reserved keyword!");
            }

            // 处理数据库密钥
            if (serverConfiguration.getDataEncrypt())
            {
                if (databaseEncryptKey == null && System.getenv("SLACKERDB_" + instanceName.toUpperCase() + "_KEY") != null)
                {
                    databaseEncryptKey = System.getenv("SLACKERDB_" + instanceName.toUpperCase() + "_KEY");
                }
                if (databaseEncryptKey == null && System.getProperty("SLACKERDB_" + instanceName.toUpperCase() + "_KEY") != null)
                {
                    databaseEncryptKey = System.getProperty("SLACKERDB_" + instanceName.toUpperCase() + "_KEY");
                }
                if (databaseEncryptKey == null)
                {
                    // 如果数据库被加密，且未在环境变量中提供密钥信息，则不再继续操作
                    logger.info("[SERVER][STARTUP    ] Instance suspend and waiting for encrypt key ...");
                    this.instanceSuspendForSecretKey = true;
                    return;
                }
            }

            String attachString;
            String dataFilePath;
            boolean ducklakeMode = serverConfiguration.isDucklakeEnabled();
            if (ducklakeMode) {
                // DuckLake 不使用本地 .db 文件：元数据库由 ducklake_meta 描述，
                // 数据文件位置由 ducklake_path 描述（为空时由 DuckLake 使用默认位置）。
                boolean ducklakeReadOnly = serverConfiguration.getAccess_mode().equals("READ_ONLY");
                MoraineLakeOptions moraineOptions = clusterRestMember != null
                        ? MoraineLakeOptions.NONE : moraineLakeOptions(serverConfiguration, ducklakeReadOnly);
                for (String warning : moraineOptions.warnings()) {
                    logger.warn("[SERVER][STARTUP    ] {}", warning);
                }
                if (!moraineOptions.options().isEmpty()) {
                    // 维护选项是 SQL 字面量，不含凭据，可以记录
                    logger.info("[SERVER][STARTUP    ] moraine attach options: {}", moraineOptions.options());
                }
                if (clusterRestMember != null) {
                    // 成员实例：维护只在主节点执行，数据路径取自服务端
                    attachString = buildRestAttachSql(clusterRestMember, instanceName);
                    dataFilePath = "ducklake:rest:" + clusterRestMember.url() + "/" + instanceName;
                } else {
                    attachString = buildDucklakeAttachSql(
                            serverConfiguration.getDucklakeMeta(),
                            S3DataPath.dataPathOf(serverConfiguration.getDucklakePath()),
                            instanceName,
                            ducklakeReadOnly,
                            userLakeOptions(serverConfiguration, moraineOptions.options()));
                    dataFilePath = "ducklake:" + redactDucklakeMeta(serverConfiguration.getDucklakeMeta());
                }
                databaseFirstOpened = true;
            } else if (serverConfiguration.getData_Dir().trim().equalsIgnoreCase(":memory:")) {
                attachString = "ATTACH ':memory:' AS \"" + instanceName + "\"";
                dataFilePath = ":memory:";
                databaseFirstOpened = true;
            } else {
                File dataFile = new File(serverConfiguration.getData_Dir(), instanceName + ".db");
                if (!dataFile.canRead() && serverConfiguration.getAccess_mode().equalsIgnoreCase("READ_ONLY")) {
                    throw new ServerException("Data [" + dataFile.getAbsolutePath() + "] can't be read!!");
                }
                if (!dataFile.exists() && !new File(serverConfiguration.getData_Dir()).canWrite()) {
                    throw new ServerException("Data [" + dataFile.getAbsolutePath() + "] can't be create!!");
                }
                if (dataFile.exists() && !dataFile.canWrite() && serverConfiguration.getAccess_mode().equalsIgnoreCase("READ_WRITE")) {
                    throw new ServerException("Data [" + dataFile.getAbsolutePath() + "] can't be write!!");
                }
                if (!dataFile.exists()) {
                    // 文件的第一次被使用
                    databaseFirstOpened = true;
                }
                dataFilePath = dataFile.getAbsolutePath();
                attachString = "ATTACH '" + dataFile.getAbsolutePath() + "' AS \"" + instanceName + "\"";
            }
            // ATTACH 的选项必须全部写在同一个括号列表里。DuckDB 只解析一段选项，
            // "ATTACH ... (COMPRESS) (ENCRYPTION_KEY '...')" 这种分两段拼接会报
            // Parser Error: syntax error at or near "("，因此这里先收集再统一拼接。
            String attachOptions = "";
            if (!ducklakeMode) {
                List<String> attachOptionItems = new ArrayList<>();
                if (serverConfiguration.getData_Dir().trim().equalsIgnoreCase(":memory:")) {
                    // 内存库同样支持压缩
                    attachOptionItems.add("COMPRESS");
                }
                if (serverConfiguration.getAccess_mode().equals("READ_ONLY")) {
                    attachOptionItems.add("READ_ONLY");
                }
                if (serverConfiguration.getDataEncrypt())
                {
                    attachOptionItems.add("ENCRYPTION_KEY '" + escapeSqlLiteral(databaseEncryptKey) + "'");
                }
                if (!attachOptionItems.isEmpty())
                {
                    attachOptions = "(" + String.join(", ", attachOptionItems) + ")";
                }
            }

            stmt = backendSysConnection.createStatement();
            if (serverConfiguration.getDataEncrypt())
            {
                // DuckDB 自带的加密模块只能读；写加密库必须先加载 httpfs
                try {
                    stmt.execute("load httpfs");
                    backendSysConnection.commit();
                }
                catch (SQLException httpfsException) {
                    // 只读挂载不需要 httpfs，因此这里不中断；挂载失败时再把原因带进报错
                    httpfsError = httpfsException.getMessage();
                    logger.warn("[SERVER] Load httpfs extension failed. Encrypted databases can only be opened read-only without it. {}", httpfsError);
                    try
                    {
                        this.backendSysConnection.rollback();
                    }
                    catch (SQLException ignored2) {}
                }
                finally {
                    try {
                        if (!stmt.isClosed())
                        {
                            stmt.close();
                        }
                    }
                    catch (SQLException ignored) {}
                }
            }
            if (ducklakeMode && clusterPreAttachSql.isEmpty() && Moraine.isMoraine(serverConfiguration.getDucklakeMeta())) {
                // 不进集群的 moraine 节点（access_mode=READ_ONLY，直接只读挂载）：同样先加载 moraine。
                // moraine 自带 DuckLake；不先加载它，DuckDB 会自动加载官方的 ducklake 扩展，再加载 moraine 时冲突
                clusterPreAttachSql = org.slackerdb.dbmoraine.cluster.ClusterConfig.readerPreAttachSql(
                        serverConfiguration.getPluginProperties(org.slackerdb.dbmoraine.cluster.ClusterConfig.PREFIX),
                        org.slackerdb.dbserver.cluster.MoraineCluster.moraineExtension(serverConfiguration.getExtension_dir()),
                        serverConfiguration.getDucklakePath(), System.getenv());
            }
            if (ducklakeMode && !clusterPreAttachSql.isEmpty()) {
                // 集群模式：S3 secret 必须在 ATTACH 之前提交。DuckLake 在自己的内部连接上挂载元数据
                // catalog，看不到本连接尚未提交的 secret；moraine 拿不到凭据就退回 AWS 默认凭据链，
                // 鉴权失败后 SlateDB 无限重试，ATTACH 永不返回。因此挂载实例库与系统库期间临时改为
                // 自动提交，挂载后恢复。见 docs/CLUSTER-POC-DESIGN.md「M2 结果」问题 1。
                backendSysConnection.commit();
                backendSysConnection.setAutoCommit(true);
                clusterAttachAutoCommit = true;
                // 加载 moraine / httpfs 并创建 S3 secret。语句含凭据，不记录。
                try (Statement preAttach = backendSysConnection.createStatement()) {
                    for (String sql : clusterPreAttachSql) {
                        preAttach.execute(sql);
                    }
                }
            }
            stmt = backendSysConnection.createStatement();
            stmt.execute(attachString + " " + attachOptions);
            stmt.close();
            stmt = null;
            // 走到这里说明实例库 ATTACH 成功。
            //
            // 注意：fake catalog（duck_catalog）**不在**这个实例库里 ——
            // createFakeCatalog 的第一条语句是 "use memory"，且它在本方法开头（ATTACH 之前）
            // 就被调用了，所以 duck_catalog 恒在内存主 catalog。不要再根据"实例库已挂载"
            // 去改 catalogName / 改写前缀，否则磁盘模式下所有连接都会在 SET search_path 阶段失败
            // （详见 catalogName 字段说明）。
            if (ducklakeMode && clusterRestMember != null) {
                logger.info("[SERVER][STARTUP    ] Instance mounted at '{}'.", dataFilePath);
            }
            else if (ducklakeMode) {
                logger.info("[SERVER][STARTUP    ] Instance mounted at DuckLake '{}' with data path '{}'.",
                        "ducklake:" + redactDucklakeMeta(serverConfiguration.getDucklakeMeta()),
                        serverConfiguration.getDucklakePath().isEmpty()
                                ? "(default)" : S3DataPath.dataPathOf(serverConfiguration.getDucklakePath()));
            }
            else if (serverConfiguration.getData_Dir().trim().equalsIgnoreCase(":memory:")) {
                if (this.serverConfiguration.getDataEncrypt())
                {
                    logger.info("[SERVER][STARTUP    ] Instance mounted with encrypted feature at ':memory:{}' successful.", instanceName);
                }
                else {
                    logger.info("[SERVER][STARTUP    ] Instance mounted at ':memory:{}'.", instanceName);
                }
            }
            else
            {
                if (this.serverConfiguration.getDataEncrypt())
                {
                    logger.info("[SERVER][STARTUP    ] Instance mounted with encrypted feature at '{}' successful.", dataFilePath);
                }
                else {
                    logger.info("[SERVER][STARTUP    ] Instance mounted at '{}'.", dataFilePath);
                }
            }

            // 实例库挂载成功后再挂系统库：加密实例的系统库使用同一把密钥。
            attachSystemDatabase(databaseEncryptKey);
            if (ducklakeMode && clusterRestServe != null) {
                startClusterRestServe(instanceName);
            }
            restoreClusterAttachAutoCommit();

            // 数据库已经被打开
            this.instanceSuspendForSecretKey = false;

            if (!serverConfiguration.getAccess_mode().equals("READ_ONLY")) {
                // 执行初始化脚本，如果有必要的话
                // 只有内存数据库或者文件数据库第一次启动的时候需要执行
                List<String> initScriptFiles = new ArrayList<>();
                if (databaseFirstOpened && !serverConfiguration.getInit_script().trim().isEmpty()) {
                    if (new File(serverConfiguration.getInit_script()).isFile()) {
                        initScriptFiles.add(new File(serverConfiguration.getInit_script()).getAbsolutePath());
                    } else if (new File(serverConfiguration.getInit_script()).isDirectory()) {
                        File[] files = new File(serverConfiguration.getInit_script()).listFiles();
                        if (files != null) {
                            for (File file : files) {
                                if (file.isFile() && file.getName().endsWith(".sql")) {
                                    initScriptFiles.add(file.getAbsolutePath());
                                }
                            }
                        }
                    } else {
                        logger.warn("[SERVER][STARTUP    ] Init script(s) [{}] does not exist!", serverConfiguration.getInit_script());
                    }
                }
                // 脚本按照名称来排序
                Collections.sort(initScriptFiles);
                for (String initScriptFile : initScriptFiles) {
                    executeScript(initScriptFile);
                }
                // 尝试提交，语句中可能不包含需要提交的部分，所以忽略Commit的错误
                try
                {
                    this.backendSysConnection.commit();
                }
                catch (SQLException ignored) {}
                logger.debug("[SERVER][STARTUP    ] Init {} script(s) execute completed.", initScriptFiles.size());

                // 执行系统启动脚本，如果有必要的话
                // 每次启动都要执行的部分
                List<String> startupScriptFiles = new ArrayList<>();
                if (!serverConfiguration.getStartup_script().trim().isEmpty()) {
                    if (new File(serverConfiguration.getStartup_script()).isFile()) {
                        startupScriptFiles.add(new File(serverConfiguration.getStartup_script()).getAbsolutePath());
                    } else if (new File(serverConfiguration.getStartup_script()).isDirectory()) {
                        File[] files = new File(serverConfiguration.getStartup_script()).listFiles();
                        if (files != null) {
                            for (File file : files) {
                                if (file.isFile() && file.getName().endsWith(".sql")) {
                                    startupScriptFiles.add(file.getAbsolutePath());
                                }
                            }
                        }
                    } else {
                        logger.warn("[SERVER][STARTUP    ] Startup script(s) [{}] does not exist!", serverConfiguration.getStartup_script());
                    }
                }
                // 脚本按照名称来排序
                Collections.sort(startupScriptFiles);
                for (String startupScriptFile : startupScriptFiles) {
                    executeScript(startupScriptFile);
                }
                logger.debug("[SERVER][STARTUP    ] Startup {} script(s) execute completed.", startupScriptFiles.size());

                // 检查模板文件是否存在（模板用于复制本地 DuckDB 库，不适用于 DuckLake）
                if (databaseFirstOpened && !ducklakeMode && !serverConfiguration.getTemplate().trim().isEmpty()) {
                    String templateFileName = serverConfiguration.getTemplate().trim();
                    File templateFile = new File(templateFileName);
                    if (!templateFile.exists() || !templateFile.canRead()) {
                        throw new ServerException("Template file [" + templateFile.getAbsolutePath() + "] does not exist or no permission!");
                    }
                    logger.info("[SERVER][STARTUP    ] Copy template database [{}] in ...", templateFile.getAbsolutePath());
                    stmt = backendSysConnection.createStatement();
                    stmt.execute("ATTACH '" + templateFile.getAbsolutePath() + "' AS _imp_db (READ_ONLY)");
                    rs = stmt.executeQuery("SELECT current_catalog()");
                    rs.next();
                    stmt.execute("COPY FROM DATABASE _imp_db TO " + rs.getString(1));
                    stmt.execute("DETACH DATABASE _imp_db");
                    stmt.close();
                    stmt = null;
                    logger.info("[SERVER][STARTUP    ] Copy template database completed.");
                }
            }
        }
        catch (SQLException | IOException exception)
        {
            throw new ServerException("Init backend connection error. Attach failed."
                    + (httpfsError == null ? "" : " Writing an encrypted database requires the DuckDB httpfs extension, "
                    + "which could not be loaded: " + httpfsError), exception);
        } finally {
            if (rs != null) {
                try {
                    rs.close();
                } catch (SQLException ignored) {}
            }
            if (stmt != null) {
                try {
                    stmt.close();
                } catch (SQLException ignored) {}
            }
            // 无论走了哪条分支（data 为空直接返回 / 加密模式第一段等密钥挂起 / 正常挂载 /
            // 挂载失败抛出），都在这里把 catalog 名与改写规则对齐：改写规则是按 catalogName
            // 生成的静态规则表，加载早了就会得到错误前缀（历史缺陷见 catalogName 字段说明）。
            //
            // 加密模式启动分两段：第一段（等密钥）会从这里返回，客户端随后发
            // ALTER DATABASE ... SET ENCRYPT KEY 会再次进入本方法；两次都走这里，
            // 因此无需再去记忆"实例库到底挂上了没有"。
            try {
                restoreClusterAttachAutoCommit();
            } catch (SQLException e) {
                logger.warn("[SERVER][STARTUP    ] Restoring autocommit after attach failed.", e);
            }
            refreshCatalogName();
            SQLReplacer.load(this);
        }
    }

    /** 见 attachDatabase 中集群模式的说明。 */
    private void restoreClusterAttachAutoCommit() throws SQLException {
        if (clusterAttachAutoCommit) {
            clusterAttachAutoCommit = false;
            backendSysConnection.setAutoCommit(false);
        }
    }

    /**
     * 挂载系统库（catalog {@value #SYSTEM_CATALOG}），用于存放服务端自己的元数据。
     *
     * <p>系统库与业务实例库分开，解决三个问题：元数据不再写进业务库；业务库只读时元数据照样可写；
     * DuckLake 模式下元数据是一个独立的 lake，不与业务表混在一起。存放位置见
     * {@link #buildSystemAttachSql}。</p>
     *
     * <p>懒加载：系统库是本地文件且文件还不存在时，这里只做登记，等到真的要写入时才由
     * {@link #ensureSystemDatabase()} 创建。文件已存在则立即挂载，历史数据启动后就能查询。
     * 内存库、网络元数据服务和 moraine（含集群，主节点要对外提供该 catalog）总是立即挂载。</p>
     *
     * @param encryptKey 实例库的加密密钥；本地文件模式且开启加密时，系统库用同一把密钥
     */
    void attachSystemDatabase(String encryptKey) throws SQLException {
        synchronized (systemDatabaseLock) {
            if (systemDatabaseAttached) {
                return;
            }
            File file = clusterRestMember != null || clusterRestServe != null
                    ? null : systemLocalFile(serverConfiguration);
            if (file != null && !file.exists()) {
                systemDatabaseEncryptKey = encryptKey;
                systemDatabaseDeferred = true;
                return;
            }
            mountSystemDatabase(backendSysConnection, encryptKey);
        }
    }

    /** 系统库是否已经挂载。没有挂载说明还没有写过任何元数据，读取方应当按"空"处理。 */
    public boolean isSystemDatabaseAttached() {
        return systemDatabaseAttached;
    }

    /**
     * 写系统库之前调用：系统库被推迟挂载时，在这里创建并挂载；已经挂载则什么都不做。
     *
     * @throws SQLException 挂载失败，或实例库本身还没有挂载（加密实例在等待密钥）
     */
    public void ensureSystemDatabase() throws SQLException {
        if (systemDatabaseAttached) {
            return;
        }
        synchronized (systemDatabaseLock) {
            if (systemDatabaseAttached) {
                return;
            }
            if (!systemDatabaseDeferred) {
                throw new SQLException("System database is not available: the instance database is not mounted yet.");
            }
            // 用独立的自动提交连接：调用方可能在任意线程，不能动 backendSysConnection 上的事务
            try (Connection connection = ((DuckDBConnection) backendSysConnection).duplicate()) {
                connection.setAutoCommit(true);
                mountSystemDatabase(connection, systemDatabaseEncryptKey);
            }
            systemDatabaseDeferred = false;
            systemDatabaseEncryptKey = null;
        }
    }

    private void mountSystemDatabase(Connection connection, String encryptKey) throws SQLException {
        String attachSql = clusterRestMember != null && serverConfiguration.isDucklakeEnabled()
                ? buildRestAttachSql(clusterRestMember, SYSTEM_CATALOG)
                : buildSystemAttachSql(serverConfiguration, encryptKey);
        if (attachSql.startsWith("ATTACH ':memory:'") && !isMemoryInstance(serverConfiguration)) {
            logger.warn("[SERVER][STARTUP    ] Data directory [{}] is not writable. "
                    + "System database falls back to memory; history and definitions will not survive a restart.",
                    serverConfiguration.getData_Dir());
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute(attachSql);
        }
        systemDatabaseAttached = true;
        logger.info("[SERVER][STARTUP    ] System database mounted as '{}' ({}).",
                SYSTEM_CATALOG, clusterRestMember != null && serverConfiguration.isDucklakeEnabled()
                        ? "ducklake:rest:" + clusterRestMember.url() + "/" + SYSTEM_CATALOG
                        : describeSystemDatabase(serverConfiguration));
    }

    /** 集群成员实例挂载一个 catalog 的 SQL：{@code <url>/<catalog>}，catalog 名即服务端的前缀。 */
    static String buildRestAttachSql(ClusterRest rest, String catalog) {
        String sql = "ATTACH 'ducklake:rest:" + escapeSqlLiteral(rest.url() + "/" + catalog) + "' AS \""
                + catalog.replace("\"", "\"\"") + "\"";
        if (!rest.token().isEmpty()) {
            sql += " (META_TOKEN '" + escapeSqlLiteral(rest.token()) + "')";
        }
        return sql;
    }

    /**
     * 集群主节点：以 DuckLake REST 服务提供实例库与系统库，前缀即 catalog 名。
     * 两个 catalog 共用一个端口：同一进程在同一端口上再 serve 一个 catalog，会加到同一个服务里。
     */
    /** 挂载完成、监听 PG 端口之前执行一次，见 {@link #setBeforeListen(Runnable)}。 */
    private volatile Runnable beforeListen;

    /**
     * 集群节点用：挂载完成、即将监听 PG 端口之前执行 {@code hook}（关闭占着同一端口的 StandBy 监听），
     * 让端口不可用的时间只剩绑定端口本身。只执行一次。
     */
    public void setBeforeListen(Runnable hook) {
        this.beforeListen = hook;
    }

    /** 集群主节点所服务的实例库名，供 {@link #restartClusterRestServe()} 使用。 */
    private volatile String clusterRestInstanceName;

    /**
     * 重新启动本主节点的 REST 服务：先停掉（可能已经停了），再按原参数启动。
     *
     * @return 成功返回 true；不是 REST 主节点或启动失败返回 false
     */
    public synchronized boolean restartClusterRestServe() {
        String instanceName = clusterRestInstanceName;
        if (clusterRestServe == null || instanceName == null || backendSysConnection == null) {
            return false;
        }
        try (Statement statement = backendSysConnection.createStatement()) {
            if (clusterRestListen != null) {
                try {
                    statement.execute("SELECT * FROM ducklake_rest_stop('" + escapeSqlLiteral(clusterRestListen) + "')");
                } catch (SQLException ignored) {
                    // 服务已经不在：继续启动
                }
            }
            startClusterRestServe(instanceName);
            return true;
        } catch (SQLException e) {
            logger.warn("[CLUSTER] Restarting the REST service failed: {}", e.getMessage());
            return false;
        }
    }

    private void startClusterRestServe(String instanceName) throws SQLException {
        clusterRestInstanceName = instanceName;
        String options = ", host := '" + escapeSqlLiteral(clusterRestServe.url()) + "', port := " + clusterRestServe.port()
                + (clusterRestServe.token().isEmpty() ? "" : ", token := '" + escapeSqlLiteral(clusterRestServe.token()) + "'");
        String listen = null;
        try (Statement statement = backendSysConnection.createStatement()) {
            for (String catalog : List.of(instanceName, SYSTEM_CATALOG)) {
                try (ResultSet rs = statement.executeQuery("SELECT listen_uri FROM ducklake_rest_serve('"
                        + escapeSqlLiteral(catalog) + "'" + options + ")")) {
                    if (rs.next()) {
                        String uri = rs.getString(1);
                        logger.info("[SERVER][STARTUP    ] Catalog '{}' served over REST at {}.", catalog, uri);
                        int path = uri.indexOf('/', uri.indexOf("://") + 3);
                        listen = path > 0 ? uri.substring(0, path) : uri;
                    }
                }
            }
        }
        clusterRestListen = listen;
    }

    private static boolean isMemoryInstance(ServerConfiguration configuration) {
        return configuration.getData() == null || configuration.getData().isBlank()
                || configuration.getData_Dir().trim().equalsIgnoreCase(":memory:");
    }

    /** 本地文件模式下系统库的文件：与实例库同目录，{@code <实例名>.sysaux.db}。 */
    static File systemDatabaseFile(ServerConfiguration configuration) {
        return new File(configuration.getData_Dir(), configuration.getData() + ".sysaux.db");
    }

    /**
     * 系统库对应的本地文件（DuckLake 为本地元数据文件），据此判断系统库是否已经创建过。
     * 内存库、网络元数据服务、moraine 以及带前缀的元数据地址（如 {@code sqlite:}）返回 null。
     */
    static File systemLocalFile(ServerConfiguration configuration) {
        if (isMemoryInstance(configuration)) {
            return null;
        }
        if (!configuration.isDucklakeEnabled()) {
            return systemDatabaseFile(configuration);
        }
        String meta = systemDucklakeMeta(configuration.getDucklakeMeta());
        // 至少两个字符的前缀才算协议，单个字母是 Windows 盘符
        return meta.matches("(?s)[A-Za-z][A-Za-z0-9+.-]+:.*") ? null : new File(meta);
    }

    /**
     * 生成挂载系统库的 SQL。系统库总是以读写方式挂载，与实例库的 {@code access_mode} 无关。
     *
     * <ul>
     *   <li>没有 {@code data}，或 {@code data_dir=:memory:}：内存库，随实例消失；</li>
     *   <li>DuckLake：独立的 lake，见 {@link #systemDucklakeMeta} 与 {@link #systemDucklakePath}；</li>
     *   <li>本地文件：{@code <data_dir>/<实例名>.sysaux.db}；目录不可写且文件不存在时退回内存库。</li>
     * </ul>
     */
    static String buildSystemAttachSql(ServerConfiguration configuration, String encryptKey) {
        String alias = "\"" + SYSTEM_CATALOG + "\"";
        if (isMemoryInstance(configuration)) {
            return "ATTACH ':memory:' AS " + alias;
        }
        if (configuration.isDucklakeEnabled()) {
            DucklakeMetaSpec meta = parseDucklakeMeta(configuration.getDucklakeMeta());
            List<String> extraOptions = new ArrayList<>();
            if (supportsMetaQuery(meta.path())) {
                // 网络元数据服务：同一个元数据库里用单独的 schema 存放系统 lake。
                extraOptions.add("METADATA_SCHEMA '" + systemMetadataSchema(configuration) + "'");
            }
            // 系统湖（审计历史等）同样持续产生快照，与业务湖用同一组 moraine 选项
            extraOptions.addAll(moraineLakeOptions(configuration, false).options());
            return buildDucklakeAttachSql(systemDucklakeMeta(configuration.getDucklakeMeta()),
                    systemDucklakePath(S3DataPath.dataPathOf(configuration.getDucklakePath())),
                    SYSTEM_CATALOG, false, extraOptions);
        }
        File file = systemDatabaseFile(configuration);
        if (!file.exists() && !new File(configuration.getData_Dir()).canWrite()) {
            return "ATTACH ':memory:' AS " + alias;
        }
        String sql = "ATTACH '" + escapeSqlLiteral(file.getAbsolutePath()) + "' AS " + alias;
        if (configuration.getDataEncrypt() && encryptKey != null) {
            sql += " (ENCRYPTION_KEY '" + escapeSqlLiteral(encryptKey) + "')";
        }
        return sql;
    }

    /** {@code lake.moraine.*} 参数对应的挂载选项；查重时对照 {@code ducklake_meta} 查询串里的选项。 */
    static MoraineLakeOptions moraineLakeOptions(ServerConfiguration configuration, boolean readOnly) {
        return MoraineLakeOptions.from(configuration.getPluginProperties(MoraineLakeOptions.PREFIX),
                configuration.getDucklakeMeta(),
                parseDucklakeMeta(configuration.getDucklakeMeta()).options().keySet(), readOnly);
    }

    /** 网络元数据服务下，系统 lake 使用的元数据 schema（没有设置 ducklake_metadata_schema 时）。 */
    static final String SYSTEM_DUCKLAKE_METADATA_SCHEMA = ServerConfiguration.SYSTEM_METADATA_SCHEMA_PREFIX;

    /**
     * 系统 lake 的元数据 schema：设置了 {@code ducklake_metadata_schema=X} 时为 {@code slackerdb_sys_X}，
     * 这样共用一个元数据服务的多个库，系统 lake 也各自独立；否则为 {@code slackerdb_sys}（与之前相同）。
     */
    static String systemMetadataSchema(ServerConfiguration configuration) {
        String schema = configuration.getDucklakeMetadataSchema();
        return schema == null || schema.isEmpty()
                ? SYSTEM_DUCKLAKE_METADATA_SCHEMA : SYSTEM_DUCKLAKE_METADATA_SCHEMA + "_" + schema;
    }

    /** 业务 lake 的挂载选项：{@code ducklake_metadata_schema} 对应的 METADATA_SCHEMA，加上 moraine 维护选项。 */
    static List<String> userLakeOptions(ServerConfiguration configuration, List<String> moraineOptions) {
        List<String> options = new ArrayList<>();
        String schema = configuration.getDucklakeMetadataSchema();
        if (schema != null && !schema.isEmpty()) {
            options.add("METADATA_SCHEMA '" + schema + "'");
        }
        options.addAll(moraineOptions);
        return options;
    }

    /**
     * 系统 lake 的元数据地址。
     *
     * <p>网络元数据服务（quack/postgres/mysql）沿用同一个地址，靠 {@code METADATA_SCHEMA} 隔开。
     * 本地元数据文件不行：同一进程不能把一个元数据文件挂两次（DuckDB 报 Unique file handle conflict），
     * 所以用同目录下的另一个文件，在扩展名前加 {@code _sys}：{@code meta.ducklake} → {@code meta_sys.ducklake}。</p>
     */
    static String systemDucklakeMeta(String ducklakeMeta) {
        String meta = stripDucklakePrefix(ducklakeMeta);
        if (supportsMetaQuery(meta)) {
            return meta;
        }
        String query = "";
        if (Moraine.isMoraine(meta) && meta.indexOf('?') >= 0) {
            // moraine 的查询串（如 rest_port）不属于路径
            query = meta.substring(meta.indexOf('?'));
            meta = meta.substring(0, meta.indexOf('?'));
        }
        // 本地路径里的 '?' 是文件名的一部分（与 parseDucklakeMeta 的口径一致），不截断
        String path = meta;
        int nameStart = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1;
        int dot = path.lastIndexOf('.');
        if (dot <= nameStart) {
            return path + "_sys" + query;
        }
        return path.substring(0, dot) + "_sys" + path.substring(dot) + query;
    }

    /** 系统 lake 的数据目录：业务 lake 数据目录下的 {@code _sys/}；业务 lake 未指定时交给 DuckLake 默认。 */
    static String systemDucklakePath(String ducklakePath) {
        if (ducklakePath == null || ducklakePath.isEmpty()) {
            return "";
        }
        String separator = ducklakePath.endsWith("/") || ducklakePath.endsWith("\\") ? "" : "/";
        return ducklakePath + separator + "_sys/";
    }

    /** 日志用的系统库位置描述，不含元数据服务的凭据。 */
    private static String describeSystemDatabase(ServerConfiguration configuration) {
        if (isMemoryInstance(configuration)) {
            return ":memory:";
        }
        if (configuration.isDucklakeEnabled()) {
            return "ducklake:" + redactDucklakeMeta(systemDucklakeMeta(configuration.getDucklakeMeta()));
        }
        return systemDatabaseFile(configuration).getAbsolutePath();
    }

    /**
     * Quack 监听地址的解析结果。
     *
     * @param address    监听地址（{@code host:port}，不含 query）
     * @param disableSsl 是否以明文 HTTP 提供服务
     */
    record QuackListenSpec(String address, boolean disableSsl) {
    }

    /**
     * 解析 {@code quack_addr}，允许带 {@code ?disable_ssl=true} 这类监听选项。
     *
     * <p>选项放在监听地址上而不是 {@code quack_token} 上：token 是密钥，可能包含
     * {@code ?}/{@code &}，不能当作连接串解析。</p>
     */
    static QuackListenSpec parseQuackListen(String quackAddr) {
        if (quackAddr == null || quackAddr.isBlank()) {
            throw new ServerException("quack_addr must not be empty!");
        }
        String raw = quackAddr.trim();
        int queryStart = raw.indexOf('?');
        if (queryStart < 0) {
            return new QuackListenSpec(raw, false);
        }
        String address = raw.substring(0, queryStart).trim();
        if (address.isEmpty()) {
            throw new ServerException("quack_addr listen address must not be empty!");
        }
        boolean disableSsl = false;
        for (String part : raw.substring(queryStart + 1).split("&", -1)) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String rawKey = eq < 0 ? part : part.substring(0, eq);
            String rawValue = eq < 0 ? "" : part.substring(eq + 1);
            String key;
            String value;
            try {
                key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8)
                        .trim().toLowerCase(Locale.ROOT);
                value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8).trim();
            } catch (IllegalArgumentException e) {
                throw new ServerException("Invalid quack_addr option: " + part);
            }
            if (!"disable_ssl".equals(key)) {
                throw new ServerException("Unsupported quack_addr option: " + key);
            }
            if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                throw new ServerException("quack_addr option 'disable_ssl' must be true or false!");
            }
            disableSsl = Boolean.parseBoolean(value);
        }
        return new QuackListenSpec(address, disableSsl);
    }

    /**
     * 拼装启动 Quack 服务的 SQL。
     *
     * <p>只有显式配置了 token 才拼接 {@code token := '...'}；未配置时省略该参数，
     * 由 DuckDB 随机生成（见 {@code quack_serve} 的文档）。SQL 字符串中的单引号
     * 统一成对转义，避免 token/地址里的引号破坏语句结构。</p>
     *
     * <p>{@code quack_addr} 可带 {@code ?disable_ssl=true}；该选项会作为
     * {@code disable_ssl := true} 传给 {@code quack_serve}。</p>
     *
     * @param quackAddr Quack 监听地址，格式为 {@code IP:PORT[?disable_ssl=true]}
     * @param quackToken 认证令牌；空串或 {@code null} 表示随机生成
     * @return 可直接执行的 {@code CALL quack_serve(...)} 语句
     */
    static String buildQuackServeSql(String quackAddr, String quackToken) {
        QuackListenSpec listen = parseQuackListen(quackAddr);
        StringBuilder sql = new StringBuilder("CALL quack_serve('quack:");
        sql.append(listen.address().replace("'", "''"));
        sql.append("'");
        if (quackToken != null && !quackToken.isEmpty()) {
            sql.append(", token := '").append(quackToken.replace("'", "''")).append("'");
        }
        if (listen.disableSsl()) {
            sql.append(", disable_ssl := true");
        }
        sql.append(", allow_other_hostname => true);");
        return sql.toString();
    }

    /**
     * 校验 DuckLake 模式的配置。
     *
     * <p>{@code data_dir=:ducklake:} 时，元数据链接必填、实例库名必填
     * （{@code ATTACH ... AS <data>} 需要它）；数据路径可以为空。数据加密语义与
     * DuckLake 的存储加密不同，这里直接拒绝而不是静默忽略。</p>
     *
     * <p>元数据通过 Quack 提供时必须带 {@code ?token=...}：Quack 客户端没有 token
     * 就连不上元数据服务，等到 ATTACH 才报错会让启动失败原因很难定位。这里前置检查。</p>
     *
     * @param configuration 服务器配置
     * @throws ServerException 配置不满足 DuckLake 模式要求
     */
    static void validateDucklakeConfiguration(ServerConfiguration configuration) {
        if (!configuration.isDucklakeEnabled()) {
            return;
        }
        if (configuration.getDucklakeMeta() == null || configuration.getDucklakeMeta().isEmpty()) {
            throw new ServerException(
                    "ducklake_meta must be specified when data_dir is '" + ServerConfiguration.DUCKLAKE_DATA_DIR + "'!");
        }
        if (configuration.getData() == null || configuration.getData().isBlank()) {
            throw new ServerException(
                    "data must be specified when data_dir is '" + ServerConfiguration.DUCKLAKE_DATA_DIR + "'!");
        }
        DucklakeMetaSpec meta = parseDucklakeMeta(configuration.getDucklakeMeta());
        String metadataSchema = configuration.getDucklakeMetadataSchema();
        if (metadataSchema != null && !metadataSchema.isEmpty() && !supportsMetaQuery(meta.path())) {
            // 本地元数据文件本来就每个库一个；moraine 不是按 schema 组织的
            throw new ServerException("ducklake_metadata_schema is only supported with a network metadata service"
                    + " (postgres:, quack:, mysql:), not with " + redactDucklakeMeta(configuration.getDucklakeMeta()));
        }
        // lake.moraine.* 写错时在挂载前报错
        moraineLakeOptions(configuration, false);
        if (isQuackMetadataPath(meta.path())
                && !meta.options().containsKey("token")
                && !meta.options().containsKey("secret")) {
            throw new ServerException(
                    "ducklake_meta must include '?token=...' when it uses a Quack server!");
        }
        if (isSelfQuackMetadata(configuration.getDucklakeMeta(), configuration.getQuackAddr())) {
            throw new ServerException(
                    "ducklake_meta points to this server's own Quack endpoint ("
                            + parseQuackListen(configuration.getQuackAddr()).address() + "). "
                            + "DuckLake metadata must be served by a separate process or host; "
                            + "for a single node use a local metadata file instead "
                            + "(e.g. ducklake_meta=/path/to/metadata.ducklake).");
        }
        if (configuration.getDataEncrypt()) {
            throw new ServerException(
                    "data_encrypt is not supported when data_dir is '" + ServerConfiguration.DUCKLAKE_DATA_DIR + "'!");
        }
    }

    /**
     * {@code ducklake_meta} 的解析结果。
     *
     * @param path    元数据地址（不含 {@code ?} 查询串）
     * @param options 元数据 catalog 的选项，会转换成 {@code META_*} ATTACH 选项
     */
    record DucklakeMetaSpec(String path, Map<String, String> options) {
    }

    /** 只对网络元数据后端解析查询串；本地文件路径里的 {@code ?} 保持原样。 */
    private static boolean supportsMetaQuery(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        return p.startsWith("quack:") || p.startsWith("postgres:")
                || p.startsWith("postgresql:") || p.startsWith("mysql:");
    }

    /**
     * 解析 {@code ducklake_meta}：
     * {@code quack:localhost:4054?token=123456&disable_ssl=true}。moraine 也可以带查询串，其中
     * {@code rest_port} 是集群 REST 服务的端口，不转成 {@code META_*}。
     *
     * <p>{@code ?} 后面的参数统一转换成 {@code META_*}，因此接 PostgreSQL 时
     * 可以直接写 {@code ?user=...&password=...}，不需要再增加新的配置项。</p>
     */
    static DucklakeMetaSpec parseDucklakeMeta(String ducklakeMeta) {
        String meta = stripDucklakePrefix(ducklakeMeta);
        int queryStart = meta.indexOf('?');
        boolean moraine = queryStart >= 0 && Moraine.isMoraine(meta.substring(0, queryStart));
        if (queryStart < 0 || !(moraine || supportsMetaQuery(meta.substring(0, queryStart)))) {
            return new DucklakeMetaSpec(meta, Map.of());
        }
        String path = meta.substring(0, queryStart);
        if (path.isBlank()) {
            throw new ServerException("ducklake_meta path must not be empty!");
        }
        Map<String, String> options = new LinkedHashMap<>();
        for (String part : meta.substring(queryStart + 1).split("&", -1)) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String rawKey = eq < 0 ? part : part.substring(0, eq);
            String rawValue = eq < 0 ? "" : part.substring(eq + 1);
            String key;
            String value;
            try {
                key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8)
                        .trim().toLowerCase(Locale.ROOT);
                value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new ServerException("Invalid ducklake_meta option: " + part);
            }
            if (key.startsWith("meta_")) {
                key = key.substring("meta_".length());
            }
            if (!key.matches("[a-z][a-z0-9_]*")) {
                throw new ServerException("Invalid ducklake_meta option name: " + rawKey);
            }
            if (moraine && key.equals(Moraine.REST_PORT_OPTION)) {
                // 集群 REST 服务的端口，由 ClusterConfig 读取，不传给 moraine
                continue;
            }
            options.put(key, value);
        }
        return new DucklakeMetaSpec(path, options);
    }

    /**
     * 去掉用户可能已经写在 {@code ducklake_meta} 里的 {@code ducklake:} 前缀。
     *
     * <p>配置里既可以写完整的 DuckLake 路径（{@code ducklake:quack:host:port}），
     * 也可以只写元数据路径（{@code quack:host:port}）。拼 SQL 时统一只加一次
     * {@code ducklake:}，避免出现 {@code ducklake:ducklake:...} 这种嵌套元数据。</p>
     */
    static String stripDucklakePrefix(String ducklakeMeta) {
        if (ducklakeMeta == null) {
            return "";
        }
        String trimmed = ducklakeMeta.trim();
        if (trimmed.regionMatches(true, 0, "ducklake:", 0, "ducklake:".length())) {
            return trimmed.substring("ducklake:".length());
        }
        return trimmed;
    }

    /** metadata 是否由 Quack 服务提供（{@code quack:host:port}）。 */
    static boolean isQuackMetadataPath(String ducklakeMeta) {
        return ducklakeMeta.regionMatches(true, 0, "quack:", 0, "quack:".length());
    }

    /**
     * 判断 {@code ducklake_meta} 是否指向本进程刚刚启动的 Quack 端点。
     *
     * <p>同一个 DuckDB 实例在 ATTACH 中等待自己启动的 Quack 返回元数据，轻则协议
     * 不匹配（服务端按非 localhost 默认 HTTPS，客户端按 localhost 用 HTTP），重则
     * 在 catalog 锁上自锁。这种配置不可能正常工作，应在启动前明确拒绝。</p>
     *
     * @param ducklakeMeta 元数据链接
     * @param quackAddr    本机 Quack 监听地址（{@code host:port}），未启用时为 null
     * @return 是否指向自己
     */
    static boolean isSelfQuackMetadata(String ducklakeMeta, String quackAddr) {
        DucklakeMetaSpec spec = parseDucklakeMeta(ducklakeMeta);
        if (!isQuackMetadataPath(spec.path()) || quackAddr == null || quackAddr.isBlank()) {
            return false;
        }
        URI metadata = parseQuackUri(spec.path());
        URI local = parseQuackUri(parseQuackListen(quackAddr).address());
        if (metadata == null || local == null) {
            return false;
        }
        int metadataPort = metadata.getPort() > 0 ? metadata.getPort() : 9494;
        int localPort = local.getPort() > 0 ? local.getPort() : 9494;
        if (metadataPort != localPort) {
            return false;
        }
        String host = metadata.getHost();
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        return host.equals("localhost") || host.equals("127.0.0.1")
                || host.equals("::1") || host.equals("0.0.0.0") || host.equals("[::1]");
    }

    /** 把 {@code quack:host:port} / {@code quack://host:port} / {@code host:port} 解析为 URI。 */
    private static URI parseQuackUri(String value) {
        String rest = stripDucklakePrefix(value);
        if (rest.regionMatches(true, 0, "quack:", 0, "quack:".length())) {
            rest = rest.substring("quack:".length());
        }
        if (rest.startsWith("//")) {
            rest = rest.substring(2);
        }
        try {
            return URI.create("quack://" + rest);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** SQL 单引号字面量转义：把 {@code '} 写成 {@code ''}。 */
    private static String escapeSqlLiteral(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    /** 需要按 BOOLEAN 字面量下发的 META 选项。 */
    private static final Set<String> BOOLEAN_META_OPTIONS = Set.of("disable_ssl");
    /** 需要按整数下发的 META 选项。 */
    private static final Set<String> INTEGER_META_OPTIONS = Set.of("heartbeat_timeout");

    /** 把 query 里的一个键值转换成 DuckLake 的 {@code META_*} ATTACH 选项。 */
    private static String metaOptionSql(String key, String value) {
        String name = "META_" + key.toUpperCase(Locale.ROOT);
        if (BOOLEAN_META_OPTIONS.contains(key)) {
            if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                throw new ServerException("ducklake_meta option '" + key + "' must be true or false!");
            }
            return name + " " + value.toLowerCase(Locale.ROOT);
        }
        if (INTEGER_META_OPTIONS.contains(key)) {
            if (!value.matches("\\d+")) {
                throw new ServerException("ducklake_meta option '" + key + "' must be an integer!");
            }
            return name + " " + value;
        }
        return name + " '" + escapeSqlLiteral(value) + "'";
    }

    /**
     * 日志里隐藏 DuckLake 元数据链接中的密码和 token。
     *
     * <p>支持两种形态：{@code user/password@host...} 和
     * {@code ...?token=...&password=...}。</p>
     */
    static String redactDucklakeMeta(String ducklakeMeta) {
        if (ducklakeMeta == null || ducklakeMeta.isEmpty()) {
            return "";
        }
        // 调用方统一在前面补 "ducklake:"，这里先去掉用户可能已经写上的前缀。
        String meta = stripDucklakePrefix(ducklakeMeta);
        int queryStart = meta.indexOf('?');
        String path = queryStart < 0 ? meta : meta.substring(0, queryStart);
        String query = queryStart < 0 ? null : meta.substring(queryStart + 1);

        int at = path.indexOf('@');
        if (at > 0) {
            int slash = path.lastIndexOf('/', at);
            if (slash >= 0) {
                path = path.substring(0, slash) + "/***" + path.substring(at);
            }
        }
        if (query == null) {
            return path;
        }
        query = query.replaceAll("(?i)(token|password|secret)=([^&]*)", "$1=***");
        return path + "?" + query;
    }

    /**
     * 拼装挂载 DuckLake 的 SQL。
     *
     * <p>形如 {@code ATTACH 'ducklake:<meta>' AS "<data>" (DATA_PATH '<path>',
     * META_TOKEN '<token>')}；{@code ducklake_path} 为空时省略 {@code DATA_PATH}，
     * query 参数为空时省略 {@code META_*}，只读模式追加 {@code READ_ONLY}。</p>
     *
     * <p>{@code ducklake_meta} 允许带 {@code ducklake:} 前缀，拼装前会统一去掉
     * 再补一次，避免生成 {@code ducklake:ducklake:...}。</p>
     *
     * @param ducklakeMeta 元数据链接，可带 {@code ?key=value&...} 选项
     * @param ducklakePath 数据路径，可为空
     * @param instanceName 挂载后的 catalog 名（即配置中的 {@code data}）
     * @param readOnly     是否以只读方式挂载
     * @return 可直接执行的 {@code ATTACH} 语句
     */
    static String buildDucklakeAttachSql(String ducklakeMeta, String ducklakePath,
                                         String instanceName, boolean readOnly) {
        return buildDucklakeAttachSql(ducklakeMeta, ducklakePath, instanceName, readOnly, List.of());
    }

    /**
     * @param extraOptions 追加的 DuckLake 选项（原样拼接，例如 {@code METADATA_SCHEMA '...'}）
     */
    static String buildDucklakeAttachSql(String ducklakeMeta, String ducklakePath,
                                         String instanceName, boolean readOnly, List<String> extraOptions) {
        DucklakeMetaSpec meta = parseDucklakeMeta(ducklakeMeta);
        StringBuilder sql = new StringBuilder("ATTACH 'ducklake:");
        sql.append(escapeSqlLiteral(meta.path()));
        sql.append("' AS \"")
                .append(instanceName == null ? "" : instanceName.replace("\"", "\"\""))
                .append("\"");
        List<String> options = new ArrayList<>();
        if (ducklakePath != null && !ducklakePath.isEmpty()) {
            options.add("DATA_PATH '" + escapeSqlLiteral(ducklakePath) + "'");
        }
        for (Map.Entry<String, String> entry : meta.options().entrySet()) {
            // DuckLake 会把 META_ 前缀的参数透传给元数据 catalog；quack/PostgreSQL
            // 的客户端选项因此可以统一写在 ducklake_meta 的 query 里。
            options.add(metaOptionSql(entry.getKey(), entry.getValue()));
        }
        options.addAll(extraOptions);
        if (readOnly) {
            options.add("READ_ONLY");
        }
        if (!options.isEmpty()) {
            sql.append(" (").append(String.join(", ", options)).append(")");
        }
        return sql.toString();
    }

    /**
     * 构造函数，根据服务器配置创建数据库实例。
     *
     * @param pServerConfiguration 服务器配置对象，包含数据库连接参数、监听端口等配置信息
     * @throws ServerException 如果实例名包含非法字符或配置无效
     */
    public DBInstance(ServerConfiguration pServerConfiguration) throws ServerException
    {
        // 加载数据库的配置信息
        serverConfiguration = pServerConfiguration;

        // Admission gate for data-service API queries (0 = unlimited).
        this.apiQueryGate = new QueryConcurrencyGate(serverConfiguration.getMax_api_concurrent_queries());
        this.replQueryGate = new QueryConcurrencyGate(serverConfiguration.getMax_repl_concurrent_queries());

        // 设置消息语言集
        resourceBundle = ResourceBundle.getBundle("message", serverConfiguration.getLocale());

        // 检查是否包含路径分隔符
        // 实例名统一取自 getInstanceName()：没有 --data 时是 memory，不要在这里用 getData() 拿到空串
        // （空的实例名会一路带到内部建表 SQL 里，拼出非法的 ".sysaux"）。
        String instanceName = serverConfiguration.getInstanceName();
        if (instanceName.contains("/") || instanceName.contains("\\")) {
            throw new ServerException("Invalid character. Invalid instance name [" + instanceName + "]");
        }
        // 检查是否包含不合法字符
        if (Pattern.compile("[\\\\/:*?\"<>|]").matcher(instanceName).find()) {
            throw new ServerException("Invalid character. Invalid instance name [" + instanceName + "]");
        }
        // 检查文件名长度（假设文件系统限制为255字符）
        if (instanceName.length() > 255) {
            throw new ServerException("Instance name is too long(>255). Invalid instance name [" + instanceName + "]");
        }
        this.instanceName = instanceName;
    }

    /** Admission gate for data-service API queries; disabled when the limit is 0. */
    public QueryConcurrencyGate getApiQueryGate() {
        return apiQueryGate;
    }

    /** Admission gate for SQL REPL statements; disabled when the limit is 0. */
    public QueryConcurrencyGate getReplQueryGate() {
        return replQueryGate;
    }

    public synchronized void start(org.slf4j.Logger appLogger) throws ServerException {
        String instanceName = serverConfiguration.getInstanceName();

        // 使用外部的日志，而不是自己创建日志
        this.logger = (ch.qos.logback.classic.Logger) appLogger;
        if (this.logger.getLevel() == null)
        {
            this.logger.setLevel(Level.INFO);
        }

        // 禁用OSHI的日志信息
        ch.qos.logback.classic.Logger oshiLogger;
        oshiLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("oshi.software.os.windows.WindowsOperatingSystem");
        oshiLogger.setLevel(ch.qos.logback.classic.Level.OFF);
        oshiLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("oshi.util.platform.windows.PerfCounterQuery");
        oshiLogger.setLevel(ch.qos.logback.classic.Level.OFF);

        // 关闭pf4j的日志, 如果不是在trace下
        Logger pf4jLogger = (Logger) LoggerFactory.getLogger("org.pf4j");
        if (!this.logger.getLevel().equals(Level.TRACE)) {
            pf4jLogger.setLevel(Level.OFF);
        }

        // 只有在停止的状态下才能启动
        if (!this.instanceState.equalsIgnoreCase("IDLE"))
        {
            throw new ServerException("SLACKERDB-00006", getMessage("SLACKERDB-00006"));
        }

        // 服务器开始启动
        this.instanceState = "STARTING";
        this.bootTime = LocalDateTime.now();

        // DuckLake 模式先校验必填参数，避免把 ":ducklake:" 当成普通目录去检查
        validateDucklakeConfiguration(serverConfiguration);

        // 检查文件目录的可用性（DuckLake 模式下 data_dir 是标志值，不是真实目录）
        if (!serverConfiguration.getData_Dir().trim().equalsIgnoreCase(":memory:")
                && !serverConfiguration.isDucklakeEnabled()) {
            if (!new File(serverConfiguration.getData_Dir()).isDirectory()) {
                throw new ServerException("Data directory [" + serverConfiguration.getData_Dir() + "] does not exist!");
            }

            // 检查文件系统剩余空间，如果少于128MB则拒绝启动
            long requiredFreeSpace = 128L * 1024 * 1024; // 128MB
            long freeSpace = OSUtil.getFreeDiskSpace(serverConfiguration.getData_Dir());
            if (freeSpace < requiredFreeSpace) {
                String freeSpaceMB = freeSpace >= 0 ? String.format("%.2f", freeSpace / (1024.0 * 1024.0)) : "unknown";
                throw new ServerException(
                        "Insufficient disk space on data directory [" + serverConfiguration.getData_Dir() + "]. " +
                                "Required: 128MB, Available: " + freeSpaceMB + "MB"
                );
            }
        }

        // 检查PID文件
        if (!this.serverConfiguration.getPid().isEmpty())
        {
            File pidFile = new File(this.serverConfiguration.getPid());
            File pidParentFile = pidFile.getParentFile();
            // 如果PID文件目录不存在，则建立这个目录。
            // 注意：pid 也可以只是一个文件名（没有父目录），此时 getParentFile() 为 null，
            // 文件落在进程工作目录下——托管实例用的就是这种写法。
            if (pidParentFile != null && !pidParentFile.exists())
            {
                var ignored = pidParentFile.mkdirs();
            }
            // 尝试锁定文件
            try {
                pidRandomAccessFile = new RandomAccessFile(pidFile, "rw");
                if (!OSUtil.isWindows()) {
                    // Windows上锁定后，会导致其他进程无法查看PID文件
                    pidFileLockHandler = pidRandomAccessFile.getChannel().tryLock();
                    if (pidFileLockHandler == null) {
                        throw new ServerException(
                                "SLACKERDB-00013",
                                Utils.getMessage("SLACKERDB-00013", this.serverConfiguration.getPid()));
                    }
                }
                pidRandomAccessFile.setLength(0);
                pidRandomAccessFile.writeBytes(String.valueOf(ProcessHandle.current().pid()));
            } catch (IOException e) {
                throw new ServerException(
                        "SLACKERDB-00013",
                        Utils.getMessage("SLACKERDB-00013", this.serverConfiguration.getPid()));
            }
        }

        // DuckDB对应的后端数据库链接字符串
        String backendConnectString = "jdbc:duckdb:memory:db" + UUID.randomUUID().toString().replace("-", "");

        // 默认容许未签名的扩展, 该参数无法启动后设置，只能依赖链接参数传入
        backendConnectProperties.setProperty("allow_unsigned_extensions", "true");
        try {
            // 初始化数据库链接
            backendSysConnection = DriverManager.getConnection(backendConnectString, backendConnectProperties);
            backendSysConnection.setAutoCommit(false);

            // DuckDB 2.0 默认把 catalog/binder 错误也视为"事务已中止"。PL/SQL 的
            // EXCEPTION 处理器需要在捕获建表/查询错误后继续执行，这里在实例级别
            // 恢复 1.5.x 的失效策略；设置是数据库全局的，之后从连接池取出的连接
            // 与 duplicate() 出来的连接都会继承。
            DuckDbTransactionCompat.configure(backendSysConnection);

            // 设置相关参数
            Statement stmt = backendSysConnection.createStatement();
            if (!serverConfiguration.getTemp_dir().isEmpty()) {
                logger.debug("[SERVER][STARTUP    ] SET temp_directory to '{}'", serverConfiguration.getTemp_dir());
                stmt.execute("SET temp_directory to '" + serverConfiguration.getTemp_dir() + "'");
            }
            if (!serverConfiguration.getExtension_dir().isEmpty()) {
                logger.debug("[SERVER][STARTUP    ] SET extension_directory to '{}'", serverConfiguration.getExtension_dir());
                stmt.execute("SET extension_directory to '" + serverConfiguration.getExtension_dir() + "'");
            }
            if (!serverConfiguration.getMemory_limit().isEmpty()) {
                logger.debug("[SERVER][STARTUP    ] SET Memory_limit to '{}'", serverConfiguration.getMemory_limit());
                stmt.execute("SET memory_limit to '" + serverConfiguration.getMemory_limit() + "'");
            }
            if (serverConfiguration.getThreads() != 0) {
                logger.debug("[SERVER][STARTUP    ] SET threads to {}", serverConfiguration.getThreads());
                stmt.execute("SET threads to " + serverConfiguration.getThreads());
            }
            // 单条查询的最长执行时间：作为数据库级 GLOBAL 设置下发，服务定义/请求头可按查询覆盖。
            logger.debug("[SERVER][STARTUP    ] SET GLOBAL max_execution_time to {}",
                    serverConfiguration.getMax_execution_time());
            stmt.execute("SET GLOBAL max_execution_time=" + serverConfiguration.getMax_execution_time());
            // 内部执行豁免：backend 连接（初始化/启动脚本、模板导入、备份、历史、维护）永远不限时。
            // 注意 duplicate() 会继承这里的会话值，因此内部派生的连接同样豁免；
            // 面向客户端的 duplicate 连接（SQL REPL）会显式 RESET 回 global。
            stmt.execute("SET SESSION max_execution_time=0");
            // 默认用后台线程来异步清除未完成的内存分配
            stmt.execute("set allocator_background_threads to true");
            // 禁用插件的自动安装机制，减少不必要的外网访问
            stmt.execute("set autoinstall_known_extensions to false");
            // 程序关闭的时候确保进行WAL回收
            stmt.execute("PRAGMA enable_checkpoint_on_shutdown");
            // 如果启用了quack，则打开quack
            if (serverConfiguration.getQuackAddr() != null)
            {
                QuackListenSpec quackListen = parseQuackListen(serverConfiguration.getQuackAddr());
                logger.info("[SERVER] Enable quack remote server on {}{}.",
                        quackListen.address(), quackListen.disableSsl() ? " (plain HTTP)" : "");
                String quackToken = serverConfiguration.getQuackToken();
                ResultSet rs = stmt.executeQuery(
                        buildQuackServeSql(serverConfiguration.getQuackAddr(), quackToken));
                if (rs.next())
                {
                    quackAuthToken = rs.getString("auth_token");
                    if (quackToken == null || quackToken.isEmpty()) {
                        logger.info("[SERVER] Quack auth token [{}] (randomly generated).", quackAuthToken);
                    } else {
                        logger.info("[SERVER] Quack auth token [{}] (configured).", quackAuthToken);
                    }
                }
                rs.close();
            }
            stmt.close();
        }
        catch (SQLException sqlException)
        {
            throw new ServerException("Init backend connection error. ", sqlException);
        }
        logger.info("[SERVER][STARTUP    ] Instance started successful.");

        // 打开数据库
        this.attachDatabase(null);

        try {
            // 初始化数据库连接池
            DBDataSourcePoolConfig dbDataSourcePoolConfig = new DBDataSourcePoolConfig();
            dbDataSourcePoolConfig.setMinimumIdle(serverConfiguration.getConnection_pool_minimum_idle());
            dbDataSourcePoolConfig.setMaximumIdle(serverConfiguration.getConnection_pool_maximum_idle());
            dbDataSourcePoolConfig.setMaximumLifeCycleTime(serverConfiguration.getConnection_pool_maximum_lifecycle_time());
            dbDataSourcePoolConfig.setMaximumPoolSize(serverConfiguration.getMax_connections());
            dbDataSourcePoolConfig.setJdbcURL(backendConnectString);
            dbDataSourcePoolConfig.setConnectProperties(backendConnectProperties);
            try {
                this.dbDataSourcePool = new DBDataSourcePool("DATABASE", dbDataSourcePoolConfig, logger);
            }
            catch (SQLException sqlException)
            {
                throw new ServerException("Init connection pool error [" + instanceName + "]", sqlException);
            }

            // 初始化SQLHistory：表建在系统库（见 attachSystemDatabase）里，与业务库分开；
            // 业务库只读时同样可用。详见 AuditHistoryWriter。
            if (serverConfiguration.getSqlHistory().equalsIgnoreCase("ON")) {
                ensureSystemDatabase();
                long maxId = AuditHistoryWriter.prepareTable(backendSysConnection, systemSchema(),
                        AuditHistoryWriter.sqlHistoryDdl(systemSchema(), serverConfiguration.isDucklakeEnabled()),
                        "SQL_HISTORY");
                backendSysConnection.commit();
                // 表随系统库持久化：接着库里已有的最大 ID 继续编号（生产端先 incrementAndGet）
                this.backendSqlHistoryId.set(maxId);
                logger.info("[SERVER][STARTUP    ] Sql history feature enabled ({}.SQL_HISTORY).", systemSchema());

                // 开启后台异步线程，用来同步SQL历史
                if (dbInstanceSQLHistoryThread == null) {
                    dbInstanceSQLHistoryThread = AuditHistoryWriter.forSqlHistory(this, backendSysConnection);
                    dbInstanceSQLHistoryThread.start();
                }
            }
        }
        catch(SQLException e){
            throw new ServerException("Init backend connection error. ", e);
        }

        // 标记服务已经挂载成功
        this.instanceState = "MOUNTED";

        // 集群：挂载完成后、监听端口之前，由节点关闭占着同一端口的 StandBy 监听
        Runnable listenHook = beforeListen;
        beforeListen = null;
        if (listenHook != null) {
            listenHook.run();
        }

        // 启动PG的协议处理程序
        String socketPath = serverConfiguration.getSocket();
        if (serverConfiguration.getPort() != -1 || (socketPath != null && !socketPath.isEmpty())) {
            protocolServer = new PostgresServer();
            protocolServer.setLogger(logger);
            protocolServer.setBindHostAndPort(serverConfiguration.getBindHost(), serverConfiguration.getPort());
            protocolServer.setPortAuto(serverConfiguration.isPortAuto());
            protocolServer.setSocketPath(socketPath);
            protocolServer.setServerTimeout(serverConfiguration.getClient_timeout(), serverConfiguration.getClient_timeout(), serverConfiguration.getClient_timeout());
            protocolServer.setNioEventThreads(serverConfiguration.getMax_Workers());
            protocolServer.setBusinessThreads(serverConfiguration.resolveBusiness_threads());
            protocolServer.setDBInstance(this);
            protocolServer.start();
            try {
                // 等待 Netty 就绪。监听器启动失败（典型：端口被占用）或长时间无进展时
                // 直接失败 —— 不能无限等待，否则 start() 会永远挂住，调用方只看到"卡死"。
                protocolServer.waitUntilReady(LISTENER_STARTUP_TIMEOUT_MILLIS);
            } catch (Exception listenerException) {
                logger.error("[SERVER][STARTUP    ] Instance listener startup failed, rolling back startup.", listenerException);
                // 回滚已经完成的挂载：停掉监听器/后台线程/连接池，把实例置回 IDLE，
                // 否则失败的实例会留下线程与文件句柄（历史上正是这样把端口和内存一直占着）。
                try {
                    stop();
                } catch (Exception stopException) {
                    logger.warn("[SERVER][STARTUP    ] Cleanup after failed startup also failed.", stopException);
                }
                if (listenerException instanceof ServerException serverException) {
                    // 已是带明确原因（端口被占用/超时）的启动失败，直接上抛，不要套娃
                    throw serverException;
                }
                throw new ServerException("Start listener error. " + listenerException.getMessage(), listenerException);
            }
            if (serverConfiguration.getPort() != -1 && protocolServer.getPort() != serverConfiguration.getPort()) {
                // 实际绑定的端口与配置不同（自动挑的端口被占用、改用了系统分配的）：写回，之后的通告、日志和客户端都用它
                serverConfiguration.adoptPort(protocolServer.getPort());
            }
            if (serverConfiguration.getPort() != -1) {
                logger.info("[SERVER][STARTUP    ] Instance opened at {}:{} successful.",
                        serverConfiguration.getBindHost(), serverConfiguration.getPort());
            }
            if (socketPath != null && !socketPath.isEmpty()) {
                logger.info("[SERVER][STARTUP    ] Instance opened UDS at {} successful.", socketPath);
            }
        }
        else
        {
            logger.info("[SERVER][STARTUP    ] Instance opened without listener successful.");
        }

        // 启动监控线程
        if (dbInstanceMonitorThread == null)
        {
            dbInstanceMonitorThread = new DBInstanceMonitorThread();
            dbInstanceMonitorThread.start();
        }

        // 如果需要，启动管理端口
        if (serverConfiguration.getPortX() != -1) {
            // 关闭Javalin, 如果不是在trace下
            Logger javalinLogger = (Logger) LoggerFactory.getLogger("io.javalin.Javalin");
            Logger jettyLogger = (Logger) LoggerFactory.getLogger("org.eclipse.jetty");
            if (!this.logger.getLevel().equals(Level.TRACE)) {
                javalinLogger.setLevel(Level.OFF);
                jettyLogger.setLevel(Level.OFF);
            }
            // 管理口装配失败（含内置调度能力的配置错误）必须让启动失败，并且**先回滚**：
            // 此时 pgwire 监听器、连接池、后台线程都已经起来了，不回滚就会把端口/句柄/线程
            // 留在同一个 JVM 里（生产上是进程退出，测试与嵌入模式下就是泄漏）。
            try {
                this.dbInstanceX = new DBInstanceX(this);
            } catch (Exception managementException) {
                logger.error("[SERVER][STARTUP    ] Management server failed, rolling back startup.",
                        managementException);
                try {
                    stop();
                } catch (Exception stopException) {
                    logger.warn("[SERVER][STARTUP    ] Cleanup after failed management startup also failed.",
                            stopException);
                }
                if (managementException instanceof ServerException serverException) {
                    throw serverException;
                }
                throw new ServerException("Management server failed. " + managementException.getMessage(),
                        managementException);
            }
        }
        else
        {
            logger.info("[SERVER][STARTUP    ] Management server listener has been disabled.");
        }

        // 启动组播通告：未配置 advertise_address 时完全跳过（不建 socket、不起线程）。
        // 放在两个监听器之后：端口为 0 时，到这里才知道系统实际分配的端口。
        try {
            startAdvertise();
        } catch (ServerException advertiseException) {
            logger.error("[SERVER][STARTUP    ] Service discovery failed, rolling back startup.", advertiseException);
            try {
                stop();
            } catch (Exception stopException) {
                logger.warn("[SERVER][STARTUP    ] Cleanup after failed discovery startup also failed.", stopException);
            }
            throw advertiseException;
        }

        // 加载数据库插件, 但是不要启动
        DBPluginContext dbPluginContext = new DBPluginContext();
        dbPluginContext.setDbBackendConn(this.backendSysConnection);
        dbPluginContext.setLogger(this.logger);
        dbPluginContext.setPluginProperties(serverConfiguration.getPluginProperties());
        if (this.dbInstanceX != null) {
            dbPluginContext.setJavalin(this.dbInstanceX.getManagementApp());
        }
        else
        {
            dbPluginContext.setJavalin(null);
        }
        if (!serverConfiguration.getPlugins_dir().isEmpty() && Path.of(serverConfiguration.getPlugins_dir()).toFile().isDirectory())
        {
            logger.info("[SERVER][PLUGIN     ] Plugin manager starting ...");
            logger.info("[SERVER][PLUGIN     ] Will scan directory [{}] for plugin ...", Path.of(serverConfiguration.getPlugins_dir()));
            this.dbPluginManager = new DBPluginManager(Path.of(serverConfiguration.getPlugins_dir()), dbPluginContext);

            try {
                dbPluginManager.loadPlugins();
            } catch (Exception e) {
                logger.error("[SERVER][PLUGIN     ] load plugins failed: {}", e.getMessage(), e);
            }
            for (int i=0; i< dbPluginManager.getPlugins().size(); i++)
            {
                String pluginId = dbPluginManager.getPlugins().get(i).getPluginId();
                logger.info("[SERVER][PLUGIN     ] start plugin [{}] ...", pluginId);
                try {
                    dbPluginManager.startPlugin(pluginId);
                } catch (Exception e) {
                    // 插件启动失败（依赖缺失、配置错误等）由插件自己负责，
                    // 不应连带把数据库服务器本身拖垮
                    logger.error("[SERVER][PLUGIN     ] start plugin [{}] failed: {}", pluginId, e.getMessage(), e);
                    throw e;
                }
            }
            logger.info("[SERVER][PLUGIN     ] Plugin manager started.");
        }
        else
        {
            this.dbPluginManager = new DBPluginManager(dbPluginContext);
        }
        logger.info("[SERVER] Server is fully operational.");

        // 标记服务已经启动完成
        this.instanceState = "RUNNING";
    }

    /**
     * 启动数据库实例。
     */
    public synchronized void start() throws ServerException {
        // 初始化日志服务
        Logger appLogger = AppLogger.createLogger(
                serverConfiguration.getInstanceName(),
                serverConfiguration.getLog_level().levelStr,
                serverConfiguration.getLog());

        // 启动应用
        this.start(appLogger);
    }

    /**
     * 停止并卸载所有插件。
     *
     * <p>插件失败不能阻塞服务器关闭；这里只记日志并继续。卸载不删除 JAR，也不调用
     * {@code delete()}（PF4J 的 {@code unloadPlugin} 语义）。</p>
     */
    private void stopPlugins() {
        if (this.dbPluginManager == null) {
            return;
        }
        List<PluginWrapper> plugins = new ArrayList<>(this.dbPluginManager.getPlugins());
        for (PluginWrapper plugin : plugins) {
            try {
                if (plugin.getPluginState() == PluginState.STARTED) {
                    this.dbPluginManager.stopPlugin(plugin.getPluginId());
                }
            } catch (Exception e) {
                if (logger != null) {
                    logger.warn("[SERVER][PLUGIN     ] stop plugin [{}] failed: {}",
                            plugin.getPluginId(), e.getMessage(), e);
                }
            }
        }
        try {
            this.dbPluginManager.unloadPlugins();
        } catch (Exception e) {
            if (logger != null) {
                logger.warn("[SERVER][PLUGIN     ] unload plugins failed: {}", e.getMessage(), e);
            }
        } finally {
            this.dbPluginManager = null;
        }
    }

    public synchronized void stop() throws ServerException
    {
        if (this.instanceState.equalsIgnoreCase("IDLE"))
        {
            // 已经在停止中，不需要重复停止
            return;
        }

        this.instanceState = "SHUTTING DOWN";
        // 集群降级时 ClusterNode 只给 demote_timeout_ms（默认 5 秒），超时就 halt。逐步记下耗时，卡住时能看出是哪一步
        StopTimer timer = new StopTimer(clusterDemoting);

        // 先停插件：插件的 onStop 可能还要用数据库连接/管理口。
        // 卸载只释放 PF4J 的类加载器，不删除 JAR。
        stopPlugins();
        timer.step("plugins");

        // 停止管理服务
        if (this.dbInstanceX != null)
        {
            this.dbInstanceX.stop();
            this.dbInstanceX = null;
        }

        // 关闭监控线程
        if (dbInstanceMonitorThread != null) {
            interruptAndJoin(dbInstanceMonitorThread, 10, "Session-Mon");
            dbInstanceMonitorThread = null;
        }
        // 停止数据库对外网络服务
        if (protocolServer != null) {
            protocolServer.stop();
        }
        timer.step("admin service, session monitor, protocol server");

        // 关闭SQLHistory的后台进程。
        // 必须放在协议服务（以及上面的管理服务）停止**之后**：生产者都停了，队列不会再增长，
        // 消费线程才能把剩余记录写完再退出。改造前先中断消费线程，队列里尚未落库的记录随之丢失，
        // 而仍在运行的会话一旦把队列写满还会永久阻塞在 offer 上。
        stopSqlHistoryThread();
        timer.step("sql history");

        // 停止组播通告（会连发 BYE，让代理立刻摘除本实例，而不是等租约超时）
        stopAdvertise();

        timer.step("advertise");

        // 关闭数据库连接池。使用中的连接正在执行查询（COPY、INSERT ... SELECT），关闭会先中断它，
        // 但要等查询停下来；查询正在写 S3 时，要等那次请求返回
        if (this.dbDataSourcePool != null) {
            int used = this.dbDataSourcePool.getUsedConnectionPoolSize();
            this.dbDataSourcePool.shutdown();
            timer.step("connection pool (" + used + " in use)");
        }

        try {
            if (backendSysConnection != null && !backendSysConnection.isClosed() && !backendSysConnection.isReadOnly()) {
                // 退出前回滚所有事务
                try { backendSysConnection.rollback();} catch (SQLException ignored) {}
                timer.step("rollback");

                Statement stmt = backendSysConnection.createStatement();

                // 如果quack服务在运行，需要停止
                if (serverConfiguration.getQuackAddr() != null)
                {
                    QuackListenSpec quackListen = parseQuackListen(serverConfiguration.getQuackAddr());
                    stmt.execute("CALL quack_stop('quack:" + quackListen.address() + "')");
                    quackAuthToken = null;
                }
                // 集群主节点：先停 REST 服务，降级后成员不再经本节点提交
                if (clusterRestListen != null) {
                    try {
                        stmt.execute("SELECT * FROM ducklake_rest_stop('" + escapeSqlLiteral(clusterRestListen) + "')");
                    } catch (SQLException e) {
                        logger.warn("[CLUSTER] Stopping the REST service at {} failed: {}", clusterRestListen, e.getMessage());
                    }
                    clusterRestListen = null;
                    timer.step("REST service");
                }
                // 数据库强制进行检查点操作。集群降级时跳过：本节点已不是写者，
                // 检查点可能写 catalog（会被 fence），也可能在 S3 中断时挂住。
                if (!clusterDemoting) {
                    stmt.execute("FORCE CHECKPOINT");
                }
                stmt.close();
            }

            // 关闭BackendSysConnection
            if (backendSysConnection != null && !backendSysConnection.isClosed()) {
                backendSysConnection.close();
            }
            timer.step("system connection");
        }
        catch (SQLException e) {
            logger.error("Force checkpoint failed.", e);
        }

        // 删除PID文件
        if (pidRandomAccessFile != null )
        {
            try {
                if (pidFileLockHandler != null) {
                    pidFileLockHandler.release();
                    pidFileLockHandler = null;
                }
                pidRandomAccessFile.close();
                File pidFile = new File(this.serverConfiguration.getPid());
                if (pidFile.exists()) {
                    var ignored = pidFile.delete();
                }
                pidRandomAccessFile = null;
            }
            catch (IOException ioException) {
                logger.warn("[SERVER][STARTUP    ] Remove pid file failed, reason unknown!", ioException);
            }
        }

        // 数据库标记为空闲
        this.instanceState = "IDLE";
        timer.done();
    }

    /** 集群降级时逐步记下 {@link #stop()} 的耗时；普通停机不记。 */
    private final class StopTimer {
        private final boolean enabled;
        private final long started = System.nanoTime();
        private long last = started;
        private final StringBuilder steps = new StringBuilder();

        StopTimer(boolean enabled) {
            this.enabled = enabled;
        }

        void step(String name) {
            if (!enabled) {
                return;
            }
            long now = System.nanoTime();
            long ms = (now - last) / 1_000_000;
            last = now;
            steps.append(steps.length() == 0 ? "" : ", ").append(name).append(' ').append(ms).append(" ms");
            // 慢的一步立刻记下：整个 stop 可能就卡在下一步，等不到 done()
            if (ms >= 500 && logger != null) {
                logger.warn("[CLUSTER] Stopping for demotion: {} took {} ms", name, ms);
            }
        }

        void done() {
            if (enabled && logger != null) {
                logger.info("[CLUSTER] Stopped for demotion in {} ms: {}",
                        (System.nanoTime() - started) / 1_000_000, steps);
            }
        }
    }

    public int getRegisteredConnectionsCount()
    {
        if (this.protocolServer == null) {
            return 0;
        }
        return this.protocolServer.getRegisteredConnectionsCount();
    }

    /** 停机时最多等审计消费线程写完剩余记录的时间。 */
    static final long HISTORY_DRAIN_TIMEOUT_SECONDS = 30;

    private void stopSqlHistoryThread() {
        AuditHistoryWriter<SQLHistoryRecord> historyThread = this.dbInstanceSQLHistoryThread;
        if (historyThread == null) {
            return;
        }
        historyThread.stopGracefully(HISTORY_DRAIN_TIMEOUT_SECONDS);
        this.dbInstanceSQLHistoryThread = null;
    }

    /**
     * SQL 历史消费线程是否存活。
     * 为 false 表示历史记录已不再落库（队列写满后生产者会被阻塞），
     * 用于运维侧观测，见 /status 的 usage.sqlHistoryThreadAlive。
     */
    public boolean isSqlHistoryThreadAlive()
    {
        return this.dbInstanceSQLHistoryThread != null && this.dbInstanceSQLHistoryThread.isAlive();
    }

    /**
     * 中断后台线程并等待其退出（最多等待 timeoutSeconds 秒），仍在运行则记录告警后继续。
     * 这样既能尽快回收资源，又不会因为某个后台线程卡住而让 stop() 永久阻塞。
     *
     * @param thread         目标线程，允许为 null
     * @param timeoutSeconds 最长等待时间（秒）
     * @param threadRole     线程角色描述，仅用于日志
     */
    void interruptAndJoin(Thread thread, long timeoutSeconds, String threadRole)
    {
        if (thread == null || !thread.isAlive()) {
            return;
        }
        thread.interrupt();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (thread.isAlive()) {
            try {
                thread.join(100);
            }
            catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
            if (System.nanoTime() >= deadline) {
                // 只告警不阻塞：后台线程为守护线程，不会阻止进程退出
                if (this.logger != null) {
                    this.logger.warn("[SERVER] {} thread did not terminate within {} seconds, proceeding anyway.",
                            threadRole, timeoutSeconds);
                }
                return;
            }
        }
    }

    // 初始化一个新的数据库会话
    public int newSession(DBSession dbSession)
    {
        // 会话号对外表现为 PG 的 BackendKeyData.pid，也是 dbproxy 取消路由的键：
        //   * 必须是正数（代理会忽略 <=0 的 pid）；
        //   * 必须跨后端唯一，否则同一别名轮询到多台时取消会杀错会话。
        // 随机 31 位在"同时活跃会话数几千"的量级下碰撞概率已经可以忽略；
        // putIfAbsent 再兜住同进程内的极小概率重复。
        int currentSessionId;
        do {
            currentSessionId = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        } while (dbSessions.putIfAbsent(currentSessionId, dbSession) != null);
        return currentSessionId;
    }

    /**
     * 客户端持续不读结果时，业务线程最多等多久（毫秒）就放弃并断开连接。
     *
     * <p>与 {@code client_timeout} 同口径：一个连接在这么长时间里既不读也不写，本来就会被空闲检测判定为死连接。</p>
     */
    public long clientWriteStallMillis()
    {
        return TimeUnit.SECONDS.toMillis(Math.max(1, serverConfiguration.getClient_timeout()));
    }

    // 根据SessionID获取对应的Session信息
    public DBSession getSession(int sessionId)
    {
        return dbSessions.get(sessionId);
    }

    /** 集群写入闸门，见字段说明。 */
    public java.util.function.BooleanSupplier getClusterGate() {
        return clusterGate;
    }

    /** 集群模式：组播通告交给节点，实例不自行通告。 */
    public void setClusterAdvertisedByNode(boolean advertisedByNode) {
        this.clusterAdvertisedByNode = advertisedByNode;
    }

    public void setClusterGate(java.util.function.BooleanSupplier clusterGate) {
        this.clusterGate = clusterGate;
    }

    /** 集群成员实例：经 REST 挂载、提交交给主节点。 */
    public boolean isClusterMember() {
        return clusterRestMember != null;
    }

    /** 集群主节点实例：持有写者身份并提供 REST 服务。 */
    public boolean isClusterPrimary() {
        return clusterRestServe != null;
    }

    /** 正因失去租约而停止，见 {@link #stopForDemotion()}。 */
    public boolean isClusterDemoting() {
        return clusterDemoting;
    }

    /**
     * 本实例所在的集群节点，供管理接口 {@code /cluster} 显示：节点 ID 与当前主节点。
     * 主节点可能在成员实例的生命周期内变化，所以每次现查。
     */
    public interface ClusterNodeView {
        /** 本节点的 ID（租约里的 holder）。 */
        String nodeId();

        /** 当前主节点；选主期间为空。 */
        java.util.Optional<org.slackerdb.dbmoraine.lease.LeaderInfo> primary();
    }

    /** 集群节点视图；单机为 null。 */
    public ClusterNodeView getClusterNodeView() {
        return clusterNodeView;
    }

    public void setClusterNodeView(ClusterNodeView view) {
        this.clusterNodeView = view;
    }

    /** 集群：成员实例经 REST 挂载。 */
    public void setClusterRestMember(ClusterRest rest) {
        this.clusterRestMember = rest;
    }

    /** 集群：主节点挂载后提供 REST 服务。 */
    public void setClusterRestServe(ClusterRest rest) {
        this.clusterRestServe = rest;
    }

    public void setClusterPreAttachSql(List<String> sql) {
        this.clusterPreAttachSql = List.copyOf(sql);
    }

    /**
     * 因失去租约而停止实例：跳过检查点，其余与 {@link #stop()} 相同。
     * 调用方负责超时（卡住时结束进程），见 ClusterNode。
     */
    public void stopForDemotion() throws ServerException {
        this.clusterDemoting = true;
        stop();
    }

    // 返回程序为独占模式
    public boolean isExclusiveMode()
    {
        return this.exclusiveMode;
    }

    // 设置程序运行的模式，是否为独占模式
    public void setExclusiveMode(boolean exclusiveMode)
    {
        this.exclusiveMode = exclusiveMode;
    }

    // 获取插件管理器
    public PluginManager getPluginManager()
    {
        return this.dbPluginManager;
    }

    // 检查磁盘空间，更新状态字段
    private void checkDiskSpace() {
        // 如果是内存数据库或 DuckLake 模式，无需检查本地数据目录
        if (serverConfiguration.getData_Dir().trim().equalsIgnoreCase(":memory:")
                || serverConfiguration.isDucklakeEnabled()) {
            diskSpaceValid = true;
            lastDiskCheckTime = System.currentTimeMillis();
            return;
        }

        long currentTime = System.currentTimeMillis();

        // 检查是否需要执行磁盘空间检查
        if (currentTime - lastDiskCheckTime > DISK_CHECK_INTERVAL) {
            long requiredFreeSpace = (long) 1024 * 1024 * 1024; // 1GB
            long freeSpace = OSUtil.getFreeDiskSpace(serverConfiguration.getData_Dir());
            diskSpaceValid = (freeSpace >= requiredFreeSpace);
            lastDiskCheckTime = currentTime;
            
            if (!diskSpaceValid) {
                String freeSpaceMB = freeSpace >= 0 ? String.format("%.2f", freeSpace / (1024.0 * 1024.0)) : "unknown";
                logger.warn("[SERVER] Insufficient disk space on data directory [{}]. Required: 128MB, Available: {}MB",
                        serverConfiguration.getData_Dir(), freeSpaceMB);
            }
        }
    }
}
