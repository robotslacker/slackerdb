package org.slackerdb.dbsyncer.engine;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbsyncer.model.ChangeBatch;
import org.slackerdb.dbsyncer.model.ChangeEvent;
import org.slackerdb.dbsyncer.model.TxPosition;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchBufferTest {

    private static ChangeEvent insert(int id) {
        return ChangeEvent.insert("db", "t", Map.of("id", id), 0);
    }

    /** G1：只有无关事务时也要交出位点，否则检查点停在最后一次相关事务。 */
    @Test
    void positionOnlyProgressIsTakenOnce() {
        BatchBuffer buffer = new BatchBuffer();
        assertNull(buffer.take());
        buffer.add(new ChangeBatch(List.of(), TxPosition.mysql("binlog.000001", 100), 1_000));
        buffer.add(new ChangeBatch(List.of(), TxPosition.mysql("binlog.000001", 200), 2_000));
        BatchBuffer.Pending pending = buffer.take();
        assertTrue(pending.events().isEmpty());
        assertEquals(200, pending.position().binlogPosition);
        assertEquals(0, pending.oldestSourceTime(), "no events: nothing is waiting to be applied");
        assertNull(buffer.take(), "the same position is not checkpointed twice");
    }

    @Test
    void eventsKeepTheLatestPositionAndTheOldestSourceTime() {
        BatchBuffer buffer = new BatchBuffer();
        buffer.add(new ChangeBatch(List.of(), TxPosition.mysql("binlog.000001", 100), 500));
        buffer.add(new ChangeBatch(List.of(insert(1)), TxPosition.mysql("binlog.000001", 200), 1_000));
        assertEquals(1_000, buffer.oldestSourceTime());
        buffer.add(new ChangeBatch(List.of(), TxPosition.mysql("binlog.000001", 300), 1_500));
        buffer.add(new ChangeBatch(List.of(insert(2)), TxPosition.mysql("binlog.000001", 400), 2_000));
        BatchBuffer.Pending pending = buffer.take();
        assertEquals(2, pending.events().size());
        assertEquals(400, pending.position().binlogPosition);
        assertEquals(1_000, pending.oldestSourceTime());
        assertEquals(0, buffer.oldestSourceTime());
        assertNull(buffer.take());
    }

    @Test
    void lagSecondsUsesTheOldestUnappliedTransaction() {
        long now = 100_000;
        // 有未提交的事件：按最早那个（正在写入的批次也算）。
        assertEquals(30L, JobRuntime.lagSeconds(now, 70_000, 90_000, true, 99_000));
        assertEquals(10L, JobRuntime.lagSeconds(now, 0, 90_000, false, 99_000));
        // 全部已提交：追平记 0，否则按最近读到的事务。
        assertEquals(0L, JobRuntime.lagSeconds(now, 0, 0, true, 40_000));
        assertEquals(60L, JobRuntime.lagSeconds(now, 0, 0, false, 40_000));
        // 时钟偏差不出负数；什么都不知道时不报。
        assertEquals(0L, JobRuntime.lagSeconds(now, 0, 120_000, false, 0));
        assertNull(JobRuntime.lagSeconds(now, 0, 0, false, 0));
    }
}
