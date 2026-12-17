package org.slackerdb.dbsyncer.it;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * PostgreSQL 端到端测试的连接参数：源库地址只配一处。
 *
 * <ul>
 *   <li>{@code dbsyncer.it.pg.host}：{@code host:port}，默认内网测试实例；</li>
 *   <li>{@code dbsyncer.it.pg.user} / {@code .password} / {@code .db}；</li>
 *   <li>{@code dbsyncer.it.pg.url}：测试代码与作业 YAML 共用的 JDBC URL，默认由 host 与 db 推导。</li>
 * </ul>
 *
 * <p>源库必须是 PostgreSQL 18（README 第 1 节），{@code wal_level=logical}。</p>
 */
final class PgIt {

    static final String HOST = IntegrationSupport.property("dbsyncer.it.pg.host", "192.168.183.147:5432");
    static final String USER = IntegrationSupport.property("dbsyncer.it.pg.user", "postgres");
    static final String PASSWORD = IntegrationSupport.property("dbsyncer.it.pg.password", "123456");
    static final String DATABASE = IntegrationSupport.property("dbsyncer.it.pg.db", "postgres");

    static final String URL = IntegrationSupport.property("dbsyncer.it.pg.url",
            "jdbc:postgresql://" + HOST + "/" + DATABASE);

    private PgIt() {
    }

    static Connection connect() throws SQLException {
        return IntegrationSupport.connect(URL, USER, PASSWORD);
    }

    /** 作业的 publication / 复制槽在作业停止后仍保留：测试结束时删掉，免得占住 WAL 和槽位。 */
    static void dropReplication(Connection pg, String jobName) {
        String slot = org.slackerdb.dbsyncer.util.ReplicationNames.slot(jobName);
        String publication = org.slackerdb.dbsyncer.util.ReplicationNames.publication(jobName);
        try {
            IntegrationSupport.execute(pg, "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots"
                    + " WHERE slot_name = '" + slot + "' AND NOT active");
            IntegrationSupport.execute(pg, "DROP PUBLICATION IF EXISTS \"" + publication + "\"");
        } catch (SQLException e) {
            System.out.println("[IT] cannot drop replication objects of " + jobName + ": " + e.getMessage());
        }
    }
}
