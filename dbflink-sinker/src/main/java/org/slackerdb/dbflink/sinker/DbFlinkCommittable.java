package org.slackerdb.dbflink.sinker;

import org.apache.flink.core.io.SimpleVersionedSerializer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;

/** One writer subtask's staging table for one checkpoint. */
public final class DbFlinkCommittable {

    private final String stagingTable;
    private final long rows;
    private final int subtask;
    private final long label;

    public DbFlinkCommittable(String stagingTable, long rows, int subtask, long label) {
        this.stagingTable = Objects.requireNonNull(stagingTable);
        this.rows = rows;
        this.subtask = subtask;
        this.label = label;
    }

    public String stagingTable() {
        return stagingTable;
    }

    public long rows() {
        return rows;
    }

    public int subtask() {
        return subtask;
    }

    public long label() {
        return label;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DbFlinkCommittable)) {
            return false;
        }
        DbFlinkCommittable that = (DbFlinkCommittable) o;
        return rows == that.rows && subtask == that.subtask && label == that.label
                && stagingTable.equals(that.stagingTable);
    }

    @Override
    public int hashCode() {
        return Objects.hash(stagingTable, rows, subtask, label);
    }

    @Override
    public String toString() {
        return "DbFlinkCommittable{" + stagingTable + ", rows=" + rows + '}';
    }

    /** Version 1: UTF stagingTable, long rows, int subtask, long label. */
    static final class Serializer implements SimpleVersionedSerializer<DbFlinkCommittable> {

        @Override
        public int getVersion() {
            return 1;
        }

        @Override
        public byte[] serialize(DbFlinkCommittable c) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeUTF(c.stagingTable);
                out.writeLong(c.rows);
                out.writeInt(c.subtask);
                out.writeLong(c.label);
            }
            return bytes.toByteArray();
        }

        @Override
        public DbFlinkCommittable deserialize(int version, byte[] serialized) throws IOException {
            if (version != 1) {
                throw new IOException("Unknown DbFlinkCommittable version " + version);
            }
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(serialized))) {
                return new DbFlinkCommittable(in.readUTF(), in.readLong(), in.readInt(), in.readLong());
            }
        }
    }
}
