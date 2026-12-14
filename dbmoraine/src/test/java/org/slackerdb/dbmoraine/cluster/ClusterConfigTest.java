package org.slackerdb.dbmoraine.cluster;

import org.junit.jupiter.api.Test;
import org.slackerdb.common.exceptions.ServerException;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 集群模式的配置解析与 StandBy 应答，不需要 S3。 */
class ClusterConfigTest {

    private static final Map<String, String> ENV = Map.of("AWS_ACCESS_KEY_ID", "k", "AWS_SECRET_ACCESS_KEY", "s'x");

    /** 一个节点的配置：{@code ducklake_meta} 与 {@code cluster.*} 参数。 */
    private record Conf(String meta, Map<String, String> p) {
        void setPluginProperty(String key, String value) {
            p.put(key.substring("cluster.".length()), value);
        }
    }

    private static Conf config(String meta) {
        Conf c = new Conf(meta, new HashMap<>());
        c.setPluginProperty("cluster.name", "c1");
        c.setPluginProperty("cluster.address", "10.0.0.1:5432");
        c.setPluginProperty("cluster.lease", "s3://bkt/c1/lease.json");
        c.setPluginProperty("cluster.s3_endpoint", "http://127.0.0.1:9000");
        c.setPluginProperty("cluster.moraine_extension", "/x/moraine.duckdb_extension");
        c.setPluginProperty("cluster.rest_address", "10.0.0.1:8181");
        return c;
    }

    private static ClusterConfig from(Conf c, Map<String, String> env) {
        return ClusterConfig.from(c.p(), true, c.meta(), "READ_WRITE", env);
    }

    @Test
    void cluster_mode_is_enabled_only_by_cluster_name() {
        assertFalse(ClusterConfig.isConfigured(Map.of()));
        assertTrue(ClusterConfig.isConfigured(config("moraine:s3://bkt/c1/lake").p()));
    }

    @Test
    void a_valid_configuration_parses_with_defaults() {
        ClusterConfig c = from(config("moraine:s3://bkt/c1/lake"), ENV);
        assertEquals("10.0.0.1:5432", c.nodeId());
        assertEquals("bkt", c.leaseBucket());
        assertEquals("c1/lease.json", c.leaseKey());
        assertEquals(4000, c.attachTimeout().toMillis());
        assertEquals(60000, c.attachTimeoutMax().toMillis());
        assertEquals(4000, c.leaseConfig().attachLimit().toMillis());
        assertEquals(60000, c.leaseConfig().attachLimitMax().toMillis());
        assertEquals(300000, c.leaseUnreachableHalt().toMillis());
        assertFalse(c.toString().contains("s'x"), "credentials must not be printed");
        // 租约时序的默认值与原来写死的相同
        assertEquals(5000, c.leaseConfig().ttl().toMillis());
        assertEquals(1000, c.leaseConfig().renewInterval().toMillis());
        assertEquals(3000, c.leaseConfig().demoteAfter().toMillis());
        assertEquals(1000, c.leaseRequestTimeout().toMillis());
    }

    @Test
    void lease_timing_is_configurable() {
        Conf conf = config("moraine:s3://bkt/c1/lake");
        conf.setPluginProperty("cluster.lease_request_timeout_ms", "15000");
        conf.setPluginProperty("cluster.lease_ttl_ms", "60000");
        conf.setPluginProperty("cluster.lease_renew_interval_ms", "1000");
        conf.setPluginProperty("cluster.lease_demote_after_ms", "30000");
        ClusterConfig c = from(conf, ENV);
        assertEquals(60000, c.leaseConfig().ttl().toMillis());
        assertEquals(1000, c.leaseConfig().renewInterval().toMillis());
        assertEquals(30000, c.leaseConfig().demoteAfter().toMillis());
        assertEquals(15000, c.leaseRequestTimeout().toMillis());
        assertTrue(c.toString().contains("leaseTtl=PT1M"));
    }

    @Test
    void lease_timing_must_keep_the_safety_order() {
        // renew_interval < demote_after < ttl，请求超时为正且短于 demote_after
        String[][] invalid = {
                {"lease_demote_after_ms", "5000"},                    // demote_after == ttl
                {"lease_demote_after_ms", "8000"},                    // demote_after > ttl
                {"lease_renew_interval_ms", "3000"},                  // renew_interval == demote_after
                {"lease_renew_interval_ms", "0"},
                {"lease_request_timeout_ms", "3000"},                 // request timeout == demote_after
                {"lease_request_timeout_ms", "0"},
                {"lease_ttl_ms", "abc"},
        };
        for (String[] kv : invalid) {
            Conf conf = config("moraine:s3://bkt/c1/lake");
            conf.setPluginProperty("cluster." + kv[0], kv[1]);
            ServerException e = assertThrows(ServerException.class, () -> from(conf, ENV), kv[0] + "=" + kv[1]);
            assertTrue(e.getMessage().contains("cluster.lease_"), e.getMessage());
        }
    }

    @Test
    void the_secret_names_the_endpoint_without_a_scheme_and_escapes_quotes() {
        String secret = from(config("moraine:s3://bkt/c1/lake"), ENV).preAttachSql().get(3);
        assertTrue(secret.contains("ENDPOINT '127.0.0.1:9000'"), secret);
        assertTrue(secret.contains("USE_SSL false"), secret);
        assertTrue(secret.contains("SECRET 's''x'"), secret);
    }

    @Test
    void the_store_memory_is_set_globally_before_the_secret_and_defaults_to_8mb() {
        var sql = from(config("moraine:s3://bkt/c1/lake"), ENV).preAttachSql();
        assertEquals("SET GLOBAL moraine_store_memory = '8MB'", sql.get(2));
        Conf c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.moraine_store_memory", "16MiB");
        assertEquals("SET GLOBAL moraine_store_memory = '16MiB'", from(c, ENV).preAttachSql().get(2));
        c.setPluginProperty("cluster.moraine_store_memory", "8MB'; DROP");
        assertThrows(ServerException.class, () -> from(c, ENV));
    }

    @Test
    void the_cache_memory_is_left_to_moraine_unless_configured() {
        var sql = from(config("moraine:s3://bkt/c1/lake"), ENV).preAttachSql();
        assertEquals(4, sql.size());
        assertFalse(sql.stream().anyMatch(q -> q.contains("moraine_cache_memory")), sql.toString());
        Conf c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.moraine_cache_memory", "256MB");
        sql = from(c, ENV).preAttachSql();
        assertEquals("SET GLOBAL moraine_cache_memory = '256MB'", sql.get(3));
        assertTrue(sql.get(4).startsWith("CREATE"), sql.get(4));
        c.setPluginProperty("cluster.moraine_cache_memory", "lots");
        assertThrows(ServerException.class, () -> from(c, ENV));
    }

    @Test
    void cluster_mode_refuses_a_catalog_without_writer_fencing() {
        assertThrows(ServerException.class, () -> from(config("/tmp/meta.ducklake"), ENV));
        assertThrows(ServerException.class, () -> from(config("postgres:dbname=x"), ENV));
        assertThrows(ServerException.class, () -> from(config("moraine:/local/catalog"), ENV));
        Conf c = config("moraine:s3://bkt/c1/lake");
        assertThrows(ServerException.class, () -> ClusterConfig.from(c.p(), false, c.meta(), "READ_WRITE", ENV));
        assertThrows(ServerException.class, () -> ClusterConfig.from(c.p(), true, c.meta(), "READ_ONLY", ENV));
    }

    @Test
    void cluster_mode_needs_credentials_from_the_environment() {
        assertThrows(ServerException.class, () -> from(config("moraine:s3://bkt/c1/lake"), Map.of()));
    }

    @Test
    void the_lease_unreachable_halt_can_be_changed_or_disabled_but_not_negative() {
        Conf c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.lease_unreachable_halt_ms", "0");
        assertEquals(0, from(c, ENV).leaseUnreachableHalt().toMillis());
        c.setPluginProperty("cluster.lease_unreachable_halt_ms", "60000");
        assertEquals(60000, from(c, ENV).leaseUnreachableHalt().toMillis());
        c.setPluginProperty("cluster.lease_unreachable_halt_ms", "-1");
        assertThrows(ServerException.class, () -> from(c, ENV));
    }

    @Test
    void the_attach_timeout_may_exceed_the_lease_ttl_but_not_its_own_cap() {
        Conf c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.attach_timeout_ms", "8000");
        assertEquals(8000, from(c, ENV).leaseConfig().attachLimit().toMillis());
        c.setPluginProperty("cluster.attach_timeout_max_ms", "6000");
        assertThrows(ServerException.class, () -> from(c, ENV));
        c.setPluginProperty("cluster.attach_timeout_ms", "0");
        c.setPluginProperty("cluster.attach_timeout_max_ms", "60000");
        assertThrows(ServerException.class, () -> from(c, ENV));
    }

    @Test
    void the_standby_error_is_a_well_formed_fatal_57p03() {
        byte[] m = StandbyListener.errorResponse("FATAL", "57P03", "not primary");
        assertEquals('E', m[0]);
        int len = ((m[1] & 0xff) << 24) | ((m[2] & 0xff) << 16) | ((m[3] & 0xff) << 8) | (m[4] & 0xff);
        assertEquals(m.length - 1, len);
        String body = new String(m, 5, m.length - 5, StandardCharsets.UTF_8);
        assertTrue(body.contains("C57P03\0"));
        assertTrue(body.contains("SFATAL\0"));
        assertEquals(0, m[m.length - 1]);
    }

    @Test
    void rest_is_the_default_mode() {
        ClusterConfig c = from(config("moraine:s3://bkt/c1/lake"), ENV);
        assertEquals(ClusterConfig.Mode.REST, c.mode());
        assertEquals("10.0.0.1:8181", c.leaseConfig().restAddress());
    }

    @Test
    void forward_mode_writes_no_rest_address_into_the_lease() {
        Conf conf = config("moraine:s3://bkt/c1/lake");
        conf.p().remove("rest_address");
        conf.setPluginProperty("cluster.mode", "forward");
        ClusterConfig c = from(conf, ENV);
        assertEquals(ClusterConfig.Mode.FORWARD, c.mode());
        assertEquals("", c.leaseConfig().restAddress());
    }

    @Test
    void rest_mode_needs_a_rest_address_and_records_it_in_the_lease() {
        Conf conf = config("moraine:s3://bkt/c1/lake");
        conf.p().remove("rest_address");
        ServerException e = assertThrows(ServerException.class, () -> from(conf, ENV));
        assertTrue(e.getMessage().contains("cluster.mode=forward"), "the default mode says how to opt out: " + e.getMessage());
        conf.setPluginProperty("cluster.mode", "rest");
        assertThrows(ServerException.class, () -> from(conf, ENV));
        conf.setPluginProperty("cluster.rest_address", "10.0.0.1");
        assertThrows(ServerException.class, () -> from(conf, ENV));
        conf.setPluginProperty("cluster.rest_address", "10.0.0.1:8181");
        Map<String, String> env = new HashMap<>(ENV);
        env.put("SLACKERDB_CLUSTER_REST_TOKEN", "tok'en");
        ClusterConfig c = from(conf, env);
        assertEquals(ClusterConfig.Mode.REST, c.mode());
        assertEquals(8181, c.restListenPort());
        assertEquals("10.0.0.1:8181", c.leaseConfig().restAddress());
        assertEquals("tok'en", c.restToken());
        assertFalse(c.toString().contains("tok'en"), "the REST token must not be printed");
    }

    @Test
    void rest_mode_records_a_build_id_that_follows_the_extension_file() throws Exception {
        java.nio.file.Path ext = java.nio.file.Files.createTempFile("moraine", ".duckdb_extension");
        java.nio.file.Path other = java.nio.file.Files.createTempFile("moraine", ".duckdb_extension");
        try {
            java.nio.file.Files.writeString(ext, "build one");
            java.nio.file.Files.writeString(other, "build two");
            Conf conf = config("moraine:s3://bkt/c1/lake");
            conf.setPluginProperty("cluster.moraine_extension", ext.toString());
            conf.setPluginProperty("cluster.mode", "forward");
            ClusterConfig forward = from(conf, ENV);
            assertEquals("", forward.leaseConfig().build(), "forward mode keeps the old lease format");

            conf.setPluginProperty("cluster.mode", "rest");
            conf.setPluginProperty("cluster.rest_address", "10.0.0.1:8181");
            ClusterConfig rest = from(conf, ENV);
            String id = rest.leaseConfig().build();
            org.junit.jupiter.api.Assertions.assertTrue(id.matches("duckdb=.+;moraine=[0-9a-f]{16}"), id);
            assertEquals(id, from(conf, ENV).buildId(), "the same file gives the same id");

            conf.setPluginProperty("cluster.moraine_extension", other.toString());
            org.junit.jupiter.api.Assertions.assertNotEquals(id, from(conf, ENV).buildId());
        } finally {
            java.nio.file.Files.deleteIfExists(ext);
            java.nio.file.Files.deleteIfExists(other);
        }
    }

    @Test
    void the_rest_listen_port_can_differ_from_the_advertised_one() {
        Conf conf = config("moraine:s3://bkt/c1/lake");
        conf.setPluginProperty("cluster.mode", "rest");
        conf.setPluginProperty("cluster.rest_address", "10.0.0.1:28181");
        conf.setPluginProperty("cluster.rest_listen_port", "18181");
        ClusterConfig c = from(conf, ENV);
        assertEquals(18181, c.restListenPort());
        assertEquals("10.0.0.1:28181", c.leaseConfig().restAddress());
    }

    @Test
    void an_unknown_mode_is_refused() {
        Conf conf = config("moraine:s3://bkt/c1/lake");
        conf.setPluginProperty("cluster.mode", "proxy");
        assertThrows(ServerException.class, () -> from(conf, ENV));
    }

    @Test
    void host_and_port_are_split_from_an_address() {
        assertEquals("10.0.0.1", ClusterConfig.hostOf("10.0.0.1:8181"));
        assertEquals("::1", ClusterConfig.hostOf("[::1]:8181"));
        assertEquals(8181, ClusterConfig.portOf("[::1]:8181"));
        assertEquals(-1, ClusterConfig.portOf("host"));
        assertEquals(-1, ClusterConfig.portOf("host:99999"));
    }
}
