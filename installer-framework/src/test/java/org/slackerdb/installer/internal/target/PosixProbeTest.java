package org.slackerdb.installer.internal.target;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PosixProbeTest {

    /** 在真实的系统上：只监听回环地址的端口也算被占用。 */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void findsListeningPort() throws Exception {
        SystemProbe probe = new LocalTarget().probe();
        int port;
        try (ServerSocket s = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            port = s.getLocalPort();
            assertTrue(probe.isPortListening(port));
        }
        assertFalse(probe.isPortListening(port));
    }

    /** Linux 的 /proc/net/tcp、tcp6 格式。 */
    @Test
    void kernelTable() {
        String table = """
                  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
                   0: 0100007F:2328 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 21539 1
                   1: 0100007F:1F90 0100007F:9C40 01 00000000:00000000 00:00000000 00000000     0        0 21540 1
                  12: 00000000000000000000000000000000:10D5 00000000000000000000000000000000:0000 0A 00000000:00000000 00
                """;
        assertTrue(find(table, 9000));
        assertTrue(find(table, 4309));
        assertFalse(find(table, 8080), "已建立的连接不是监听");
        assertFalse(find(table, 40000), "对端端口");
        assertFalse(find(table, 9001));
    }

    private static boolean find(String table, int port) {
        return Pattern.compile(PosixProbe.listening(port), Pattern.MULTILINE | Pattern.CASE_INSENSITIVE).matcher(table).find();
    }
}
