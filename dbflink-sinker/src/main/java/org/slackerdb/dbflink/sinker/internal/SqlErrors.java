package org.slackerdb.dbflink.sinker.internal;

import java.sql.SQLException;
import java.util.Locale;

/**
 * Which failures a commit may retry on a new connection.
 *
 * <p>The commit is idempotent (see {@code DbFlinkGlobalCommitter}), so retrying is safe even
 * when it is unknown whether the previous COMMIT took effect.</p>
 */
public final class SqlErrors {

    private SqlErrors() {
    }

    public static boolean isRetryable(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException) {
                String state = ((SQLException) t).getSQLState();
                if (state != null) {
                    // 08xxx: connection failure; 57P03: node cannot serve yet (cluster joining,
                    // no primary), statement not run; 25006: node fenced by a new primary, nothing
                    // written; 40001/40P01: serialization failure / deadlock; 57P01: admin shutdown;
                    // 40003: the cluster cannot tell whether the COMMIT took effect (the next attempt
                    // reads the state table, so it is skipped if it did); 72000: snapshot expired by
                    // maintenance, a new transaction reads a fresh one
                    if (state.startsWith("08") || state.equals("57P03") || state.equals("25006")
                            || state.equals("40001") || state.equals("40P01") || state.equals("57P01")
                            || state.equals("40003") || state.equals("72000")) {
                        return true;
                    }
                }
            }
            if (t instanceof java.io.IOException) {
                return true;
            }
            String message = t.getMessage();
            if (message != null) {
                String m = message.toLowerCase(Locale.ROOT);
                // DuckLake: "Failed to commit DuckLake transaction"; DuckDB: "Conflict on update!"
                if (m.contains("failed to commit") || m.contains("conflict on")
                        || m.contains("transaction conflict")) {
                    return true;
                }
            }
        }
        return false;
    }
}
