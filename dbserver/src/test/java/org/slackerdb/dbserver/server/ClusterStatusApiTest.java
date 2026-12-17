package org.slackerdb.dbserver.server;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 管理口的集群角色与 dbsyncer 状态：{@code /cluster}、{@code /capabilities.cluster}，以及没有 dbsyncer
 * 能力时 {@code /dbsyncer/status} 给出原因（dbdesk 据此说明同步在哪个节点上运行）。
 */
class ClusterStatusApiTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Test
    @DisplayName("单机：/cluster 是 single，capabilities 没有 cluster，/dbsyncer/status 说明能力不在")
    void singleNode() throws Exception {
        DBInstance instance = startInstance(baseConfiguration(), null);
        try {
            String baseUrl = "http://127.0.0.1:" + instance.serverConfiguration.getPortX();

            JSONObject cluster = JSONObject.parseObject(send(baseUrl + "/cluster").body());
            assertEquals("single", cluster.getString("mode"));

            JSONObject capabilities = JSONObject.parseObject(send(baseUrl + "/capabilities").body());
            assertNull(capabilities.get("cluster"), capabilities.toJSONString());
            assertFalse(capabilities.getJSONObject("features").getBooleanValue("dbsyncer"));

            HttpResponse<String> status = send(baseUrl + "/dbsyncer/status");
            assertEquals(200, status.statusCode(), status.body());
            JSONObject data = JSONObject.parseObject(status.body()).getJSONObject("data");
            assertFalse(data.getBooleanValue("enabled"));
            assertNotNull(data.getString("reason"), status.body());

            assertEquals(404, send(baseUrl + "/dbsyncer/jobs").statusCode(),
                    "only the status endpoint answers without the capability");
        } finally {
            instance.stop();
        }
    }

    @Test
    @DisplayName("集群节点：/cluster 给出本节点与当前主节点，主节点变化后现查")
    void clusterNodeReportsTheCurrentPrimary() throws Exception {
        AtomicReference<LeaderInfo> leader = new AtomicReference<>(new LeaderInfo(3, "node-b", "10.0.0.2:4309"));
        DBInstance.ClusterNodeView view = new DBInstance.ClusterNodeView() {
            @Override
            public String nodeId() {
                return "node-a";
            }

            @Override
            public Optional<LeaderInfo> primary() {
                return Optional.ofNullable(leader.get());
            }
        };
        DBInstance instance = startInstance(baseConfiguration(), view);
        try {
            String baseUrl = "http://127.0.0.1:" + instance.serverConfiguration.getPortX();

            JSONObject capabilities = JSONObject.parseObject(send(baseUrl + "/capabilities").body());
            JSONObject declared = capabilities.getJSONObject("cluster");
            assertNotNull(declared, capabilities.toJSONString());
            assertEquals("moraine", declared.getString("mode"));
            assertEquals("node-a", declared.getString("node"));

            JSONObject cluster = JSONObject.parseObject(send(baseUrl + "/cluster").body());
            assertEquals("moraine", cluster.getString("mode"));
            assertEquals("node-a", cluster.getString("node"));
            JSONObject primary = cluster.getJSONObject("primary");
            assertEquals("node-b", primary.getString("node"));
            assertEquals("10.0.0.2:4309", primary.getString("address"));
            assertEquals(3, primary.getLongValue("term"));

            leader.set(null);
            cluster = JSONObject.parseObject(send(baseUrl + "/cluster").body());
            assertNull(cluster.get("primary"), "while electing there is no primary: " + cluster.toJSONString());
        } finally {
            instance.stop();
        }
    }

    private ServerConfiguration baseConfiguration() {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(-1);
        configuration.setPortX(0);
        configuration.setData("mem");
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        configuration.setDataServiceHistory("OFF");
        return configuration;
    }

    private static DBInstance startInstance(ServerConfiguration configuration, DBInstance.ClusterNodeView view) {
        DBInstance instance = new DBInstance(configuration);
        instance.setClusterNodeView(view);
        instance.start();
        assertEquals("RUNNING", instance.instanceState.toUpperCase());
        return instance;
    }

    private static HttpResponse<String> send(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
