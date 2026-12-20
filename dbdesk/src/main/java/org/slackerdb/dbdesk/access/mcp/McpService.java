package org.slackerdb.dbdesk.access.mcp;

/**
 * 一个数据服务在 MCP 里的样子（资源 {@code slackerdb://services}）：工具页选择"调用数据服务"时用它列出可绑定的服务。
 *
 * @param tool 调用它的工具名（{@code svc_<名字>_<版本>}）；服务端关闭了服务工具或撞名时为 {@code null}
 */
public record McpService(String name, String version, String method, String description, String category,
                         String tool) {
}
