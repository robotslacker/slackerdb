package org.slackerdb.dbserver.configuration;

import org.slackerdb.common.exceptions.ServerException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import ch.qos.logback.classic.Level;
import org.slackerdb.common.discovery.MulticastAddress;
import org.slackerdb.common.utils.Utils;

public class ServerConfiguration {
    // 设置默认参数
    /**
     * 内存模式下实例库的 catalog 名：DuckDB 后端连接的默认 catalog 就叫 {@code memory}
     * （连接串固定为 {@code jdbc:duckdb:memory:db<UUID>}）。见 {@link #getInstanceName()}。
     */
    public static final String MEMORY_DATABASE = "memory";

    /**
     * DuckLake 模式的 {@code data_dir} 取值。
     *
     * <p>该模式下实例库不再使用本地 {@code .db} 文件，而是通过
     * {@code ATTACH 'ducklake:<ducklake_meta>' ...} 挂载数据湖；此时
     * {@link #getDucklakeMeta()} 必填，{@link #getDucklakePath()} 可选。</p>
     */
    public static final String DUCKLAKE_DATA_DIR = ":ducklake:";

    // 默认的数据库名称
    private final String default_data = "";
    // 默认启动在内存下
    private final String default_data_dir = ":memory:";
    // 数据湖元数据链接（仅 data_dir=:ducklake: 时使用）
    private final String default_ducklake_meta = "";
    // 数据湖数据路径（仅 data_dir=:ducklake: 时使用，可为空）
    private final String default_ducklake_path = "";
    // 数据湖在网络元数据服务中使用的 schema（为空：元数据服务的缺省 schema）
    private final String default_ducklake_metadata_schema = "";
    // 内存模式和文件模式的默认值不同
    // 内存模式: 系统的临时目录
    // 文件模式: 等同data_dir
    private final String default_temp_dir = "";

    // 是否开启数据库的加密特性
    private final boolean default_data_encrypt = false;

    //  默认使用系统的配置，即不主动配置
    private final String default_extension_dir = "";

    // 默认日志打印到控制台
    private final String default_log = "console";

    // 默认系统的日志级别为INFO
    private final Level default_log_level = Level.INFO;

    // 默认数据库访问服务的端口
    private final int default_port = 0;

    // 默认数据库的管理端口
    private final int default_portX = -1;

    // 默认的插件目录
    private final String default_plugins_dir = "";

    // 默认绑定的主机地址
    private final String default_bind = "0.0.0.0";
    // 组播通告地址（<组IP>:<端口>）。刻意没有默认值：不配置就是不启用服务发现。
    //
    // 之所以不给默认值：组播组是 dbserver 与 dbproxy 之间唯一的会合点，而且两端是各自配置的。
    // 一旦内置一个"看起来能用"的默认组，用户很容易只在一端配置、另一端忘了配，表现是
    // "什么都发现不了"却没有任何报错。要求两端都显式配置，配合启动日志与实际生效地址的回显，
    // 把这类错误变成一眼可见的配置差异。
    private final String default_advertise_address = "";
    // 组播使用的本机网卡（网卡名或本机 IP），留空 = 自动选一块。
    private final String default_advertise_nic = "";
    // 默认内存上限取系统总内存的 80%（与移除"自动工作负载阈值"之前的默认档位一致）。
    // 直接交给 DuckDB 按百分比解析后，memory_limit 只剩"绝对大小"和"百分比"两种写法。
    private static final int DEFAULT_MEMORY_LIMIT_PERCENT = 80;
    private final String default_memory_limit = DEFAULT_MEMORY_LIMIT_PERCENT + "%";
    // 默认线程数（在构造函数中基于默认内存限制计算）
    private final int default_threads;
    // 单条查询的最长执行时间（毫秒），0 表示不限制
    private final long default_max_execution_time = 0L;
    // 默认数据库可读可写
    private final String default_access_mode = "READ_WRITE";

    // 默认使用全部的CPU作为Netty的后台线程数
    private final int default_max_workers = Runtime.getRuntime().availableProcessors();
    // 业务处理线程数的默认值：0 表示"自动"，即跟随 max_connections（每个会话一个业务线程）。
    //
    // 之所以这样取默认值：业务线程组是按 channel 固定分配 executor 的，同一 executor 上的连接
    // 会互相排队；被拖累的连接数约为 (连接数 / 业务线程数 - 1)。取 max_connections 可让该值为 0，
    // 即彻底消除"一条慢查询拖住别的连接"。而服务端本来就为每个会话独占一个物理数据库连接，
    // 再配一个业务线程属于同一量级的资源。Netty 的线程是首次派发任务时才真正创建的，
    // 因此实际线程数约等于实际并发连接数，而不是配置值。
    // 取值含义：0 = 自动（= max_connections）；> 0 = 显式指定
    private final int default_business_threads = 0;
    // 默认客户端的超时时间
    private final int default_client_timeout = 600;
    // 默认不配置初始化脚本
    private final String default_init_script = "";
    private final String default_startup_script = "";
    // 默认不记录SQL执行历史信息
    private final String default_sqlHistory = "OFF";
    private final String default_sqlHistoryStats = "OFF";
    // 默认不记录API执行历史信息
    private final String default_data_service_history = "OFF";
    // 默认不提供管理口的 OpenAPI 文档（/openapi、/swagger）
    private final String default_openapi = "OFF";
    // 默认设置系统默认的语言集
    private final Locale default_locale = Locale.getDefault();
    // 系统的PID文件
    private final String default_pid = "";
    // 系统支持的最大同时客户端连接
    private final int    default_max_connections = 256;
    // SQL REPL 最大并发会话数（每个会话持有一条私有连接）
    private final int    default_repl_max_connections = 64;
    private final int    default_max_api_concurrent_queries = 0;
    private final int    default_max_repl_concurrent_queries = 0;
    // 系统的启动模板文件
    private final String default_template = "";

    // 是否用后台方式启动
    private final boolean defaultDaemonMode = false;
    // 设置数据库连接池的各项参数
    private final int default_connection_pool_minimum_idle = 3;
    private final int default_connection_pool_maximum_idle = 10;
    private final int default_connection_pool_maximum_lifecycle_time = 15*60*1000;

    // 数据库API查询结果缓存区大小
    private final long default_query_result_cache_size = 1024 * 1024 * 1024;

    // 数据服务初始化加载文件
    private final String default_data_service_schema = "";
    // MCP配置路径
    private final String default_mcp_config = "";
    // MCP LLM服务器配置
    private final String default_mcp_llm_server = "";
    // MCP LLM密钥配置
    private final String default_mcp_llm_key = "";
    // 数据服务是否各自作为 MCP 工具出现：ALL 或 NONE（NONE 时只能用 call_service 调用）
    private final String default_mcp_service_tools = "ALL";
    // MCP run_sql 不带 max_rows 时最多返回的行数；0 表示不限
    private final int default_mcp_max_rows = 1000;

    // 默认的Unix Domain Socket文件路径（空表示不启用UDS）
    private final String default_socket = "";

    // Quack remote server addr（空表示不启用Quack）
    private final String default_quack_addr = null;

    /**
     * Quack 认证令牌的最短长度。
     *
     * <p>DuckDB 的 {@code quack_serve} 要求显式指定的 token 至少 4 个字符；
     * 在配置阶段就按这个规则校验，避免启动到一半才由 SQL 报错。</p>
     */
    public static final int QUACK_TOKEN_MIN_LENGTH = 4;

    // Quack 认证令牌（空表示由DuckDB随机生成）
    private final String default_quack_token = "";

    private String   data;

    private String   data_dir;
    private String   ducklake_meta;
    private String   ducklake_path;
    private String   ducklake_metadata_schema;
    private String   temp_dir;

    private String   extension_dir;
    private String   plugins_dir;
    private String   log;
    private Level    log_level;
    private int      port;
    private int      portX;
    /**
     * 端口是不是由本配置自动挑的（配置为 0）。挑好到真正绑定之间端口可能被别人占走；
     * 这时监听器改用系统分配的端口并写回（见 {@link #adoptPort} / {@link #adoptPortX}），而不是启动失败。
     */
    private boolean  portAuto;
    private boolean  portXAuto;
    private String   bind;
    private String   advertise_address;
    private String   advertise_nic;
    /**
     * 实际生效的通告地址（组 IP 的文本形式，不含端口），在 {@code startAdvertise} 解析网卡时确定。
     * 仅供状态查询与日志使用；未启用通告时为 null。
     */
    private String   advertise_host;
    private String   memory_limit;
    private long     max_execution_time;
    private int      threads;
    private String   access_mode;
    private int      max_workers;
    private int      business_threads;
    private int      client_timeout;
    private String   init_script;
    private String   startup_script;
    private String   sqlHistory;
    private String   sqlHistoryStats;
    private String   data_service_history;
    private String   openapi;
    private Locale   locale;
    private String   pid;
    private int      max_connections;
    private int      repl_max_connections;
    private int      max_api_concurrent_queries;
    private int      max_repl_concurrent_queries;
    private String   template;
    private boolean  daemonMode;
    private boolean  data_encrypt;
    private int connection_pool_minimum_idle;
    private int connection_pool_maximum_idle;
    private int connection_pool_maximum_lifecycle_time;
    private long query_result_cache_size;
    private String data_service_schema;
    private String mcp_config;
    private String mcp_llm_server;
    private String mcp_llm_key;
    private String mcp_service_tools;
    private int mcp_max_rows;
    private String socket;
    private String quack_addr;
    private String quack_token;

    // 插件自定义参数，格式为 <pluginId>.<paramName>
    private final Map<String, String> pluginProperties = new HashMap<>();

    public ServerConfiguration() throws ServerException
    {
        // 系统第一次的值和默认值相同
        data = default_data;

        data_dir = default_data_dir;
        ducklake_meta = default_ducklake_meta;
        ducklake_path = default_ducklake_path;
        ducklake_metadata_schema = default_ducklake_metadata_schema;
        temp_dir = default_temp_dir;
        extension_dir = default_extension_dir;

        log = default_log;
        log_level = default_log_level;
        port = default_port;
        portX = default_portX;
        bind = default_bind;
        advertise_address = default_advertise_address;
        advertise_nic = default_advertise_nic;
        advertise_host = null;
        access_mode = default_access_mode;
        max_workers = default_max_workers;
        business_threads = default_business_threads;
        client_timeout = default_client_timeout;
        init_script = default_init_script;
        startup_script = default_startup_script;
        sqlHistory = default_sqlHistory;
        sqlHistoryStats = default_sqlHistoryStats;
        openapi = default_openapi;
        locale = default_locale;
        pid = default_pid;
        max_connections = default_max_connections;
        repl_max_connections = default_repl_max_connections;
        max_api_concurrent_queries = default_max_api_concurrent_queries;
        max_repl_concurrent_queries = default_max_repl_concurrent_queries;
        connection_pool_minimum_idle = default_connection_pool_minimum_idle;
        connection_pool_maximum_idle = default_connection_pool_maximum_idle;
        connection_pool_maximum_lifecycle_time = default_connection_pool_maximum_lifecycle_time;
        template = default_template;
        daemonMode = defaultDaemonMode;
        query_result_cache_size = default_query_result_cache_size;
        data_service_schema = default_data_service_schema;
        data_service_history = default_data_service_history;
        mcp_config = default_mcp_config;
        mcp_llm_server = default_mcp_llm_server;
        mcp_llm_key = default_mcp_llm_key;
        mcp_service_tools = default_mcp_service_tools;
        mcp_max_rows = default_mcp_max_rows;
        data_encrypt = default_data_encrypt;
        plugins_dir = default_plugins_dir;
        socket = default_socket;
        quack_addr = default_quack_addr;
        quack_token = default_quack_token;

        // 初始化默认一个系统的临时端口
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
            portAuto = true;
        } catch (IOException e) {
            throw new ServerException(Utils.getMessage("SLACKERDB-00007"));
        }

        // 默认内存上限是系统总内存的 80%（与改造前一致），直接交给 DuckDB 按百分比解析；
        // 线程数按这个默认档位（GB）/ 10 估算。
        memory_limit = default_memory_limit;
        max_execution_time = default_max_execution_time;
        OperatingSystemMXBean operatingSystemMXBean = (OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
        long totalMemoryBytes = operatingSystemMXBean.getTotalMemorySize();
        int memoryLimitGB = (int) ((totalMemoryBytes * (DEFAULT_MEMORY_LIMIT_PERCENT / 100.0)) / 1024 / 1024 / 1024);

        // 默认线程数为内存限制（GB）除以10的整数，至少为1
        default_threads = Math.max(1, memoryLimitGB / 10);
        threads = default_threads;
    }

    // 读取参数配置文件
    public void loadConfigurationFile(String configurationFileName) throws ServerException {
        Properties appProperties = new Properties();
        File configurationFile;

        // 首先读取参数配置里头的信息
        if (configurationFileName != null)
        {
            configurationFile = new File(configurationFileName);
            try (InputStream input = new FileInputStream(configurationFile)) {
                // 加载属性文件
                appProperties.load(input);
            } catch (Exception ex) {
                throw new ServerException(Utils.getMessage("SLACKERDB-00003", configurationFileName), ex);
            }
        }

        // 加载配置信息，根据参数配置信息修改默认配置
        for (Map.Entry<Object, Object> entry : appProperties.entrySet()) {
            switch (entry.getKey().toString().toUpperCase()) {
                case "DAEMON" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        daemonMode = this.defaultDaemonMode;
                    } else {
                        setDaemon(entry.getValue().toString().trim());
                    }
                }
                case "LOCALE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        locale = this.default_locale;
                    } else {
                        setLocale(entry.getValue().toString().trim());
                    }
                }
                case "DATA" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        data = this.default_data;
                    } else {
                        setData(entry.getValue().toString().trim());
                    }
                }
                case "DATA_DIR" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        data_dir = this.default_data_dir;
                    } else {
                        setData_dir(entry.getValue().toString().trim());
                    }
                }
                case "DUCKLAKE_META" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        ducklake_meta = this.default_ducklake_meta;
                    } else {
                        setDucklakeMeta(entry.getValue().toString());
                    }
                }
                case "DUCKLAKE_PATH" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        ducklake_path = this.default_ducklake_path;
                    } else {
                        setDucklakePath(entry.getValue().toString());
                    }
                }
                case "DUCKLAKE_METADATA_SCHEMA" -> setDucklakeMetadataSchema(entry.getValue().toString());
                case "TEMP_DIR" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        temp_dir = this.default_temp_dir;
                    } else {
                        setTemp_dir(entry.getValue().toString().trim());
                    }
                }
                case "EXTENSION_DIR" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        extension_dir = this.default_extension_dir;
                    } else {
                        setExtension_dir(entry.getValue().toString().trim());
                    }
                }
                case "LOG", "LOGFILE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        log = this.default_log;
                    } else {
                        setLog(entry.getValue().toString().trim());
                    }
                }
                case "LOG_LEVEL" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        log_level = this.default_log_level;
                    } else {
                        setLog_level(entry.getValue().toString().trim());
                    }
                }
                case "PORT" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        port = this.default_port;
                    } else {
                        setPort(entry.getValue().toString().trim());
                    }
                }
                case "PORT_X" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        portX = this.default_portX;
                    } else {
                        setPortX(entry.getValue().toString().trim());
                    }
                }
                case "BIND" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        bind = this.default_bind;
                    } else {
                        setBindHost(entry.getValue().toString().trim());
                    }
                }
                case "ADVERTISE_ADDRESS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        advertise_address = this.default_advertise_address;
                    } else {
                        setAdvertiseAddress(entry.getValue().toString().trim());
                    }
                }
                case "ADVERTISE_NIC" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        advertise_nic = this.default_advertise_nic;
                    } else {
                        setAdvertiseNic(entry.getValue().toString().trim());
                    }
                }
                case "CLIENT_TIMEOUT" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        client_timeout = this.default_client_timeout;
                    } else {
                        setClient_timeout(entry.getValue().toString().trim());
                    }
                }
                case "ACCESS_MODE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        access_mode = this.default_access_mode;
                    } else {
                        setAccess_mode(entry.getValue().toString().trim());
                    }
                }
                case "MAX_CONNECTIONS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        max_connections = this.default_max_connections;
                    } else {
                        setMax_connections(entry.getValue().toString().trim());
                    }
                }
                case "REPL_MAX_CONNECTIONS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        repl_max_connections = this.default_repl_max_connections;
                    } else {
                        setRepl_max_connections(entry.getValue().toString().trim());
                    }
                }
                case "MAX_API_CONCURRENT_QUERIES" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        max_api_concurrent_queries = this.default_max_api_concurrent_queries;
                    } else {
                        setMax_api_concurrent_queries(entry.getValue().toString().trim());
                    }
                }
                case "MAX_REPL_CONCURRENT_QUERIES" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        max_repl_concurrent_queries = this.default_max_repl_concurrent_queries;
                    } else {
                        setMax_repl_concurrent_queries(entry.getValue().toString().trim());
                    }
                }
                case "MAX_WORKERS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        max_workers = this.default_max_workers;
                    } else {
                        setMax_workers(entry.getValue().toString().trim());
                    }
                }
                case "BUSINESS_THREADS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        business_threads = this.default_business_threads;
                    } else {
                        setBusiness_threads(entry.getValue().toString().trim());
                    }
                }
                case "THREADS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        threads = this.default_threads;
                    } else {
                        setThreads(entry.getValue().toString().trim());
                    }
                }
                case "MEMORY_LIMIT" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        memory_limit = this.default_memory_limit;
                    } else {
                        setMemory_limit(entry.getValue().toString().trim());
                    }
                }
                case "MAX_EXECUTION_TIME" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        max_execution_time = this.default_max_execution_time;
                    } else {
                        setMax_execution_time(entry.getValue().toString().trim());
                    }
                }
                case "INIT_SCRIPT" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        init_script = this.default_init_script;
                    } else {
                        setInit_script(entry.getValue().toString().trim());
                    }
                }
                case "STARTUP_SCRIPT" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        startup_script = this.default_startup_script;
                    } else {
                        setStartup_script(entry.getValue().toString().trim());
                    }
                }
                case "TEMPLATE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        template = this.default_template;
                    } else {
                        setTemplate(entry.getValue().toString().trim());
                    }
                }
                case "SQL_HISTORY" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        sqlHistory = this.default_sqlHistory;
                    } else {
                        setSqlHistory(entry.getValue().toString().trim());
                    }
                }
                case "OPENAPI" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        openapi = this.default_openapi;
                    } else {
                        setOpenapi(entry.getValue().toString().trim());
                    }
                }
                case "SQL_HISTORY_STATS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        sqlHistoryStats = this.default_sqlHistoryStats;
                    } else {
                        setSqlHistoryStats(entry.getValue().toString().trim());
                    }
                }
                case "DATA_SERVICE_SCHEMA" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        data_service_schema = this.default_data_service_schema;
                    } else {
                        setDataServiceSchema(entry.getValue().toString().trim());
                    }
                }
                case "DATA_SERVICE_HISTORY" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        data_service_history = this.default_data_service_history;
                    } else {
                        setDataServiceHistory(entry.getValue().toString().trim());
                    }
                }
                case "PID" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        pid = this.default_pid;
                    } else {
                        setPid(entry.getValue().toString().trim());
                    }
                }
                case "CONNECTION_POOL_MINIMUM_IDLE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        connection_pool_minimum_idle = this.default_connection_pool_minimum_idle;
                    } else {
                        setConnection_pool_minimum_idle(Integer.parseInt(entry.getValue().toString().trim()));
                    }
                }
                case "CONNECTION_POOL_MAXIMUM_IDLE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        connection_pool_maximum_idle = this.default_connection_pool_maximum_idle;
                    } else {
                        setConnection_pool_maximum_idle(Integer.parseInt(entry.getValue().toString().trim()));
                    }
                }
                case "CONNECTION_POOL_MAXIMUM_LIFECYCLE_TIME" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        connection_pool_maximum_lifecycle_time = this.default_connection_pool_maximum_lifecycle_time;
                    } else {
                        setConnection_pool_maximum_lifecycle_time(Integer.parseInt(entry.getValue().toString().trim()));
                    }
                }
                case "QUERY_RESULT_CACHE_SIZE" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        query_result_cache_size = this.default_query_result_cache_size;
                    } else {
                        setQuery_result_cache_size(Long.parseLong(entry.getValue().toString().trim()));
                    }
                }
                case "PLUGINS_DIR" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        plugins_dir = this.default_plugins_dir;
                    } else {
                        setPlugins_dir(entry.getValue().toString().trim());
                    }
                }
                case "DATA_ENCRYPT" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        data_encrypt = this.default_data_encrypt;
                    } else {
                        setDataEncrypt(entry.getValue().toString().trim());
                    }
                }
                case "MCP_CONFIG" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        mcp_config = this.default_mcp_config;
                    } else {
                        setMcpConfig(entry.getValue().toString().trim());
                    }
                }
                case "MCP_LLM_SERVER" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        mcp_llm_server = this.default_mcp_llm_server;
                    } else {
                        setMcpLlmServer(entry.getValue().toString().trim());
                    }
                }
                case "MCP_MAX_ROWS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        mcp_max_rows = this.default_mcp_max_rows;
                    } else {
                        setMcpMaxRows(entry.getValue().toString().trim());
                    }
                }
                case "MCP_SERVICE_TOOLS" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        mcp_service_tools = this.default_mcp_service_tools;
                    } else {
                        setMcpServiceTools(entry.getValue().toString().trim());
                    }
                }
                case "MCP_LLM_KEY" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        mcp_llm_key = this.default_mcp_llm_key;
                    } else {
                        setMcpLlmKey(entry.getValue().toString().trim());
                    }
                }
                case "SOCKET" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        socket = this.default_socket;
                    } else {
                        setSocket(entry.getValue().toString().trim());
                    }
                }
                case "QUACK_ADDR" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        quack_addr = this.default_quack_addr;
                    } else {
                        setQuackAddr(entry.getValue().toString().trim());
                    }
                }
                case "QUACK_TOKEN" -> {
                    if (entry.getValue().toString().isEmpty()) {
                        quack_token = this.default_quack_token;
                    } else {
                        setQuackToken(entry.getValue().toString());
                    }
                }
                default -> {
                    // 检查是否为插件参数，格式为 <pluginId>.<paramName>
                    String key = entry.getKey().toString();
                    int dotIndex = key.indexOf('.');
                    if (dotIndex > 0 && dotIndex < key.length() - 1) {
                        // 这是一个插件参数，记录到pluginProperties中
                        pluginProperties.put(key, entry.getValue().toString().trim());
                    } else {
                        throw new ServerException(Utils.getMessage("SLACKERDB-00004", entry.getKey().toString(), configurationFileName));
                    }
                }
            }
        }

        // 替换log中可能包含的data信息
        this.log = this.log.replace("${data}", this.data);
    }

    /**
     * 获取插件自定义参数
     * @return 插件参数Map，key为"<pluginId>.<paramName>"格式
     */
    public Map<String, String> getPluginProperties() {
        return pluginProperties;
    }

    /**
     * 获取指定插件的所有参数
     * @param pluginId 插件ID
     * @return 该插件的参数Map，key为参数名，value为参数值
     */
    public Map<String, String> getPluginProperties(String pluginId) {
        Map<String, String> result = new HashMap<>();
        String prefix = pluginId + ".";
        for (Map.Entry<String, String> entry : pluginProperties.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                result.put(entry.getKey().substring(prefix.length()), entry.getValue());
            }
        }
        return result;
    }

    /**
     * 设置单个插件参数
     * @param key 参数key，格式为"<pluginId>.<paramName>"
     * @param value 参数值
     */
    public void setPluginProperty(String key, String value) {
        this.pluginProperties.put(key, value);
    }

    public void setConnection_pool_maximum_idle(int connection_pool_maximum_idle) {
        this.connection_pool_maximum_idle = connection_pool_maximum_idle;
    }

    public void setConnection_pool_minimum_idle(int connection_pool_minimum_idle) {
        this.connection_pool_minimum_idle = connection_pool_minimum_idle;
    }

    public void setConnection_pool_maximum_lifecycle_time(int connection_pool_maximum_lifecycle_time) {
        this.connection_pool_maximum_lifecycle_time = connection_pool_maximum_lifecycle_time;
    }
    public void setQuery_result_cache_size(String query_result_cache_size)
    {
        try {
            this.query_result_cache_size = Long.parseLong(query_result_cache_size);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "query_result_cache_size", query_result_cache_size)
            );
        }
    }

    public void setQuery_result_cache_size(long query_result_cache_size)
    {
        this.query_result_cache_size = query_result_cache_size;
    }
    public int getConnection_pool_maximum_idle() {
        return connection_pool_maximum_idle;
    }

    public int getConnection_pool_minimum_idle() {
        return connection_pool_minimum_idle;
    }

    public long getQuery_result_cache_size()
    {
        return this.query_result_cache_size;
    }

    public int getConnection_pool_maximum_lifecycle_time() {
        return connection_pool_maximum_lifecycle_time;
    }

    public String getLog()
    {
        return log;
    }
    public Level getLog_level() { return log_level;}

    public int getPort()
    {
        return port;
    }
    public int getPortX()
    {
        return portX;
    }

    public String getBindHost()
    {
        return bind;
    }
    public MulticastAddress getAdvertiseAddress()
    {
        return advertise_address.isEmpty() ? null : MulticastAddress.parse(advertise_address);
    }

    /**
     * 实际生效的通告地址（本机 IP）。未启用通告、或尚未完成网卡解析时为 null。
     * 供 status 查询与日志使用，与"是否已启用通告"是两件事。
     */
    public String getAdvertiseHost()
    {
        return advertise_host;
    }

    /** 通告是否已启用（只看配置，不看网卡是否解析成功）。 */
    public boolean isAdvertiseEnabled()
    {
        return !advertise_address.isEmpty();
    }
    public int getClient_timeout()
    {
        return client_timeout;
    }
    public String getAccess_mode()
    {
        return access_mode;
    }
    public String getData()
    {
        return data;
    }

    /**
     * 实例库名：{@code ATTACH} 进来的 catalog 名，也是内部服务拼 {@code <库名>.sysaux} 用的名字。
     *
     * <p><b>拼 SQL 标识符时不要直接用 {@link #getData()}</b>：没有配置 {@code --data} 时它返回空串，
     * 拼出来就是 {@code .sysaux} / {@code .duck_catalog.pg_type} 这种非法 SQL，DuckDB 直接报
     * {@code Parser Error: syntax error at or near "."}。此时服务端根本不 ATTACH 任何库
     * （见 {@code DBInstance#attachDatabase}），连接的默认 catalog 就是 {@code memory}，
     * 所以这里回落到 {@link #MEMORY_DATABASE}。</p>
     */
    public String getInstanceName()
    {
        return data == null || data.isBlank() ? MEMORY_DATABASE : data;
    }
    public String getData_Dir()
    {
        return data_dir;
    }

    /**
     * 是否启用了 DuckLake 模式（{@code data_dir=:ducklake:}）。
     */
    public boolean isDucklakeEnabled()
    {
        return data_dir != null && DUCKLAKE_DATA_DIR.equalsIgnoreCase(data_dir.trim());
    }

    public String getDucklakeMeta()
    {
        return ducklake_meta;
    }

    public String getDucklakePath()
    {
        return ducklake_path;
    }

    /** 数据湖在网络元数据服务中的 schema；为空表示元数据服务的缺省 schema。 */
    public String getDucklakeMetadataSchema()
    {
        return ducklake_metadata_schema;
    }

    public String getMemory_limit()
    {
        return memory_limit;
    }

    /**
     * 单条查询的最长执行时间，单位毫秒，{@code 0} 表示不限制。
     *
     * <p>该值以 DuckDB 的 {@code GLOBAL max_execution_time} 下发，作用于所有未显式覆盖的
     * 连接；服务定义与 API 请求头可以按查询覆盖。服务器自身的 backend 连接、初始化/启动脚本、
     * SQL 历史等内部执行始终豁免（会话值固定为 0）。</p>
     */
    public long getMax_execution_time()
    {
        return max_execution_time;
    }

    public int getThreads()
    {
        return threads;
    }

    public int getMax_Workers()
    {
        return max_workers;
    }

    /**
     * 业务处理线程数的配置原值：0 自动、&gt; 0 显式指定。
     * 实际生效的值请用 {@link #resolveBusiness_threads()}。
     */
    public int getBusiness_threads()
    {
        return business_threads;
    }

    /**
     * 实际生效的业务处理线程数：
     * <ul>
     *   <li>{@code 0}（默认）—— 自动，等于 {@code max_connections}（每个会话一个业务线程）。
     *       这样"被一条慢查询拖累的连接数"（约为 连接数/业务线程数 - 1）为 0；</li>
     *   <li>{@code > 0} —— 显式指定的业务线程数。</li>
     * </ul>
     */
    public int resolveBusiness_threads()
    {
        if (business_threads > 0) {
            return business_threads;
        }
        return Math.max(1, max_connections);
    }

    public void setBusiness_threads(String pBusinessThreads) throws ServerException
    {
        int temp;
        try
        {
            temp = Integer.parseInt(pBusinessThreads);
        }
        catch (NumberFormatException numberFormatException)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "business_threads", pBusinessThreads));
        }
        // 0 表示"自动跟随 max_connections"
        if (temp < 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "business_threads", pBusinessThreads));
        }
        business_threads = temp;
    }

    public void setBusiness_threads(int pBusinessThreads)
    {
        business_threads = pBusinessThreads;
    }

    public int getMax_connections() { return max_connections; }

    public int getRepl_max_connections() { return repl_max_connections; }

    /** 鍚屾椂鎵ц鏌ヨ鏁颁笂闄愶紱0 琛ㄧず涓嶉檺鍒躲€?*/

    // Cap on simultaneously executing SQL statements; 0 = unlimited.
    public int getMax_api_concurrent_queries() { return max_api_concurrent_queries; }

    public void setMax_api_concurrent_queries(String pMaxConcurrentQueries) throws ServerException
    {
        int parsed;
        try {
            parsed = Integer.parseInt(pMaxConcurrentQueries.trim());
        } catch (NumberFormatException ignored) {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_api_concurrent_queries", pMaxConcurrentQueries)
            );
        }
        setMax_api_concurrent_queries(parsed);
    }

    public void setMax_api_concurrent_queries(int pMaxConcurrentQueries) throws ServerException
    {
        if (pMaxConcurrentQueries < 0) {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_api_concurrent_queries", pMaxConcurrentQueries)
            );
        }
        max_api_concurrent_queries = pMaxConcurrentQueries;
    }

    // Cap on simultaneously executing SQL REPL statements; 0 = unlimited.
    public int getMax_repl_concurrent_queries() { return max_repl_concurrent_queries; }

    public void setMax_repl_concurrent_queries(String pMaxReplConcurrentQueries) throws ServerException
    {
        int parsed;
        try {
            parsed = Integer.parseInt(pMaxReplConcurrentQueries.trim());
        } catch (NumberFormatException ignored) {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_repl_concurrent_queries", pMaxReplConcurrentQueries)
            );
        }
        setMax_repl_concurrent_queries(parsed);
    }

    public void setMax_repl_concurrent_queries(int pMaxReplConcurrentQueries) throws ServerException
    {
        if (pMaxReplConcurrentQueries < 0) {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_repl_concurrent_queries", pMaxReplConcurrentQueries)
            );
        }
        max_repl_concurrent_queries = pMaxReplConcurrentQueries;
    }

    public String getTemp_dir()
    {
        if (temp_dir.isEmpty())
        {
            if (data_dir.isEmpty() || data_dir.equalsIgnoreCase(":MEMORY:") || isDucklakeEnabled())
            {
                return System.getProperty("java.io.tmpdir");
            }
            else
            {
                return data_dir;
            }
        }
        else
        {
            return temp_dir;
        }
    }

    public String getExtension_dir()
    {
        return extension_dir;
    }
    public String getInit_script()
    {
        return init_script;
    }
    public String getStartup_script()
    {
        return startup_script;
    }
    public String getTemplate()
    {
        return template;
    }

    public String getSqlHistory()
    {
        return sqlHistory;
    }

    /** {@code sql_history_stats} 的配置值（ON / OFF）。只有 {@code sql_history=ON} 时才生效，见 {@link #isSqlHistoryStatsEnabled()}。 */
    public String getSqlHistoryStats()
    {
        return sqlHistoryStats;
    }

    /** SQL 历史是否同时记录执行统计：{@code sql_history} 与 {@code sql_history_stats} 都为 ON。 */
    public boolean isSqlHistoryStatsEnabled()
    {
        return "ON".equalsIgnoreCase(sqlHistory) && "ON".equalsIgnoreCase(sqlHistoryStats);
    }

    public String getDataServiceHistory()
    {
        return data_service_history;
    }

    public Locale getLocale()
    {
        return locale;
    }
    public String getPid() {return pid;}

    public boolean getDaemonMode()
    {
        return this.daemonMode;
    }

    public void setLog_level(String pLog_level) throws ServerException {
        log_level = Level.valueOf(pLog_level);

        if (!log_level.levelStr.equalsIgnoreCase(pLog_level))
        {
            // 如果LogLevel的参数有错误，设置内容将不会有效
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "log_level", pLog_level)
            );
        }
        this.setLog_level(log_level);
    }
    public void setLog_level(Level pLog_level) throws ServerException {
        log_level = pLog_level;
    }


    public void setLog(String pLog) { log = pLog.trim();}
    public void setBindHost(String pHost)
    {
        bind = pHost;
    }

    /**
     * 设置组播通告地址。
     *
     * <p>格式错误在这里就报错（启动期），而不是等到真正开始通告——组播配错的表现是"静默不发现"，
     * 越早失败越好。</p>
     */
    public void setAdvertiseAddress(String pAdvertiseAddress) throws ServerException
    {
        if (pAdvertiseAddress == null || pAdvertiseAddress.trim().isEmpty())
        {
            advertise_address = this.default_advertise_address;
            return;
        }
        try {
            // 只做校验，规范化后的文本由 getAdvertiseAddress() 按需解析
            MulticastAddress parsed = MulticastAddress.parse(pAdvertiseAddress.trim());
            advertise_address = parsed.toString();
        }
        catch (IllegalArgumentException iae) {
            throw new ServerException("SLACKERDB-00020",
                    Utils.getMessage("SLACKERDB-00020", pAdvertiseAddress, iae.getMessage())
            );
        }
    }

    /**
     * 设置组播使用的本机网卡。
     *
     * <p>这里<b>只记下取值、不解析网卡</b>：解析要依赖本机实际网卡，属于"启动时才知道"的事，
     * 而且通告未启用时这个参数根本不该被使用（更不该因为它而让进程起不来）。真正的解析与报错
     * 发生在 {@code DBInstance} 启动通告时。</p>
     *
     * @param pAdvertiseNic 网卡名（如 eth0 / Ethernet）或本机 IP；留空表示自动选择
     */
    public void setAdvertiseNic(String pAdvertiseNic)
    {
        advertise_nic = pAdvertiseNic == null ? this.default_advertise_nic : pAdvertiseNic.trim();
    }

    /** 网卡配置原值（可能是空、网卡名或本机 IP）。 */
    public String getAdvertiseNic()
    {
        return advertise_nic;
    }

    /** 记录实际生效的通告地址，由启动通告的一方写入。 */
    public void setAdvertiseHost(String pAdvertiseHost)
    {
        advertise_host = pAdvertiseHost;
    }

    public void setPort(String pPort) throws ServerException
    {
        int tempPort;
        try {
            tempPort = Integer.parseInt(pPort);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "port", pPort)
            );
        }
        if (tempPort < -1)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "port", pPort)
            );
        }
        this.setPort(tempPort);
    }

    public void setPortX(String pPort) throws ServerException
    {
        int tempPort;
        try {
            tempPort = Integer.parseInt(pPort);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "port", pPort)
            );
        }
        if (tempPort < -1)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "port", pPort)
            );
        }
        this.setPortX(tempPort);
    }

    public void setPort(int pPort) throws ServerException
    {
        int tempPort = pPort;
        if (tempPort == 0) {
            try (ServerSocket socket = new ServerSocket(0)) {
                tempPort = socket.getLocalPort();
            } catch (IOException e) {
                throw new ServerException(Utils.getMessage("SLACKERDB-00007"));
            }
        }
        if (tempPort < -1)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "port", pPort)
            );
        }
        port = tempPort;
        portAuto = pPort == 0;
    }

    /** 端口是否由配置自动挑选（配置为 0）。 */
    public boolean isPortAuto()
    {
        return portAuto;
    }

    /** 监听器实际绑定的端口（自动挑的端口被占用、改用系统分配时）；仍算自动挑选。 */
    public void adoptPort(int boundPort)
    {
        port = boundPort;
    }

    public void setPortX(int pPort) throws ServerException
    {
        int tempPort = pPort;
        if (tempPort == 0) {
            try (ServerSocket socket = new ServerSocket(0)) {
                tempPort = socket.getLocalPort();
            } catch (IOException e) {
                throw new ServerException(Utils.getMessage("SLACKERDB-00007"));
            }
        }
        if (tempPort < -1)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "port", pPort)
            );
        }
        portX = tempPort;
        portXAuto = pPort == 0;
    }

    /** 管理端口是否由配置自动挑选（配置为 0）。 */
    public boolean isPortXAuto()
    {
        return portXAuto;
    }

    /** 管理口实际绑定的端口（自动挑的端口被占用、改用系统分配时）；仍算自动挑选。 */
    public void adoptPortX(int boundPort)
    {
        portX = boundPort;
    }

    public void setTemp_dir(String pTemp_dir)
    {
        temp_dir = pTemp_dir;
    }

    public void setExtension_dir(String pExtension_dir)
    {
        extension_dir = pExtension_dir;
    }

    public void setData(String pData)
    {
        data = pData;
    }

    public void setData_dir(String pData_dir)
    {
        data_dir = pData_dir;
    }

    /**
     * 设置 DuckLake 元数据链接。空值表示未配置；只在 {@code data_dir=:ducklake:} 时使用。
     */
    public void setDucklakeMeta(String pDucklakeMeta)
    {
        ducklake_meta = pDucklakeMeta == null ? this.default_ducklake_meta : pDucklakeMeta.trim();
    }

    /**
     * 设置 DuckLake 数据路径（文件系统或 S3）。允许为空，只在 {@code data_dir=:ducklake:} 时使用。
     */
    public void setDucklakePath(String pDucklakePath)
    {
        ducklake_path = pDucklakePath == null ? this.default_ducklake_path : pDucklakePath.trim();
    }

    /** 系统 lake 的 schema 前缀：设置了 ducklake_metadata_schema=X 时，系统 lake 用 slackerdb_sys_X。 */
    public static final String SYSTEM_METADATA_SCHEMA_PREFIX = "slackerdb_sys";

    /**
     * PostgreSQL 标识符最长 63 字节，超出会被静默截断（不同的库可能截成同一个 schema）。
     * 系统 lake 的 schema 是 {@code slackerdb_sys_<schema>}，所以这里最多 63 - 14 = 49 个字符。
     */
    public static final int MAX_DUCKLAKE_METADATA_SCHEMA_LENGTH = 63 - SYSTEM_METADATA_SCHEMA_PREFIX.length() - 1;

    /**
     * 设置数据湖在网络元数据服务（PostgreSQL、quack、MySQL）中使用的 schema。
     *
     * <p>多个数据库共用同一个元数据服务时，每个库必须用不同的 schema，否则它们会挂载到同一个 DuckLake catalog。
     * 只允许小写字母开头、小写字母/数字/下划线，最长 {@value #MAX_DUCKLAKE_METADATA_SCHEMA_LENGTH} 个字符，
     * 且不能以 {@code slackerdb_sys} 开头（保留给系统 lake）。为空表示元数据服务的缺省 schema。</p>
     */
    public void setDucklakeMetadataSchema(String pSchema)
    {
        String schema = pSchema == null ? "" : pSchema.trim();
        if (!schema.isEmpty()) {
            if (!schema.matches("[a-z][a-z0-9_]*") || schema.length() > MAX_DUCKLAKE_METADATA_SCHEMA_LENGTH) {
                throw new ServerException("ducklake_metadata_schema must start with a lowercase letter, contain only"
                        + " lowercase letters, digits and underscores, and be at most "
                        + MAX_DUCKLAKE_METADATA_SCHEMA_LENGTH + " characters: " + schema);
            }
            if (schema.startsWith(SYSTEM_METADATA_SCHEMA_PREFIX)) {
                throw new ServerException("ducklake_metadata_schema must not start with '"
                        + SYSTEM_METADATA_SCHEMA_PREFIX + "' (reserved for the system lake): " + schema);
            }
        }
        ducklake_metadata_schema = schema;
    }

    public void setMax_workers(String pMax_workers) throws ServerException
    {
        try {
            max_workers = Integer.parseInt(pMax_workers);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_workers", pMax_workers)
            );
        }
        if (max_workers <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_workers", pMax_workers)
            );
        }
    }

    public void setMax_connections(String pMax_connections) throws ServerException
    {
        int tempMax_connections;
        try {
            tempMax_connections = Integer.parseInt(pMax_connections);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_connections", pMax_connections)
            );
        }
        if (tempMax_connections <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_connections", pMax_connections)
            );
        }
        this.setMax_connections(tempMax_connections);
    }

    public void setMax_connections(int pMax_connections) throws ServerException
    {
        if (pMax_connections <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_connections", pMax_connections)
            );
        }
        max_connections = pMax_connections;
    }

    public void setRepl_max_connections(String pReplMaxConnections) throws ServerException
    {
        int tempReplMaxConnections;
        try {
            tempReplMaxConnections = Integer.parseInt(pReplMaxConnections);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "repl_max_connections", pReplMaxConnections)
            );
        }
        this.setRepl_max_connections(tempReplMaxConnections);
    }

    public void setRepl_max_connections(int pReplMaxConnections) throws ServerException
    {
        if (pReplMaxConnections <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "repl_max_connections", pReplMaxConnections)
            );
        }
        repl_max_connections = pReplMaxConnections;
    }

    public void setMax_workers(int pMax_workers) throws ServerException
    {
        max_workers = pMax_workers;
        if (max_workers <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_workers", pMax_workers)
            );
        }
    }

    public void setThreads(String pThreads) throws ServerException
    {
        try {
            threads = Integer.parseInt(pThreads);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "threads", pThreads)
            );
        }
        if (threads <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "threads", pThreads)
            );
        }
    }

    public void setThreads(int pThreads) throws ServerException
    {
        threads = pThreads;
        if (threads <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "threads", pThreads)
            );
        }
    }

    /**
     * 设置内存使用上限，取值原样交给 DuckDB 执行 {@code SET memory_limit}。
     *
     * <p>支持 DuckDB 的两种写法：</p>
     * <ul>
     *   <li>绝对大小，带 K/M/G 后缀，例如 {@code 4G}；</li>
     *   <li>系统总内存的百分比，例如 {@code 60%}（由 DuckDB 在启动时按系统总内存实时解析）。</li>
     * </ul>
     * <p>{@code -1} 表示不限制（仅内存模式）。</p>
     */
    public void setMemory_limit(String pMemory_limit)
    {
        memory_limit = pMemory_limit;
    }

    /**
     * 设置单条查询的最长执行时间（毫秒），{@code 0} 表示不限制；负数/非数字被拒绝。
     */
    public void setMax_execution_time(String pMax_execution_time) throws ServerException
    {
        long parsed;
        try {
            parsed = Long.parseLong(pMax_execution_time.trim());
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_execution_time", pMax_execution_time)
            );
        }
        setMax_execution_time(parsed);
    }

    public void setMax_execution_time(long pMax_execution_time) throws ServerException
    {
        if (pMax_execution_time < 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "max_execution_time", pMax_execution_time)
            );
        }
        max_execution_time = pMax_execution_time;
    }

    public void setInit_script(String pInit_script)
    {
        init_script = pInit_script;
    }

    public void setStartup_script(String pStartup_script)
    {
        startup_script = pStartup_script;
    }

    public void setTemplate(String pTemplate)
    {
        this.template = pTemplate;
    }

    /** 管理口是否提供 OpenAPI 文档（{@code openapi=ON}）：GET /openapi 与 /swagger。 */
    public boolean isOpenapiEnabled()
    {
        return "ON".equals(openapi);
    }

    public String getOpenapi()
    {
        return openapi;
    }

    public void setOpenapi(String pOpenapi)
    {
        if (pOpenapi.trim().equalsIgnoreCase("ON") || pOpenapi.trim().equalsIgnoreCase("OFF")) {
            openapi = pOpenapi.trim().toUpperCase();
        }
        else
        {
            throw new ServerException("[SERVER] Invalid config of openapi [" + pOpenapi + "]. ON or OFF only.");
        }
    }

    public void setSqlHistory(String pSQLHistory)
    {
        if (pSQLHistory.trim().equalsIgnoreCase("ON") || (pSQLHistory.trim().equalsIgnoreCase("OFF"))) {
            sqlHistory = pSQLHistory.trim().toUpperCase();
        }
        else
        {
            throw new ServerException("[SERVER] Invalid config of sqlHistory. ON or OFF only.");
        }
    }

    public void setSqlHistoryStats(String pSqlHistoryStats)
    {
        if (pSqlHistoryStats.trim().equalsIgnoreCase("ON") || pSqlHistoryStats.trim().equalsIgnoreCase("OFF")) {
            sqlHistoryStats = pSqlHistoryStats.trim().toUpperCase();
        }
        else
        {
            throw new ServerException("[SERVER] Invalid config of sqlHistoryStats. ON or OFF only.");
        }
    }

    public void setDataServiceHistory(String val)
    {
        if (val.trim().equalsIgnoreCase("ON") || (val.trim().equalsIgnoreCase("OFF"))) {
            data_service_history = val.trim().toUpperCase();
        }
        else
        {
            throw new ServerException("[SERVER] Invalid config of data_service_history. ON or OFF only.");
        }
    }
    public void setLocale(String pLocale) throws ServerException
    {
        if (pLocale == null || pLocale.isEmpty())
        {
            locale = Locale.getDefault();
        }
        else
        {
            try
            {
                locale = Utils.toLocale(pLocale);
            }
            catch (IllegalArgumentException ignored)
            {
                throw new ServerException(
                        Utils.getMessage("SLACKERDB-00005", "locale", pLocale)
                );
            }
        }
    }

    public void setDaemon(String pDaemonMode) throws ServerException {
        if (pDaemonMode.trim().equalsIgnoreCase("true"))
        {
            daemonMode = true;
        } else if (pDaemonMode.trim().equalsIgnoreCase("false"))
        {
            daemonMode = false;
        }
        else {
            throw new ServerException("Invalid daemon mode parameter. true/false only.");
        }
    }

    public void setClient_timeout(String pClient_Timeout) throws ServerException {
        int  temp_client_timeout;
        try {
            temp_client_timeout = Integer.parseInt(pClient_Timeout);
        }
        catch (NumberFormatException ignored)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "client_timeout", pClient_Timeout)
            );
        }
        if (temp_client_timeout <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "client_timeout", pClient_Timeout)
            );
        }
        this.setClient_timeout(temp_client_timeout);
    }

    public void setClient_timeout(int pClient_Timeout) throws ServerException {
        if (pClient_Timeout <= 0)
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "client_timeout", pClient_Timeout)
            );
        }
        client_timeout = pClient_Timeout;
    }

    public void setAccess_mode(String pAccessMode) throws ServerException
    {
        if (!pAccessMode.equalsIgnoreCase("READ_WRITE") && !pAccessMode.equalsIgnoreCase("READ_ONLY"))
        {
            throw new ServerException(
                    Utils.getMessage("SLACKERDB-00005", "access_mode", pAccessMode)
            );
        }
        access_mode = pAccessMode;
    }

    public void setPid(String pPid)
    {
        pid = pPid;
    }

    public void setDataServiceSchema(String val)
    {
        this.data_service_schema = val;
    }

    public String getData_service_schema()
    {
        return this.data_service_schema;
    }

    public void setDataEncrypt(String val)
    {
        if (val.trim().equalsIgnoreCase("true") || (val.trim().equalsIgnoreCase("false"))) {
            data_encrypt = Boolean.parseBoolean(val.trim().toLowerCase());
        }
        else
        {
            throw new ServerException("[SERVER] Invalid config of data_encrypt. true or false only.");
        }
    }

    public void setDataEncrypt(boolean val)
    {
        data_encrypt = val;
    }

    public boolean getDataEncrypt()
    {
        return data_encrypt;
    }

    public void setPlugins_dir(String val)
    {
        this.plugins_dir = val;
    }

    public String getPlugins_dir()
    {
        return this.plugins_dir;
    }

    /** MCP {@code run_sql} 不带 {@code max_rows} 时最多返回的行数；{@code 0} 表示不限。 */
    public void setMcpMaxRows(String val)
    {
        try {
            int rows = Integer.parseInt(val.trim());
            if (rows < 0) {
                throw new NumberFormatException();
            }
            this.mcp_max_rows = rows;
        } catch (RuntimeException e) {
            throw new ServerException("Invalid mcp_max_rows [" + val + "]: expected 0 (no limit) or a positive integer.");
        }
    }

    public int getMcpMaxRows()
    {
        return this.mcp_max_rows;
    }

    /** {@code ALL}：每个数据服务都是一个 MCP 工具；{@code NONE}：只能用 {@code call_service} 调用。 */
    public void setMcpServiceTools(String val)
    {
        String normalized = val == null ? "" : val.trim().toUpperCase(java.util.Locale.ROOT);
        if (!normalized.equals("ALL") && !normalized.equals("NONE")) {
            throw new ServerException("Invalid mcp_service_tools [" + val + "]: expected ALL or NONE.");
        }
        this.mcp_service_tools = normalized;
    }

    public String getMcpServiceTools()
    {
        return this.mcp_service_tools;
    }

    public void setMcpConfig(String val)
    {
        this.mcp_config = val;
    }

    public String getMcpConfig()
    {
        return this.mcp_config;
    }

    public void setMcpLlmServer(String val)
    {
        this.mcp_llm_server = val;
    }

    public String getMcpLlmServer()
    {
        return this.mcp_llm_server;
    }

    public void setMcpLlmKey(String val) {
        this.mcp_llm_key = val;
    }

    public String getMcpLlmKey() {
        return this.mcp_llm_key;
    }

    public String getSocket() {
        return socket;
    }

    public void setSocket(String socket) {
        this.socket = socket;
    }

    public String getQuackAddr() {
        return quack_addr;
    }

    public void setQuackAddr(String quack_addr) {
        this.quack_addr = quack_addr;
    }

    public String getQuackToken() {
        return quack_token;
    }

    /**
     * 设置 Quack 认证令牌。
     *
     * <p>空值（或未配置）表示不指定 token，由 DuckDB 在启动时随机生成；非空值直接
     * 作为 {@code quack_serve} 的 {@code token} 参数，长度不足 4 个字符时在此处
     * 直接报错，而不是等到启动 SQL 执行失败。</p>
     */
    public void setQuackToken(String quackToken) {
        if (quackToken == null) {
            quack_token = this.default_quack_token;
            return;
        }
        String token = quackToken.trim();
        if (token.isEmpty()) {
            quack_token = this.default_quack_token;
            return;
        }
        if (token.length() < QUACK_TOKEN_MIN_LENGTH) {
            throw new ServerException(
                    "SLACKERDB-00005",
                    Utils.getMessage("SLACKERDB-00005", "quack_token", quackToken)
            );
        }
        quack_token = token;
    }
}
