package org.slackerdb.dbsyncer.model;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 一个源事务的变更：超过 {@code spillBytes} 后溢出到临时文件，内存只留读写缓冲。
 *
 * <p>源事务要整体提交（检查点只能落在事务边界），所以一个几百万行的 UPDATE 必须整个收齐才能写目标；
 * 全放内存会撑爆 JVM。溢出后的列表只适合<b>顺序读</b>：{@link #get(int)} 往前读很便宜，往回读要从头重读文件。
 * 写入端按 {@code maxRows} 一块块顺序复制出来再处理（见 {@code DuckDbWriter.apply}），重试时从头再读一遍。</p>
 *
 * <p>用完要 {@link #close()}（或 {@link #clear()}）删除临时文件。</p>
 */
public final class SpillableEventList extends AbstractList<ChangeEvent> implements AutoCloseable {

    /** ObjectOutputStream 会记住写过的每个对象（用于回引用），定期 reset 才不会在内存里攒一份。 */
    private static final int RESET_EVERY = 1000;

    private final long spillBytes;
    private final List<ChangeEvent> memory = new ArrayList<>();
    private long memoryBytes;
    private int size;

    private Path file;
    private ObjectOutputStream out;
    private int written;

    private ObjectInputStream in;
    /** 已从文件读出的个数；{@code current} 是第 {@code cursor - 1} 个。 */
    private int cursor;
    private ChangeEvent current;

    public SpillableEventList(long spillBytes) {
        this.spillBytes = spillBytes;
    }

    @Override
    public boolean add(ChangeEvent event) {
        if (in != null) {
            throw new IllegalStateException("cannot add to a spilled list that is being read");
        }
        size++;
        if (file == null) {
            memory.add(event);
            memoryBytes += estimate(event);
            if (memoryBytes > spillBytes) {
                spill();
            }
        } else {
            write(event);
        }
        return true;
    }

    @Override
    public ChangeEvent get(int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException(index + " of " + size);
        }
        if (file == null) {
            return memory.get(index);
        }
        try {
            if (out != null) {
                out.close();
                out = null;
            }
            if (in == null || index < cursor - 1) {
                reopen();
            }
            while (cursor <= index) {
                current = (ChangeEvent) in.readObject();
                cursor++;
            }
            return current;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read spilled transaction " + file, e);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int size() {
        return size;
    }

    public boolean spilled() {
        return file != null;
    }

    /** 清空并删除临时文件。 */
    @Override
    public void clear() {
        memory.clear();
        memoryBytes = 0;
        size = 0;
        written = 0;
        cursor = 0;
        current = null;
        closeQuietly();
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                file.toFile().deleteOnExit();
            }
            file = null;
        }
    }

    @Override
    public void close() {
        clear();
    }

    private void spill() {
        try {
            file = Files.createTempFile("dbsyncer-tx-", ".bin");
            file.toFile().deleteOnExit();
            out = new ObjectOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 1 << 16));
            for (ChangeEvent event : memory) {
                write(event);
            }
            memory.clear();
            memoryBytes = 0;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot spill a large transaction to a temporary file", e);
        }
    }

    private void write(ChangeEvent event) {
        try {
            out.writeObject(event);
            if (++written % RESET_EVERY == 0) {
                out.reset();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot spill a large transaction to " + file, e);
        }
    }

    private void reopen() throws IOException {
        if (in != null) {
            in.close();
        }
        in = new ObjectInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16));
        cursor = 0;
        current = null;
    }

    private void closeQuietly() {
        try {
            if (out != null) {
                out.close();
            }
        } catch (IOException ignored) {
        }
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
        }
        out = null;
        in = null;
    }

    /** 粗略的内存占用估计（与 BatchBuffer 相同的口径）。 */
    public static long estimate(ChangeEvent event) {
        return 64 + estimate(event.before()) + estimate(event.after());
    }

    private static long estimate(Map<String, Object> row) {
        long total = 0;
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            total += 32L + entry.getKey().length() * 2L;
            Object value = entry.getValue();
            if (value instanceof byte[] bytes) {
                total += bytes.length;
            } else if (value != null) {
                total += String.valueOf(value).length() * 2L;
            }
        }
        return total;
    }
}
