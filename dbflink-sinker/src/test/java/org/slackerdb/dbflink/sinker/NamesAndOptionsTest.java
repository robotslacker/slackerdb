package org.slackerdb.dbflink.sinker;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbflink.sinker.internal.Identifiers;
import org.slackerdb.dbflink.sinker.internal.StagingNames;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NamesAndOptionsTest {

    @Test
    void stagingNamesRoundTrip() {
        String name = StagingNames.newName("ods_events", 42, 3);
        StagingNames.Parsed p = StagingNames.parse("ods_events", name).orElseThrow();
        assertEquals(42, p.label);
        assertEquals(3, p.subtask);
        // another sink's tables never match
        assertTrue(StagingNames.parse("ods", name).isEmpty());
        assertTrue(StagingNames.parse("ods_events", "ckpt_ods_events").isEmpty());
    }

    @Test
    void leftoverRule() {
        StagingNames.Parsed own5 = StagingNames.parse("s", StagingNames.newName("s", 5, 1)).orElseThrow();
        StagingNames.Parsed own3 = StagingNames.parse("s", StagingNames.newName("s", 3, 1)).orElseThrow();
        StagingNames.Parsed gone7 = StagingNames.parse("s", StagingNames.newName("s", 7, 6)).orElseThrow();
        // restored from checkpoint 4, parallelism 4
        assertTrue(DbFlinkSinkWriter.isLeftover(own5, 4, 1, 4), "created after the restored checkpoint");
        assertFalse(DbFlinkSinkWriter.isLeftover(own3, 4, 1, 4), "may still wait for the committer");
        assertFalse(DbFlinkSinkWriter.isLeftover(own5, 4, 2, 4), "another live subtask's table");
        assertTrue(DbFlinkSinkWriter.isLeftover(gone7, 4, 0, 4), "subtask index gone after scaling down");
        assertFalse(DbFlinkSinkWriter.isLeftover(gone7, 4, 1, 4), "only subtask 0 cleans vanished indexes");
    }

    @Test
    void sinkIdIsChecked() {
        Identifiers.checkSinkId("ods_events_v1");
        for (String bad : new String[]{null, "", "Ods", "1abc", "a__b", "a-b", "x".repeat(41)}) {
            assertThrows(IllegalArgumentException.class, () -> Identifiers.checkSinkId(bad), String.valueOf(bad));
        }
    }

    @Test
    void builderRequiresSinkIdAndTable() {
        assertThrows(IllegalArgumentException.class, () -> DbFlinkSink.<Object[]>builder()
                .url("jdbc:slackerdb://h:1/db").table("t").converter(RecordConverter.objectArray()).build());
        assertThrows(IllegalArgumentException.class, () -> DbFlinkSink.<Object[]>builder()
                .url("jdbc:slackerdb://h:1/db").sinkId("s").converter(RecordConverter.objectArray()).build());
        assertThrows(IllegalArgumentException.class, () -> DbFlinkSink.<Object[]>builder()
                .url("jdbc:postgresql://h:1/db").table("t").sinkId("s")
                .converter(RecordConverter.objectArray()).build());
        assertEquals("ods.t", DbFlinkSink.<Object[]>builder().url("jdbc:slackerdb://h:1/db").table("ods.t")
                .sinkId("s").converter(RecordConverter.objectArray()).build().options().table());
    }

    @Test
    void committableSerializerRoundTrip() throws IOException {
        DbFlinkCommittable c = new DbFlinkCommittable("stg_s__c1__s0__0000abcd", 12, 0, 1);
        DbFlinkCommittable.Serializer ser = new DbFlinkCommittable.Serializer();
        assertEquals(c, ser.deserialize(ser.getVersion(), ser.serialize(c)));
    }
}
