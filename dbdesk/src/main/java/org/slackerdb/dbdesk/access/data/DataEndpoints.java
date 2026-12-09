package org.slackerdb.dbdesk.access.data;

/**
 * 仪表板取数的默认端点（dbserver 管理口地址）。仪表板定义里的 {@code endpoint} 为空时用它。
 *
 * <p>来源依次为：启动时由 web 层注入的 {@code dbdesk.data.endpoint}（Spring 配置/命令行）、
 * 同名系统属性、{@code dbdesk.management.url}、{@code http://127.0.0.1:8080}。
 * 代理（转发）与设计器（服务列表、试取数）都用这里，保证两边指向同一个 dbserver。</p>
 */
public final class DataEndpoints {

    private static volatile String configured;

    private DataEndpoints() {
    }

    /** web 层在启动时调用（空值忽略）。 */
    public static void configure(String endpoint) {
        configured = endpoint == null || endpoint.isBlank() ? null : endpoint.strip();
    }

    public static String defaultEndpoint() {
        for (String candidate : new String[] {configured, System.getProperty("dbdesk.data.endpoint"),
                System.getProperty("dbdesk.management.url")}) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.strip();
            }
        }
        return "http://127.0.0.1:8080";
    }

    /** 仪表板端点为空时回落到默认端点。 */
    public static String resolve(String dashboardEndpoint) {
        return dashboardEndpoint == null || dashboardEndpoint.isBlank() ? defaultEndpoint() : dashboardEndpoint.strip();
    }
}
