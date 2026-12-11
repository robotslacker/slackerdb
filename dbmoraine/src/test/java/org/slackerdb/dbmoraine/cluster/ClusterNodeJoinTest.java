package org.slackerdb.dbmoraine.cluster;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClusterNodeJoinTest {

    @Test
    void failed_joins_back_off_exponentially_up_to_a_minute() {
        assertEquals(1000, ClusterNode.joinBackoffMillis(1));
        assertEquals(2000, ClusterNode.joinBackoffMillis(2));
        assertEquals(32_000, ClusterNode.joinBackoffMillis(6));
        assertEquals(60_000, ClusterNode.joinBackoffMillis(7));
        assertEquals(60_000, ClusterNode.joinBackoffMillis(1000));
    }

    @Test
    void the_logged_cause_names_every_layer_once() {
        Exception root = new java.sql.SQLException("IO Error: Missing or invalid token for the DuckLake REST server\nLINE 1: ...");
        Exception wrapped = new RuntimeException("Init backend connection error. Attach failed.", root);
        assertEquals("Init backend connection error. Attach failed. <- "
                        + "IO Error: Missing or invalid token for the DuckLake REST server",
                ClusterNode.causes(new RuntimeException(wrapped.getMessage(), wrapped)));
    }
}
