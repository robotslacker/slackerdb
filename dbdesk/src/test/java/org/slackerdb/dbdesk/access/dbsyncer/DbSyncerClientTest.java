package org.slackerdb.dbdesk.access.dbsyncer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dbsyncer 管理口客户端：解析作业状态、集群角色与配置校验，非 2xx 带上服务端的 retMsg。
 */
class DbSyncerClientTest {

    private HttpServer server;
    private DbSyncerClient client;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    private record Answer(int status, String body) {
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        client = new DbSyncerClient("http://127.0.0.1:" + server.getAddress().getPort() + "/",
                Duration.ofSeconds(5));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    @DisplayName("作业列表：检查点、GTID、落后秒数与字节数、计数、表")
    void parsesJobs() throws Exception {
        answers.put("GET /dbsyncer/jobs", new Answer(200, """
                {"retCode":0,"retMsg":"OK","data":{"jobs":[{
                  "name":"orders","description":"MySQL orders","state":"STREAMING","phase":"CDC",
                  "mode":"snapshot+cdc","orphaned":false,"startedAt":"2026-12-17T01:00:00Z","uptimeSeconds":75,
                  "lastError":null,"lastFailedDdl":"ALTER TABLE t ADD x INT",
                  "source":{"name":"mysql1","type":"mysql"},
                  "target":{"name":"local","catalog":"lake","schema":"main"},
                  "checkpoint":{"type":"mysql","value":"binlog.000003:1234","gtidSet":"uuid:1-42","serverUuid":"uuid"},
                  "lag":{"bytes":512,"seconds":3,"updatedAt":"2026-12-17T01:01:15Z"},
                  "metrics":{"eventsRead":100,"eventsApplied":98,"inserts":60,"updates":30,"deletes":8,
                             "batches":7,"lastCommitAt":"2026-12-17T01:01:14Z"},
                  "tables":[{"source":"shop.orders","target":"main.orders","snapshotDone":true,
                             "snapshotRows":500,"lastOp":"UPDATE"}]
                },{"name":"idle","state":"STOPPED","mode":"cdc","source":{},"target":{},"metrics":{},"tables":[]}]}}
                """));

        List<DbSyncerClient.Job> jobs = client.jobs();
        assertEquals(2, jobs.size());
        DbSyncerClient.Job job = jobs.get(0);
        assertEquals("orders", job.name());
        assertEquals("STREAMING", job.state());
        assertTrue(job.running());
        assertEquals("uuid:1-42", job.checkpointText(), "GTID set wins over the file position");
        assertEquals("binlog.000003:1234", job.checkpointValue());
        assertEquals(512L, job.lagBytes());
        assertEquals(3L, job.lagSeconds());
        assertEquals(100, job.eventsRead());
        assertEquals(8, job.deletes());
        assertEquals("", job.lastError(), "null becomes empty");
        assertEquals("ALTER TABLE t ADD x INT", job.lastFailedDdl());
        assertEquals("mysql", job.sourceType());
        assertEquals("lake", job.targetCatalog());
        assertEquals(1, job.tables().size());
        assertEquals(500, job.tables().get(0).snapshotRows());

        DbSyncerClient.Job idle = jobs.get(1);
        assertFalse(idle.running());
        assertNull(idle.lagSeconds(), "no lag object means unknown, not zero");
        assertEquals("", idle.checkpointText());
    }

    @Test
    @DisplayName("集群成员：/cluster 给出主节点；/dbsyncer/status 说明能力不在本节点")
    void memberKnowsThePrimary() throws Exception {
        answers.put("GET /cluster", new Answer(200, """
                {"mode":"moraine","node":"node-a","role":"MEMBER",
                 "primary":{"node":"node-b","address":"10.0.0.2:4309","term":4}}
                """));
        answers.put("GET /dbsyncer/status", new Answer(200, """
                {"retCode":0,"retMsg":"OK","data":{"enabled":false,
                 "reason":"cluster member; dbsyncer runs on the primary node"}}
                """));

        DbSyncerClient.ClusterRole role = client.cluster();
        assertTrue(role.cluster());
        assertTrue(role.member());
        assertFalse(role.electing());
        assertEquals("node-b", role.primaryNode());
        assertEquals("10.0.0.2:4309", role.primaryAddress());
        assertEquals(4, role.term());

        DbSyncerClient.Status status = client.status();
        assertFalse(status.enabled());
        assertTrue(status.reason().contains("primary"), status.reason());
    }

    @Test
    @DisplayName("选主期间没有主节点；旧服务端没有 /cluster 时按单机处理")
    void electingAndOldServers() throws Exception {
        answers.put("GET /cluster", new Answer(200, "{\"mode\":\"moraine\",\"node\":\"node-a\",\"role\":\"MEMBER\"}"));
        assertTrue(client.cluster().electing());

        answers.remove("GET /cluster");
        DbSyncerClient.ClusterRole single = client.cluster();
        assertFalse(single.cluster(), "404 means a server without cluster support");
    }

    @Test
    @DisplayName("启动 / resync / 停止发对请求体；202 当成功")
    void startStopAndResync() throws Exception {
        answers.put("POST /dbsyncer/jobs/my%20job/start", new Answer(202,
                "{\"retCode\":0,\"retMsg\":\"Accepted\",\"data\":{\"job\":\"my job\",\"state\":\"STARTING\"}}"));
        answers.put("POST /dbsyncer/jobs/my%20job/stop", new Answer(200,
                "{\"retCode\":0,\"retMsg\":\"OK\",\"data\":{\"job\":\"my job\",\"state\":\"STOPPED\"}}"));

        assertEquals("STARTING", client.start("my job", false));
        assertEquals("STARTING", client.start("my job", true));
        assertEquals("STOPPED", client.stop("my job"));

        assertEquals(List.of(
                "POST /dbsyncer/jobs/my%20job/start {\"resync\":false}",
                "POST /dbsyncer/jobs/my%20job/start {\"resync\":true}",
                "POST /dbsyncer/jobs/my%20job/stop {\"wait\":true,\"timeoutMs\":10000}"), requests);
    }

    @Test
    @DisplayName("非 2xx 抛异常并带上 retMsg（例如运行中的作业 resync 是 409）")
    void conflictCarriesTheServerMessage() {
        answers.put("POST /dbsyncer/jobs/orders/start", new Answer(409,
                "{\"retCode\":409,\"retMsg\":\"job is running; stop it before resync\"}"));
        DbSyncerClient.DbSyncerException error = assertThrows(DbSyncerClient.DbSyncerException.class,
                () -> client.start("orders", true));
        assertEquals("error.dbsyncer.httpStatusWithDetail", error.getMessage());
        assertEquals(List.of(409, "job is running; stop it before resync"), List.of(error.messageArgs()));
    }

    @Test
    @DisplayName("配置校验：非法配置的 400 仍解析出 errors")
    void invalidConfigurationIsAResultNotAnError() throws Exception {
        answers.put("POST /dbsyncer/validate", new Answer(400, """
                {"retCode":400,"retMsg":"bad","data":{"valid":false,
                 "errors":[{"path":"jobs[0].source","message":"unknown connection"}],"warnings":[]}}
                """));
        DbSyncerClient.Validation validation = client.validate();
        assertFalse(validation.valid());
        assertEquals(List.of("jobs[0].source: unknown connection"), validation.errors());

        answers.put("POST /dbsyncer/validate", new Answer(200,
                "{\"retCode\":0,\"retMsg\":\"OK\",\"data\":{\"valid\":true,\"errors\":[],\"warnings\":[]}}"));
        assertTrue(client.validate().valid());
    }

    @Test
    @DisplayName("热加载结果与运行历史")
    void reloadAndRuns() throws Exception {
        answers.put("POST /dbsyncer/reload", new Answer(200, """
                {"retCode":0,"retMsg":"OK","data":{"added":["b"],"updated":[],"removed":["c"],
                 "staleRunning":["c"],"warnings":["job [c] was removed; it keeps running until stopped"],
                 "configHash":"h"}}
                """));
        DbSyncerClient.ReloadResult reload = client.reload();
        assertEquals(List.of("b"), reload.added());
        assertEquals(List.of("c"), reload.staleRunning());
        assertEquals(1, reload.warnings().size());

        answers.put("GET /dbsyncer/jobs/orders/runs?limit=20", new Answer(200, """
                {"retCode":0,"retMsg":"OK","data":{"job":"orders","runs":[
                 {"runId":"r1","startedAt":"2026-12-17T01:00:00Z","endedAt":null,"state":"STREAMING",
                  "error":null,"rowsRead":10,"rowsApplied":9}]}}
                """));
        List<DbSyncerClient.Run> runs = client.runs("orders", 20);
        assertEquals(1, runs.size());
        assertEquals("", runs.get(0).endedAt());
        assertEquals(9, runs.get(0).rowsApplied());
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String uri = exchange.getRequestURI().getRawPath()
                + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery());
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if ("POST".equals(method) && uri.contains("/jobs/")) {
            requests.add(method + " " + uri + " " + body);
        }
        Answer answer = answers.getOrDefault(method + " " + uri,
                new Answer(404, "{\"retCode\":404,\"retMsg\":\"not found\"}"));
        byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(answer.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }
}
