package org.slackerdb.dbmoraine.lease;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** 本地文件租约的条件写语义与 S3 相同。 */
class FileLeaseStoreTest {

    private static LeaseRecord record(long term, String holder) {
        return new LeaseRecord("c1", term, holder, holder + ":5432", 0, 5000, holder + "-" + term, false);
    }

    @Test
    void create_and_replace_are_conditional(@TempDir Path dir) throws Exception {
        FileLeaseStore store = new FileLeaseStore(dir.resolve("sub/lake.lease.json"));
        assertTrue(store.read().isEmpty());
        WriteOutcome first = store.create(record(1, "a"));
        String etag = assertInstanceOf(WriteOutcome.Written.class, first).etag();
        assertInstanceOf(WriteOutcome.Conflict.class, store.create(record(1, "b")));
        VersionedLease read = store.read().orElseThrow();
        assertEquals(record(1, "a"), read.record());
        assertEquals(etag, read.etag());
        String next = assertInstanceOf(WriteOutcome.Written.class, store.replace(record(2, "b"), etag)).etag();
        assertInstanceOf(WriteOutcome.Conflict.class, store.replace(record(3, "c"), etag), "a stale etag loses");
        assertEquals(2, store.read().orElseThrow().record().term());
        assertEquals(next, store.read().orElseThrow().etag());
    }

    @Test
    void replacing_a_missing_lease_is_a_conflict(@TempDir Path dir) {
        FileLeaseStore store = new FileLeaseStore(dir.resolve("lease.json"));
        assertInstanceOf(WriteOutcome.Conflict.class, store.replace(record(1, "a"), "nope"));
    }

    @Test
    void a_malformed_file_fails_the_read(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("lease.json");
        Files.writeString(file, "not json");
        assertThrows(LeaseStoreException.class, () -> new FileLeaseStore(file).read());
    }

    @Test
    void only_one_of_many_concurrent_writers_wins(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("lease.json");
        new FileLeaseStore(file).create(record(1, "a"));
        String etag = new FileLeaseStore(file).read().orElseThrow().etag();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<WriteOutcome>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String holder = "n" + i;
            results.add(pool.submit(() -> {
                go.await();
                return new FileLeaseStore(file).replace(record(2, holder), etag);
            }));
        }
        go.countDown();
        int written = 0;
        for (Future<WriteOutcome> f : results) {
            WriteOutcome o = f.get();
            assertFalse(o instanceof WriteOutcome.Unknown, o.toString());
            written += o instanceof WriteOutcome.Written ? 1 : 0;
        }
        pool.shutdown();
        assertEquals(1, written);
    }
}
