package org.slackerdb.dbsyncer.engine;

import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.SpillableEventList;
import org.slackerdb.dbsyncer.model.TxPosition;

import java.util.ArrayList;
import java.util.List;

/**
 * 跨多个源事务聚合事件；flush 时把最后一个事务位点一起提交。
 *
 * <p>只推进位点的批次（没有事件）也会记下位点：缓冲里没有事件时，{@link #take()} 仍返回一个
 * 只带位点的 {@link Pending}，由调用方写一次只含位点的检查点。否则同步的表长期不变时，
 * 检查点会停在最后一次相关事务上，重启要重放大量无关 binlog，超过保留期后只能 resync。</p>
 */
final class BatchBuffer {

    private final List<ChangeEvent> events = new ArrayList<>();
    private TxPosition position;
    /** position 是否还没交给 take()。 */
    private boolean positionPending;
    private long bytes;
    /** 缓冲中最早一个事件所在事务的源库提交时间；用于 lag 秒数。0 表示没有事件或未知。 */
    private long oldestSourceTime;

    /** 已溢出到磁盘的大事务：不复制进缓冲（那会把它读回内存），原样交给 take()。 */
    private List<ChangeEvent> large;

    /**
     * 放入一个已溢出的大事务。调用方必须先把缓冲 flush 掉，并在之后立刻再 flush 一次：
     * 它不与其他批次合并。
     */
    synchronized void addLarge(ChangeBatch batch) {
        if (!events.isEmpty() || large != null) {
            throw new IllegalStateException("flush the buffer before adding a spilled transaction");
        }
        large = batch.events();
        position = batch.position();
        positionPending = true;
        oldestSourceTime = batch.sourceTime();
    }

    synchronized void add(ChangeBatch batch) {
        if (!batch.events().isEmpty() && events.isEmpty()) {
            oldestSourceTime = batch.sourceTime();
        }
        for (ChangeEvent event : batch.events()) {
            events.add(event);
            bytes += estimate(event);
        }
        position = batch.position();
        positionPending = position != null;
    }

    /** 丢弃缓冲：写入持续失败并暂停作业时使用，重放交给检查点。 */
    synchronized void clear() {
        if (large instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
        large = null;
        events.clear();
        position = null;
        positionPending = false;
        bytes = 0;
        oldestSourceTime = 0;
    }

    /** 取出全部事件与最新位点；既没有事件、也没有新位点时返回 null。 */
    synchronized Pending take() {
        if (events.isEmpty() && !positionPending) {
            return null;
        }
        List<ChangeEvent> taken = large != null ? large : new ArrayList<>(events);
        large = null;
        Pending pending = new Pending(taken, position, oldestSourceTime);
        events.clear();
        position = null;
        positionPending = false;
        bytes = 0;
        oldestSourceTime = 0;
        return pending;
    }

    synchronized long oldestSourceTime() {
        return oldestSourceTime;
    }

    synchronized int size() {
        return events.size();
    }

    synchronized long sizeBytes() {
        return bytes;
    }

    private static long estimate(ChangeEvent event) {
        return SpillableEventList.estimate(event);
    }

    record Pending(List<ChangeEvent> events, TxPosition position, long oldestSourceTime) {
    }
}
