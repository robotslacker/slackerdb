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

    /**
     * The commit's connection does not see the state table (dropped here by hand; seen once on
     * Windows/DuckLake right after the committer created it): the commit is retried on a new
     * connection, which creates the table again.
     */
    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void missingStateTableIsRetriedOnANewConnection(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            String a = "stg_t__c1__s0__0000000a";
            String b = "stg_t__c2__s0__0000000b";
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
                committer.commit(List.of(new Request(new DbFlinkCommittable(a, 2, 0, 1))));
                db.exec("DROP TABLE \"__dbflink\".ckpt_t");

                Request rb = new Request(new DbFlinkCommittable(b, 1, 0, 2));
                committer.commit(List.of(rb));
                assertFalse(rb.alreadyCommitted);
                assertEquals(3, db.scalarLong("SELECT count(*) FROM t"));
                assertEquals(0, db.stagingTables());
                assertEquals(1, db.scalarLong("SELECT count(*) FROM \"__dbflink\".ckpt_t"),
                        "the new state table records the second checkpoint");
            }
        }
    }

    /** A staging table holding fewer rows than its writer copied in is never committed. */
    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void stagedRowsMustMatchAppend(String mode) throws Exception {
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
                // the writer of b copied in 2 rows, but only 1 can be read back
                List<CommitRequest<DbFlinkCommittable>> requests = List.of(new Request(new DbFlinkCommittable(a, 2, 0, 1)),
                        new Request(new DbFlinkCommittable(b, 2, 1, 1)));
                IOException e = assertThrows(IOException.class, () -> committer.commit(requests));
                assertTrue(e.getMessage().contains("Row count mismatch") && e.getMessage().contains(b),
                        e.getMessage());
                // rolled back as a whole: nothing in the target, nothing recorded, staging kept
                assertEquals(0, db.scalarLong("SELECT count(*) FROM t"));
                assertEquals(0, db.scalarLong("SELECT count(*) FROM \"__dbflink\".ckpt_t"));
                assertEquals(2, db.stagingTables());

                // with the right counts the same tables commit
                committer.commit(List.of(new Request(new DbFlinkCommittable(a, 2, 0, 1)),
                        new Request(new DbFlinkCommittable(b, 1, 1, 1))));
                assertEquals(3, db.scalarLong("SELECT count(*) FROM t"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void stagedRowsMustMatchUpsert(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            String a = "stg_t__c1__s0__0000000a";
            db.exec("CREATE TABLE t (id BIGINT, v VARCHAR)",
                    "CREATE SCHEMA \"__dbflink\"",
                    "CREATE TABLE \"__dbflink\"." + a + " (id BIGINT, v VARCHAR, "
                            + DbFlinkSinkOptions.SEQ_COLUMN + " BIGINT, " + DbFlinkSinkOptions.DELETE_COLUMN + " BOOLEAN)",
                    "INSERT INTO \"__dbflink\"." + a + " VALUES (1, 'a', 1, false), (2, 'a', 2, true)");
            DbFlinkSinkOptions options = DbFlinkSink.<Object[]>builder().url(db.url()).username("main").password("")
                    .table("t").sinkId("t").columns("id", "v").primaryKey("id").commitMaxRetries(1)
                    .commitRetryBackoff(Duration.ofMillis(10), Duration.ofMillis(10))
                    .converter(RecordConverter.objectArray()).build().options();
            try (DbFlinkGlobalCommitter committer = new DbFlinkGlobalCommitter(options)) {
                IOException e = assertThrows(IOException.class,
                        () -> committer.commit(List.of(new Request(new DbFlinkCommittable(a, 3, 0, 1)))));
                assertTrue(e.getMessage().contains("Row count mismatch"), e.getMessage());
                assertEquals(0, db.scalarLong("SELECT count(*) FROM t"));
                assertEquals(1, db.stagingTables());

                // 2 staged changes, 1 surviving row (the other is a delete)
                committer.commit(List.of(new Request(new DbFlinkCommittable(a, 2, 0, 1))));
                assertEquals(1, db.scalarLong("SELECT count(*) FROM t"));
            }
        }
    }

    /** DuckLake: the staging schema has inlining off, so a 1-row insert there writes a data file. */
    @org.junit.jupiter.api.Test
    void stagingSchemaHasNoInlining() throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(EmbeddedSlackerDb.DUCKLAKE, dir)) {
            db.exec("CREATE TABLE t (id BIGINT, v VARCHAR)", "INSERT INTO t VALUES (0, 'x')",
                    "CREATE SCHEMA \"__dbflink\"");
            try (java.sql.Connection c = db.connect()) {
                assertTrue(SinkTables.disableInlining(c, "__dbflink"));
                long snapshots = db.scalarLong("SELECT count(*) FROM ducklake_snapshots(current_database())");
                assertTrue(SinkTables.disableInlining(c, "__dbflink"));
                // set once: the second call changes nothing
                assertEquals(snapshots, db.scalarLong("SELECT count(*) FROM ducklake_snapshots(current_database())"));
            }
            String a = "stg_t__c1__s0__0000000a";
            db.exec("CREATE TABLE \"__dbflink\"." + a + " AS SELECT * FROM t LIMIT 0",
                    "INSERT INTO \"__dbflink\"." + a + " VALUES (1, 'a')");
            assertEquals(1, fileCount(db, a));
            // other schemas keep DuckLake's default: the target's 1-row insert stayed inlined
            assertEquals(0, fileCount(db, "t"));

            DbFlinkSinkOptions options = DbFlinkSink.<Object[]>builder().url(db.url()).username("main").password("")
                    .table("t").sinkId("t").converter(RecordConverter.objectArray()).build().options();
            try (DbFlinkGlobalCommitter committer = new DbFlinkGlobalCommitter(options)) {
                committer.commit(List.of(new Request(new DbFlinkCommittable(a, 1, 0, 1))));
            }
            assertEquals(2, db.scalarLong("SELECT count(*) FROM t"));
        }
        // single node: nothing to do
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(EmbeddedSlackerDb.SINGLE,
                java.nio.file.Files.createDirectories(dir.resolve("single")));
             java.sql.Connection c = db.connect()) {
            assertFalse(SinkTables.disableInlining(c, "__dbflink"));
        }
    }

    /** The committer sets the option itself when it first connects. */
    @org.junit.jupiter.api.Test
    void committerDisablesInlining() throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(EmbeddedSlackerDb.DUCKLAKE, dir)) {
            String a = "stg_t__c1__s0__0000000a";
            db.exec("CREATE TABLE t (id BIGINT, v VARCHAR)", "CREATE SCHEMA \"__dbflink\"",
                    "CREATE TABLE \"__dbflink\"." + a + " AS SELECT * FROM t LIMIT 0",
                    "INSERT INTO \"__dbflink\"." + a + " VALUES (1, 'a')");
            DbFlinkSinkOptions options = DbFlinkSink.<Object[]>builder().url(db.url()).username("main").password("")
                    .table("t").sinkId("t").converter(RecordConverter.objectArray()).build().options();
            try (DbFlinkGlobalCommitter committer = new DbFlinkGlobalCommitter(options)) {
                committer.commit(List.of(new Request(new DbFlinkCommittable(a, 1, 0, 1))));
            }
            assertEquals(1, db.scalarLong("SELECT count(*) FROM ducklake_options(current_database()) "
                    + "WHERE option_name = 'data_inlining_row_limit' AND scope = 'SCHEMA' "
                    + "AND scope_entry = '__dbflink' AND value = '0'"));
        }
    }

    private static long fileCount(EmbeddedSlackerDb db, String table) throws java.sql.SQLException {
        return db.scalarLong("SELECT file_count FROM ducklake_table_info(current_database()) "
                + "WHERE table_name = '" + table + "'");
    }
}
