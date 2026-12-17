package org.slackerdb.dbsyncer.target;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 宿主提供的 DuckDB 入口：dbserver 用 backendSysConnection.duplicate() 实现。
 */
public interface DuckDbHost {

    Connection duplicate() throws SQLException;

    /** 实例库 catalog 名（没有 --data 时是 memory）。 */
    String catalog();

    /**
     * 错误对应的 SQLSTATE。内嵌 DuckDB 的异常大多不带 SQLSTATE，dbserver 按消息映射
     * （{@code 40001} 冲突、{@code 40003} 提交结果未知、{@code 25006} 写者被 fence、{@code 08006} 等），
     * 与客户端经 pgwire 看到的一致。
     */
    default String sqlState(SQLException error) {
        return error.getSQLState();
    }

    /**
     * 本节点是 moraine 集群的主节点：上一任主节点失去租约时仍在运行的作业，由本节点从湖里的检查点续传。
     * 单机实例返回 false，残留的运行态照旧标成 FAILED。
     */
    default boolean resumesInterruptedJobs() {
        return false;
    }
}
