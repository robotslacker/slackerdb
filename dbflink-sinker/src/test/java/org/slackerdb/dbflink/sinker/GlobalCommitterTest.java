package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.connector.sink2.Committer.CommitRequest;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The commit is idempotent: a replayed committable never writes its rows twice. */
class GlobalCommitterTest {

    @TempDir
    Path dir;

    static final class Request implements CommitRequest<DbFlinkCommittable> {
        final DbFlinkCommittable committable;
        boolean alreadyCommitted;

        Request(DbFlinkCommittable committable) {
            this.committable = committable;
        }

        @Override
        public DbFlinkCommittable getCommittable() {
            return committable;
        }

        @Override
        public int getNumberOfRetries() {
            return 0;
        }

        @Override
        public void signalFailedWithKnownReason(Throwable t) {
            throw new AssertionError(t);
        }

        @Override
        public void signalFailedWithUnknownReason(Throwable t) {
            throw new AssertionError(t);
        }

        @Override
        public void retryLater() {
            throw new AssertionError("retryLater");
        }

        @Override
        public void updateAndRetryLater(DbFlinkCommittable committable) {
            throw new AssertionError("updateAndRetryLater");
        }

        @Override
        public void signalAlreadyCommitted() {
            alreadyCommitted = true;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void replayIsSkippedAndMissingStagingFails(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            String a = "stg_t__c1__s0__0000000a";
            String b = "stg_t__c1__s1__0000000b";
            db.exec("CREATE TABLE t (id BIGINT, v VARCHAR)",
                    "CREATE SCHEMA \"__dbflink\"",
                    "CREATE TABLE \"__dbflink\"." + a + " AS SELECT * FROM t LIMIT 0",
                    "CREATE TABLE \"__dbflink\"." + b + " AS SELECT * FROM t LIMIT 0",
                    "INSERT INTO \"__dbflink\"." + a + " VALUES (1, 'a'), (2, 'a')",
                    "INSERT INTO \"__dbflink\"." + b + " VALUES (3, 'b')");
            DbFlinkSinkOptions options = DbFlinkSink.<Object[]>builder().url(db.url()).username("main").password("")
                    .table("t").sinkId("t").commitMaxRetries(1)
                    .commitRetryBackoff(Duration.ofMillis(10), Duration.ofMillis(10))
                    .converter(RecordConverter.objectArray()).build().options();

            try (DbFlinkGlobalCommitter committer = new DbFlinkGlobalCommitter(options)) {
                Request ra = new Request(new DbFlinkCommittable(a, 2, 0, 1));
                Request rb = new Request(new DbFlinkCommittable(b, 1, 1, 1));
                committer.commit(List.of(ra, rb));
                assertFalse(ra.alreadyCommitted);
                assertEquals(3, db.scalarLong("SELECT count(*) FROM t"));
                assertEquals(0, db.stagingTables());

                // replay of the same checkpoint (failover, or a COMMIT whose reply was lost)
                Request ra2 = new Request(new DbFlinkCommittable(a, 2, 0, 1));
                Request rb2 = new Request(new DbFlinkCommittable(b, 1, 1, 1));
                committer.commit(List.of(ra2, rb2));
                assertTrue(ra2.alreadyCommitted && rb2.alreadyCommitted);
                assertEquals(3, db.scalarLong("SELECT count(*) FROM t"));

                // a staging table that is neither present nor recorded must not be ignored
                Request lost = new Request(new DbFlinkCommittable("stg_t__c2__s0__0000000c", 5, 0, 2));
                IOException e = assertThrows(IOException.class, () -> committer.commit(List.of(lost)));
                assertTrue(e.getMessage().contains("is missing"), e.getMessage());
                assertEquals(3, db.scalarLong("SELECT count(*) FROM t"));
            }
            // a new committer instance (after a restart) sees the same state
            try (DbFlinkGlobalCommitter committer = new DbFlinkGlobalCommitter(options)) {
                Request ra3 = new Request(new DbFlinkCommittable(a, 2, 0, 1));
                committer.commit(List.of(ra3));
                assertTrue(ra3.alreadyCommitted);
                assertEquals(3, db.scalarLong("SELECT count(*) FROM t"));
            }
        }
    }
}
