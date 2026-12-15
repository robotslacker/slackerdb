package org.slackerdb.dbflink.sinker.internal;

import java.util.regex.Pattern;

/** SQL identifier helpers. */
public final class Identifiers {

    /** sink.id: names the staging and state tables, so keep it short and plain. */
    private static final Pattern SINK_ID = Pattern.compile("[a-z][a-z0-9_]{0,39}");

    private Identifiers() {
    }

    public static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    public static String qualified(String schema, String table) {
        return quote(schema) + "." + quote(table);
    }

    /** SQL string literal. */
    public static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    public static String checkSinkId(String sinkId) {
        if (sinkId == null || !SINK_ID.matcher(sinkId).matches() || sinkId.contains("__")) {
            throw new IllegalArgumentException("sink.id [" + sinkId + "] is invalid: use 1-40 characters, "
                    + "a lowercase letter first, then lowercase letters, digits or single underscores.");
        }
        return sinkId;
    }
}
