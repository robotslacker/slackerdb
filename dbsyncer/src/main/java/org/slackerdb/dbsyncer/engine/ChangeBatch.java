package org.slackerdb.dbsyncer.engine;

import java.util.ArrayList;
import java.util.List;

/** 一个或多个源事务聚合后的变更集合。 */
public final class ChangeBatch {

    public final List<ChangeEvent> events;
    public final TxPosition position;

    public ChangeBatch(List<ChangeEvent> events, TxPosition position) {
        this.events = events == null ? new ArrayList<>() : events;
        this.position = position;
    }
}
