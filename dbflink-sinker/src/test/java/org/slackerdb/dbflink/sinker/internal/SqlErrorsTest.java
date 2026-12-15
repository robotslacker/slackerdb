package org.slackerdb.dbflink.sinker.internal;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlErrorsTest {

    @Test
    void clusterErrorsAreRetried() {
        for (String state : new String[]{"08006", "08003", "57P03", "25006", "40001", "40P01", "57P01",
                "40003", "72000"}) {
            assertTrue(SqlErrors.isRetryable(new SQLException("x", state)), state);
            assertTrue(SqlErrors.isRetryable(new RuntimeException(new SQLException("x", state))), state);
        }
        assertTrue(SqlErrors.isRetryable(new SQLException("Failed to commit DuckLake transaction.", "XX000")));
        assertTrue(SqlErrors.isRetryable(new SQLException("TransactionContext Error: Conflict on update!")));
    }

    @Test
    void otherErrorsAreNot() {
        for (String state : new String[]{"42P01", "22003", "23505", "0A000", "XX000"}) {
            assertFalse(SqlErrors.isRetryable(new SQLException("x", state)), state);
        }
        assertFalse(SqlErrors.isRetryable(new IllegalStateException("Staging table is missing")));
    }
}
