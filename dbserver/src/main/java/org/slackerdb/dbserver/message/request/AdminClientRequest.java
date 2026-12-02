package org.slackerdb.dbserver.message.request;

import io.netty.channel.ChannelHandlerContext;
import org.duckdb.DuckDBConnection;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.common.utils.SessionId;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbserver.BuildInfo;
import org.slackerdb.dbserver.message.PostgresMessage;
import org.slackerdb.dbserver.message.PostgresRequest;
import org.slackerdb.dbserver.message.response.AdminClientResp;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.server.DBSession;

import java.lang.management.ManagementFactory;
import com.sun.management.OperatingSystemMXBean;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

public class AdminClientRequest  extends PostgresRequest {
    public static final byte[] AdminClientRequestHeader = {0x00, 0x00, 0x00, 0x08, 0x01, 0x01, 0x01, 0x01};

    public String clientRequestCommand;

    public AdminClientRequest(DBInstance pDbInstance) {
        super(pDbInstance);
    }

    @Override
    public void decode(byte[] data) {
        clientRequestCommand = new String(data, StandardCharsets.UTF_8);
        super.decode(data);
    }

    @Override
    public void process(ChannelHandlerContext ctx, Object request) throws IOException {
        // 记录会话的开始时间，以及业务类型
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingFunction = this.getClass().getSimpleName();
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingSQL = clientRequestCommand;
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingTime = LocalDateTime.now();

        StringBuilder feedBackMsg = new StringBuilder();
        if (clientRequestCommand.trim().toUpperCase().startsWith("STOP"))
        {
            // 关闭数据库
            try {
                this.dbInstance.stop();
            } catch (ServerException e) {
                this.dbInstance.logger.error("Error closing backend connection", e);
            }
            feedBackMsg.append("Server stop successful.");
        }
        else if (clientRequestCommand.trim().toUpperCase().startsWith("STATUS"))
        {
            Connection conn = null;
            try {
                conn = ((DuckDBConnection) this.dbInstance.backendSysConnection).duplicate();

                LocalDateTime currentTime = LocalDateTime.now();

                // 获取数据库的一些基本信息
                // 包括使用的内存大小，文件大小
                String database_size = "";
                String memory_usage = "";
                String wal_size = "";
                String database_version = "";
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "select  version() as version,* " +
                                "from    pragma_database_size() " +
                                "where   database_name = current_database()");
                if (rs.next()) {
                    database_size = rs.getString("database_size");
                    memory_usage = rs.getString("memory_usage");
                    database_version = rs.getString("version");
                    wal_size = rs.getString("wal_size");
                }
                rs.close();
                stmt.close();

                // 版本与构建时刻来自构建期生成的 META-INF/build-info.properties
                String version = BuildInfo.version();
                String localBuildDate = BuildInfo.buildTime();

                // 显示当前服务状态
                feedBackMsg.append("SERVER STATUS: ").append(this.dbInstance.instanceState).append("\n");
                feedBackMsg.append("  VERSION : ").append(version).append("\n");
                feedBackMsg.append("  BUILD : ").append(localBuildDate).append("\n");
                feedBackMsg.append("  PID : ").append(ProcessHandle.current().pid()).append("\n");
                feedBackMsg.append("  Now : ").append(currentTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
                if (this.dbInstance.bootTime != null) {
                    feedBackMsg.append("  Boot: ").append(this.dbInstance.bootTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");

                    // 计算时间差
                    Duration duration = Duration.between(this.dbInstance.bootTime, currentTime);
                    long days = duration.toDays();
                    long hours = duration.minusDays(days).toHours();
                    long minutes = duration.minusDays(days).minusHours(hours).toMinutes();
                    long seconds = duration.minusDays(days).minusHours(hours).minusMinutes(minutes).getSeconds();
                    String readableTimeDifference = String.format("%d day%s, %d hour%s, %d minute%s, and %d second%s",
                            days, days == 1 ? "" : "s",
                            hours, hours == 1 ? "" : "s",
                            minutes, minutes == 1 ? "" : "s",
                            seconds, seconds == 1 ? "" : "s"
                    );
                    feedBackMsg.append("  Run : ").append(readableTimeDifference).append("\n");
                }
                feedBackMsg.append("  DB VERSION  : ").append(database_version).append("\n");
                feedBackMsg.append("  DB SIZE     : ").append(database_size).append("\n");
                feedBackMsg.append("  MEMORY USAGE: ").append(memory_usage).append("\n");
                feedBackMsg.append("  WAL SIZE    : ").append(wal_size).append("\n");

                // 打印服务器的运行参数
                feedBackMsg.append("SERVER PARAMETER: \n");
                feedBackMsg.append(String.format("%-20s", "  Bind_Host:")).append(this.dbInstance.serverConfiguration.getBindHost()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Port:")).append(this.dbInstance.serverConfiguration.getPort()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Port_X:")).append(this.dbInstance.serverConfiguration.getPortX()).append("\n");
                // 组播通告状态：服务发现配错时的表现是"静默不发现"，所以这里把实际生效的
                // 组地址、网卡、以及本机通告地址都回显出来，方便和代理侧对比
                String advertiseText = "(disabled)";
                if (this.dbInstance.serverConfiguration.isAdvertiseEnabled()) {
                    String advertiseNic = this.dbInstance.serverConfiguration.getAdvertiseNic();
                    String advertiseHost = this.dbInstance.serverConfiguration.getAdvertiseHost();
                    advertiseText = this.dbInstance.serverConfiguration.getAdvertiseAddress()
                            + " as " + (advertiseHost == null ? "?" : advertiseHost)
                            + " (nic: " + (advertiseNic.isEmpty() ? "auto" : advertiseNic) + ")";
                }
                feedBackMsg.append(String.format("%-20s", "  Advertise:")).append(advertiseText).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Data:")).append(this.dbInstance.instanceName).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Data_Dir:")).append(this.dbInstance.serverConfiguration.getData_Dir()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Temp_Dir:")).append(this.dbInstance.serverConfiguration.getTemp_dir()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Data_Encrypt:")).append(this.dbInstance.serverConfiguration.getDataEncrypt()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  SQLHistory:")).append(this.dbInstance.serverConfiguration.getSqlHistory()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Template:")).append(this.dbInstance.serverConfiguration.getTemplate()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Init_Script:")).append(this.dbInstance.serverConfiguration.getInit_script()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Startup_Script:")).append(this.dbInstance.serverConfiguration.getStartup_script()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Extension_Dir:")).append(this.dbInstance.serverConfiguration.getExtension_dir()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Plugins_Dir:")).append(this.dbInstance.serverConfiguration.getPlugins_dir()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Threads:")).append(this.dbInstance.serverConfiguration.getThreads()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Memory_Limit:")).append(this.dbInstance.serverConfiguration.getMemory_limit()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Max_Execution_Time:"))
                        .append(this.dbInstance.serverConfiguration.getMax_execution_time()).append(" ms\n");
                feedBackMsg.append(String.format("%-20s", "  Max_Workers:")).append(this.dbInstance.serverConfiguration.getMax_Workers()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Access_mode:")).append(this.dbInstance.serverConfiguration.getAccess_mode()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Log:")).append(this.dbInstance.serverConfiguration.getLog()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Log_Level:")).append(this.dbInstance.serverConfiguration.getLog_level().levelStr).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Locale:")).append(this.dbInstance.serverConfiguration.getLocale()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Client_Timeout:")).append(this.dbInstance.serverConfiguration.getClient_timeout()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Query_Result_Cache_Size:"))
                        .append(Utils.formatBytes(this.dbInstance.serverConfiguration.getQuery_result_cache_size())).append("\n");
                feedBackMsg.append(String.format("%-20s", "  Data_Service_Schema:")).append(this.dbInstance.serverConfiguration.getData_service_schema()).append("\n");
                feedBackMsg.append(String.format("%-20s", "  MCP_Config:")).append(this.dbInstance.serverConfiguration.getMcpConfig()).append("\n");
                // Quack 未启用时两项都显示 disabled；启用后 token 回显实际生效值
                // （未显式配置时是 DuckDB 随机生成的那个，与启动日志一致）
                String quackAddr = this.dbInstance.serverConfiguration.getQuackAddr();
                boolean quackEnabled = quackAddr != null && !quackAddr.isEmpty();
                feedBackMsg.append(String.format("%-20s", "  Quack_Addr:"))
                        .append(quackEnabled ? quackAddr : "(disabled)").append("\n");
                String quackToken = this.dbInstance.quackAuthToken;
                feedBackMsg.append(String.format("%-20s", "  Quack_Token:"))
                        .append(quackEnabled
                                ? (quackToken == null || quackToken.isEmpty() ? "(unknown)" : quackToken)
                                : "(disabled)")
                        .append("\n");
                feedBackMsg.append(String.format("%-20s", "  Plugin_Properties:"))
                        .append(this.dbInstance.serverConfiguration.getPluginProperties()).append("\n");

                // 显示数据库基本信息
                feedBackMsg.append("SERVER USAGE: \n");
                feedBackMsg.append("  Max Connections(High water mark): ").append(this.dbInstance.dbDataSourcePool.getHighWaterMark()).append("\n");
                feedBackMsg.append("  Current Connections(DB): ").append(this.dbInstance.dbDataSourcePool.getUsedConnectionPoolSize()).append("\n");
                feedBackMsg.append("  Idle Connections(DB): ").append(this.dbInstance.dbDataSourcePool.getIdleConnectionPoolSize()).append("\n");
                feedBackMsg.append("  Active Sessions: ").append(this.dbInstance.activeSessions).append("\n");
                feedBackMsg.append("  Active Channels: ").append(this.dbInstance.getRegisteredConnectionsCount()).append("\n");
                feedBackMsg.append("  Current Queued SQLHistory: ").append(this.dbInstance.sqlHistoryList.size()).append("\n");

                OperatingSystemMXBean osBean = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
                feedBackMsg.append(String.format("  CPU Load: %.2f%%", osBean.getProcessCpuLoad() * 100)).append("\n");
                ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
                feedBackMsg.append("  Active Threads:   ").append(threadBean.getThreadCount()).append("\n");
                feedBackMsg.append(String.format("  Heap Memory: %s, Non-Heap Memory: %s",
                        Utils.formatBytes(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()),
                        Utils.formatBytes(ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed()))).append("\n");

                feedBackMsg.append("SERVER EXTENSIONS: \n");
                stmt = conn.createStatement();
                rs = stmt.executeQuery("select extension_name from duckdb_extensions() where installed = TRUE");
                while (rs.next()) {
                    feedBackMsg.append("  Installed extensions:   ").append(rs.getString(1)).append("\n");
                }
                rs.close();
                stmt.close();

                // 显示当前的数据库会话情况
                feedBackMsg.append("SERVER SESSIONS: \n");
                feedBackMsg.append("  Total ").append(this.dbInstance.dbSessions.size()).append(" clients connected.\n");
                for (Integer sessionId : this.dbInstance.dbSessions.keySet()) {
                    // 会话可能在遍历过程中被关闭并从 dbSessions 摘除（keySet 是弱一致视图），
                    // 因此这里必须判空，否则会 NPE。
                    DBSession dbSession = this.dbInstance.getSession(sessionId);
                    if (dbSession == null) {
                        continue;
                    }
                    // 会话号用十六进制短写展示：用户可以直接复制到 KILL 里
                    feedBackMsg.append("    ").append("Session ID(hex): ").append(SessionId.format(sessionId)).append("\n");
                    feedBackMsg.append("    ").append(" Connected: ").append(dbSession.connectedTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
                    feedBackMsg.append("    ").append(" Client IP: ").append(dbSession.clientAddress).append("\n");
                    feedBackMsg.append("    ").append("    Status: ").append(dbSession.status).append("\n");
                    feedBackMsg.append("    ").append("Executing Function  : ").append(dbSession.executingFunction).append("\n");
                    String[] executingSQLasList = dbSession.executingSQL.split("\n");
                    for (int i = 0; i < executingSQLasList.length; i++) {
                        if (i == 0) {
                            feedBackMsg.append("    ").append("Executing SQL       : ").append(executingSQLasList[i]).append("\n");
                        } else {
                            feedBackMsg.append("    ").append("                     ").append(executingSQLasList[i]).append("\n");
                        }
                    }

                    if (dbSession.executingTime == null) {
                        feedBackMsg.append("    ").append("Executing Time      : N/A").append("\n");
                    } else {
                        feedBackMsg.append("    ").append("Executing Time      : ")
                                .append(dbSession.executingTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
                        // 计算时间差
                        feedBackMsg.append("  (").append(Duration.between(dbSession.executingTime, currentTime).getSeconds()).append(" seconds)\n");

                    }
                    feedBackMsg.append("\n");
                }
            }
            catch (SQLException se)
            {
                feedBackMsg.append("Failed to get database info. ").append(se.getMessage()).append("\n");
            }
            finally {
                try {
                    if (conn != null && !conn.isClosed()) {
                        conn.close();
                    }
                }
                catch (SQLException ignored) {}
            }
        }
        else if (clientRequestCommand.trim().toUpperCase().startsWith("KILL"))
        {
            // 会话号对外是十六进制短写（如 1a2b3c4d）。这里同时容忍
            // "KILL 1a2b3c4d" 和 "KILL --sessionid 1a2b3c4d" 两种写法：取最后一个 token。
            String rawTarget = clientRequestCommand.trim().replaceFirst("(?i)^KILL", "").trim();
            String[] parts = rawTarget.isEmpty() ? new String[0] : rawTarget.split("\\s+");
            String targetSessionIdStr = parts.length == 0 ? "" : parts[parts.length - 1];

            Integer targetSessionId = this.dbInstance.resolveSessionId(targetSessionIdStr);
            if (targetSessionId != null && this.dbInstance.killSession(targetSessionId))
            {
                String idText = SessionId.format(targetSessionId);
                this.dbInstance.logger.info("[KILL SESSION] Will kill session [{}] ...", idText);
                feedBackMsg.append("[KILL SESSION] Will kill session [").append(idText).append("] ...");
                this.dbInstance.logger.info("[KILL SESSION] Session [{}] has been killed.", idText);
                feedBackMsg.append("[KILL SESSION] Session [").append(idText).append("] has been killed.");
            }
            else
            {
                feedBackMsg.append("[KILL SESSION] Unknown sessionID [").append(targetSessionIdStr)
                        .append("]. Use the hex id shown by SERVER SESSIONS (for example 1a2b3c4d).");
            }
        }
        else
        {
            feedBackMsg.append("[ADMIN CMD] Unknown command [").append(clientRequestCommand).append("].");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        AdminClientResp adminClientResp = new AdminClientResp(this.dbInstance);
        adminClientResp.setReturnMsg(feedBackMsg.toString());
        adminClientResp.process(ctx, request, out);

        // 发送并刷新返回消息
        PostgresMessage.writeAndFlush(ctx, AdminClientResp.class.getSimpleName(), out, this.dbInstance.logger);
        out.close();

        // 取消会话的开始时间，以及业务类型
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingFunction = "";
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingSQL = "";
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingTime = null;

        // 如果是独占模式, 则停止命令将同时停止程序运行
        if (clientRequestCommand.trim().toUpperCase().startsWith("STOP") && this.dbInstance.isExclusiveMode())
        {
            System.exit(0);
        }
    }
}
