package org.slackerdb.dbmoraine;

import org.slackerdb.dbmoraine.cluster.ClusterSignals;

/** moraine 特有的错误对应的 SQLSTATE，由 dbserver 的 {@code SqlStateMapper} 最先查询。 */
public final class MoraineErrors {

    private MoraineErrors() {
    }

    /**
     * @param lowerCaseMessage 小写的错误消息
     * @return 对应的 SQLSTATE；不是 moraine 的错误时返回 null
     */
    public static String sqlState(String lowerCaseMessage) {
        // 提交已发出但无法确认是否生效：不能报成普通失败，客户端必须对账后再决定是否重做。
        // PostgreSQL 用 40003 statement_completion_unknown 表示同样的含义。
        if (lowerCaseMessage.contains("commit outcome unknown")) {
            return "40003";
        }
        // 另一个节点以写者身份挂载了同一 catalog，本节点的写入被拒绝且没有写入任何字节。
        // 与 PG 备库拒绝写入时一致，用 25006 read_only_sql_transaction；同时通知集群立即降级。
        if (lowerCaseMessage.contains("writer fenced")) {
            ClusterSignals.fenced();
            return "25006";
        }
        return null;
    }
}
