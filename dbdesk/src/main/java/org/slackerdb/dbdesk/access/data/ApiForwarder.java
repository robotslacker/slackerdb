package org.slackerdb.dbdesk.access.data;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * 把浏览器对数据服务的请求原样转给 dbserver 的 {@code /api/{version}/{name}}。
 *
 * <p>只做传输：不解析、不改写响应体，也不做任何鉴权（dbDesk 是内部工具）。
 * 放在 access 层是因为它开 HTTP 连接；Spring 的控制器只负责把请求交给它。</p>
 */
public final class ApiForwarder {

    /** 转发结果：状态码、内容类型、原始字节。 */
    public record Response(int status, String contentType, byte[] body) {
    }

    private final HttpClient http;
    private final Duration timeout;

    public ApiForwarder(Duration timeout) {
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    /**
     * @param endpoint dbserver 管理口地址，例如 {@code http://127.0.0.1:8080}
     * @param method   GET 或 POST
     * @param query    原始查询串（不含 {@code ?}），可为空
     * @param body     POST 请求体，GET 时忽略
     */
    public Response forward(String endpoint, String method, String version, String name,
                            String query, byte[] body) throws IOException, InterruptedException {
        return forward(endpoint, method, version, name, query, body, Map.of());
    }

    /**
     * 同上，另带请求头（数据服务页"试调用"用它传 {@code snapshotLimit: 0} 绕过缓存）。
     */
    public Response forward(String endpoint, String method, String version, String name,
                            String query, byte[] body, Map<String, String> headers)
            throws IOException, InterruptedException {
        String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        String target = base + callPath(version, name)
                + (query == null || query.isEmpty() ? "" : "?" + query);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target)).timeout(timeout);
        if (headers != null) {
            headers.forEach(builder::header);
        }
        if ("POST".equalsIgnoreCase(method)) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body == null ? new byte[0] : body));
        } else {
            builder.GET();
        }
        HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        String contentType = response.headers().firstValue("Content-Type").orElse("application/json");
        return new Response(response.statusCode(), contentType, response.body());
    }

    /**
     * 服务的调用路径 {@code /api/<版本>/<服务名>}，两段都按路径段编码：
     * 名字里有空格等字符时（服务端允许），不编码会让 {@code URI.create} 直接抛异常。
     */
    public static String callPath(String version, String name) {
        return "/api/" + encodeSegment(version) + "/" + encodeSegment(name);
    }

    private static String encodeSegment(String text) {
        return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
