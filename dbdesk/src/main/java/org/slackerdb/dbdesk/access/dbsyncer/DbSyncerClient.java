package org.slackerdb.dbdesk.access.dbsyncer;

import org.slackerdb.dbdesk.i18n.LocalizedException;
import org.slackerdb.dbdesk.i18n.LocalizedMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * dbsyncer（内置 CDC 同步）的管理口客户端：{@code /dbsyncer/*}，以及集群角色 {@code /cluster}。
 *
 * <p>服务端的响应包在 {@code {retCode, retMsg, data}} 里；非 2xx 一律抛 {@link DbSyncerException}，
 * 消息带上服务端的 {@code retMsg}，界面直接显示。只依赖 {@code java.net.http}。</p>
 */
public final class DbSyncerClient implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 本实例的 dbsyncer 能力（{@code GET /dbsyncer/status}）。
     *
     * @param enabled 本实例是否运行 dbsyncer；为假时 {@code reason} 说明原因（例如集群成员）
     */
    public record Status(boolean enabled, String reason, boolean started, boolean autoStart,
                         int jobCount, int runningJobs, String configPath, String configHash) {
    }

    /**
     * 本实例在集群里的角色（{@code GET /cluster}）。
     *
     * @param mode           {@code single} 或 {@code moraine}
     * @param node           本节点 ID（单机为空）
     * @param role           {@code PRIMARY} / {@code MEMBER}（单机为空）
     * @param primaryNode    当前主节点 ID；选主期间为空
     * @param primaryAddress 当前主节点的 PG 地址（host:port）；选主期间为空
     * @param term           当前任期；选主期间为 0
     */
    public record ClusterRole(String mode, String node, String role, String primaryNode,
                              String primaryAddress, long term) {

        public static final ClusterRole SINGLE = new ClusterRole("single", "", "", "", "", 0);

        public boolean cluster() {
            return "moraine".equalsIgnoreCase(mode);
        }

        public boolean primary() {
            return "PRIMARY".equalsIgnoreCase(role);
        }

        public boolean member() {
            return "MEMBER".equalsIgnoreCase(role);
        }

        public boolean electing() {
            return cluster() && primaryNode.isBlank();
        }
    }

    /** 作业里的一张表。 */
    public record TableRow(String source, String target, boolean snapshotDone, long snapshotRows, String lastOp) {
    }

    /**
     * 一个作业的运行状态（{@code GET /dbsyncer/jobs[/{name}]}）。
     *
     * @param lagBytes   落后源库的字节数；算不出时为 null
     * @param lagSeconds 落后源库的秒数（MySQL 增量阶段）；算不出时为 null
     */
    public record Job(String name, String description, String state, String phase, String mode,
                      boolean orphaned, String startedAt, String stoppedAt, long uptimeSeconds,
                      String lastError, String lastFailedDdl, String sourceName, String sourceType,
                      String targetCatalog, String targetSchema, String checkpointType,
                      String checkpointValue, String gtidSet, Long lagBytes, Long lagSeconds,
                      long eventsRead, long eventsApplied, long inserts, long updates, long deletes,
                      long batches, String lastCommitAt, List<TableRow> tables) {

        /** 正在运行（启动、快照或增量）。 */
        public boolean running() {
            return switch (state) {
                case "STARTING", "SNAPSHOT", "STREAMING", "STOPPING" -> true;
                default -> false;
            };
        }

        /** 检查点的展示文本：有 GTID 集合时显示它，否则显示位点。 */
        public String checkpointText() {
            if (gtidSet != null && !gtidSet.isBlank()) {
                return gtidSet;
            }
            return checkpointValue == null ? "" : checkpointValue;
        }
    }

    /** 一次运行（{@code GET /dbsyncer/jobs/{name}/runs}）。 */
    public record Run(String runId, String startedAt, String endedAt, String state, String error,
                      long rowsRead, long rowsApplied) {
    }

    /** 配置校验结果；{@code errors} 每条是 "路径: 消息"。 */
    public record Validation(boolean valid, List<String> errors) {
    }

    /** 热加载结果。 */
    public record ReloadResult(List<String> added, List<String> updated, List<String> removed,
                               List<String> staleRunning, List<String> warnings) {
    }

    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient http;

    public DbSyncerClient(String baseUrl) {
        this(baseUrl, Duration.ofSeconds(10));
    }

    public DbSyncerClient(String baseUrl, Duration timeout) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    public Status status() throws DbSyncerException {
        JsonNode data = data(get("/dbsyncer/status"));
        return new Status(
                data.path("enabled").asBoolean(false),
                text(data, "reason"),
                data.path("started").asBoolean(false),
                data.path("autoStart").asBoolean(false),
                data.path("jobCount").asInt(0),
                data.path("runningJobs").asInt(0),
                text(data, "configPath"),
                text(data, "configHash"));
    }

    /** 集群角色；服务端没有 {@code /cluster}（旧版本）时按单机处理。 */
    public ClusterRole cluster() throws DbSyncerException {
        Response response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/cluster")).GET());
        if (response.status() == 404) {
            return ClusterRole.SINGLE;
        }
        JsonNode root = response.json();
        if (!"moraine".equalsIgnoreCase(text(root, "mode"))) {
            return ClusterRole.SINGLE;
        }
        JsonNode primary = root.path("primary");
        return new ClusterRole(
                "moraine",
                text(root, "node"),
                text(root, "role"),
                primary.isObject() ? text(primary, "node") : "",
                primary.isObject() ? text(primary, "address") : "",
                primary.isObject() ? primary.path("term").asLong(0) : 0);
    }

    public List<Job> jobs() throws DbSyncerException {
        List<Job> jobs = new ArrayList<>();
        for (JsonNode node : data(get("/dbsyncer/jobs")).path("jobs")) {
            jobs.add(job(node));
        }
        return jobs;
    }

    public Job job(String name) throws DbSyncerException {
        return job(data(get("/dbsyncer/jobs/" + encode(name))));
    }

    public List<Run> runs(String name, int limit) throws DbSyncerException {
        List<Run> runs = new ArrayList<>();
        for (JsonNode node : data(get("/dbsyncer/jobs/" + encode(name) + "/runs?limit=" + limit)).path("runs")) {
            runs.add(new Run(
                    text(node, "runId"),
                    text(node, "startedAt"),
                    text(node, "endedAt"),
                    text(node, "state"),
                    text(node, "error"),
                    node.path("rowsRead").asLong(0),
                    node.path("rowsApplied").asLong(0)));
        }
        return runs;
    }

    /**
     * 启动作业。
     *
     * @param resync 为真时清掉检查点与已同步的数据，从快照重新开始
     * @return 服务端接受后的状态
     */
    public String start(String name, boolean resync) throws DbSyncerException {
        ObjectNode body = JSON.createObjectNode();
        body.put("resync", resync);
        return text(data(post("/dbsyncer/jobs/" + encode(name) + "/start", body)), "state");
    }

    /** 停止作业，最多等 10 秒；仍在停止中时返回 {@code STOPPING}。 */
    public String stop(String name) throws DbSyncerException {
        ObjectNode body = JSON.createObjectNode();
        body.put("wait", true);
        body.put("timeoutMs", 10_000);
        return text(data(post("/dbsyncer/jobs/" + encode(name) + "/stop", body)), "state");
    }

    /** 校验服务器上的配置文件。配置非法时服务端回 400，但仍带结构化的 errors。 */
    public Validation validate() throws DbSyncerException {
        Response response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/dbsyncer/validate"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));
        JsonNode data = response.json().path("data");
        if (response.status() == 400 && data.has("valid")) {
            return validation(data);
        }
        response.requireSuccess();
        return validation(data);
    }

    /** 重新读取配置文件：新增、更新、删除作业。 */
    public ReloadResult reload() throws DbSyncerException {
        JsonNode data = data(post("/dbsyncer/reload", JSON.createObjectNode()));
        return new ReloadResult(strings(data.path("added")), strings(data.path("updated")),
                strings(data.path("removed")), strings(data.path("staleRunning")), strings(data.path("warnings")));
    }

    @Override
    public void close() {
        // HttpClient 不需要显式关闭；留这个方法是为了调用方写法统一
    }

    private static Validation validation(JsonNode data) {
        List<String> errors = new ArrayList<>();
        for (JsonNode error : data.path("errors")) {
            String path = text(error, "path");
            String message = text(error, "message");
            errors.add(path.isBlank() ? message : path + ": " + message);
        }
        return new Validation(data.path("valid").asBoolean(false), List.copyOf(errors));
    }

    private static Job job(JsonNode node) {
        JsonNode source = node.path("source");
        JsonNode target = node.path("target");
        JsonNode checkpoint = node.path("checkpoint");
        JsonNode lag = node.path("lag");
        JsonNode metrics = node.path("metrics");
        List<TableRow> tables = new ArrayList<>();
        for (JsonNode table : node.path("tables")) {
            tables.add(new TableRow(
                    text(table, "source"),
                    text(table, "target"),
                    table.path("snapshotDone").asBoolean(false),
                    table.path("snapshotRows").asLong(0),
                    text(table, "lastOp")));
        }
        return new Job(
                text(node, "name"),
                text(node, "description"),
                text(node, "state"),
                text(node, "phase"),
                text(node, "mode"),
                node.path("orphaned").asBoolean(false),
                text(node, "startedAt"),
                text(node, "stoppedAt"),
                node.path("uptimeSeconds").asLong(0),
                text(node, "lastError"),
                text(node, "lastFailedDdl"),
                text(source, "name"),
                text(source, "type"),
                text(target, "catalog"),
                text(target, "schema"),
                text(checkpoint, "type"),
                text(checkpoint, "value"),
                text(checkpoint, "gtidSet"),
                optionalLong(lag, "bytes"),
                optionalLong(lag, "seconds"),
                metrics.path("eventsRead").asLong(0),
                metrics.path("eventsApplied").asLong(0),
                metrics.path("inserts").asLong(0),
                metrics.path("updates").asLong(0),
                metrics.path("deletes").asLong(0),
                metrics.path("batches").asLong(0),
                text(metrics, "lastCommitAt"),
                List.copyOf(tables));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? "" : value.asString("");
    }

    private static Long optionalLong(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asLong() : null;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode value : array) {
            values.add(value.asString(""));
        }
        return List.copyOf(values);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ========== HTTP ==========

    private record Response(int status, String body) {

        JsonNode json() throws DbSyncerException {
            try {
                return body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
            } catch (RuntimeException e) {
                throw new DbSyncerException(LocalizedMessage.of("error.dbsyncer.httpStatusRaw", status, body));
            }
        }

        void requireSuccess() throws DbSyncerException {
            if (status >= 200 && status < 300) {
                return;
            }
            String message = "";
            try {
                message = JSON.readTree(body).path("retMsg").asString("");
            } catch (RuntimeException ignored) {
                // 非 JSON：原样带上
            }
            throw new DbSyncerException(message.isBlank()
                    ? LocalizedMessage.of("error.dbsyncer.httpStatusRaw", status, body)
                    : LocalizedMessage.of("error.dbsyncer.httpStatusWithDetail", status, message));
        }
    }

    private static JsonNode data(Response response) throws DbSyncerException {
        response.requireSuccess();
        return response.json().path("data");
    }

    private Response get(String path) throws DbSyncerException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET());
    }

    private Response post(String path, JsonNode body) throws DbSyncerException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }

    private Response send(HttpRequest.Builder builder) throws DbSyncerException {
        try {
            HttpResponse<String> response = http.send(builder.timeout(timeout).build(),
                    HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body() == null ? "" : response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DbSyncerException(e, "error.dbsyncer.unreachable", e.getMessage());
        } catch (Exception e) {
            throw new DbSyncerException(e, "error.dbsyncer.unreachable", e.getMessage());
        }
    }

    /**
     * dbsyncer 调用失败：携带 i18n key 与参数，由界面层用 {@code I18n.message(e)} 按当前语言渲染。
     */
    public static class DbSyncerException extends LocalizedException {
        public DbSyncerException(Throwable cause, String messageKey, Object... messageArgs) {
            super(cause, messageKey, messageArgs);
        }

        public DbSyncerException(LocalizedMessage detail) {
            super(detail.messageKey(), detail.messageArgs());
        }
    }
}
