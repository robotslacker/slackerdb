package org.slackerdb.dbflink.sinker.internal;

import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Staging table names: {@code stg_<sinkId>__c<label>__s<subtask>__<8 hex>}.
 *
 * <p>{@code label} is the writer's last snapshotted checkpoint id plus one when the table was
 * created. A table is always closed at the first checkpoint barrier after it was created, so
 * a table with {@code label > R} was created after checkpoint R and is not part of any
 * checkpoint up to R. When a writer restores from R it drops such tables (they are leftovers
 * of the failed attempt). The random suffix keeps names unique when the same label is used
 * again after a restore.</p>
 */
public final class StagingNames {

    private StagingNames() {
    }

    public static String stateTable(String sinkId) {
        return "ckpt_" + sinkId;
    }

    public static String newName(String sinkId, long label, int subtask) {
        return String.format("stg_%s__c%d__s%d__%08x", sinkId, label, subtask,
                ThreadLocalRandom.current().nextInt());
    }

    /** LIKE pattern matching every staging table of the sink ({@code _} escaped). */
    public static String likePattern(String sinkId) {
        return ("stg_" + sinkId + "__c").replace("_", "\\_") + "%";
    }

    public static Optional<Parsed> parse(String sinkId, String tableName) {
        Matcher m = Pattern.compile("stg_" + Pattern.quote(sinkId) + "__c(\\d+)__s(\\d+)__[0-9a-f]{8}")
                .matcher(tableName);
        if (!m.matches()) {
            return Optional.empty();
        }
        return Optional.of(new Parsed(Long.parseLong(m.group(1)), Integer.parseInt(m.group(2))));
    }

    /** Label and subtask of a staging table. */
    public static final class Parsed {
        public final long label;
        public final int subtask;

        Parsed(long label, int subtask) {
            this.label = label;
            this.subtask = subtask;
        }
    }
}
