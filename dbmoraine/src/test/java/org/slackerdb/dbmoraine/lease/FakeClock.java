package org.slackerdb.dbmoraine.lease;

import java.time.Duration;
import java.util.function.LongSupplier;

/** 测试用单调时钟，手动推进。 */
final class FakeClock implements LongSupplier {
    private long nanos = 1_000_000_000L;

    @Override
    public synchronized long getAsLong() {
        return nanos;
    }

    synchronized void advance(Duration d) {
        nanos += d.toNanos();
    }
}
