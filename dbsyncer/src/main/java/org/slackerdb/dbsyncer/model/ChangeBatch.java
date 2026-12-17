package org.slackerdb.dbsyncer.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个或多个源事务聚合后的变更集合。
 *
 * <p>{@code events} 可以为空：只推进位点（源库上与本作业无关的事务），见 {@code BatchBuffer}。
 * {@code sourceTime} 是最后一个事务在源库的提交时间（epoch 毫秒，源库时钟），0 表示未知。</p>
 */
public record ChangeBatch(List<ChangeEvent> events, TxPosition position, long sourceTime) {

    public ChangeBatch(List<ChangeEvent> events, TxPosition position, long sourceTime) {
        this.events = events == null ? new ArrayList<>() : events;
        this.position = position;
        this.sourceTime = sourceTime;
    }

    public ChangeBatch(List<ChangeEvent> events, TxPosition position) {
        this(events, position, 0);
    }
}
