package org.slackerdb.dbmoraine;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbmoraine.cluster.ClusterSignals;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** moraine 错误的 SQLSTATE 与 fencing 信号；moraine 元数据的识别。 */
class MoraineErrorsTest {

    private static String state(String message) {
        return MoraineErrors.sqlState(message.toLowerCase(Locale.ROOT));
    }

    @Test
    void moraine_errors_map_to_their_sqlstates_and_fencing_is_signalled() {
        AtomicInteger fenced = new AtomicInteger();
        ClusterSignals.onFenced(fenced::incrementAndGet);
        try {
            assertEquals("40003", state(
                    "TransactionContext Error: Failed to commit: DuckLake commit outcome unknown; files retained for "
                            + "reconciliation. moraine: commit outcome unknown; retain files and reconcile catalog state"));
            assertEquals(0, fenced.get());
            assertEquals("25006", state(
                    "TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog "
                            + "read-write and took over as the writer; this handle can no longer commit — re-attach to write"));
            assertEquals(1, fenced.get());
            assertNull(state("Constraint Error: duplicate key"));
            assertEquals(1, fenced.get());
        } finally {
            ClusterSignals.onFenced(null);
        }
    }

    @Test
    void only_moraine_metadata_is_moraine() {
        assertTrue(Moraine.isMoraine("moraine:s3://b/c"));
        assertTrue(Moraine.isMoraine(" ducklake:MORAINE:s3://b/c"));
        assertFalse(Moraine.isMoraine("postgres:dbname=x"));
        assertFalse(Moraine.isMoraine("quack:host:4054?token=t"));
        assertFalse(Moraine.isMoraine("/data/meta.ducklake"));
        assertFalse(Moraine.isMoraine(null));
    }

    @org.junit.jupiter.api.Test
    void a_rest_member_losing_the_primary_reports_unknown_commits_and_unavailable_reads() {
        org.junit.jupiter.api.Assertions.assertEquals("40003", MoraineErrors.sqlState(("TransactionContext Error: "
                + "Failed to commit: Failed to send DuckLake REST request \"POST /v1/lake/transactions/commit\" "
                + "to http://127.0.0.1:50532: Failed to read connection").toLowerCase()));
        org.junit.jupiter.api.Assertions.assertEquals("57P03", MoraineErrors.sqlState(("IO Error: Failed to send "
                + "DuckLake REST request \"GET /v1/lake/snapshots/latest?include_catalog=false\" "
                + "to http://127.0.0.1:50532: Could not establish connection").toLowerCase()));
    }
}
