package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.internal.target.TargetConnector;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/** 本机供其他节点访问的地址。 */
public final class LocalAddress {

    private LocalAddress() {
    }

    /** 到这些节点的路由所用的本机地址；没有其他节点时看缺省路由。UDP 的 connect 只查路由，不发送数据。 */
    public static String towards(List<String> nodes) {
        List<String> peers = new ArrayList<>(nodes.stream().filter(n -> !TargetConnector.LOCAL.equals(n)).toList());
        // 文档专用地址（RFC 5737），只用来选出缺省路由
        peers.add("192.0.2.1");
        for (String p : peers) {
            try (DatagramSocket s = new DatagramSocket()) {
                s.connect(new InetSocketAddress(InetAddress.getByName(p), 9));
                InetAddress a = s.getLocalAddress();
                if (!a.isAnyLocalAddress() && !a.isLoopbackAddress()) {
                    return a.getHostAddress();
                }
            } catch (java.io.IOException | RuntimeException e) {
                // 名字解析不了或没有路由：试下一个
            }
        }
        return "127.0.0.1";
    }
}
