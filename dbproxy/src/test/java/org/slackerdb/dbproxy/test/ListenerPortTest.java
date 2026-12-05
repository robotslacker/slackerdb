package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbproxy.configuration.ServerConfiguration;
import org.slackerdb.dbproxy.server.ProxyInstance;

import java.net.Socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListenerPortTest {

    @Test
    void portZeroIsResolvedWhenTheListenersBind() throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        // 启动前不能预先挑端口，否则在 bind 之前可能被别人占用
        assertEquals(0, configuration.getPort());
        assertEquals(0, configuration.getPortX());

        ProxyInstance proxy = new ProxyInstance(configuration);
        proxy.start();
        try {
            assertTrue(configuration.getPort() > 0);
            assertTrue(configuration.getPortX() > 0);
            new Socket("127.0.0.1", configuration.getPort()).close();
            new Socket("127.0.0.1", configuration.getPortX()).close();
        } finally {
            proxy.stop();
        }
    }
}
