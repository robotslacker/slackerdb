package org.slackerdb.dbmoraine.lease;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 内存中的租约对象，语义与 S3 条件写一致，并可注入故障。
 */
final class MemoryLeaseStore implements LeaseStore {

    /** 下一次写入的行为。 */
    enum Fault {
        /** 正常写入。 */
        NONE,
        /** 写入生效，但调用方得到「结果未知」（响应丢失）。 */
        UNKNOWN_APPLIED,
        /** 写入未生效，调用方得到「结果未知」（请求丢失）。 */
        UNKNOWN_LOST
    }

    private VersionedLease current;
    private long version;
    private boolean readsFail;
    private Fault nextWriteFault = Fault.NONE;
    private boolean writesUnavailable;
    final List<LeaseRecord> history = new ArrayList<>();
    /** {@link #reconnect()} 被调用的次数。 */
    int reconnects;

    synchronized void readsFail(boolean fail) {
        readsFail = fail;
    }

    /** 存储整体不可用：读失败，写结果未知且未生效。 */
    synchronized void unavailable(boolean down) {
        readsFail = down;
        writesUnavailable = down;
    }

    synchronized void nextWrite(Fault fault) {
        nextWriteFault = fault;
    }

    @Override
    public synchronized void reconnect() {
        reconnects++;
    }

    synchronized Optional<LeaseRecord> peek() {
        return Optional.ofNullable(current).map(VersionedLease::record);
    }

    @Override
    public synchronized Optional<VersionedLease> read() throws LeaseStoreException {
        if (readsFail) {
            throw new LeaseStoreException("injected read failure", null);
        }
        return Optional.ofNullable(current);
    }

    @Override
    public synchronized WriteOutcome create(LeaseRecord record) {
        return write(record, current == null);
    }

    @Override
    public synchronized WriteOutcome replace(LeaseRecord record, String expectedEtag) {
        return write(record, current != null && current.etag().equals(expectedEtag));
    }

    private WriteOutcome write(LeaseRecord record, boolean preconditionHolds) {
        Fault fault = nextWriteFault;
        nextWriteFault = Fault.NONE;
        if (writesUnavailable || fault == Fault.UNKNOWN_LOST) {
            return new WriteOutcome.Unknown(new RuntimeException("injected: request lost"));
        }
        if (!preconditionHolds) {
            return new WriteOutcome.Conflict("412 PreconditionFailed");
        }
        current = new VersionedLease(record, "\"v" + (++version) + "\"");
        history.add(record);
        if (fault == Fault.UNKNOWN_APPLIED) {
            return new WriteOutcome.Unknown(new RuntimeException("injected: response lost"));
        }
        return new WriteOutcome.Written(current.etag());
    }
}
