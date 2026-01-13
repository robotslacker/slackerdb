package org.slackerdb.pluginExample;

import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slackerdb.plugin.DBPluginContext;

import java.sql.Connection;
import java.sql.DriverManager;

/**
 * 简单的插件运行器示例。
 * 展示如何直接使用插件类，而不依赖 PF4J 复杂机制。
 * 
 * <p>本示例通过以下步骤演示：
 * <ol>
 *   <li>创建数据库连接、Javalin 实例和日志记录器</li>
 *   <li>创建 DBPluginContext 并注入资源</li>
 *   <li>创建一个简单的插件实例（通过继承 DBPlugin）</li>
 *   <li>手动调用插件的生命周期方法</li>
 * </ol>
 * </p>
 * 
 * <p>注意：这种方法仅适用于测试和演示目的，实际生产环境应使用完整的插件管理器。</p>
 */
public class SimplePluginRunner {
    
    private static final Logger LOG = LoggerFactory.getLogger(SimplePluginRunner.class);
    
    /**
     * 简单的插件包装器，仅用于满足构造函数要求。
     * 不实际执行任何 PF4J 功能。
     */
    private static class SimplePluginWrapper extends org.pf4j.PluginWrapper {
        public SimplePluginWrapper() {
            // 使用最简单的参数，避免复杂依赖
            super(new SimplePluginManager(), 
                  new org.pf4j.DefaultPluginDescriptor("test-plugin", "Test Plugin", "1.0.0", "", "", "", ""),
                  java.nio.file.Paths.get("."), 
                  SimplePluginRunner.class.getClassLoader());
        }
    }
    
    /**
     * 简单的插件管理器，仅提供空实现。
     */
    private static class SimplePluginManager extends org.pf4j.DefaultPluginManager {
        // 使用默认实现即可
    }
    
    public static void main(String[] args) throws Exception {
        LOG.info("开始简单插件运行示例...");
        
        // 1. 创建数据库连接（使用 DuckDB 内存数据库）
        Connection conn = createDuckDBConnection();
        LOG.info("数据库连接创建成功");
        
        // 2. 创建 Javalin 应用实例
        Javalin javalin = Javalin.create();
        LOG.info("Javalin 应用实例创建成功");
        
        // 3. 创建日志记录器
        Logger pluginLogger = LoggerFactory.getLogger(PluginExample.class);
        
        // 4. 创建 DBPluginContext 并注入资源
        DBPluginContext ctx = new DBPluginContext();
        ctx.setDbBackendConn(conn);
        ctx.setLogger(pluginLogger);
        ctx.setJavalin(javalin);
        LOG.info("DBPluginContext 创建并配置完成");
        
        // 5. 创建插件实例（使用独立运行支持）
        PluginExample plugin = PluginExample.standAloneInstance();
        
        // 6. 注入上下文
        plugin.setDBPluginContext(ctx);
        
        // 7. 直接调用插件的 onStart 方法（通过 start() 方法间接调用）
        LOG.info("调用插件 start() 方法...");
        plugin.start();
        LOG.info("插件 start() 方法执行完成");
        
        // 8. 等待一段时间后停止插件
        Thread.sleep(1000);
        
        LOG.info("调用插件 stop() 方法...");
        plugin.stop();
        LOG.info("插件 stop() 方法执行完成");
        
        // 9. 清理资源
        conn.close();
        LOG.info("数据库连接已关闭");
        
        LOG.info("简单插件运行示例执行完毕");
    }
    
    /**
     * 创建 DuckDB 内存数据库连接。
     */
    private static Connection createDuckDBConnection() throws Exception {
        Class.forName("org.duckdb.DuckDBDriver");
        Connection conn = DriverManager.getConnection("jdbc:duckdb:memory:");
        // 简单的初始化
        conn.createStatement().execute("CREATE TABLE IF NOT EXISTS demo (id INT, name VARCHAR)");
        conn.createStatement().execute("INSERT INTO demo VALUES (1, '测试数据')");
        return conn;
    }
}