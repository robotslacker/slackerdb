package org.slackerdb.dbflink.sinker.copy;

/**
 * Writes one non-null value as a PostgreSQL binary COPY field (Int32 length + payload).
 *
 * <p>The wire format is chosen by the <b>target</b> DuckDB column type, because that is what
 * the SlackerDB COPY decoder reads (see dbserver {@code CopyDoneRequest}).</p>
 */
@FunctionalInterface
public interface ColumnEncoder {
    void encode(Object value, CopyBuffer out);
}
