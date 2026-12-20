package org.slackerdb.dbdesk.access.mcp;

/**
 * MCP 工具定义（{@code tools/list} 的展示字段）。
 *
 * @param inputSchema JSON Schema，保留为通用对象，避免把 MCP 的 schema 形状写死；
 *                    注册绑定服务的工具时可为 {@code null}（由服务的参数生成）
 * @param kind        工具从哪来：{@code builtin}（内置）、{@code custom}（注册的）、{@code service}（每个数据服务一个）；
 *                    旧服务器不给时为 {@code null}
 * @param handler     工具做什么：{@code builtin:<名字>}、{@code service:<服务>[@<版本>]}、{@code echo}（只回显入参）
 */
public record McpTool(String name, String description, Object inputSchema, String category,
                      String kind, String handler) {

    public static final String KIND_BUILTIN = "builtin";
    public static final String KIND_CUSTOM = "custom";
    public static final String KIND_SERVICE = "service";

    /** 只有注册的工具能注销；旧服务器不给 kind 时按可注销处理，由服务器判断。 */
    public boolean removable() {
        return kind == null || KIND_CUSTOM.equals(kind);
    }
}
