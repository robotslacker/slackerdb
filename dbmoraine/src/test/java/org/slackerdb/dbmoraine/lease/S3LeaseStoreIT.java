package org.slackerdb.dbmoraine.lease;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对真实 S3（或兼容存储）验证 {@link S3LeaseStore} 与 {@link LeaseManager}。
 * 设置 LEASE_S3_ENDPOINT、LEASE_S3_BUCKET、AWS_ACCESS_KEY_ID、AWS_SECRET_ACCESS_KEY 后运行；
 * AWS S3 上把 LEASE_S3_ENDPOINT 设为空串以外的官方端点或留空并设置 LEASE_S3_REGION。
 */
@EnabledIfEnvironmentVariable(named = "LEASE_S3_BUCKET", matches = ".+")
class S3LeaseStoreIT {

    private static S3LeaseStore store;
    private static String key;

    @BeforeAll
    static void open() {
        key = "lease-it/" + UUID.randomUUID() + "/lease.json";
        store = new S3LeaseStore(S3LeaseStore.client(
                System.getenv("LEASE_S3_ENDPOINT"),
                System.getenv().getOrDefault("LEASE_S3_REGION", "us-east-1"),
                System.getenv("AWS_ACCESS_KEY_ID"),
                System.getenv("AWS_SECRET_ACCESS_KEY"),
                Duration.ofMillis(800)), System.getenv("LEASE_S3_BUCKET"), key);
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void conditional_writes_follow_s3_semantics() throws Exception {
        assertTrue(store.read().isEmpty());
        LeaseRecord r1 = new LeaseRecord("it", 1, "a", "a:1", 0, 5000, "w1", false);
        var created = assertInstanceOf(WriteOutcome.Written.class, store.create(r1));
        assertInstanceOf(WriteOutcome.Conflict.class, store.create(r1), "If-None-Match on an existing object");
        VersionedLease read = store.read().orElseThrow();
        assertEquals(r1, read.record());
        assertEquals(created.etag(), read.etag());
        LeaseRecord r2 = new LeaseRecord("it", 2, "b", "b:1", 0, 5000, "w2", false);
        var replaced = assertInstanceOf(WriteOutcome.Written.class, store.replace(r2, created.etag()));
        assertInstanceOf(WriteOutcome.Conflict.class, store.replace(r1, created.etag()), "If-Match on a stale ETag");
        assertEquals(replaced.etag(), store.read().orElseThrow().etag());
    }

    @Test
    void a_reconnected_store_keeps_working_and_closes_the_old_client() throws Exception {
        java.util.List<software.amazon.awssdk.services.s3.S3Client> built = new CopyOnWriteArrayList<>();
        try (S3LeaseStore own = new S3LeaseStore(() -> {
            var c = S3LeaseStore.client(
                    System.getenv("LEASE_S3_ENDPOINT"),
                    System.getenv().getOrDefault("LEASE_S3_REGION", "us-east-1"),
                    System.getenv("AWS_ACCESS_KEY_ID"),
                    System.getenv("AWS_SECRET_ACCESS_KEY"),
                    Duration.ofMillis(800));
            built.add(c);
            return c;
        }, System.getenv("LEASE_S3_BUCKET"), key + ".reconnect")) {
            LeaseRecord r1 = new LeaseRecord("it", 1, "a", "a:1", 0, 5000, "w1", false);
            var created = assertInstanceOf(WriteOutcome.Written.class, own.create(r1));
            own.reconnect();
            assertEquals(2, built.size());
            // 旧客户端已关闭：再用它会失败
            assertThrows(RuntimeException.class, () -> built.get(0).listBuckets());
            assertEquals(created.etag(), own.read().orElseThrow().etag());
            LeaseRecord r2 = new LeaseRecord("it", 2, "b", "b:1", 0, 5000, "w2", false);
            assertInstanceOf(WriteOutcome.Written.class, own.replace(r2, created.etag()));
        }
    }

    @Test
    void two_managers_fail_over_on_real_storage_within_the_ttl() throws Exception {
        S3LeaseStore own = new S3LeaseStore(S3LeaseStore.client(
                System.getenv("LEASE_S3_ENDPOINT"),
                System.getenv().getOrDefault("LEASE_S3_REGION", "us-east-1"),
                System.getenv("AWS_ACCESS_KEY_ID"),
                System.getenv("AWS_SECRET_ACCESS_KEY"),
                Duration.ofMillis(800)), System.getenv("LEASE_S3_BUCKET"), key + ".failover");
        CopyOnWriteArrayList<String> log = new CopyOnWriteArrayList<>();
        LeaseManager[] nodes = new LeaseManager[2];
        for (int i = 0; i < 2; i++) {
            int idx = i;
            nodes[i] = new LeaseManager(LeaseConfig.defaults("it", "n" + i, "n" + i + ":5432"), own,
                    new LeaseListener() {
                        @Override
                        public void onAcquired(long term) {
                            log.add("n" + idx + " acquired " + term);
                            new Thread(() -> nodes[idx].confirmPrimary(term)).start();
                        }
                    });
        }
        try {
            nodes[0].start();
            waitFor(() -> nodes[0].isPrimaryValid(), 3000);
            nodes[1].start();
            Thread.sleep(3000);
            assertEquals(NodeRole.STANDBY, nodes[1].role());
            assertEquals("n0", nodes[1].leader().orElseThrow().holder());
            long stopped = System.nanoTime();
            nodes[0].close(); // 主节点「崩溃」：停止续约
            waitFor(() -> nodes[1].isPrimaryValid(), 10_000);
            long ms = (System.nanoTime() - stopped) / 1_000_000;
            System.out.println("[IT] failover took " + ms + " ms: " + log);
            assertTrue(ms < 8000, "failover took " + ms + " ms");
        } finally {
            nodes[0].close();
            nodes[1].close();
            own.close();
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier cond, long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000;
        while (!cond.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "condition not met within " + ms + " ms");
            Thread.sleep(20);
        }
    }
}
