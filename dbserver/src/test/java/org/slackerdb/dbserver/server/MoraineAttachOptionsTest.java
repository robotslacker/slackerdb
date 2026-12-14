package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    void the_rest_port_stays_out_of_attach_and_other_moraine_options_become_meta_options() throws Exception {
        ServerConfiguration c = config("moraine:s3://bucket/catalog?rest_port=18432&foo=1");
        c.setDucklakePath("us-east-1:http://s3-host:9000/bucket/data/");
        String user = DBInstance.buildDucklakeAttachSql(c.getDucklakeMeta(),
                org.slackerdb.dbmoraine.S3DataPath.dataPathOf(c.getDucklakePath()), "lake", false);
        assertTrue(user.startsWith("ATTACH 'ducklake:moraine:s3://bucket/catalog' AS \"lake\""), user);
        assertTrue(user.contains("DATA_PATH 's3://bucket/data/'"), user);
        assertTrue(user.contains("META_FOO"), user);
        assertFalse(user.toLowerCase().contains("rest_port"), user);
        String sys = DBInstance.buildSystemAttachSql(c, null);
        assertTrue(sys.startsWith("ATTACH 'ducklake:moraine:s3://bucket/catalog_sys' AS"), sys);
        assertTrue(sys.contains("DATA_PATH 's3://bucket/data/_sys/'"), sys);
        assertFalse(sys.toLowerCase().contains("rest_port"), sys);
        assertFalse(sys.contains("METADATA_SCHEMA"), sys);
        assertEquals("moraine:s3://bucket/catalog_sys?rest_port=18432",
                DBInstance.systemDucklakeMeta("moraine:s3://bucket/catalog?rest_port=18432"));
    }
}
