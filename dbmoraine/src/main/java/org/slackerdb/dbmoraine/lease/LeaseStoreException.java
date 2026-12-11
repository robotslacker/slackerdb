package org.slackerdb.dbmoraine.lease;

/** 租约存储暂时不可用（读取失败）。 */
public class LeaseStoreException extends Exception {
    public LeaseStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
