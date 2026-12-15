package org.slackerdb.dbflink.sinker.copy;

import java.util.Arrays;

/**
 * Growable big-endian byte buffer holding PostgreSQL binary COPY tuples.
 *
 * <p>Only the tuples are kept here; {@link #HEADER} and {@link #TRAILER} are sent around them
 * when the buffer is flushed, so one buffer can be reused for every flush.</p>
 */
public final class CopyBuffer {

    /** 11-byte signature, Int32 flags (0), Int32 header extension length (0). */
    public static final byte[] HEADER = {
            'P', 'G', 'C', 'O', 'P', 'Y', '\n', (byte) 0xFF, '\r', '\n', 0,
            0, 0, 0, 0,
            0, 0, 0, 0
    };

    /** File trailer: Int16 -1. */
    public static final byte[] TRAILER = {(byte) 0xFF, (byte) 0xFF};

    private byte[] data;
    private int size;
    private long rows;

    public CopyBuffer(int initialCapacity) {
        this.data = new byte[Math.max(64, initialCapacity)];
    }

    public byte[] array() {
        return data;
    }

    public int size() {
        return size;
    }

    public long rows() {
        return rows;
    }

    public void reset() {
        size = 0;
        rows = 0;
    }

    /**
     * Encodes one tuple. On failure the buffer is left exactly as it was before the call, so a
     * bad record never leaves half a tuple behind.
     */
    public void addRow(Object[] fields, ColumnEncoder[] encoders) {
        if (fields.length != encoders.length) {
            throw new IllegalArgumentException("The record has " + fields.length
                    + " fields but the sink writes " + encoders.length + " columns.");
        }
        int mark = size;
        try {
            writeShort(encoders.length);
            for (int i = 0; i < encoders.length; i++) {
                Object value = fields[i];
                if (value == null) {
                    writeInt(-1);
                } else {
                    encoders[i].encode(value, this);
                }
            }
        } catch (RuntimeException e) {
            size = mark;
            throw e;
        }
        rows++;
    }

    /** Appends one tuple encoded earlier by {@link #addRow} (in another buffer). */
    public void addEncodedRow(byte[] tuple) {
        writeBytes(tuple);
        rows++;
    }

    /** The tuples encoded so far, as one array. */
    public byte[] copyOfContent() {
        return Arrays.copyOf(data, size);
    }

    void ensure(int extra) {
        int needed = size + extra;
        if (needed < 0) {
            throw new IllegalStateException("COPY buffer exceeds 2 GB; lower sink.buffer-flush.max-bytes.");
        }
        if (needed > data.length) {
            int grown = data.length << 1;
            if (grown < 0) {
                grown = Integer.MAX_VALUE - 8;
            }
            data = Arrays.copyOf(data, Math.max(grown, needed));
        }
    }

    void writeByte(int v) {
        ensure(1);
        data[size++] = (byte) v;
    }

    void writeShort(int v) {
        ensure(2);
        data[size++] = (byte) (v >>> 8);
        data[size++] = (byte) v;
    }

    void writeInt(int v) {
        ensure(4);
        data[size++] = (byte) (v >>> 24);
        data[size++] = (byte) (v >>> 16);
        data[size++] = (byte) (v >>> 8);
        data[size++] = (byte) v;
    }

    void writeLong(long v) {
        writeInt((int) (v >>> 32));
        writeInt((int) v);
    }

    void writeBytes(byte[] bytes) {
        ensure(bytes.length);
        System.arraycopy(bytes, 0, data, size, bytes.length);
        size += bytes.length;
    }

    /** Writes a length-prefixed field. */
    void writeField(byte[] bytes) {
        writeInt(bytes.length);
        writeBytes(bytes);
    }
}
