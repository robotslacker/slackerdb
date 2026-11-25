package org.slackerdb.dbcli.engine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code _LOAD RDBMS} 载入的**命名连接定义**（来自 Hop 的 {@code metadata/rdbms/*.json}）。
 *
 * <p>这里只保存 JSON 里的**原文**（{@code manualUrl} / {@code hostname} / {@code port} /
 * {@code databaseName} / {@code username} / {@code password}）。{@code ${...}} 在 {@code _USE}
 * 的时候才用**当时的**脚本变量解析，因此 {@code --var}、环境变量、{@code _SET} 都能生效，
 * 也不会把口令等敏感值提前展开进内存里的“死”配置。</p>
 *
 * <p>命名连接与 {@code _CONNECT ... AS <name>} 落在同一张会话表里：{@code _USE <name>} 先看
 * 活着的命名会话，没有再按本目录的定义连一条。因此“先用过、再切回”不会重复建连。</p>
 */
public final class ConnectionCatalog {

    /**
     * 一条连接定义。
     *
     * @param name   JSON 的 {@code name}（缺失时用文件名去扩展名）
     * @param fields 字段原文（键见类注释）
     */
    public record Definition(String name, Map<String, String> fields) {
    }

    private final Map<String, Definition> byName = new LinkedHashMap<>();

    /** 登记/覆盖一条定义（同名以后来的为准）。 */
    public void add(Definition definition) {
        if (definition == null || definition.name() == null || definition.name().isBlank()) {
            throw new IllegalArgumentException("RDBMS connection definition needs a name.");
        }
        byName.put(definition.name(), definition);
    }

    public boolean contains(String name) {
        return name != null && byName.containsKey(name);
    }

    public Definition get(String name) {
        return name == null ? null : byName.get(name);
    }

    /** 已登记的名字（保持载入顺序）。 */
    public List<String> names() {
        return List.copyOf(byName.keySet());
    }

    public int size() {
        return byName.size();
    }

    public void clear() {
        byName.clear();
    }

    /**
     * 把一条定义变成 {@code _CONNECT} 的 IR（供 {@code _USE} 现连）。
     *
     * <p>优先用 {@code manualUrl}（Hop 已经拼好的 URL）；没有才用
     * {@code jdbc:slackerdb://host:port/database} 拼。解析后仍含 {@code ${...}} 视为未解析，
     * 直接报错——否则驱动会拿一个字面量占位符去连，错误信息很难懂。</p>
     *
     * @throws IllegalArgumentException 定义缺失或 URL 无法确定
     */
    public Map<String, Object> connectIr(String name, VariableResolver variables) {
        Definition definition = byName.get(name);
        if (definition == null) {
            throw new IllegalArgumentException("RDBMS connection [" + name + "] is not loaded.");
        }
        Map<String, String> fields = definition.fields();
        String url = resolve(fields.get("manualUrl"), variables);
        if (url == null || url.isBlank()) {
            String host = resolve(fields.get("hostname"), variables);
            String port = resolve(fields.get("port"), variables);
            if (host == null || host.isBlank() || port == null || port.isBlank()) {
                throw new IllegalArgumentException("RDBMS connection [" + name
                        + "] has neither manualUrl nor hostname/port.");
            }
            String scheme = jdbcScheme(fields.get("pluginId"));
            if (scheme == null) {
                throw new IllegalArgumentException("RDBMS connection [" + name
                        + "] has no manualUrl and pluginId [" + fields.get("pluginId")
                        + "] cannot be turned into a JDBC URL.");
            }
            String database = resolve(fields.get("databaseName"), variables);
            url = scheme + "://" + host + ":" + port + "/"
                    + (database == null ? "" : database);
        }
        if (url.contains("${")) {
            throw new IllegalArgumentException("Unresolved variable in RDBMS connection [" + name
                    + "]: " + url);
        }
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("name", "CONNECT");
        ir.put("connectString", url);
        ir.put("jdbcUrl", url);
        putIfPresent(ir, "username", resolve(fields.get("username"), variables));
        putIfPresent(ir, "password", resolve(fields.get("password"), variables));
        return ir;
    }

    /** Hop {@code pluginId} → JDBC URL scheme；没有 manualUrl 时用它拼 URL。 */
    private static String jdbcScheme(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            return "jdbc:slackerdb";
        }
        switch (pluginId.strip().toUpperCase(java.util.Locale.ROOT)) {
            case "MYSQL":
                return "jdbc:mysql";
            case "POSTGRESQL":
            case "POSTGRES":
                return "jdbc:postgresql";
            case "GENERIC":
            case "SLACKERDB":
                return "jdbc:slackerdb";
            default:
                return null;
        }
    }
    private static String resolve(String value, VariableResolver variables) {
        return variables == null ? value : variables.resolve(value);
    }

    private static void putIfPresent(Map<String, Object> ir, String key, String value) {
        if (value != null && !value.isBlank()) {
            ir.put(key, value);
        }
    }
}
