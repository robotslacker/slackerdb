package org.slackerdb.dbdesk.access;

import org.slackerdb.common.profiles.ProfileStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 控制台的连接配置存储。**契约 C-4**：与 {@code dbcli} 共用 {@code ~/.slackerdb/profiles.json}，
 * 读写规则（默认项、原子写、坏文件降级、旧格式迁移）都在 {@link ProfileStore} 里，这里只做
 * "URL 形态 ↔ host/port/database" 的转换。
 *
 * <p>为什么控制台的历史版本用 {@code ~/.dbdesk/connections.json}（只有 jdbcUrl）：
 * 那时候还没有 CLI 共用需求。现在统一到 C-4 —— 两处各存一份格式不同步，是维护上最疼的地方。
 * 旧文件不需要手工迁移：{@code ProfileStore} 读的时候认识旧格式，下一次保存自动升级。</p>
 */
public final class ConnectionStore {

    private final Path file;
    private final ProfileStore store;

    public ConnectionStore(Path file) {
        this.file = file;
        this.store = new ProfileStore(file);
    }

    /** 默认位置：{@code ~/.slackerdb/profiles.json}（C-4）；可用 {@code -Ddbdesk.connections.file=…} 覆盖。 */
    public static ConnectionStore defaultStore() {
        String override = System.getProperty("dbdesk.connections.file");
        Path path = override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of(System.getProperty("user.home"), ".slackerdb", "profiles.json");
        return new ConnectionStore(path);
    }

    public Path file() {
        return file;
    }

    /** 读全部；文件不存在/损坏都返回默认的"本机 m0"。 */
    public List<ConnectionProfile> load() {
        List<ConnectionProfile> profiles = new ArrayList<>();
        for (org.slackerdb.common.profiles.ConnectionProfile profile : store.profiles()) {
            try {
                profiles.add(toConsoleProfile(profile));
            } catch (RuntimeException ignored) {
                // 单条坏了跳过，不影响其它连接
            }
        }
        return profiles.isEmpty() ? new ArrayList<>(List.of(ConnectionProfile.localDefault())) : profiles;
    }

    /** 原子写入。 */
    public void save(List<ConnectionProfile> profiles) throws IOException {
        List<org.slackerdb.common.profiles.ConnectionProfile> common = new ArrayList<>(profiles.size());
        for (ConnectionProfile profile : profiles) {
            common.add(toCommonProfile(profile));
        }
        String defaultName = profiles.isEmpty() ? null : profiles.get(0).name();
        store.save(common, defaultName);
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

    // ========== 形态转换 ==========

    private static ConnectionProfile toConsoleProfile(org.slackerdb.common.profiles.ConnectionProfile profile) {
        return new ConnectionProfile(profile.name(), profile.jdbcUrl(), profile.managementUrl());
    }

    /**
     * {@code jdbc:postgresql://host:port/database[?k=v]} → C-4 的 host/port/database。
     *
     * <p>解析失败就抛 {@link IllegalArgumentException}：宁可让调用方看到"这条配置存不进去"，
     * 也不要静默写一条 host 为空的记录。</p>
     */
    private static org.slackerdb.common.profiles.ConnectionProfile toCommonProfile(ConnectionProfile profile) {
        String url = profile.jdbcUrl();
        String prefix = "jdbc:postgresql://";
        if (!url.startsWith(prefix)) {
            throw new IllegalArgumentException("只支持 pgwire 连接串: " + url);
        }
        String rest = url.substring(prefix.length());
        String options = "";
        int query = rest.indexOf('?');
        if (query >= 0) {
            options = rest.substring(query + 1);
            rest = rest.substring(0, query);
        }
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        String database = slash < 0 ? "" : rest.substring(slash + 1);
        int colon = hostPort.lastIndexOf(':');
        String host = colon < 0 ? hostPort : hostPort.substring(0, colon);
        int port = colon < 0 ? 5432 : Integer.parseInt(hostPort.substring(colon + 1));

        int portX = 0;
        String managementUrl = profile.managementUrl();
        if (managementUrl != null && !managementUrl.isBlank()) {
            int lastColon = managementUrl.lastIndexOf(':');
            if (lastColon > 0) {
                try {
                    portX = Integer.parseInt(managementUrl.substring(lastColon + 1).replaceAll("/.*$", "").trim());
                } catch (NumberFormatException ignored) {
                    portX = 0;
                }
            }
        }

        java.util.Map<String, String> parsedOptions = new java.util.LinkedHashMap<>();
        for (String pair : options.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                parsedOptions.put(pair.substring(0, equals), pair.substring(equals + 1));
            }
        }
        return new org.slackerdb.common.profiles.ConnectionProfile(profile.name(),
                org.slackerdb.common.profiles.ConnectionProfile.KIND_SERVER,
                host, port, portX, database, "", parsedOptions);
    }
}
