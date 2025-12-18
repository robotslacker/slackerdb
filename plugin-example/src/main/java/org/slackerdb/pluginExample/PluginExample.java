package org.slackerdb.pluginExample;

import io.javalin.Javalin;
import org.duckdb.DuckDBConnection;
import org.pf4j.Plugin;
import org.pf4j.PluginManager;
import org.slackerdb.plugin.DBPluginManager;
import org.slf4j.Logger;

import java.sql.Connection;
import java.sql.SQLException;

public class PluginExample extends Plugin {
    // pluginManager is injected from DBInstance, so, please do not remove or rename it.
    private PluginManager pluginManager;
    // backendConn is an internal connection, do not close this conn or execute any call on this(except duplicate)
    private Connection backendConn = null;
    private Connection conn;
    private Javalin    app = null;
    private Logger     logger = null;

    @Override
    public void start() {
        DBPluginManager mgr = (DBPluginManager) pluginManager;
        this.backendConn = (Connection) mgr.getContextValue("Connection");
        try {
            // clone internal connection for you. do not close this conn or execute any call on backendConn(except duplicate)
            this.conn = ((DuckDBConnection) this.backendConn).duplicate();
        }
        catch (SQLException ignored) {}
        this.app = (Javalin) mgr.getContextValue("JavalinApp");
        this.logger = (Logger) mgr.getContextValue("Logger");

        System.out.println("[PluginExample] Start ...");
    }

    @Override
    public void stop() {
        if (this.conn != null)
        {
            try {
                this.conn.close();
            }
            catch (SQLException ignored) {}
        }
        System.out.println("[PluginExample] Stopped.");
    }
}
