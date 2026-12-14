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

    private static final ClusterConfig.Local LOCAL =
            new ClusterConfig.Local("c1", "10.0.0.1", 5432, "/x/moraine.duckdb_extension");

    /** 一个节点的配置：{@code ducklake_meta}、{@code ducklake_path} 与 {@code cluster.*} 参数。 */
    private record Conf(String meta, String path, Map<String, String> p) {
        void setPluginProperty(String key, String value) {
            p.put(key.substring("cluster.".length()), value);
        }
    }

    /** {@code meta} 不带查询串时补上 {@code ?rest_port=8181}。 */
    private static Conf config(String meta) {
        Conf c = new Conf(meta.startsWith("moraine:") && !meta.contains("?") ? meta + "?rest_port=8181" : meta,
                "eu-west-1:http://127.0.0.1:9000/bkt/c1/data/", new HashMap<>());
        c.setPluginProperty("cluster.lease", "s3://bkt/c1/lease.json");
        return c;
    }

    private static ClusterConfig from(Conf c, Map<String, String> env) {
        return from(c, LOCAL, env);
    }

    private static ClusterConfig from(Conf c, ClusterConfig.Local local, Map<String, String> env) {
        return ClusterConfig.from(c.p(), local, true, c.meta(), c.path(), "READ_WRITE", env);
    }

    @Test
    void the_lease_sits_next_to_the_moraine_catalog_unless_configured() {
        Conf s3 = new Conf("moraine:s3://bkt/c1/lake/?rest_port=8181", "", new HashMap<>());
        ClusterConfig c = from(s3, ENV);
        assertTrue(c.isS3Lease());
        assertEquals("s3://bkt/c1/lake.lease.json", c.lease());
        assertEquals("bkt", c.leaseBucket());
        assertEquals("c1/lake.lease.json", c.leaseKey());
        Conf local = new Conf("moraine:/data/lake?rest_port=8181", "/data/files/", new HashMap<>());
        ClusterConfig l = from(local, ENV);
        assertFalse(l.isS3Lease());
        assertEquals(java.nio.file.Path.of("/data/lake.lease.json").toAbsolutePath().toString(), l.lease());
        local.setPluginProperty("cluster.lease", "/other/lease.json");
        assertEquals(java.nio.file.Path.of("/other/lease.json").toAbsolutePath().toString(), from(local, ENV).lease());
        local.setPluginProperty("cluster.lease", "gs://b/lease.json");
        assertThrows(ServerException.class, () -> from(local, ENV));
        local.setPluginProperty("cluster.lease", "s3://b");
        assertThrows(ServerException.class, () -> from(local, ENV));
    }

    @Test
    void the_name_and_addresses_come_from_the_server_configuration() {
        ClusterConfig c = from(config("moraine:s3://bkt/c1/lake"), ENV);
        assertEquals("c1", c.name());
        assertEquals("c1", c.leaseConfig().cluster());
        assertEquals("10.0.0.1:5432", c.address());
        assertEquals("10.0.0.1:5432", c.nodeId());
        assertEquals("10.0.0.1:8181", c.restAddress());
        assertEquals(8181, c.restPort());
        assertEquals("/x/moraine.duckdb_extension", c.moraineExtension());
        ClusterConfig v6 = from(config("moraine:s3://bkt/c1/lake"),
                new ClusterConfig.Local("c1", "fd00::1", 5432, "/x/m"), ENV);
        assertEquals("[fd00::1]:5432", v6.address());
        assertEquals("[fd00::1]:8181", v6.restAddress());
        assertEquals(8181, ClusterConfig.portOf(v6.restAddress()));
        assertEquals("fd00::1", ClusterConfig.hostOf(v6.restAddress()));
    }

    @Test
    void the_s3_region_and_endpoint_come_from_the_ducklake_path() {
        ClusterConfig c = from(config("moraine:s3://bkt/c1/lake"), ENV);
        assertEquals("eu-west-1", c.s3Region());
        assertEquals("http://127.0.0.1:9000", c.s3Endpoint());
        Conf aws = new Conf("moraine:s3://bkt/c1/lake?rest_port=8181", "s3://bkt/c1/data/", config("x").p());
        assertEquals("us-east-1", from(aws, ENV).s3Region());
        assertEquals("", from(aws, ENV).s3Endpoint());
        Conf awsRegion = new Conf(aws.meta(), "ap-east-1:s3://bkt/c1/data/", aws.p());
        assertEquals("ap-east-1", from(awsRegion, ENV).s3Region());
        assertEquals("", from(awsRegion, ENV).s3Endpoint());
    }

    @Test
    void the_rest_port_must_be_in_the_ducklake_meta() {
        for (String meta : new String[]{"moraine:s3://bkt/c1/lake?x=1", "moraine:s3://bkt/c1/lake?rest_port=abc",
                "moraine:s3://bkt/c1/lake?rest_port=0", "moraine:s3://bkt/c1/lake?rest_port=70000"}) {
            Conf c = new Conf(meta, "", config("x").p());
            ServerException e = assertThrows(ServerException.class, () -> from(c, ENV), meta);
            assertTrue(e.getMessage().contains("moraine:s3://bkt/c1/lake?rest_port=<port>"), e.getMessage());
        }
        Conf same = new Conf("moraine:s3://bkt/c1/lake?rest_port=5432", "", config("x").p());
        assertThrows(ServerException.class, () -> from(same, ENV));
        Conf ok = new Conf("ducklake:moraine:s3://bkt/c1/lake?foo=1&REST_PORT=18432", "", config("x").p());
        assertEquals(18432, from(ok, ENV).restPort());
    }

    @Test
    void cluster_mode_needs_a_name_a_host_a_port_and_the_extension() {
        Conf c = config("moraine:s3://bkt/c1/lake");
        assertThrows(ServerException.class, () -> from(c, new ClusterConfig.Local("", "10.0.0.1", 5432, "/x/m"), ENV));
        assertThrows(ServerException.class, () -> from(c, new ClusterConfig.Local("c1", "", 5432, "/x/m"), ENV));
        assertThrows(ServerException.class, () -> from(c, new ClusterConfig.Local("c1", "10.0.0.1", 0, "/x/m"), ENV));
        assertThrows(ServerException.class, () -> from(c, new ClusterConfig.Local("c1", "10.0.0.1", 5432, ""), ENV));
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
        assertTrue(secret.contains("REGION 'eu-west-1'"), secret);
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
        // 本地的 moraine 也是集群：租约在本地文件里
        Conf local = config("moraine:/local/catalog");
        local.p().remove("lease");
        assertFalse(from(local, ENV).isS3Lease());
        Conf c = config("moraine:s3://bkt/c1/lake");
        assertThrows(ServerException.class,
                () -> ClusterConfig.from(c.p(), LOCAL, false, c.meta(), c.path(), "READ_WRITE", ENV));
        assertThrows(ServerException.class,
                () -> ClusterConfig.from(c.p(), LOCAL, true, c.meta(), c.path(), "READ_ONLY", ENV));
    }

    @Test
    void without_credentials_the_secret_carries_none() {
        String secret = from(config("moraine:s3://bkt/c1/lake"), Map.of()).preAttachSql().get(3);
        assertTrue(secret.startsWith("CREATE OR REPLACE SECRET"), secret);
        assertFalse(secret.contains("KEY_ID"), secret);
        assertFalse(secret.contains("SECRET '"), secret);
        assertTrue(secret.contains("ENDPOINT '127.0.0.1:9000'"), secret);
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
    void the_lease_records_the_rest_address_and_the_token_is_not_printed() {
        Map<String, String> env = new HashMap<>(ENV);
        env.put("SLACKERDB_CLUSTER_REST_TOKEN", "tok'en");
        ClusterConfig c = from(config("moraine:s3://bkt/c1/lake"), env);
        assertEquals("10.0.0.1:8181", c.leaseConfig().restAddress());
        assertEquals("tok'en", c.restToken());
        assertFalse(c.toString().contains("tok'en"), "the REST token must not be printed");
    }

    @Test
    void the_lease_records_a_build_id_that_follows_the_extension_file() throws Exception {
        java.nio.file.Path ext = java.nio.file.Files.createTempFile("moraine", ".duckdb_extension");
        java.nio.file.Path other = java.nio.file.Files.createTempFile("moraine", ".duckdb_extension");
        try {
            java.nio.file.Files.writeString(ext, "build one");
            java.nio.file.Files.writeString(other, "build two");
            Conf conf = config("moraine:s3://bkt/c1/lake");
            ClusterConfig.Local one = new ClusterConfig.Local("c1", "10.0.0.1", 5432, ext.toString());
            String id = from(conf, one, ENV).leaseConfig().build();
            assertTrue(id.matches("duckdb=.+;moraine=[0-9a-f]{16}"), id);
            assertEquals(id, from(conf, one, ENV).buildId(), "the same file gives the same id");
            ClusterConfig.Local two = new ClusterConfig.Local("c1", "10.0.0.1", 5432, other.toString());
            assertNotEquals(id, from(conf, two, ENV).buildId());
        } finally {
            java.nio.file.Files.deleteIfExists(ext);
            java.nio.file.Files.deleteIfExists(other);
        }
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
