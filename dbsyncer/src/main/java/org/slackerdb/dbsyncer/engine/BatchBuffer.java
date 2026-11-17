package org.slackerdb.dbsyncer.engine;

import java.util.ArrayList;
import java.util.List;

/** 跨多个源事务聚合事件；flush 时把最后一个事务位点一起提交。 */
final class BatchBuffer {

    private final List<ChangeEvent> events = new ArrayList<>();
    private TxPosition position;
    private long bytes;

    synchronized void add(ChangeBatch batch) {
        for (ChangeEvent event : batch.events()) {
            events.add(event);
            bytes += estimate(event);
        }
        position = batch.position();
    }

    synchronized void requeue(Pending pending) {
        if (pending == null || pending.events().isEmpty()) {
            return;
        }
        events.addAll(0, pending.events());
        bytes += pending.bytes();
        if (position == null) {
            position = pending.position();
        }
    }

    synchronized Pending take() {
        if (events.isEmpty()) {
            return null;
        }
        Pending pending = new Pending(new ArrayList<>(events), position, bytes);
        events.clear();
        position = null;
        bytes = 0;
        return pending;
    }

    synchronized int size() {
        return events.size();
    }

    synchronized long sizeBytes() {
        return bytes;
    }

    private static long estimate(ChangeEvent event) {
        long total = 64;
        total += estimate(event.before());
        total += estimate(event.after());
        return total;
    }

    private static long estimate(java.util.Map<String, Object> row) {
        long total = 0;
        for (java.util.Map.Entry<String, Object> entry : row.entrySet()) {
            total += 32L + entry.getKey().length() * 2L;
            Object value = entry.getValue();
            if (value instanceof byte[] bytes) {
                total += bytes.length;
            } else if (value != null) {
                total += String.valueOf(value).length() * 2L;
            }
        }
        return total;
    }

    record Pending(List<ChangeEvent> events, TxPosition position, long bytes) {
    }
}
