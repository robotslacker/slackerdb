package org.slackerdb.plugin.osmon;

import io.javalin.Javalin;
import org.duckdb.DuckDBConnection;
import org.pf4j.Plugin;
import org.pf4j.PluginManager;
import org.slackerdb.plugin.DBPluginManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public class SystemMonitor extends Plugin {
    // pluginManager is injected from DBInstance, so, please do not remove or rename it.
    private PluginManager pluginManager;
    private Connection backendConn = null;
    private Javalin    app = null;
    private Logger     logger = null;

    private MonitorThread monitorThread = null;

    public SystemMonitor()
    {
        // 禁用OSHI的日志信息
        ch.qos.logback.classic.Logger oshiLogger;
        oshiLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("oshi.software.os.windows.WindowsOperatingSystem");
        oshiLogger.setLevel(ch.qos.logback.classic.Level.OFF);

        oshiLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("oshi.util.platform.windows.PerfCounterQuery");
        oshiLogger.setLevel(ch.qos.logback.classic.Level.OFF);

    }

    class MonitorThread extends Thread {
        @Override
        public void run()
        {
            Connection dbConn = null;
            try {
                // 获取数据库连接
                dbConn = ((DuckDBConnection) backendConn).duplicate();
                // 处理Web端口注册
                while (true) {
                    try {
                        Thread.sleep(1 * 1000);
                        System.err.println("Hello world!");
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
            catch (SQLException sqlException)
            {
            }
            finally {
                if (dbConn != null)
                {
                    try
                    {
                        dbConn.close();
                    }
                    catch (SQLException ignored) {}
                }
            }
        }
    }

    @Override
    public void start()  {
        DBPluginManager mgr = (DBPluginManager) pluginManager;
        this.backendConn = (Connection) mgr.getContextValue("Connection");
        this.app = (Javalin) mgr.getContextValue("JavalinApp");
        this.logger = (Logger) mgr.getContextValue("Logger");

        // 连接到数据库上，建立数据库表
        if (monitorThread == null)
        {
            this.monitorThread = new MonitorThread();
            this.monitorThread.start();

        }
//        String sql;
//        Statement stmt;
//        sql = "CREATE SCHEMA IF NOT EXISTS osmon";
//        stmt = conn.createStatement();
//
//        System.out.println("[PluginExample] Using DB => " + conn);
    }

    @Override
    public void stop() {
        if (this.monitorThread != null)
        {
            this.monitorThread.interrupt();
            this.monitorThread = null;
        }
    }
}
