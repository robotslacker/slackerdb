package org.slackerdb.dbserver.cluster;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbmoraine.cluster.ClusterSignals;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.sql.SqlStateMapper;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 只有 moraine 元数据才走选主与转发；PostgreSQL、quack 等其他元数据方式每个节点都直接运行、都可写，
 * 配置了 {@code cluster.*} 也只记警告。
 */
class MetadataModeTest {

    private static ServerConfiguration config(String meta, boolean cluster) {
        ServerConfiguration c = new ServerConfiguration();
        c.setData("lake");
        c.setData_dir(ServerConfiguration.DUCKLAKE_DATA_DIR);
        c.setDucklakeMeta(meta);
        if (cluster) {
            c.setPluginProperty("cluster.name", "c1");
            c.setPluginProperty("cluster.address", "10.0.0.1:5432");
        }
        return c;
    }

    @Test
    void a_moraine_catalog_with_a_cluster_name_runs_as_a_moraine_cluster() {
        assertEquals(MetadataMode.MORAINE_CLUSTER, MetadataMode.of(config("moraine:s3://b/c", true)));
        assertEquals(MetadataMode.MORAINE_CLUSTER, MetadataMode.of(config("ducklake:moraine:s3://b/c", true)));
        assertEquals(java.util.List.of(), MetadataMode.warnings(config("moraine:s3://b/c", true)));
    }

    @Test
    void a_moraine_catalog_without_a_cluster_name_runs_directly() {
        assertEquals(MetadataMode.DIRECT, MetadataMode.of(config("moraine:s3://b/c", false)));
        assertEquals(java.util.List.of(), MetadataMode.warnings(config("moraine:s3://b/c", false)));
    }

    @Test
    void other_metadata_runs_directly_on_every_node_and_ignores_cluster_settings() {
        for (String meta : new String[]{"postgres:dbname=lake host=pg", "quack:meta-host:4054?token=t",
                "/data/meta.ducklake"}) {
            ServerConfiguration c = config(meta, true);
            assertEquals(MetadataMode.DIRECT, MetadataMode.of(c), meta);
            assertEquals(1, MetadataMode.warnings(c).size(), meta);
            assertEquals(java.util.List.of(), MetadataMode.warnings(config(meta, false)), meta);
        }
    }

    @Test
    void a_moraine_meta_outside_ducklake_mode_is_not_a_cluster() {
        ServerConfiguration c = config("moraine:s3://b/c", true);
        c.setData_dir("/tmp/data");
        assertEquals(MetadataMode.DIRECT, MetadataMode.of(c));
    }

    @Test
    void the_sqlstate_mapper_asks_dbmoraine_first() {
        AtomicInteger fenced = new AtomicInteger();
        ClusterSignals.onFenced(fenced::incrementAndGet);
        try {
            assertEquals("40003", SqlStateMapper.fromMessage("moraine: commit outcome unknown"));
            assertEquals("25006", SqlStateMapper.fromMessage("Failed to commit: writer fenced: another process"));
            assertEquals(1, fenced.get());
        } finally {
            ClusterSignals.onFenced(null);
        }
    }
}
