package org.slackerdb.dbmoraine.cluster;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClusterNodeHaltDumpTest {

    @Test
    void dumpShowsTheRoleThreadAndSkipsOthers() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch parked = new CountDownLatch(2);
        Runnable park = () -> {
            parked.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        };
        Thread role = Thread.ofPlatform().daemon().name("cluster-role").start(park);
        Thread other = Thread.ofPlatform().daemon().name("unrelated-worker").start(park);
        try {
            parked.await();
            Thread.sleep(50);
            String dump = ClusterNode.stuckThreads();
            assertTrue(dump.contains("\"cluster-role\" WAITING"), dump);
            assertTrue(dump.contains("CountDownLatch.await"), dump);
            assertFalse(dump.contains("unrelated-worker"), dump);
        } finally {
            release.countDown();
            role.join();
            other.join();
        }
    }
}
