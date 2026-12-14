package org.slackerdb.dbserver.test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * 测试用的 path-style S3：只有一个桶 {@code lake}，实现 GetObject、PutObject 与 ListObjectsV2（带 {@code /} 分隔）。
 * 键以 {@code secret/} 开头的一律回 403，用来测访问被拒。
 */
final class FakeS3 implements AutoCloseable {

    final Map<String, String> objects = new ConcurrentSkipListMap<>();
    private final HttpServer server;
    final String endpoint;

    FakeS3() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 这个存储上某个键的完整位置，写法与 ducklake_path 相同。 */
    String at(String key) {
        return "us-east-1:" + endpoint + "/lake/" + key;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String[] parts = path.substring(1).split("/", 2);
        String bucket = parts[0];
        String key = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        if (!"lake".equals(bucket)) {
            respond(exchange, 404, error("NoSuchBucket"));
            return;
        }
        if (key.startsWith("secret/") || query.getOrDefault("prefix", "").startsWith("secret/")) {
            respond(exchange, 403, error("AccessDenied"));
            return;
        }
        if ("PUT".equals(exchange.getRequestMethod())) {
            objects.put(key, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add("ETag", "\"" + Integer.toHexString(objects.get(key).hashCode()) + "\"");
            respond(exchange, 200, "");
            return;
        }
        if (key.isEmpty() && "2".equals(query.get("list-type"))) {
            String prefix = query.getOrDefault("prefix", "");
            StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<ListBucketResult><Name>lake</Name><Prefix>" + prefix + "</Prefix><IsTruncated>false</IsTruncated>");
            TreeSet<String> folders = new TreeSet<>();
            for (String k : objects.keySet()) {
                if (!k.startsWith(prefix)) {
                    continue;
                }
                String rest = k.substring(prefix.length());
                int slash = rest.indexOf('/');
                if (slash >= 0) {
                    folders.add(prefix + rest.substring(0, slash + 1));
                } else {
                    xml.append("<Contents><Key>").append(k).append("</Key><Size>1</Size></Contents>");
                }
            }
            for (String folder : folders) {
                xml.append("<CommonPrefixes><Prefix>").append(folder).append("</Prefix></CommonPrefixes>");
            }
            respond(exchange, 200, xml.append("</ListBucketResult>").toString());
            return;
        }
        String content = objects.get(key);
        if (content == null) {
            respond(exchange, 404, error("NoSuchKey"));
        } else {
            respond(exchange, 200, content);
        }
    }

    private static String error(String code) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>" + code + "</Code><Message>" + code
                + "</Message></Error>";
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                map.put(name, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
