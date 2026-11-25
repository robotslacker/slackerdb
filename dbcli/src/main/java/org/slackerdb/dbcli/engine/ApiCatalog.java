package org.slackerdb.dbcli.engine;

import org.slackerdb.dbcli.api.ApiConnection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code _API USING} 自动加载的 REST 连接定义。
 *
 * <p>与连接目录一样是**每个会话一份**；{@code _START} 共享，作业有独立副本。
 * 载入只登记；{@code base_url} 里的 {@code ${...}} 在 {@code _API} 调用时由
 * {@code VariableResolver} 解析（与 RDBMS 的 {@code _USE} 一致）。</p>
 */
public final class ApiCatalog {

    private final Map<String, ApiConnection> byName = new LinkedHashMap<>();

    public void add(ApiConnection connection) {
        if (connection == null || connection.name() == null || connection.name().isBlank()) {
            throw new IllegalArgumentException("API connection definition needs a name.");
        }
        byName.put(connection.name(), connection);
    }

    public boolean contains(String name) {
        return name != null && byName.containsKey(name);
    }

    public ApiConnection get(String name) {
        return name == null ? null : byName.get(name);
    }

    public List<String> names() {
        return List.copyOf(byName.keySet());
    }

    public int size() {
        return byName.size();
    }

    public void clear() {
        byName.clear();
    }
}
