package org.slackerdb.dbserver.cluster;

import org.junit.jupiter.api.Test;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.sql.SqlStateMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 集群模式的配置解析、错误映射与 StandBy 应答，不需要 S3。 */
class ClusterUnitTest {

    private static final Map<String, String> ENV = Map.of("AWS_ACCESS_KEY_ID", "k", "AWS_SECRET_ACCESS_KEY", "s'x");

    private static ServerConfiguration config(String meta) {
        ServerConfiguration c = new ServerConfiguration();
        c.setData("lake");
        c.setData_dir(ServerConfiguration.DUCKLAKE_DATA_DIR);
        c.setDucklakeMeta(meta);
        c.setPluginProperty("cluster.name", "c1");
        c.setPluginProperty("cluster.address", "10.0.0.1:5432");
        c.setPluginProperty("cluster.lease", "s3://bkt/c1/lease.json");
        c.setPluginProperty("cluster.s3_endpoint", "http://127.0.0.1:9000");
        c.setPluginProperty("cluster.moraine_extension", "/x/moraine.duckdb_extension");
        return c;
    }

    @Test
    void cluster_mode_is_enabled_only_by_cluster_name() {
        assertFalse(ClusterConfig.isEnabled(new ServerConfiguration()));
        assertTrue(ClusterConfig.isEnabled(config("moraine:s3://bkt/c1/lake")));
    }

    @Test
    void a_valid_configuration_parses_with_defaults() {
        ClusterConfig c = ClusterConfig.from(config("moraine:s3://bkt/c1/lake"), ENV);
        assertEquals("10.0.0.1:5432", c.nodeId());
        assertEquals("bkt", c.leaseBucket());
        assertEquals("c1/lease.json", c.leaseKey());
        assertEquals(4000, c.attachTimeout().toMillis());
        assertEquals(60000, c.attachTimeoutMax().toMillis());
        assertEquals(4000, c.leaseConfig().attachLimit().toMillis());
        assertEquals(60000, c.leaseConfig().attachLimitMax().toMillis());
        assertEquals(300000, c.leaseUnreachableHalt().toMillis());
        assertFalse(c.toString().contains("s'x"), "credentials must not be printed");
    }

    @Test
    void the_secret_names_the_endpoint_without_a_scheme_and_escapes_quotes() {
        String secret = ClusterConfig.from(config("moraine:s3://bkt/c1/lake"), ENV).preAttachSql().get(3);
        assertTrue(secret.contains("ENDPOINT '127.0.0.1:9000'"), secret);
        assertTrue(secret.contains("USE_SSL false"), secret);
        assertTrue(secret.contains("SECRET 's''x'"), secret);
    }

    @Test
    void the_store_memory_is_set_globally_before_the_secret_and_defaults_to_8mb() {
        var sql = ClusterConfig.from(config("moraine:s3://bkt/c1/lake"), ENV).preAttachSql();
        assertEquals("SET GLOBAL moraine_store_memory = '8MB'", sql.get(2));
        ServerConfiguration c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.moraine_store_memory", "16MiB");
        assertEquals("SET GLOBAL moraine_store_memory = '16MiB'", ClusterConfig.from(c, ENV).preAttachSql().get(2));
        c.setPluginProperty("cluster.moraine_store_memory", "8MB'; DROP");
        assertThrows(ServerException.class, () -> ClusterConfig.from(c, ENV));
    }

    @Test
    void cluster_mode_refuses_a_catalog_without_writer_fencing() {
        assertThrows(ServerException.class, () -> ClusterConfig.from(config("/tmp/meta.ducklake"), ENV));
        assertThrows(ServerException.class, () -> ClusterConfig.from(config("postgres:dbname=x"), ENV));
    }

    @Test
    void cluster_mode_needs_credentials_from_the_environment() {
        assertThrows(ServerException.class, () -> ClusterConfig.from(config("moraine:s3://bkt/c1/lake"), Map.of()));
    }

    @Test
    void the_lease_unreachable_halt_can_be_changed_or_disabled_but_not_negative() {
        ServerConfiguration c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.lease_unreachable_halt_ms", "0");
        assertEquals(0, ClusterConfig.from(c, ENV).leaseUnreachableHalt().toMillis());
        c.setPluginProperty("cluster.lease_unreachable_halt_ms", "60000");
        assertEquals(60000, ClusterConfig.from(c, ENV).leaseUnreachableHalt().toMillis());
        c.setPluginProperty("cluster.lease_unreachable_halt_ms", "-1");
        assertThrows(ServerException.class, () -> ClusterConfig.from(c, ENV));
    }

    @Test
    void the_attach_timeout_may_exceed_the_lease_ttl_but_not_its_own_cap() {
        ServerConfiguration c = config("moraine:s3://bkt/c1/lake");
        c.setPluginProperty("cluster.attach_timeout_ms", "8000");
        assertEquals(8000, ClusterConfig.from(c, ENV).leaseConfig().attachLimit().toMillis());
        c.setPluginProperty("cluster.attach_timeout_max_ms", "6000");
        assertThrows(ServerException.class, () -> ClusterConfig.from(c, ENV));
        c.setPluginProperty("cluster.attach_timeout_ms", "0");
        c.setPluginProperty("cluster.attach_timeout_max_ms", "60000");
        assertThrows(ServerException.class, () -> ClusterConfig.from(c, ENV));
    }

    @Test
    void moraine_errors_map_to_their_sqlstates_and_fencing_is_signalled() {
        AtomicInteger fenced = new AtomicInteger();
        ClusterSignals.onFenced(fenced::incrementAndGet);
        try {
            assertEquals("40003", SqlStateMapper.fromMessage(
                    "TransactionContext Error: Failed to commit: DuckLake commit outcome unknown; files retained for "
                            + "reconciliation. moraine: commit outcome unknown; retain files and reconcile catalog state"));
            assertEquals(0, fenced.get());
            assertEquals("25006", SqlStateMapper.fromMessage(
                    "TransactionContext Error: Failed to commit: writer fenced: another process attached this catalog "
                            + "read-write and took over as the writer; this handle can no longer commit — re-attach to write"));
            assertEquals(1, fenced.get());
        } finally {
            ClusterSignals.onFenced(null);
        }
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
}
