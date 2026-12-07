package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.test.support.PgWireClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端读得比服务端产出慢时，扩展协议的大结果集要靠背压等待，而不是报错。
 *
 * <p><b>被测缺陷</b>（改造前）：背压等待用的是 {@code ctx.writeAndFlush} 返回的 future，
 * 它绑定在处理器所在的业务线程上，而等待恰好也发生在这个线程上，Netty 判定为死锁，
 * 直接抛 {@code BlockingOperationException}，客户端收到
 * {@code ERROR: DefaultChannelPromise@...(incomplete)}，结果集只发出一部分。</p>
 */
public class SlowReaderBackpressureTest {

    private static final int ROWS = 2_000_000;
    private static DBInstance dbInstance;
    private static int dbPort;

    @BeforeAll
    static void initAll() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("slowreader");
        cfg.setSqlHistory("OFF");
        dbInstance = new DBInstance(cfg);
        dbInstance.start();
        dbPort = cfg.getPort();
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        dbInstance.stop();
    }

    @Test
    void a_large_result_to_a_reader_that_pauses_arrives_whole() throws Exception {
        try (PgWireClient client = new PgWireClient("127.0.0.1", dbPort, "slowreader", 60_000)) {
            client.sendParse("", "SELECT i, 'padding-' || i FROM range(" + ROWS + ") t(i)");
            client.sendBind("", "");
            client.sendExecute("", 0);
            client.sendSync();
            // 不读：服务端的出站缓冲越过高水位，进入背压等待
            Thread.sleep(1_500);
            int rows = 0;
            boolean error = false;
            String errorText = "";
            while (true) {
                PgWireClient.Frame frame = client.readFrame();
                if (frame.type == 'D') {
                    rows++;
                } else if (frame.type == 'E') {
                    error = true;
                    errorText = frame.text();
                } else if (frame.type == 'Z') {
                    break;
                }
            }
            assertFalse(error, errorText);
            assertEquals(ROWS, rows);
            assertTrue(client.backendPid() != 0);
        }
    }
}
