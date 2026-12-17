package org.slackerdb.dbsyncer.it;

/**
 * MySQL 端到端测试的连接参数：源库地址只配一处。
 *
 * <ul>
 *   <li>{@code dbsyncer.it.mysql.host}：{@code host:port}，默认内网测试实例；</li>
 *   <li>{@code dbsyncer.it.mysql.user} / {@code .password} / {@code .db}；</li>
 *   <li>{@code dbsyncer.it.mysql.url}：测试代码自己用的 JDBC URL（不带库名），默认由 host 推导；</li>
 *   <li>{@code dbsyncer.it.mysql.jdbcUrl}：写进作业 YAML 的 JDBC URL，默认由 host 推导。</li>
 * </ul>
 *
 * <p>作业 URL 默认只带 README 推荐的参数（{@code useCursorFetch}/{@code useServerPrepStmts}），
 * 不加 {@code serverTimezone}、{@code tinyInt1isBit} 之类会掩盖问题的参数：测试要覆盖用户照文档配置的情形。</p>
 */
final class MySqlIt {

    static final String HOST = IntegrationSupport.property("dbsyncer.it.mysql.host", "192.168.183.147:3406");
    static final String USER = IntegrationSupport.property("dbsyncer.it.mysql.user", "root");
    static final String PASSWORD = IntegrationSupport.property("dbsyncer.it.mysql.password", "123456");
    static final String DATABASE = IntegrationSupport.property("dbsyncer.it.mysql.db", "jtls_sdc");

    static final String SERVER_URL = IntegrationSupport.property("dbsyncer.it.mysql.url",
            "jdbc:mysql://" + HOST + "/?connectTimeout=5000&socketTimeout=60000"
                    + "&allowPublicKeyRetrieval=true");

    static final String JOB_URL = IntegrationSupport.property("dbsyncer.it.mysql.jdbcUrl",
            "jdbc:mysql://" + HOST + "/" + DATABASE + "?useCursorFetch=true&useServerPrepStmts=true");

    private MySqlIt() {
    }
}
