package org.slackerdb.dbserver.cluster;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbmoraine.cluster.ClusterSignals;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.sql.SqlStateMapper;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * moraine 元数据一律走选主（一个节点也是）；PostgreSQL、quack 等其他元数据方式每个节点都直接运行、都可写。
 */
class MetadataModeTest {

    private static ServerConfiguration config(String meta) {
        ServerConfiguration c = new ServerConfiguration();
        c.setData("lake");
        c.setData_dir(ServerConfiguration.DUCKLAKE_DATA_DIR);
        c.setDucklakeMeta(meta);
        return c;
    }

    @Test
    void every_moraine_catalog_runs_as_a_cluster_even_on_one_node() {
        for (String meta : new String[]{"moraine:s3://b/c", "ducklake:moraine:s3://b/c", "moraine:/data/lake"}) {
            assertEquals(MetadataMode.MORAINE_CLUSTER, MetadataMode.of(config(meta)), meta);
        }
    }

    @Test
    void a_read_only_moraine_node_attaches_directly_without_election() {
        ServerConfiguration c = config("moraine:s3://b/c?rest_port=18432");
        c.setAccess_mode("READ_ONLY");
        assertEquals(MetadataMode.DIRECT, MetadataMode.of(c));
    }

    @Test
    void other_metadata_runs_directly_on_every_node() {
        for (String meta : new String[]{"postgres:dbname=lake host=pg", "quack:meta-host:4054?token=t",
                "/data/meta.ducklake"}) {
            ServerConfiguration c = config(meta);
            c.setPluginProperty("cluster.lease_ttl_ms", "5000");
            assertEquals(MetadataMode.DIRECT, MetadataMode.of(c), meta);
        }
    }

    @Test
    void a_moraine_meta_outside_ducklake_mode_is_not_a_cluster() {
        ServerConfiguration c = config("moraine:s3://b/c");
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
