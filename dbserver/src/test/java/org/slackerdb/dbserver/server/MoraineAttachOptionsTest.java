package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dbserver 把 dbmoraine 算出的 {@code lake.moraine.*} 挂载选项带进业务湖与系统湖的 ATTACH。 */
class MoraineAttachOptionsTest {

    private static ServerConfiguration config(String meta) throws Exception {
        ServerConfiguration c = new ServerConfiguration();
        c.setData("lake");
        c.setData_dir(":ducklake:");
        c.setDucklakeMeta(meta);
        return c;
    }

    @Test
    void both_lakes_get_the_options_and_other_catalogs_get_none() throws Exception {
        ServerConfiguration c = config("ducklake:moraine:s3://bucket/catalog");
        c.setDucklakePath("s3://bucket/data/");
        String sys = DBInstance.buildSystemAttachSql(c, null);
        assertTrue(sys.contains("META_MAINTENANCE_KIND 'routine'"), sys);
        assertTrue(sys.contains("DATA_PATH 's3://bucket/data/_sys/'"), sys);
        assertTrue(DBInstance.moraineLakeOptions(c, false).options().contains("META_MAINTENANCE_KIND 'routine'"));
        String plain = DBInstance.buildSystemAttachSql(config("/data/meta.ducklake"), null);
        assertFalse(plain.contains("META_MAINTENANCE"), plain);
        assertTrue(DBInstance.moraineLakeOptions(config("postgres:dbname=x"), false).options().isEmpty());
    }
}
