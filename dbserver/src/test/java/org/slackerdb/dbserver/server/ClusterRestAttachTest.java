package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** cluster.mode=rest 成员实例的挂载语句。 */
class ClusterRestAttachTest {

    @Test
    void a_member_attaches_each_catalog_under_its_own_path() {
        DBInstance.ClusterRest rest = new DBInstance.ClusterRest("http://127.0.0.1:5000", 0, "");
        assertEquals("ATTACH 'ducklake:rest:http://127.0.0.1:5000/lake' AS \"lake\"",
                DBInstance.buildRestAttachSql(rest, "lake"));
        assertEquals("ATTACH 'ducklake:rest:http://127.0.0.1:5000/sys' AS \"sys\"",
                DBInstance.buildRestAttachSql(rest, DBInstance.SYSTEM_CATALOG));
    }

    @Test
    void a_token_is_passed_as_meta_token_and_not_printed() {
        DBInstance.ClusterRest rest = new DBInstance.ClusterRest("http://127.0.0.1:5000", 0, "t'k");
        assertEquals("ATTACH 'ducklake:rest:http://127.0.0.1:5000/lake' AS \"lake\" (META_TOKEN 't''k')",
                DBInstance.buildRestAttachSql(rest, "lake"));
        assertFalse(rest.toString().contains("t'k"));
    }
}
