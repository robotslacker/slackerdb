package org.slackerdb.plugins.mysqlconnector;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.lmax.disruptor.dsl.Disruptor;
import io.javalin.Javalin;
import io.javalin.http.Context;
import org.pf4j.PluginWrapper;
import org.slackerdb.plugin.DBPlugin;
import org.slf4j.Logger;
import com.lmax.disruptor.util.DaemonThreadFactory;

import java.sql.Connection;
import java.sql.Statement;
import java.sql.ResultSet;
import java.sql.PreparedStatement;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Duckdb MYSQL 同步
 */
public class DuckdbMysqlConnector extends DBPlugin {
    private final ConcurrentHashMap<String, SyncEngineManager> syncManagerList = new ConcurrentHashMap<>();

    /**
     * 注册消息处理回调，启动同步管理器
     *
     */
    public DuckdbMysqlConnector(PluginWrapper wrapper) {
        super(wrapper);
    }

    private void processEvent(BinlogEvent event, long seq, boolean end)
    {
        String rawJson = event.getValue();
        if (rawJson == null || rawJson.isEmpty()) return;

        String syncerName = event.getSyncerName();
        if (syncerName == null) {
            System.err.println("Event has no syncer name");
            return;
        }

        // 获取同步引擎管理器
        SyncEngineManager manager = syncManagerList.get(syncerName);
        if (manager == null) {
            System.err.println("No manager found for syncer: " + syncerName);
            return;
        }

        List<StartEngineRequest.RuleInfo> rules = manager.getRules();
        if (rules == null || rules.isEmpty()) {
            System.err.println("No rules found for syncer: " + syncerName);
            return;
        }

        // 解析JSON
        JSONObject root = JSON.parseObject(rawJson);
        JSONObject payload = root.getJSONObject("payload");
        if (payload == null) return;

        // 检查是否是事务元数据（有status字段）
        if (payload.containsKey("status")) {
            // 事务事件，不过滤，直接处理（目前仅打印）
            String status = payload.getString("status");
            String txId = payload.getString("id");
            System.out.println("Transaction event: " + status + " TXID: " + txId + " [Syncer: " + syncerName + "]");
            return;
        }

        // 检查是否是数据变更（有op字段）
        if (payload.containsKey("op")) {
            JSONObject source = payload.getJSONObject("source");
            if (source == null) return;

            String db = source.getString("db");
            String table = source.getString("table");
            String dbTable = db + "." + table;
            String op = payload.getString("op");

            // 遍历所有规则，找到第一个匹配的
            StartEngineRequest.RuleInfo matchedRule = null;
            for (StartEngineRequest.RuleInfo rule : rules) {
                if (rule.source_pattern == null || rule.source_pattern.isEmpty() || rule.source_pattern.equals("*")) {
                    matchedRule = rule;
                    break;
                }
                try {
                    if (dbTable.matches(rule.source_pattern)) {
                        matchedRule = rule;
                        break;
                    }
                } catch (Exception e) {
                    System.err.println("Invalid source pattern: " + rule.source_pattern + " for rule: " + rule.rule_name);
                }
            }

            if (matchedRule != null) {
                // 匹配成功，处理事件
                System.out.println("Process event: [" + op + "] " + dbTable +
                                 " [Syncer: " + syncerName + ", Rule: " + matchedRule.rule_name +
                                 ", Target: " + matchedRule.target_pattern + "]");
                // TODO: 实际处理逻辑，如写入目标数据库，使用target_pattern确定目标表
            } else {
                // 不匹配任何规则，丢弃事件
                System.out.println("Discard event: [" + op + "] " + dbTable +
                                 " does not match any source pattern [Syncer: " + syncerName + "]");
            }
        } else {
            // 其他类型事件
            System.out.println("Unknown event type: " + payload.keySet() + " [Syncer: " + syncerName + "]");
        }
    }

    @Override
    protected void onStart() {
        Logger logger = this.getLogger();

        try {
            logger.info("[DB-Syncer] Starting ...");

            // 在数据库中创建同步点的配置
            Connection conn = this.getDbConnection();
            String sql = """
                    CREATE SCHEMA IF NOT EXISTS sysaux;
                    
                    CREATE TABLE IF NOT EXISTS sysaux.v$dbsyncer
                    (
                        syncer_type     VARCHAR,
                        syncer_name     VARCHAR PRIMARY KEY,
                        syncer_source   VARCHAR,
                        auto            BOOLEAN,
                        enabled         BOOLEAN,
                        status          VARCHAR,
                        create_time     TIMESTAMP,
                        update_time     TIMESTAMP
                    );
                    COMMENT ON TABLE sysaux.v$dbsyncer IS '数据库同步器配置';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.syncer_type IS '同步类型(MYSQL,POSTGRES,...)';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.syncer_name IS '同步名称';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.syncer_source IS '同步数据源配置';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.auto IS '是否自动启动';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.enabled IS '是否启用';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.status IS '同步器状态. CREATED, RUNNING, STOPPED, FAILED';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.create_time IS '创建时间';
                    COMMENT ON COLUMN sysaux.v$dbsyncer.update_time IS '更新时间';
                    
                    CREATE TABLE IF NOT EXISTS sysaux.v$dbsyncer_rule
                    (
                        syncer_name     VARCHAR,
                        rule_name       VARCHAR,
                        source_pattern  VARCHAR,
                        target_pattern  VARCHAR,
                        enabled         BOOLEAN,
                        status          VARCHAR,
                        offset_data     VARCHAR,
                        create_time     TIMESTAMP,
                        update_time     TIMESTAMP
                    );
                    
                    COMMENT ON TABLE sysaux.v$dbsyncer_rule IS '数据库同步器-规则配置';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.syncer_name IS '同步名称';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.rule_name IS '规则名称';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.source_pattern IS '源数据表规则配置';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.target_pattern IS '目标数据表规则配置';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.enabled IS '是否启用';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.offset_data IS '上次同步偏移信息';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.status IS '运行状态. CREATED, RUNNING, STOPPED, FAILED';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.create_time IS '创建时间';
                    COMMENT ON COLUMN sysaux.v$dbsyncer_rule.update_time IS '更新时间';
                    
                    """;
            Statement stmt = conn.createStatement();
            stmt.execute(sql);
            conn.commit();

            // 启动并注册外部服务
            Javalin    app = this.getJavalinApp();

            // 状态查看
            app.get("/plugin/syncer/status", this::processEngineStatus);
            app.get("/plugin/syncer/{rule_name}/status", this::processEngineStatus);

            // 启动
            app.post("/plugin/syncer/start", this::processEngineStart);
            app.post("/plugin/syncer/{rule_name}/start", this::processEngineStart);

            // 停止
            app.post("/plugin/syncer/stop", this::processEngineStop);
            app.post("/plugin/syncer/{rule_name}/stop", this::processEngineStop);

            // 创建、删除、设置
            app.post("/plugin/syncer/create", this::processEngineCreate);
            app.post("/plugin/syncer/{syncer_name}/delete", this::processEngineDelete);
            app.post("/plugin/syncer/{syncer_name}/set", this::processEngineSet);
            app.post("/plugin/syncer/{syncer_name}/role/createrole", this::processEngineRoleCreate);
            app.post("/plugin/syncer/{syncer_name}/role/{rule_name}/delete", this::processEngineRoleDelete);
            app.post("/plugin/syncer/{syncer_name}/role/{rule_name}/set", this::processEngineRoleSet);

            // 从数据库中检索需要自动同步的信息，随后依次调用startEngine
            sql = """
                    SELECT d.syncer_name, d.syncer_type, d.syncer_source as rule_source, d.auto,
                           r.rule_name, r.source_pattern as rule_pattern, r.target_pattern, r.offset_data, r.status
                    FROM sysaux.v$dbsyncer d
                    JOIN sysaux.v$dbsyncer_rule r ON d.syncer_name = r.syncer_name
                    WHERE d.auto = true
                    AND r.status IN ('CREATED', 'STOPPED')
                    AND d.enabled = true
                    AND r.enabled = true
                    ORDER BY d.syncer_name, r.rule_name
                """;
            stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery(sql);

            // 按syncer分组收集规则
            Map<String, StartEngineRequest> syncerMap = new HashMap<>();
            Map<String, List<StartEngineRequest.RuleInfo>> ruleMap = new HashMap<>();

            while (rs.next())
            {
                String syncerName = rs.getString("syncer_name");
                String ruleName = rs.getString("rule_name");

                // 创建或获取syncer请求
                if (!syncerMap.containsKey(syncerName)) {
                    StartEngineRequest syncerRequest = new StartEngineRequest();
                    syncerRequest.syncer_name = syncerName;
                    syncerRequest.syncer_type = rs.getString("syncer_type");
                    syncerRequest.rule_source = rs.getString("rule_source");
                    syncerRequest.auto = rs.getBoolean("auto");
                    // 使用第一个规则的rule_name作为主要标识（向后兼容）
                    syncerRequest.rule_name = ruleName;
                    syncerMap.put(syncerName, syncerRequest);
                    ruleMap.put(syncerName, new ArrayList<>());
                }

                // 添加规则信息
                StartEngineRequest.RuleInfo ruleInfo = new StartEngineRequest.RuleInfo();
                ruleInfo.rule_name = ruleName;
                ruleInfo.source_pattern = rs.getString("rule_pattern");
                ruleInfo.target_pattern = rs.getString("target_pattern");
                ruleInfo.offset_data = rs.getString("offset_data");
                ruleInfo.status = rs.getString("status");
                ruleInfo.enabled = true;

                ruleMap.get(syncerName).add(ruleInfo);
            }
            rs.close();
            stmt.close();

            // 为每个syncer启动引擎
            for (String syncerName : syncerMap.keySet()) {
                StartEngineRequest syncerRequest = syncerMap.get(syncerName);
                syncerRequest.rules = ruleMap.get(syncerName);
                // 设置第一个规则的offset_data（暂定）
                if (!syncerRequest.rules.isEmpty()) {
                    syncerRequest.offset_data = syncerRequest.rules.get(0).offset_data;
                }
                // 启动同步
                startEngine(syncerRequest);
            }

            logger.info("[DB-Syncer] Started successful.");
        }
        catch (Exception ex)
        {
            logger.error("[DB-Syncer] Start failed. ", ex);
        }
    }

    // 解析请求中的连接字符串
    private Properties parseConnectionConfig(String ruleSource, String syncerType) {
        // 验证syncerType
        if (!"MYSQL".equalsIgnoreCase(syncerType) && !"POSTGRES".equalsIgnoreCase(syncerType)) {
            throw new IllegalArgumentException("Unsupported syncer type: " + syncerType + ". Must be MYSQL or POSTGRES.");
        }
        Properties connectionProps = new Properties();
        try {
            // 尝试解析为JSON
            JSONObject json = JSON.parseObject(ruleSource);

            if ("MYSQL".equalsIgnoreCase(syncerType)) {
                connectionProps.put("database.hostname", json.getString("hostname"));
                connectionProps.put("database.port", json.getString("port"));
                connectionProps.put("database.user", json.getString("user"));
                connectionProps.put("database.password", json.getString("password"));
                connectionProps.put("database.server.id", json.getString("serverId"));
                connectionProps.put("database.include.list", json.getString("database"));
            } else if ("POSTGRES".equalsIgnoreCase(syncerType)) {
                connectionProps.put("database.hostname", json.getString("hostname"));
                connectionProps.put("database.port", json.getString("port"));
                connectionProps.put("database.user", json.getString("user"));
                connectionProps.put("database.password", json.getString("password"));
                connectionProps.put("database.dbname", json.getString("database"));
                // PostgreSQL 特定参数
                connectionProps.put("plugin.name", "pgoutput");
                connectionProps.put("slot.name", json.getString("slotName") != null ? json.getString("slotName") : "debezium_slot");
                connectionProps.put("publication.name", json.getString("publicationName") != null ? json.getString("publicationName") : "debezium_publication");
                // 架构包含列表
                if (json.containsKey("schema.include.list")) {
                    connectionProps.put("schema.include.list", json.getString("schema.include.list"));
                }
            }

            // 可选参数
            if (json.containsKey("topic.prefix")) {
                connectionProps.put("topic.prefix", json.getString("topic.prefix"));
            }
        } catch (Exception e) {
            // 如果不是JSON，使用默认值
            System.err.println("Failed to parse rule_source as JSON, using default values: " + e.getMessage());

            if ("MYSQL".equalsIgnoreCase(syncerType)) {
                connectionProps.put("database.hostname", "localhost");
                connectionProps.put("database.port", "3306");
                connectionProps.put("database.user", "root");
                connectionProps.put("database.password", "");
                connectionProps.put("database.server.id", "1001");
                connectionProps.put("database.include.list", "");
            } else if ("POSTGRES".equalsIgnoreCase(syncerType)) {
                connectionProps.put("database.hostname", "localhost");
                connectionProps.put("database.port", "5432");
                connectionProps.put("database.user", "postgres");
                connectionProps.put("database.password", "");
                connectionProps.put("database.dbname", "postgres");
                connectionProps.put("plugin.name", "pgoutput");
                connectionProps.put("slot.name", "debezium_slot");
                connectionProps.put("publication.name", "debezium_publication");
            }
        }
        return connectionProps;
    }

    private void startEngine(StartEngineRequest startEngineRequest) throws Exception
    {
        // 使用syncer_name作为键
        String syncerKey = startEngineRequest.syncer_name != null ?
                          startEngineRequest.syncer_name : startEngineRequest.rule_name;

        SyncEngineManager syncEngineManager;

        if (syncManagerList.containsKey(syncerKey))
        {
            syncEngineManager = syncManagerList.get(syncerKey);
            // 更新规则列表
            syncEngineManager.setRules(startEngineRequest.rules);
        }
        else
        {
            // 初始化 Disruptor
            Disruptor<BinlogEvent> disruptor = new Disruptor<>(
                    BinlogEvent::new, 1024, DaemonThreadFactory.INSTANCE);
            // 处理BinLog消息
            disruptor.handleEventsWith(this::processEvent);
            // 启动队列服务
            disruptor.start();

            // 初始化引擎管理器
            syncEngineManager = new SyncEngineManager(disruptor.getRingBuffer());
            syncEngineManager.setDisruptor(disruptor);
            syncEngineManager.setRules(startEngineRequest.rules);

            // 添加到同步引擎的列表
            syncManagerList.put(syncerKey, syncEngineManager);
        }

        // 启动引擎
        Properties props = new Properties();
        // 写入debezium必须的参数
        // schemas.enable=false: 禁用schema信息，减少payload大小
        props.putIfAbsent("schemas.enable", "false");
        // provide.transaction.metadata=true: 必须开启，否则收不到 BEGIN/END 事务元数据
        props.putIfAbsent("provide.transaction.metadata", "true");

        // 设置位点存储为文件
        Path tempDir = Paths.get(System.getProperty("java.io.tmpdir"));
        Files.createDirectories(tempDir);
        Path offsetFile = tempDir.resolve(startEngineRequest.rule_name + ".offset.json");

        // 检查点处理：如果有有效的offset_data，则使用检查点，否则从头开始
        boolean hasValidOffset = false;
        if (startEngineRequest.offset_data != null && !startEngineRequest.offset_data.isEmpty()) {
            try {
                // 验证offset_data是否为有效的JSON
                JSON.parseObject(startEngineRequest.offset_data);
                // 写入offset文件
                Files.writeString(offsetFile, startEngineRequest.offset_data);
                hasValidOffset = true;
                System.out.println("[DB-Syncer] Using existing checkpoint for syncer: " + startEngineRequest.rule_name);
            } catch (Exception e) {
                System.err.println("[DB-Syncer] Invalid offset_data, starting from beginning: " + e.getMessage());
                hasValidOffset = false;
                // 创建空的offset文件，让Debezium从头开始
                Files.writeString(offsetFile, "{}");
            }
        } else {
            System.out.println("[DB-Syncer] No checkpoint found, starting from beginning for syncer: " + startEngineRequest.rule_name);
            // 创建空的offset文件，让Debezium从头开始
            Files.writeString(offsetFile, "{}");
        }

        props.putIfAbsent("offset.storage", "org.apache.kafka.connect.storage.FileOffsetBackingStore");
        // offset.storage: 使用文件存储偏移量
        props.putIfAbsent("offset.storage.file.filename", offsetFile.toString());

        // 设置 Schema 历史记录为内存
        // schema.history.internal: 使用内存存储schema历史，重启后需要重新快照
        props.putIfAbsent("schema.history.internal", "io.debezium.relational.history.MemorySchemaHistory");

        // 根据数据库类型设置不同的连接器和参数
        String syncerType = startEngineRequest.syncer_type != null ?
                           startEngineRequest.syncer_type.toUpperCase() : "MYSQL";

        // 设置公共参数
        props.put("name", startEngineRequest.rule_name);

        // 数据库特定配置
        Properties dbConfig = parseConnectionConfig(startEngineRequest.rule_source, syncerType);

        if ("MYSQL".equals(syncerType)) {
            props.put("connector.class", "io.debezium.connector.mysql.MySqlConnector");
            props.putIfAbsent("database.history", "io.debezium.relational.history.MemoryDatabaseHistory");

            // MySQL 特定参数
            props.put("database.hostname", dbConfig.getProperty("database.hostname"));
            props.put("database.port", dbConfig.getProperty("database.port"));
            props.put("database.user", dbConfig.getProperty("database.user"));
            props.put("database.password", dbConfig.getProperty("database.password"));
            props.put("database.server.id", dbConfig.getProperty("database.server.id"));
            props.put("database.include.list", dbConfig.getProperty("database.include.list"));

            // 如果没有检查点，设置从头开始（对于MySQL是snapshot.mode=initial）
            if (!hasValidOffset) {
                props.put("snapshot.mode", "initial");
            } else {
                props.put("snapshot.mode", "never"); // 有检查点时不进行快照
            }

        } else if ("POSTGRES".equals(syncerType)) {
            props.put("connector.class", "io.debezium.connector.postgresql.PostgresConnector");

            // PostgreSQL 特定参数
            props.put("database.hostname", dbConfig.getProperty("database.hostname"));
            props.put("database.port", dbConfig.getProperty("database.port"));
            props.put("database.user", dbConfig.getProperty("database.user"));
            props.put("database.password", dbConfig.getProperty("database.password"));
            props.put("database.dbname", dbConfig.getProperty("database.dbname"));
            props.put("plugin.name", dbConfig.getProperty("plugin.name"));
            props.put("slot.name", dbConfig.getProperty("slot.name"));
            props.put("publication.name", dbConfig.getProperty("publication.name"));

            if (dbConfig.containsKey("schema.include.list")) {
                props.put("schema.include.list", dbConfig.getProperty("schema.include.list"));
            }

            // PostgreSQL 复制槽相关
            props.put("slot.drop.on.stop", "false");
            props.put("publication.autocreate.mode", "filtered");

            // 如果没有检查点，设置从头开始（对于PostgreSQL是snapshot.mode=initial）
            if (!hasValidOffset) {
                props.put("snapshot.mode", "initial");
            } else {
                props.put("snapshot.mode", "never"); // 有检查点时不进行快照
            }

        } else {
            throw new IllegalArgumentException("Unsupported syncer type: " + syncerType);
        }

        // 公共可选参数
        if (dbConfig.containsKey("topic.prefix")) {
            props.put("topic.prefix", dbConfig.getProperty("topic.prefix"));
        } else {
            props.putIfAbsent("topic.prefix", startEngineRequest.rule_name);
        }

        // 启动引擎
        syncEngineManager.setStartEngineRequest(startEngineRequest);
        syncEngineManager.setOffsetFilePath(offsetFile.toString());
        syncEngineManager.startEngine(props);

        // 检查点文件由Debezium维护，用于持久化偏移量

        // 标记数据库状态
        Connection dbConn = this.getDbConnection();
        String sql = """
                UPDATE  sysaux.v$dbsyncer_rule
                SET     status = ?,
                        update_time = CURRENT_TIMESTAMP
                WHERE   syncer_name = ?
                AND     enabled = true
            """;
        PreparedStatement pStmt = dbConn.prepareStatement(sql);
        pStmt.setString(1, "RUNNING");
        String syncerName = startEngineRequest.syncer_name != null ?
                           startEngineRequest.syncer_name : startEngineRequest.rule_name;
        pStmt.setString(2, syncerName);
        pStmt.executeUpdate();
        dbConn.commit();
        pStmt.close();
    }

    // 处理引擎启动
    private void processEngineStart(Context ctx)
    {
        try {
            // 获取日志句柄
            Logger logger = this.getLogger();
            Connection dbConn = this.getDbConnection();
            String sql;
            if (ctx.pathParam("rule_name").isEmpty()) {
                // 从数据库中检索需要自动同步的信息，随后依次调用startEngine
                // 按syncer分组启动
                sql = """
                            SELECT d.syncer_name, d.syncer_type, d.syncer_source as rule_source, d.auto,
                                   r.rule_name, r.source_pattern as rule_pattern, r.target_pattern, r.offset_data, r.status
                            FROM sysaux.v$dbsyncer d
                            JOIN sysaux.v$dbsyncer_rule r ON d.syncer_name = r.syncer_name
                            WHERE d.auto = true
                            AND r.status IN ('CREATED', 'STOPPED')
                            AND d.enabled = true
                            AND r.enabled = true
                            ORDER BY d.syncer_name, r.rule_name
                        """;
                Statement stmt = dbConn.createStatement();
                ResultSet rs = stmt.executeQuery(sql);

                // 按syncer分组收集规则
                Map<String, StartEngineRequest> syncerMap = new HashMap<>();
                Map<String, List<StartEngineRequest.RuleInfo>> ruleMap = new HashMap<>();

                while (rs.next()) {
                    String syncerName = rs.getString("syncer_name");
                    String ruleName = rs.getString("rule_name");

                    // 创建或获取syncer请求
                    if (!syncerMap.containsKey(syncerName)) {
                        StartEngineRequest syncerRequest = new StartEngineRequest();
                        syncerRequest.syncer_name = syncerName;
                        syncerRequest.syncer_type = rs.getString("syncer_type");
                        syncerRequest.rule_source = rs.getString("rule_source");
                        syncerRequest.auto = rs.getBoolean("auto");
                        // 使用第一个规则的rule_name作为主要标识（向后兼容）
                        syncerRequest.rule_name = ruleName;
                        syncerMap.put(syncerName, syncerRequest);
                        ruleMap.put(syncerName, new ArrayList<>());
                    }

                    // 添加规则信息
                    StartEngineRequest.RuleInfo ruleInfo = new StartEngineRequest.RuleInfo();
                    ruleInfo.rule_name = ruleName;
                    ruleInfo.source_pattern = rs.getString("rule_pattern");
                    ruleInfo.target_pattern = rs.getString("target_pattern");
                    ruleInfo.offset_data = rs.getString("offset_data");
                    ruleInfo.status = rs.getString("status");
                    ruleInfo.enabled = true;

                    ruleMap.get(syncerName).add(ruleInfo);
                }
                rs.close();
                stmt.close();

                // 为每个syncer启动引擎
                for (String syncerName : syncerMap.keySet()) {
                    StartEngineRequest syncerRequest = syncerMap.get(syncerName);
                    syncerRequest.rules = ruleMap.get(syncerName);
                    // 设置第一个规则的offset_data（暂定）
                    if (!syncerRequest.rules.isEmpty()) {
                        syncerRequest.offset_data = syncerRequest.rules.get(0).offset_data;
                    }
                    // 启动同步
                    logger.info("[DB-Syncer] Starting syncer {} ...", syncerName);
                    startEngine(syncerRequest);
                    logger.info("[DB-Syncer] Syncer {} started successful.", syncerName);
                }
            } else {
                // 从数据库中检索需要自动同步的信息，随后依次调用startEngine
                // 先根据rule_name找到syncer，然后获取该syncer的所有规则
                sql = """
                            SELECT d.syncer_name, d.syncer_type, d.syncer_source as rule_source, d.auto,
                                   r.rule_name, r.source_pattern as rule_pattern, r.target_pattern, r.offset_data, r.status
                            FROM sysaux.v$dbsyncer d
                            JOIN sysaux.v$dbsyncer_rule r ON d.syncer_name = r.syncer_name
                            WHERE d.auto = true
                            AND r.status IN ('CREATED', 'STOPPED')
                            AND d.enabled = true
                            AND r.enabled = true
                            AND d.syncer_name = (SELECT syncer_name FROM sysaux.v$dbsyncer_rule WHERE rule_name = {rule_name})
                            ORDER BY d.syncer_name, r.rule_name
                        """;
                sql = sql.replace("{rule_name}", ctx.pathParam("rule_name"));
                Statement stmt = dbConn.createStatement();
                ResultSet rs = stmt.executeQuery(sql);

                // 按syncer分组收集规则
                Map<String, StartEngineRequest> syncerMap = new HashMap<>();
                Map<String, List<StartEngineRequest.RuleInfo>> ruleMap = new HashMap<>();

                while (rs.next()) {
                    String syncerName = rs.getString("syncer_name");
                    String ruleName = rs.getString("rule_name");

                    // 创建或获取syncer请求
                    if (!syncerMap.containsKey(syncerName)) {
                        StartEngineRequest syncerRequest = new StartEngineRequest();
                        syncerRequest.syncer_name = syncerName;
                        syncerRequest.syncer_type = rs.getString("syncer_type");
                        syncerRequest.rule_source = rs.getString("rule_source");
                        syncerRequest.auto = rs.getBoolean("auto");
                        // 使用第一个规则的rule_name作为主要标识（向后兼容）
                        syncerRequest.rule_name = ruleName;
                        syncerMap.put(syncerName, syncerRequest);
                        ruleMap.put(syncerName, new ArrayList<>());
                    }

                    // 添加规则信息
                    StartEngineRequest.RuleInfo ruleInfo = new StartEngineRequest.RuleInfo();
                    ruleInfo.rule_name = ruleName;
                    ruleInfo.source_pattern = rs.getString("rule_pattern");
                    ruleInfo.target_pattern = rs.getString("target_pattern");
                    ruleInfo.offset_data = rs.getString("offset_data");
                    ruleInfo.status = rs.getString("status");
                    ruleInfo.enabled = true;

                    ruleMap.get(syncerName).add(ruleInfo);
                }
                rs.close();
                stmt.close();

                // 为每个syncer启动引擎
                for (String syncerName : syncerMap.keySet()) {
                    StartEngineRequest syncerRequest = syncerMap.get(syncerName);
                    syncerRequest.rules = ruleMap.get(syncerName);
                    // 设置第一个规则的offset_data（暂定）
                    if (!syncerRequest.rules.isEmpty()) {
                        syncerRequest.offset_data = syncerRequest.rules.get(0).offset_data;
                    }
                    // 启动同步
                    logger.info("[DB-Syncer] Starting syncer {} ...", syncerName);
                    startEngine(syncerRequest);
                    logger.info("[DB-Syncer] Syncer {} started successful.", syncerName);
                }
                ctx.json(Map.of("retCode", 0, "retMsg", "Syncer engine start successful"));
            }
        }
        catch (Exception exception)
        {
            ctx.json(Map.of("retCode", -1, "retMsg", "Syncer engine start failed. " + exception.getMessage()));
        }
    }

    // 处理引擎停止
    private void processEngineStop(Context ctx)
    {
        try {
            String ruleName = ctx.pathParam("rule_name");

            if (ruleName.isEmpty()) {
                // 停止所有的同步配置
                for (String s : syncManagerList.keySet()) {
                    SyncEngineManager manager = syncManagerList.get(s);
                    if (manager.isRunning()) {
                        manager.stopEngine();
                        // 保存offset到数据库
                        String offsetFilePath = manager.getOffsetFilePath();
                        if (offsetFilePath != null) {
                            saveOffsetToDatabase(manager.getSyncerName(), offsetFilePath);
                        }
                        // 标记数据库状态
                        Connection dbConn = this.getDbConnection();
                        String sql = """
                            UPDATE  sysaux.v$dbsyncer_rule
                            SET     status = ?,
                                    update_time = CURRENT_TIMESTAMP
                            WHERE   rule_name = ?
                        """;
                        PreparedStatement pStmt = dbConn.prepareStatement(sql);
                        pStmt.setString(1, "STOPPED");
                        pStmt.setString(2, manager.getStartEngineRequest().rule_name);
                        pStmt.executeUpdate();
                        dbConn.commit();
                        pStmt.close();
                    }
                }
                ctx.json(Collections.singletonMap("message", "All sync configs stopped"));
            } else {
                // 停止指定的同步配置
                if (!syncManagerList.containsKey(ruleName))
                {
                    ctx.json(Map.of("retCode", -1, "retMsg", "Syncer " + ruleName + " does not exist!"));
                    return;
                }
                SyncEngineManager manager = syncManagerList.get(ruleName);
                if (manager.isRunning()) {
                    manager.stopEngine();
                    // 保存offset到数据库
                    String offsetFilePath = manager.getOffsetFilePath();
                    if (offsetFilePath != null) {
                        saveOffsetToDatabase(manager.getSyncerName(), offsetFilePath);
                    }
                    // 标记数据库状态
                    Connection dbConn = this.getDbConnection();
                    String sql = """
                            UPDATE  sysaux.v$dbsyncer_rule
                            SET     status = ?,
                                    update_time = CURRENT_TIMESTAMP
                            WHERE   rule_name = ?
                        """;
                    PreparedStatement pStmt = dbConn.prepareStatement(sql);
                    pStmt.setString(1, "STOPPED");
                    pStmt.setString(2, ruleName);
                    pStmt.executeUpdate();
                    dbConn.commit();
                    pStmt.close();
                }
                ctx.json(Collections.singletonMap("message", "Sync config " + ruleName + " stopped"));
            }
        } catch (Exception e) {
            ctx.status(500).json(Collections.singletonMap("error", e.getMessage()));
        }
    }

    // 处理引擎的状态
    private void processEngineStatus(Context ctx)
    {
        List<JSONObject> ret = new ArrayList<>();
        try {
            String ruleName = ctx.pathParam("rule_name");
            Connection dbConn = this.getDbConnection();
            String sql;
            if (ruleName.isEmpty()) {
                sql = "SELECT r.rule_name, d.syncer_type, d.syncer_source as rule_source, r.source_pattern as rule_pattern, d.auto, r.offset_data, r.status, r.create_time, r.update_time FROM sysaux.v$dbsyncer d JOIN sysaux.v$dbsyncer_rule r ON d.syncer_name = r.syncer_name ORDER BY r.rule_name";
            } else {
                sql = "SELECT r.rule_name, d.syncer_type, d.syncer_source as rule_source, r.source_pattern as rule_pattern, d.auto, r.offset_data, r.status, r.create_time, r.update_time FROM sysaux.v$dbsyncer d JOIN sysaux.v$dbsyncer_rule r ON d.syncer_name = r.syncer_name WHERE r.rule_name = '" + ruleName + "'";
            }
            Statement stmt = dbConn.createStatement();
            ResultSet rs = stmt.executeQuery(sql);
            while (rs.next()) {
                JSONObject config = new JSONObject();
                config.put("id", rs.getString("rule_name"));
                config.put("syncer_type", rs.getString("syncer_type"));
                config.put("rule_name", rs.getString("rule_name"));
                config.put("rule_source", rs.getString("rule_source"));
                config.put("rule_pattern", rs.getString("rule_pattern"));
                config.put("auto", rs.getBoolean("auto"));
                config.put("offset_data", rs.getString("offset_data"));
                config.put("status", rs.getString("status"));
                config.put("create_time", rs.getTimestamp("create_time").toString());
                config.put("update_time", rs.getTimestamp("update_time").toString());
                ret.add(config);
            }
            rs.close();
            stmt.close();
            ctx.json(Map.of("retCode", 0, "data", ret));
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Query syncer engine status failed. " + e.getMessage()));
        }
    }

    // 处理创建同步配置
    private void processEngineCreate(Context ctx) {
        try {
            JSONObject body = JSON.parseObject(ctx.body());
            String syncerType = body.getString("syncer_type");
            String syncerName = body.getString("syncer_name");
            String syncerSource = body.getString("syncer_source");
            boolean auto = body.getBooleanValue("auto");
            boolean enabled = body.getBooleanValue("enabled", true);
            String status = body.getString("status");
            if (status == null || status.isEmpty()) {
                status = "CREATED";
            }

            Connection dbConn = this.getDbConnection();
            String sql = """
                    INSERT INTO sysaux.v$dbsyncer (syncer_type, syncer_name, syncer_source, auto, enabled, status, create_time, update_time)
                    VALUES (?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """;
            PreparedStatement pStmt = dbConn.prepareStatement(sql);
            pStmt.setString(1, syncerType);
            pStmt.setString(2, syncerName);
            pStmt.setString(3, syncerSource);
            pStmt.setBoolean(4, auto);
            pStmt.setBoolean(5, enabled);
            pStmt.setString(6, status);
            pStmt.executeUpdate();
            dbConn.commit();
            pStmt.close();

            ctx.json(Map.of("retCode", 0, "retMsg", "Syncer created successfully"));
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Failed to create syncer: " + e.getMessage()));
        }
    }

    // 处理删除同步配置
    private void processEngineDelete(Context ctx) {
        try {
            String syncerName = ctx.pathParam("syncer_name");
            Connection dbConn = this.getDbConnection();

            // 先删除相关规则
            String deleteRulesSql = "DELETE FROM sysaux.v$dbsyncer_rule WHERE syncer_name = ?";
            PreparedStatement pStmt1 = dbConn.prepareStatement(deleteRulesSql);
            pStmt1.setString(1, syncerName);
            pStmt1.executeUpdate();
            pStmt1.close();

            // 删除同步器配置
            String deleteSyncerSql = "DELETE FROM sysaux.v$dbsyncer WHERE syncer_name = ?";
            PreparedStatement pStmt2 = dbConn.prepareStatement(deleteSyncerSql);
            pStmt2.setString(1, syncerName);
            int rows = pStmt2.executeUpdate();
            pStmt2.close();
            dbConn.commit();

            if (rows > 0) {
                ctx.json(Map.of("retCode", 0, "retMsg", "Syncer deleted successfully"));
            } else {
                ctx.json(Map.of("retCode", -1, "retMsg", "Syncer not found"));
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Failed to delete syncer: " + e.getMessage()));
        }
    }

    // 处理设置（更新）同步配置
    private void processEngineSet(Context ctx) {
        try {
            String syncerName = ctx.pathParam("syncer_name");
            JSONObject body = JSON.parseObject(ctx.body());

            // 构建动态更新语句
            List<String> updates = new ArrayList<>();
            List<Object> params = new ArrayList<>();

            if (body.containsKey("syncer_type")) {
                updates.add("syncer_type = ?");
                params.add(body.getString("syncer_type"));
            }
            if (body.containsKey("syncer_source")) {
                updates.add("syncer_source = ?");
                params.add(body.getString("syncer_source"));
            }
            if (body.containsKey("auto")) {
                updates.add("auto = ?");
                params.add(body.getBoolean("auto"));
            }
            if (body.containsKey("enabled")) {
                updates.add("enabled = ?");
                params.add(body.getBoolean("enabled"));
            }
            if (body.containsKey("status")) {
                updates.add("status = ?");
                params.add(body.getString("status"));
            }

            if (updates.isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "No fields to update"));
                return;
            }

            updates.add("update_time = CURRENT_TIMESTAMP");

            Connection dbConn = this.getDbConnection();
            String sql = "UPDATE sysaux.v$dbsyncer SET " + String.join(", ", updates) + " WHERE syncer_name = ?";
            params.add(syncerName);

            PreparedStatement pStmt = dbConn.prepareStatement(sql);
            for (int i = 0; i < params.size(); i++) {
                Object param = params.get(i);
                if (param instanceof String) {
                    pStmt.setString(i + 1, (String) param);
                } else if (param instanceof Boolean) {
                    pStmt.setBoolean(i + 1, (Boolean) param);
                }
            }
            int rows = pStmt.executeUpdate();
            dbConn.commit();
            pStmt.close();

            if (rows > 0) {
                ctx.json(Map.of("retCode", 0, "retMsg", "Syncer updated successfully"));
            } else {
                ctx.json(Map.of("retCode", -1, "retMsg", "Syncer not found"));
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Failed to update syncer: " + e.getMessage()));
        }
    }

    // 处理引擎规则的添加
    private void processEngineRoleCreate(Context ctx) {
        try {
            String syncerName = ctx.pathParam("syncer_name");
            JSONObject body = JSON.parseObject(ctx.body());
            String ruleName = body.getString("rule_name");
            String sourcePattern = body.getString("source_pattern");
            String targetPattern = body.getString("target_pattern");
            boolean enabled = body.getBooleanValue("enabled", true);
            String status = body.getString("status");
            if (status == null || status.isEmpty()) {
                status = "CREATED";
            }
            String offsetData = body.getString("offset_data");

            Connection dbConn = this.getDbConnection();
            String sql = """
                    INSERT INTO sysaux.v$dbsyncer_rule (syncer_name, rule_name, source_pattern, target_pattern, enabled, status, offset_data, create_time, update_time)
                    VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """;
            PreparedStatement pStmt = dbConn.prepareStatement(sql);
            pStmt.setString(1, syncerName);
            pStmt.setString(2, ruleName);
            pStmt.setString(3, sourcePattern);
            pStmt.setString(4, targetPattern);
            pStmt.setBoolean(5, enabled);
            pStmt.setString(6, status);
            pStmt.setString(7, offsetData);
            pStmt.executeUpdate();
            dbConn.commit();
            pStmt.close();

            ctx.json(Map.of("retCode", 0, "retMsg", "Rule created successfully"));
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Failed to create rule: " + e.getMessage()));
        }
    }

    // 处理引擎规则的删除
    private void processEngineRoleDelete(Context ctx) {
        try {
            String syncerName = ctx.pathParam("syncer_name");
            String ruleName = ctx.pathParam("rule_name");

            Connection dbConn = this.getDbConnection();
            String sql = "DELETE FROM sysaux.v$dbsyncer_rule WHERE syncer_name = ? AND rule_name = ?";
            PreparedStatement pStmt = dbConn.prepareStatement(sql);
            pStmt.setString(1, syncerName);
            pStmt.setString(2, ruleName);
            int rows = pStmt.executeUpdate();
            dbConn.commit();
            pStmt.close();

            if (rows > 0) {
                ctx.json(Map.of("retCode", 0, "retMsg", "Rule deleted successfully"));
            } else {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rule not found"));
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Failed to delete rule: " + e.getMessage()));
        }
    }

    // 处理引擎规则的设置
    private void processEngineRoleSet(Context ctx) {
        try {
            String syncerName = ctx.pathParam("syncer_name");
            String ruleName = ctx.pathParam("rule_name");
            JSONObject body = JSON.parseObject(ctx.body());

            // 构建动态更新语句
            List<String> updates = new ArrayList<>();
            List<Object> params = new ArrayList<>();

            if (body.containsKey("source_pattern")) {
                updates.add("source_pattern = ?");
                params.add(body.getString("source_pattern"));
            }
            if (body.containsKey("target_pattern")) {
                updates.add("target_pattern = ?");
                params.add(body.getString("target_pattern"));
            }
            if (body.containsKey("enabled")) {
                updates.add("enabled = ?");
                params.add(body.getBoolean("enabled"));
            }
            if (body.containsKey("status")) {
                updates.add("status = ?");
                params.add(body.getString("status"));
            }
            if (body.containsKey("offset_data")) {
                updates.add("offset_data = ?");
                params.add(body.getString("offset_data"));
            }

            if (updates.isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "No fields to update"));
                return;
            }

            updates.add("update_time = CURRENT_TIMESTAMP");

            Connection dbConn = this.getDbConnection();
            String sql = "UPDATE sysaux.v$dbsyncer_rule SET " + String.join(", ", updates) + " WHERE syncer_name = ? AND rule_name = ?";
            params.add(syncerName);
            params.add(ruleName);

            PreparedStatement pStmt = dbConn.prepareStatement(sql);
            for (int i = 0; i < params.size(); i++) {
                Object param = params.get(i);
                if (param instanceof String) {
                    pStmt.setString(i + 1, (String) param);
                } else if (param instanceof Boolean) {
                    pStmt.setBoolean(i + 1, (Boolean) param);
                }
            }
            int rows = pStmt.executeUpdate();
            dbConn.commit();
            pStmt.close();

            if (rows > 0) {
                ctx.json(Map.of("retCode", 0, "retMsg", "Rule updated successfully"));
            } else {
                ctx.json(Map.of("retCode", -1, "retMsg", "Rule not found"));
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Failed to update rule: " + e.getMessage()));
        }
    }

    /**
     * Logic when the plugin stops.
     * Resources can be released here, connections closed, tasks stopped, etc.
     */
    protected void onStop() {
        // 停止所有运行中的同步引擎
        for (SyncEngineManager manager : syncManagerList.values()) {
            if (manager.isRunning()) {
                manager.stopEngine();
                // 保存offset到数据库
                String offsetFilePath = manager.getOffsetFilePath();
                if (offsetFilePath != null) {
                    saveOffsetToDatabase(manager.getSyncerName(), offsetFilePath);
                }
            }
        }
        // 清空管理器列表
        syncManagerList.clear();

        // 注意：这里不更新数据库状态，因为插件停止可能是临时的
        // 数据库状态保持原样，下次启动时会根据状态恢复
    }

    /**
     * Logic when the plugin is deleted.
     * Permanent cleanup operations can be performed here, such as deleting temporary files, unregistering entries, etc.
     */
    protected void onDelete() {}

    // ========== Lifecycle Hook Methods ==========

    /**
     * Executed before onStart().
     * Can be used for configuration initialization, environment validation, etc.
     */
    protected void beforeStart() {
        // Example: Check if dependent services are available
    }

    /**
     * Executed after onStart().
     * Can be used for post-startup notifications, status reporting, etc.
     */
    protected void afterStart() {
        // Example: Log successful plugin startup
    }

    /**
     * Executed before onStop().
     * Can be used for saving state, preparing for shutdown, etc.
     */
    protected void beforeStop() {
        // Example: Notify related components about impending shutdown
    }

    /**
     * Executed after onStop().
     * Can be used for final cleanup, resource release confirmation, etc.
     */
    protected void afterStop() {
        // Example: Confirm all resources have been released
    }

    /**
     * Executed before onDelete().
     * Can be used for data backup, delete operation confirmation, etc.
     */
    protected void beforeDelete() {
        // Example: Backup plugin data
    }

    /**
     * Executed after onDelete().
     * Can be used for post-deletion cleanup work.
     */
    protected void afterDelete() {
        // Example: Delete backup temporary files
    }

    // ========== Offset Management ==========

    /**
     * 读取offset文件内容并保存到数据库
     * @param syncerName 同步器名称
     * @param offsetFilePath offset文件路径
     */
    private void saveOffsetToDatabase(String syncerName, String offsetFilePath) {
        try {
            Path path = Paths.get(offsetFilePath);
            if (Files.exists(path)) {
                String offsetData = Files.readString(path);
                // 验证是否为有效JSON
                if (offsetData != null && !offsetData.isEmpty()) {
                    JSON.parseObject(offsetData); // 验证JSON格式
                    Connection dbConn = this.getDbConnection();
                    String sql = """
                            UPDATE sysaux.v$dbsyncer_rule
                            SET offset_data = ?,
                                update_time = CURRENT_TIMESTAMP
                            WHERE syncer_name = ?
                            """;
                    PreparedStatement pStmt = dbConn.prepareStatement(sql);
                    pStmt.setString(1, offsetData);
                    pStmt.setString(2, syncerName);
                    pStmt.executeUpdate();
                    dbConn.commit();
                    pStmt.close();
                    System.out.println("[DB-Syncer] Offset saved to database for syncer: " + syncerName);
                }
            }
        } catch (Exception e) {
            System.err.println("[DB-Syncer] Failed to save offset to database: " + e.getMessage());
        }
    }

    /**
     * 从offset文件读取内容
     * @param offsetFilePath offset文件路径
     * @return offset内容，如果文件不存在或读取失败则返回null
     */
    private String readOffsetFromFile(String offsetFilePath) {
        try {
            Path path = Paths.get(offsetFilePath);
            if (Files.exists(path)) {
                return Files.readString(path);
            }
        } catch (Exception e) {
            System.err.println("[DB-Syncer] Failed to read offset file: " + e.getMessage());
        }
        return null;
    }

    // ========== Standalone Running Support ==========

    /**
     * Create standalone plugin instance.
     * This method returns a plugin instance configured with a simulated PluginWrapper, suitable for testing and standalone execution.
     * Users need to manually set DBPluginContext and call start() method.
     *
     * @return Standalone plugin instance
     * @throws Exception if creation fails
     */
    public static DuckdbMysqlConnector standAloneInstance() throws Exception {
        return DBPlugin.Standalone.createInstance(DuckdbMysqlConnector.class);
    }
}
