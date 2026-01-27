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
        System.out.println("Queue received: " + event.getValue());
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
                    
                    CREATE OR REPLACE SEQUENCE sysaux.Seq_Syncer start with 1;
                    
                    CREATE TABLE IF NOT EXISTS sysaux.syncer_offsets
                    (
                        id              VARCHAR PRIMARY KEY default nextval('Seq_Syncer'),
                        syncer_type     VARCHAR,
                        rule_name       VARCHAR,
                        rule_source     VARCHAR,
                        rule_pattern    VARCHAR,
                        auto            BOOLEAN,
                        offset_data     VARCHAR,
                        status          VARCHAR,
                        create_time     TIMESTAMP,
                        update_time     TIMESTAMP
                    );
                    
                    COMMENT ON TABLE sysaux.syncer_offsets IS '数据库同步状态信息保持';
                    COMMENT ON COLUMN sysaux.syncer_offsets.id IS '自增序列';
                    COMMENT ON COLUMN sysaux.syncer_offsets.syncer_type IS '同步类型(MYSQL,POSTGRES)';
                    COMMENT ON COLUMN sysaux.syncer_offsets.rule_name IS '规则名称';
                    COMMENT ON COLUMN sysaux.syncer_offsets.rule_source IS '数据源信息。JDBC配置';
                    COMMENT ON COLUMN sysaux.syncer_offsets.auto IS '是否自动恢复';
                    COMMENT ON COLUMN sysaux.syncer_offsets.offset_data IS '上次同步偏移信息';
                    COMMENT ON COLUMN sysaux.syncer_offsets.status IS '运行状态. CREATED, RUNNING, STOPPED, FAILED';
                    COMMENT ON COLUMN sysaux.syncer_offsets.create_time IS '创建时间';
                    COMMENT ON COLUMN sysaux.syncer_offsets.update_time IS '更新时间';
                    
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
            app.post("/plugin/syncer/{rule_name}/delete", this::processEngineDelete);
            app.post("/plugin/syncer/{rule_name}/set", this::processEngineSet);

            // 从数据库中检索需要自动同步的信息，随后依次调用startEngine
            sql = """
                    SELECT * FROM sysaux.syncer_offsets
                    WHERE   auto = true
                    and     status IN ('CREATED', 'STOPPED');
                """;
            stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery(sql);
            while (rs.next())
            {
                StartEngineRequest startEngineRequest = new StartEngineRequest();
                startEngineRequest.rule_name = rs.getString("rule_name");
                startEngineRequest.rule_source = rs.getString("rule_source");
                startEngineRequest.rule_pattern = rs.getString("rule_pattern");
                startEngineRequest.auto = rs.getBoolean("auto");
                startEngineRequest.offset_data = rs.getString("offset_data");
                startEngineRequest.status = rs.getString("status");

                // 启动同步
                startEngine(startEngineRequest);

            }
            rs.close();
            stmt.close();

            logger.info("[DB-Syncer] Started successful.");
        }
        catch (Exception ex)
        {
            logger.error("[DB-Syncer] Start failed. ", ex);
        }
    }

    // 解析请求中的连接字符串
    private Properties parseConnectionConfig(String ruleSource) {
        Properties connectionProps = new Properties();
        try {
            // 尝试解析为JSON
            JSONObject json = JSON.parseObject(ruleSource);
            connectionProps.put("database.hostname", json.getString("hostname"));
            connectionProps.put("database.port", json.getString("port"));
            connectionProps.put("database.user", json.getString("user"));
            connectionProps.put("database.password", json.getString("password"));
            connectionProps.put("database.server.id", json.getString("serverId"));
            connectionProps.put("database.include.list", json.getString("database"));
            // 可选参数
            if (json.containsKey("topic.prefix")) {
                connectionProps.put("topic.prefix", json.getString("topic.prefix"));
            }
        } catch (Exception e) {
            // 如果不是JSON，尝试解析为JDBC URL格式
            // 示例: jdbc:mysql://hostname:port/database?user=xxx&password=xxx
            System.err.println("Failed to parse rule_source as JSON, using default values: " + e.getMessage());
            // 使用默认值
            connectionProps.put("database.hostname", "localhost");
            connectionProps.put("database.port", "3306");
            connectionProps.put("database.user", "root");
            connectionProps.put("database.password", "");
            connectionProps.put("database.server.id", "1001");
            connectionProps.put("database.include.list", "");
        }
        return connectionProps;
    }

    private void startEngine(StartEngineRequest startEngineRequest) throws Exception
    {
        SyncEngineManager syncEngineManager;

        if (syncManagerList.containsKey(startEngineRequest.rule_name))
        {
            syncEngineManager = syncManagerList.get(startEngineRequest.rule_name);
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

            // 添加到同步引擎的列表
            syncManagerList.put(startEngineRequest.rule_name, syncEngineManager);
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
        Files.writeString(offsetFile, startEngineRequest.offset_data);
        props.putIfAbsent("offset.storage", "org.apache.kafka.connect.storage.FileOffsetBackingStore");
        // offset.storage: 使用文件存储偏移量
        props.putIfAbsent("offset.storage.file.filename", offsetFile.toString());

        // 设置 Schema 历史记录为内存
        // schema.history.internal: 使用内存存储schema历史，重启后需要重新快照
        props.putIfAbsent("schema.history.internal", "io.debezium.relational.history.MemorySchemaHistory");

        // MySQL 必须参数
        // 链接信息需要从参数中解析
        props.putIfAbsent("database.history", "io.debezium.relational.history.MemoryDatabaseHistory");
        props.put("name", startEngineRequest.rule_name);
        props.put("connector.class", "io.debezium.connector.mysql.MySqlConnector");

        // 从rule_source解析MySQL连接配置
        Properties mysqlConfig = parseConnectionConfig(startEngineRequest.rule_source);
        props.put("database.hostname", mysqlConfig.getProperty("database.hostname"));
        props.put("database.port", mysqlConfig.getProperty("database.port"));
        props.put("database.user", mysqlConfig.getProperty("database.user"));
        props.put("database.password", mysqlConfig.getProperty("database.password"));
        props.put("database.server.id", mysqlConfig.getProperty("database.server.id"));
        props.put("database.include.list", mysqlConfig.getProperty("database.include.list"));

        props.putIfAbsent("topic.prefix", startEngineRequest.rule_name);

        // 启动引擎
        syncEngineManager.setStartEngineRequest(startEngineRequest);
        syncEngineManager.startEngine(props);

        // 启动成功后不再保留检查点文件
        Files.deleteIfExists(offsetFile);

        // 标记数据库状态
        Connection dbConn = this.getDbConnection();
        String sql = """
                UPDATE  sysaux.syncer_offsets
                SET     status = ?,
                        update_time = CURRENT_TIMESTAMP
                WHERE   rule_name = ?
            """;
        PreparedStatement pStmt = dbConn.prepareStatement(sql);
        pStmt.setString(1, "RUNNING");
        pStmt.setString(2, startEngineRequest.rule_name);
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
                sql = """
                            SELECT * FROM sysaux.syncer_offsets
                            WHERE   auto = true
                            and     status IN ('CREATED', 'STOPPED');
                        """;
                Statement stmt = dbConn.createStatement();
                ResultSet rs = stmt.executeQuery(sql);
                while (rs.next()) {
                    StartEngineRequest startEngineRequest = new StartEngineRequest();
                    startEngineRequest.rule_name = rs.getString("rule_name");
                    startEngineRequest.rule_source = rs.getString("rule_source");
                    startEngineRequest.rule_pattern = rs.getString("rule_pattern");
                    startEngineRequest.auto = rs.getBoolean("auto");
                    startEngineRequest.offset_data = rs.getString("offset_data");
                    startEngineRequest.status = rs.getString("status");

                    // 启动同步
                    logger.info("[DB-Syncer] Starting syncer {} ...", startEngineRequest.rule_name);
                    startEngine(startEngineRequest);
                    logger.info("[DB-Syncer] Syncer {} started successful.", startEngineRequest.rule_name);
                }
                rs.close();
                stmt.close();
            } else {
                // 从数据库中检索需要自动同步的信息，随后依次调用startEngine
                sql = """
                            SELECT * FROM sysaux.syncer_offsets
                            WHERE   auto = true
                            and     status IN ('CREATED', 'STOPPED')
                            and     rule_name = {rule_name};
                        """;
                sql = sql.replace("{rule_name}", ctx.pathParam("rule_name"));
                Statement stmt = dbConn.createStatement();
                ResultSet rs = stmt.executeQuery(sql);
                while (rs.next()) {
                    StartEngineRequest startEngineRequest = new StartEngineRequest();
                    startEngineRequest.rule_name = rs.getString("rule_name");
                    startEngineRequest.rule_source = rs.getString("rule_source");
                    startEngineRequest.rule_pattern = rs.getString("rule_pattern");
                    startEngineRequest.auto = rs.getBoolean("auto");
                    startEngineRequest.offset_data = rs.getString("offset_data");
                    startEngineRequest.status = rs.getString("status");

                    // 启动同步
                    logger.info("[DB-Syncer] Starting syncer {} ...", startEngineRequest.rule_name);
                    startEngine(startEngineRequest);
                    logger.info("[DB-Syncer] Syncer {} started successful.", startEngineRequest.rule_name);
                }
                rs.close();
                stmt.close();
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
                        // 标记数据库状态
                        Connection dbConn = this.getDbConnection();
                        String sql = """
                            UPDATE  sysaux.syncer_offsets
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
                    // 标记数据库状态
                    Connection dbConn = this.getDbConnection();
                    String sql = """
                            UPDATE  sysaux.syncer_offsets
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
                sql = "SELECT * FROM sysaux.syncer_offsets ORDER BY rule_name";
            } else {
                sql = "SELECT * FROM sysaux.syncer_offsets WHERE rule_name = '" + ruleName + "'";
            }
            Statement stmt = dbConn.createStatement();
            ResultSet rs = stmt.executeQuery(sql);
            while (rs.next()) {
                JSONObject config = new JSONObject();
                config.put("id", rs.getString("id"));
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
            Logger logger = this.getLogger();
            Connection dbConn = this.getDbConnection();

            // 解析请求体
            String body = ctx.body();
            JSONObject request = JSON.parseObject(body);

            // 验证必需字段
            String ruleName = request.getString("rule_name");
            String syncerType = request.getString("syncer_type");
            String ruleSource = request.getString("rule_source");

            if (ruleName == null || ruleName.isEmpty() ||
                syncerType == null || syncerType.isEmpty() ||
                ruleSource == null || ruleSource.isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Missing required fields: rule_name, syncer_type, rule_source"));
                return;
            }

            // 检查是否已存在
            String checkSql = "SELECT COUNT(*) FROM sysaux.syncer_offsets WHERE rule_name = ?";
            try (PreparedStatement checkStmt = dbConn.prepareStatement(checkSql)) {
                checkStmt.setString(1, ruleName);
                try (ResultSet rs = checkStmt.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        ctx.json(Map.of("retCode", -1, "retMsg", "Sync config with rule_name '" + ruleName + "' already exists"));
                        return;
                    }
                }
            }

            // 插入新配置
            String sql = """
                INSERT INTO sysaux.syncer_offsets
                (syncer_type, rule_name, rule_source, rule_pattern, auto, offset_data, status, create_time, update_time)
                VALUES (?, ?, ?, ?, ?, NULL, 'CREATED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """;

            try (PreparedStatement pStmt = dbConn.prepareStatement(sql)) {
                pStmt.setString(1, syncerType);
                pStmt.setString(2, ruleName);
                pStmt.setString(3, ruleSource);
                pStmt.setString(4, request.getString("rule_pattern")); // 可能为null
                pStmt.setBoolean(5, request.getBooleanValue("auto")); // 默认为false

                int affected = pStmt.executeUpdate();
                dbConn.commit();

                if (affected > 0) {
                    logger.info("[DB-Syncer] Created sync config '{}'", ruleName);
                    ctx.json(Map.of("retCode", 0, "retMsg", "Sync config created successfully"));
                } else {
                    ctx.json(Map.of("retCode", -1, "retMsg", "Failed to create sync config"));
                }
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Create sync config failed: " + e.getMessage()));
        }
    }

    // 处理删除同步配置
    private void processEngineDelete(Context ctx) {
        try {
            Logger logger = this.getLogger();
            Connection dbConn = this.getDbConnection();

            String ruleName = ctx.pathParam("rule_name");
            if (ruleName == null || ruleName.isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Missing rule_name parameter"));
                return;
            }

            // 检查是否在运行中
            if (syncManagerList.containsKey(ruleName)) {
                SyncEngineManager manager = syncManagerList.get(ruleName);
                if (manager != null && manager.isRunning()) {
                    ctx.json(Map.of("retCode", -1, "retMsg", "Cannot delete running sync config. Stop it first."));
                    return;
                }
                // 从管理器列表中移除
                syncManagerList.remove(ruleName);
            }

            // 从数据库中删除
            String sql = "DELETE FROM sysaux.syncer_offsets WHERE rule_name = ?";
            try (PreparedStatement pStmt = dbConn.prepareStatement(sql)) {
                pStmt.setString(1, ruleName);
                int affected = pStmt.executeUpdate();
                dbConn.commit();

                if (affected > 0) {
                    logger.info("[DB-Syncer] Deleted sync config '{}'", ruleName);
                    ctx.json(Map.of("retCode", 0, "retMsg", "Sync config deleted successfully"));
                } else {
                    ctx.json(Map.of("retCode", -1, "retMsg", "Sync config not found"));
                }
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Delete sync config failed: " + e.getMessage()));
        }
    }

    // 处理设置（更新）同步配置
    private void processEngineSet(Context ctx) {
        try {
            Logger logger = this.getLogger();
            Connection dbConn = this.getDbConnection();

            String ruleName = ctx.pathParam("rule_name");
            if (ruleName == null || ruleName.isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "Missing rule_name parameter"));
                return;
            }

            // 解析请求体
            String body = ctx.body();
            JSONObject request = JSON.parseObject(body);

            // 检查配置是否存在
            String checkSql = "SELECT COUNT(*) FROM sysaux.syncer_offsets WHERE rule_name = ?";
            try (PreparedStatement checkStmt = dbConn.prepareStatement(checkSql)) {
                checkStmt.setString(1, ruleName);
                try (ResultSet rs = checkStmt.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        ctx.json(Map.of("retCode", -1, "retMsg", "Sync config with rule_name '" + ruleName + "' not found"));
                        return;
                    }
                }
            }

            // 构建更新语句（只更新提供的字段）
            StringBuilder sqlBuilder = new StringBuilder("UPDATE sysaux.syncer_offsets SET ");
            List<Object> params = new ArrayList<>();

            if (request.containsKey("syncer_type")) {
                sqlBuilder.append("syncer_type = ?, ");
                params.add(request.getString("syncer_type"));
            }
            if (request.containsKey("rule_source")) {
                sqlBuilder.append("rule_source = ?, ");
                params.add(request.getString("rule_source"));
            }
            if (request.containsKey("rule_pattern")) {
                sqlBuilder.append("rule_pattern = ?, ");
                params.add(request.getString("rule_pattern"));
            }
            if (request.containsKey("auto")) {
                sqlBuilder.append("auto = ?, ");
                params.add(request.getBooleanValue("auto"));
            }
            if (request.containsKey("offset_data")) {
                sqlBuilder.append("offset_data = ?, ");
                params.add(request.getString("offset_data"));
            }
            if (request.containsKey("status")) {
                sqlBuilder.append("status = ?, ");
                params.add(request.getString("status"));
            }

            // 如果没有提供任何可更新字段
            if (params.isEmpty()) {
                ctx.json(Map.of("retCode", -1, "retMsg", "No fields to update"));
                return;
            }

            sqlBuilder.append("update_time = CURRENT_TIMESTAMP WHERE rule_name = ?");
            params.add(ruleName);

            String sql = sqlBuilder.toString();

            try (PreparedStatement pStmt = dbConn.prepareStatement(sql)) {
                for (int i = 0; i < params.size(); i++) {
                    Object param = params.get(i);
                    if (param instanceof String) {
                        pStmt.setString(i + 1, (String) param);
                    } else if (param instanceof Boolean) {
                        pStmt.setBoolean(i + 1, (Boolean) param);
                    } else {
                        pStmt.setObject(i + 1, param);
                    }
                }

                int affected = pStmt.executeUpdate();
                dbConn.commit();

                if (affected > 0) {
                    logger.info("[DB-Syncer] Updated sync config '{}'", ruleName);
                    ctx.json(Map.of("retCode", 0, "retMsg", "Sync config updated successfully"));
                } else {
                    ctx.json(Map.of("retCode", -1, "retMsg", "Failed to update sync config"));
                }
            }
        } catch (Exception e) {
            ctx.json(Map.of("retCode", -1, "retMsg", "Update sync config failed: " + e.getMessage()));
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
