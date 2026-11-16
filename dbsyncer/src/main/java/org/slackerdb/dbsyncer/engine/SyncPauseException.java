package org.slackerdb.dbsyncer.engine;

/** 需要人工介入的数据/DDL 错误：作业进入 PAUSED，而不是 FAILED/重连。 */
public class SyncPauseException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SyncPauseException(String message) {
        super(message);
    }
}
