package org.slackerdb.dbdesk.access.portal;

import org.slackerdb.dbdesk.access.http.ManagementClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 门户访问日志（M6）：服务端后端走 `/portal-access`，文件后端追加到
 * {@code ~/.dbdesk/portal-access.jsonl}。
 *
 * <p>写日志是**尽力而为**：门户页哪怕日志写失败也必须正常渲染（用户在看板，不该被审计拖住），
 * 所以 {@link #record} 吞掉异常并返回布尔值，调用方不需要 try/catch。</p>
 */
public final class PortalAccessLog {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LIMIT = 500;

    /** 一条访问记录。 */
    public record Entry(String portalId, String token, String path, String at) {
    }

    private final Path file;
    private final String managementUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public PortalAccessLog(Path file, String managementUrl) {
        this.file = file;
        this.managementUrl = managementUrl;
    }

    /** 默认：有管理口就写服务端，否则写本机文件。 */
    public static PortalAccessLog defaultLog() {
        String managementUrl = System.getProperty("dbdesk.management.url");
        String override = System.getProperty("dbdesk.portal-access.file");
        Path target = override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of(System.getProperty("user.home"), ".dbdesk", "portal-access.jsonl");
        return new PortalAccessLog(target,
                managementUrl == null || managementUrl.isBlank() ? null : managementUrl);
    }

    /** 记录一次访问；失败返回 false（不抛异常）。 */
    public boolean record(String portalId, String token, String path) {
        Entry entry = new Entry(portalId, token == null ? "" : token,
                path == null ? "" : path, Instant.now().toString());
        if (managementUrl != null) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("portalId", entry.portalId());
                body.put("token", entry.token());
                body.put("path", entry.path());
                HttpRequest request = HttpRequest.newBuilder(URI.create(managementUrl + "/portal-access"))
                        .timeout(Duration.ofSeconds(3))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body),
                                StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                return response.statusCode() >= 200 && response.statusCode() < 300;
            } catch (Exception ignored) {
                return false;
            }
        }
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, JSON.writeValueAsString(Map.of(
                            "portalId", entry.portalId(),
                            "token", entry.token(),
                            "path", entry.path(),
                            "at", entry.at())) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** 最近的访问记录（新在前）。{@code portalId} 为空表示不过滤。 */
    public List<Entry> recent(String portalId, int limit) {
        int bound = Math.max(1, Math.min(MAX_LIMIT, limit));
        if (managementUrl != null) {
            return recentFromServer(portalId, bound);
        }
        return recentFromFile(portalId, bound);
    }

    private List<Entry> recentFromServer(String portalId, int limit) {
        try {
            String url = managementUrl + "/portal-access?limit=" + limit
                    + (portalId == null || portalId.isBlank() ? "" : "&portalId=" + portalId);
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return List.of();
            }
            List<Entry> entries = new ArrayList<>();
            JsonNode root = JSON.readTree(response.body());
            for (JsonNode node : root.path("items")) {
                entries.add(new Entry(node.path("portalId").asString(""),
                        node.path("token").asString(""),
                        node.path("path").asString(""),
                        node.path("at").asString("")));
            }
            return entries;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private List<Entry> recentFromFile(String portalId, int limit) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>();
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0 && entries.size() < limit; i--) {
                String line = lines.get(i);
                if (line.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = JSON.readTree(line);
                    String id = node.path("portalId").asString("");
                    if (portalId == null || portalId.isBlank() || portalId.equals(id)) {
                        entries.add(new Entry(id, node.path("token").asString(""),
                                node.path("path").asString(""), node.path("at").asString("")));
                    }
                } catch (RuntimeException ignored) {
                    // 半截行（进程被杀）跳过
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        return entries;
    }

    /** 是否是服务端后端（页面提示用）。 */
    public boolean serverBacked() {
        return managementUrl != null;
    }

    /** 测试/排查：直接用管理口探测是否可达。 */
    public static boolean managementReachable(String managementUrl) {
        try (ManagementClient client = new ManagementClient(managementUrl)) {
            client.health();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
