package org.slackerdb.dbserver.sql;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlStateMapperConflictTest {

    @Test
    void moraineCommitConflictIsSerializationFailure() {
        assertEquals("40001", SqlStateMapper.fromMessage("TransactionContext Error: Failed to commit: Transaction conflict"
                + " - commit conflict: commit conflict: snapshot 385 changed state this request read or wrote"));
        assertEquals("40001", SqlStateMapper.fromMessage("TransactionContext Error: Failed to commit: Transaction conflict"
                + " - commit conflict: data file 48 in table 1 is no longer live; retry the operation"));
    }

    @Test
    void otherTransactionContextErrorsKeepTheirStates() {
        assertEquals("25000", SqlStateMapper.fromMessage("TransactionContext Error: cannot start a transaction"));
        assertEquals("25P02", SqlStateMapper.fromMessage("TransactionContext Error: Current transaction is aborted"));
        assertEquals("40003", SqlStateMapper.fromMessage("TransactionContext Error: Failed to commit: commit outcome unknown"));
    }
}
