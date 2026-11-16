package org.slackerdb.dbsyncer.engine;

import java.util.ArrayList;
import java.util.List;

/** 一个源事务的完整变更集合。 */
public final class ChangeBatch {

    public final List<ChangeEvent> events;
    public final TxPosition position;
    public final long bytes;

    public ChangeBatch(List<ChangeEvent> events, TxPosition position, long bytes) {
        this.events = events == null ? new ArrayList<>() : events;
        this.position = position;
        this.bytes = bytes;
    }

    public static ChangeBatch of(List<ChangeEvent> events, TxPosition position) {
        return new ChangeBatch(events, position, 0);
    }

    public boolean isEmpty() {
        return events.isEmpty();
    }
}
