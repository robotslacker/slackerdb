package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集群降级时 {@link DBInstance#stopForDemotion()} 必须在 demote_timeout_ms（默认 5 秒）内结束，
 * 即使还有会话在执行长查询：关闭连接池会中断这些查询，不能等它们自己跑完。
 */
public class StopForDemotionTest {

    @Test
    void demotionDoesNotWaitForARunningQuery() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("demote");
        cfg.setSqlHistory("OFF");
        cfg.setLog_level("INFO");
        DBInstance db = new DBInstance(cfg);
        db.start();
        int port = cfg.getPort();

        CountDownLatch running = new CountDownLatch(1);
        Thread client = Thread.ofPlatform().daemon().start(() -> {
            try (Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/demote", "", "");
                 Statement s = c.createStatement()) {
                running.countDown();
                // 单线程跑要几分钟的查询
                s.execute("SELECT count(*) FROM range(1000000000000) a WHERE a.range % 7 = 3");
            } catch (Exception expected) {
                // 降级断开连接，查询失败是预期的
            }
        });
        assertTrue(running.await(10, TimeUnit.SECONDS));
        Thread.sleep(1000); // 让查询真正在执行

        long started = System.nanoTime();
        db.stopForDemotion();
        long ms = (System.nanoTime() - started) / 1_000_000;
        System.out.println("stopForDemotion took " + ms + " ms");
        assertTrue(ms < 5000, "stopForDemotion took " + ms + " ms");
        client.join(10_000);
    }
}
