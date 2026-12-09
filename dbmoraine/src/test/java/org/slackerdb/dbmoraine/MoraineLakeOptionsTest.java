package org.slackerdb.dbmoraine;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.exceptions.ServerException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code lake.moraine.*} → moraine 挂载选项：总开关加透传前缀，自定义维护选项整组替换默认。
 */
class MoraineLakeOptionsTest {

    private static final String MORAINE = "moraine:s3://bucket/catalog";

    /** {@code ducklake_meta} 与 {@code lake.moraine.*} 参数（不含前缀）。 */
    private record Conf(String meta, Map<String, String> properties) {
    }

    private static Conf config(String meta, String... properties) {
        Map<String, String> p = new LinkedHashMap<>();
        for (int i = 0; i < properties.length; i += 2) {
            p.put(properties[i].substring((MoraineLakeOptions.PREFIX + ".").length()), properties[i + 1]);
        }
        return new Conf(meta, p);
    }

    private static MoraineLakeOptions from(Conf c, Set<String> metaOptions, boolean readOnly) {
        return MoraineLakeOptions.from(c.properties(), c.meta(), metaOptions, readOnly);
    }

    private static List<String> options(Conf c) {
        return from(c, Set.of(), false).options();
    }

    @Test
    @DisplayName("No lake.moraine.* → the built-in maintenance set, KIND included")
    void defaultsWhenNothingIsConfigured() {
        assertEquals(List.of(
                "META_MAINTENANCE_INTERVAL INTERVAL '10 minutes'",
                "META_MAINTENANCE_KIND 'routine'",
                "META_MAINTENANCE_AFTER_SNAPSHOTS 20000",
                "META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN INTERVAL '1 hour'",
                "META_MAINTENANCE_FLUSH_INLINED_DATA true",
                "META_MAINTENANCE_MERGE_ADJACENT_FILES true",
                "META_MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN INTERVAL '1 hour'"),
                options(config(MORAINE)));
    }

    @Test
    @DisplayName("maintenance=false → no maintenance options")
    void switchOff() {
        assertEquals(List.of(), options(config(MORAINE, "lake.moraine.maintenance", "false")));
    }

    @Test
    @DisplayName("Any option.MAINTENANCE_* replaces the whole default set; nothing is merged")
    void customMaintenanceReplacesDefaults() {
        MoraineLakeOptions o = from(config(MORAINE,
                "lake.moraine.option.MAINTENANCE_INTERVAL", "INTERVAL '30 minutes'",
                "lake.moraine.option.maintenance_expire_snapshots_older_than", "INTERVAL '10 minutes'"),
                Set.of(), false);
        assertEquals(List.of(
                "META_MAINTENANCE_INTERVAL INTERVAL '30 minutes'",
                "META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN INTERVAL '10 minutes'"), o.options());
        assertEquals(1, o.warnings().size(), "a custom set without KIND is warned about");
        assertTrue(o.warnings().get(0).contains("MAINTENANCE_KIND"));
    }

    @Test
    @DisplayName("A non-maintenance option passes through and leaves the defaults in place")
    void otherOptionsPassThrough() {
        List<String> o = options(config(MORAINE, "lake.moraine.option.META_SOME_FLAG", "true"));
        assertTrue(o.contains("META_SOME_FLAG true"), o.toString());
        assertTrue(o.contains("META_MAINTENANCE_KIND 'routine'"), o.toString());
        List<String> off = options(config(MORAINE, "lake.moraine.maintenance", "false",
                "lake.moraine.option.SOME_FLAG", "true"));
        assertEquals(List.of("META_SOME_FLAG true"), off);
    }

    @Test
    @DisplayName("Switch off plus a custom MAINTENANCE_* is refused")
    void switchOffWithCustomMaintenanceIsRefused() {
        assertThrows(ServerException.class, () -> options(config(MORAINE,
                "lake.moraine.maintenance", "false",
                "lake.moraine.option.MAINTENANCE_INTERVAL", "INTERVAL '1 hour'")));
    }

    @Test
    @DisplayName("Bad input is refused at startup")
    void badInputIsRefused() {
        assertThrows(ServerException.class, () -> options(config(MORAINE, "lake.moraine.maintenance", "yes")));
        assertThrows(ServerException.class, () -> options(config(MORAINE, "lake.moraine.interval", "10m")));
        assertThrows(ServerException.class, () -> options(config(MORAINE, "lake.moraine.option.BAD-NAME", "1")));
        assertThrows(ServerException.class, () -> options(config(MORAINE, "lake.moraine.option.X", " ")));
        assertThrows(ServerException.class, () -> options(config(MORAINE,
                "lake.moraine.option.X", "1", "lake.moraine.option.META_X", "2")));
    }

    @Test
    @DisplayName("An option also set in ducklake_meta is refused")
    void duplicateWithDucklakeMetaIsRefused() {
        Conf c = config(MORAINE, "lake.moraine.option.SOME_FLAG", "true");
        assertThrows(ServerException.class, () -> from(c, Set.of("some_flag"), false));
    }

    @Test
    @DisplayName("A read-only attach gets no maintenance options")
    void readOnlyAttach() {
        Conf c = config(MORAINE, "lake.moraine.option.SOME_FLAG", "true");
        assertEquals(List.of("META_SOME_FLAG true"), from(c, Set.of(), true).options());
    }

    @Test
    @DisplayName("Not a moraine catalog → nothing added; a configured lake.moraine.* is warned about")
    void otherCatalogsIgnoreTheParameters() {
        assertEquals(MoraineLakeOptions.NONE,
                from(config("/data/meta.ducklake"), Set.of(), false));
        MoraineLakeOptions o = from(
                config("/data/meta.ducklake", "lake.moraine.maintenance", "true"), Set.of(), false);
        assertEquals(List.of(), o.options());
        assertEquals(1, o.warnings().size());
    }
}
