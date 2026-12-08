package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code lake.moraine.*} → moraine 挂载选项：总开关加透传前缀，自定义维护选项整组替换默认。
 */
class MoraineLakeOptionsTest {

    private static final String MORAINE = "moraine:s3://bucket/catalog";

    private static ServerConfiguration config(String meta, String... properties) throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setData("lake");
        configuration.setData_dir(":ducklake:");
        configuration.setDucklakeMeta(meta);
        for (int i = 0; i < properties.length; i += 2) {
            configuration.setPluginProperty(properties[i], properties[i + 1]);
        }
        return configuration;
    }

    private static List<String> options(ServerConfiguration configuration) {
        return MoraineLakeOptions.from(configuration, Set.of(), false).options();
    }

    @Test
    @DisplayName("No lake.moraine.* → the built-in maintenance set, KIND included")
    void defaultsWhenNothingIsConfigured() throws Exception {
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
    void switchOff() throws Exception {
        assertEquals(List.of(), options(config(MORAINE, "lake.moraine.maintenance", "false")));
    }

    @Test
    @DisplayName("Any option.MAINTENANCE_* replaces the whole default set; nothing is merged")
    void customMaintenanceReplacesDefaults() throws Exception {
        MoraineLakeOptions o = MoraineLakeOptions.from(config(MORAINE,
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
    void otherOptionsPassThrough() throws Exception {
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
    void duplicateWithDucklakeMetaIsRefused() throws Exception {
        ServerConfiguration c = config(MORAINE, "lake.moraine.option.SOME_FLAG", "true");
        assertThrows(ServerException.class, () -> MoraineLakeOptions.from(c, Set.of("some_flag"), false));
    }

    @Test
    @DisplayName("A read-only attach gets no maintenance options")
    void readOnlyAttach() throws Exception {
        ServerConfiguration c = config(MORAINE, "lake.moraine.option.SOME_FLAG", "true");
        assertEquals(List.of("META_SOME_FLAG true"), MoraineLakeOptions.from(c, Set.of(), true).options());
    }

    @Test
    @DisplayName("Not a moraine catalog → nothing added; a configured lake.moraine.* is warned about")
    void otherCatalogsIgnoreTheParameters() throws Exception {
        assertEquals(MoraineLakeOptions.NONE,
                MoraineLakeOptions.from(config("/data/meta.ducklake"), Set.of(), false));
        MoraineLakeOptions o = MoraineLakeOptions.from(
                config("/data/meta.ducklake", "lake.moraine.maintenance", "true"), Set.of(), false);
        assertEquals(List.of(), o.options());
        assertEquals(1, o.warnings().size());
    }

    @Test
    @DisplayName("Both lakes get the options; the system lake's ATTACH carries them")
    void systemLakeCarriesTheOptions() throws Exception {
        ServerConfiguration c = config("ducklake:" + MORAINE);
        c.setDucklakePath("s3://bucket/data/");
        String sys = DBInstance.buildSystemAttachSql(c, null);
        assertTrue(sys.contains("META_MAINTENANCE_KIND 'routine'"), sys);
        assertTrue(sys.contains("DATA_PATH 's3://bucket/data/_sys/'"), sys);
        String plain = DBInstance.buildSystemAttachSql(config("/data/meta.ducklake"), null);
        assertFalse(plain.contains("META_MAINTENANCE"), plain);
    }
}
