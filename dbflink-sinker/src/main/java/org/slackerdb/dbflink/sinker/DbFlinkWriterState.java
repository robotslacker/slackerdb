package org.slackerdb.dbflink.sinker;

import org.apache.flink.core.io.SimpleVersionedSerializer;

import java.io.IOException;

/**
 * The writer keeps no state: it is stateful only so that Flink tells it the id of every
 * checkpoint ({@code snapshotState(checkpointId)}), which names its staging tables.
 * No instance is ever produced; the serializer exists because Flink requires one.
 */
public final class DbFlinkWriterState {

    private DbFlinkWriterState() {
    }

    static final class Serializer implements SimpleVersionedSerializer<DbFlinkWriterState> {

        @Override
        public int getVersion() {
            return 1;
        }

        @Override
        public byte[] serialize(DbFlinkWriterState state) {
            return new byte[0];
        }

        @Override
        public DbFlinkWriterState deserialize(int version, byte[] serialized) throws IOException {
            return new DbFlinkWriterState();
        }
    }
}
