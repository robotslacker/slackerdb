package org.slackerdb.dbdesk.access.data;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 设计器的"试取数"：按组件的 source 调一次数据服务，返回列信息与前几行，用于字段映射下拉与预览表。
 *
 * <p>走与浏览器相同的 {@link ApiForwarder}（同一个端点、同一套参数传法），所以这里能取到的，
 * 画布上也能取到。</p>
 */
public final class ServicePreview {

    /** 预览结果；{@code error} 非空表示失败（其余字段为空）。 */
    public record Result(List<String> columns, List<String> types, List<List<Object>> rows, int totalRows,
                         long millis, String error, boolean cached) {
        public boolean ok() {
            return error == null;
        }

        static Result failure(String message, long millis) {
            return new Result(List.of(), List.of(), List.of(), 0, millis, message, false);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ApiForwarder forwarder;

    public ServicePreview() {
        this(new ApiForwarder(Duration.ofSeconds(60)));
    }

    public ServicePreview(ApiForwarder forwarder) {
        this.forwarder = forwarder;
    }

    public Result fetch(String endpoint, String method, String version, String name, Map<String, ?> params,
                        int maxRows) {
        return fetch(endpoint, method, version, name, params, Map.of(), maxRows);
    }

    /** 带请求头的取数（如 {@code snapshotLimit: 0} 绕过缓存、{@code maxExecutionTime}）。 */
    public Result fetch(String endpoint, String method, String version, String name, Map<String, ?> params,
                        Map<String, String> headers, int maxRows) {
        long started = System.nanoTime();
        try {
            boolean post = "POST".equalsIgnoreCase(method);
            Map<String, Object> values = new LinkedHashMap<>();
            if (params != null) {
                params.forEach((k, v) -> {
                    if (v != null && !String.valueOf(v).isBlank()) {
                        values.put(k, v);
                    }
                });
            }
            String query = post ? null : values.entrySet().stream()
                    .map(e -> encode(e.getKey()) + "=" + encode(String.valueOf(e.getValue())))
                    .collect(Collectors.joining("&"));
            byte[] body = post ? JSON.writeValueAsBytes(values) : null;
            ApiForwarder.Response response = forwarder.forward(endpoint, post ? "POST" : "GET", version, name,
                    query == null || query.isEmpty() ? null : query, body, headers);
            return parse(response.status(), response.body(), maxRows, millisSince(started));
        } catch (IOException | IllegalArgumentException e) {
            return Result.failure(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), millisSince(started));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.failure("interrupted", millisSince(started));
        }
    }

    /** dbserver 返回体 → Result（单测直接调用）。 */
    static Result parse(int status, byte[] body, int maxRows, long millis) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (RuntimeException e) {
            return Result.failure("HTTP " + status, millis);
        }
        if (root.path("retCode").asInt(-1) != 0) {
            String message = root.path("retMsg").asString("");
            return Result.failure(message.isBlank() ? "HTTP " + status : message, millis);
        }
        JsonNode data = root.path("data");
        List<String> columns = new ArrayList<>();
        data.path("columnNames").forEach(n -> columns.add(n.asString("")));
        List<String> types = new ArrayList<>();
        data.path("columnTypes").forEach(n -> types.add(n.asString("")));
        List<List<Object>> rows = new ArrayList<>();
        JsonNode dataset = data.path("dataset");
        for (int i = 0; i < dataset.size() && i < maxRows; i++) {
            List<Object> row = new ArrayList<>();
            dataset.get(i).forEach(cell -> row.add(cell.isNull() ? null
                    : cell.isNumber() ? cell.numberValue() : cell.isBoolean() ? cell.asBoolean() : cell.isString() ? cell.asString() : cell.toString()));
            rows.add(row);
        }
        return new Result(List.copyOf(columns), List.copyOf(types), rows, dataset.size(), millis, null,
                root.path("cached").asBoolean(false));
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static long millisSince(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
