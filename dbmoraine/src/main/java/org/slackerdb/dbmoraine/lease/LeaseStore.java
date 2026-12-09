package org.slackerdb.dbmoraine.lease;

import java.util.Optional;

/**
 * 租约对象的存储。实现必须满足：读是强一致的；条件写是原子的，
 * 并发的条件写只有一个成功。S3 实现见 {@link S3LeaseStore}。
 *
 * <p>实现不得自行重试条件写：重试会把「结果未知」掩盖成「冲突」或「成功」。
 */
public interface LeaseStore {

    /** 读取当前版本；对象不存在时返回空。 */
    Optional<VersionedLease> read() throws LeaseStoreException;

    /** 仅当对象不存在时创建（If-None-Match: *）。 */
    WriteOutcome create(LeaseRecord record);

    /** 仅当当前版本的 ETag 等于 {@code expectedEtag} 时替换（If-Match）。 */
    WriteOutcome replace(LeaseRecord record, String expectedEtag);

    /**
     * 丢弃现有连接与客户端状态，重新建立。{@link LeaseManager} 在连续失败一段时间后调用，
     * 用于从客户端自身卡住的状态里恢复。默认什么也不做。
     */
    default void reconnect() {
    }
}
