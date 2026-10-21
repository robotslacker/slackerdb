package org.slackerdb.dbdesk.access;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 连接配置的本地存储（一个 JSON 文件，默认 {@code ~/.dbdesk/connections.json}）。
 *
 * <p><b>为什么是文件而不是数据库</b>：这是"本机控制台"的偏好设置，不是业务数据 ——
 * 丢了最多重新填一次，不该为它引入一个库。用 JSON 是为了人可以直接看/改。</p>
 *
 * <p><b>写入是原子的</b>（先写 {@code .tmp} 再 {@code ATOMIC_MOVE}）：控制台可能被强杀，
 * 半截文件会让下次启动读不出连接。读取遇到坏文件时**退回默认值**而不是抛异常 ——
 * 打不开控制台比少一个连接严重得多。</p>
 */
public final class ConnectionStore {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;

    public ConnectionStore(Path file) {
        this.file = file;
    }

    /** 默认位置：{@code ~/.dbdesk/connections.json}；可用 {@code -Ddbdesk.connections.file=…} 覆盖（CI/测试用）。 */
    public static ConnectionStore defaultStore() {
        String override = System.getProperty("dbdesk.connections.file");
        Path path = override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of(System.getProperty("user.home"), ".dbdesk", "connections.json");
        return new ConnectionStore(path);
    }

    public Path file() {
        return file;
    }

    /** 读全部；文件不存在/损坏都返回默认的"本机 m0"。 */
    public List<ConnectionProfile> load() {
        if (!Files.isRegularFile(file)) {
            return new ArrayList<>(List.of(ConnectionProfile.localDefault()));
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
            JsonNode array = root.path("connections");
            if (!array.isArray()) {
                return new ArrayList<>(List.of(ConnectionProfile.localDefault()));
            }
            List<ConnectionProfile> profiles = new ArrayList<>();
            for (JsonNode node : array) {
                String name = node.path("name").asText("");
                String jdbcUrl = node.path("jdbcUrl").asText("");
                if (name.isBlank() || jdbcUrl.isBlank()) {
                    continue; // 跳过残缺条目，而不是整份作废
                }
                profiles.add(new ConnectionProfile(name, jdbcUrl, node.path("managementUrl").asText("")));
            }
            return profiles.isEmpty()
                    ? new ArrayList<>(List.of(ConnectionProfile.localDefault()))
                    : profiles;
        } catch (IOException | RuntimeException e) {
            return new ArrayList<>(List.of(ConnectionProfile.localDefault()));
        }
    }

    /** 原子写入。 */
    public void save(List<ConnectionProfile> profiles) throws IOException {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode array = root.putArray("connections");
        for (ConnectionProfile profile : profiles) {
            ObjectNode node = array.addObject();
            node.put("name", profile.name());
            node.put("jdbcUrl", profile.jdbcUrl());
            node.put("managementUrl", profile.managementUrl());
        }

        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** 按 name upsert 后保存，返回新的完整列表。 */
    public List<ConnectionProfile> upsert(ConnectionProfile profile) throws IOException {
        List<ConnectionProfile> profiles = load();
        List<ConnectionProfile> updated = new ArrayList<>(profiles.size() + 1);
        boolean replaced = false;
        for (ConnectionProfile existing : profiles) {
            if (existing.name().equals(profile.name())) {
                updated.add(profile);
                replaced = true;
            } else {
                updated.add(existing);
            }
        }
        if (!replaced) {
            updated.add(profile);
        }
        save(updated);
        return List.copyOf(updated);
    }

    /** 按 name 删除后保存，返回新的完整列表。 */
    public List<ConnectionProfile> remove(String name) throws IOException {
        List<ConnectionProfile> remaining = load().stream()
                .filter(profile -> !profile.name().equals(name))
                .toList();
        save(remaining);
        return remaining;
    }
}
