package org.slackerdb.dbmoraine.lease;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * 本地文件（或共享文件系统）上的租约。用于 {@code ducklake_meta=moraine:<本地路径>}。
 *
 * <p>条件写在旁边的 {@code <文件>.lock} 上加文件锁，锁内比较当前内容的摘要（即 ETag），再写临时文件、
 * 原子改名替换。读不加锁：改名是原子的，读到的总是某个完整版本。ETag 是内容的 SHA-256：
 * 每次写入的 {@code writeId} 都不同，内容相同的两个版本不会出现。</p>
 *
 * <p>文件锁只在同一台机器、或正确支持 {@code fcntl} 锁的共享文件系统上可靠。</p>
 */
public final class FileLeaseStore implements LeaseStore, AutoCloseable {

    /** 同一进程内对同一文件的写互斥：同一 JVM 里两个通道锁同一文件会抛 OverlappingFileLockException。 */
    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> IN_PROCESS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final Path file;
    private final Path lock;

    public FileLeaseStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath();
        this.lock = this.file.resolveSibling(this.file.getFileName() + ".lock");
    }

    @Override
    public Optional<VersionedLease> read() throws LeaseStoreException {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new LeaseStoreException("cannot read " + file, e);
        }
        LeaseRecord record;
        try {
            record = LeaseRecord.fromBytes(bytes);
        } catch (IllegalArgumentException e) {
            throw new LeaseStoreException("lease file " + file + " is malformed", e);
        }
        return Optional.of(new VersionedLease(record, etag(bytes)));
    }

    @Override
    public WriteOutcome create(LeaseRecord record) {
        return write(record, null);
    }

    @Override
    public WriteOutcome replace(LeaseRecord record, String expectedEtag) {
        return write(record, Objects.requireNonNull(expectedEtag, "expectedEtag"));
    }

    /** {@code expectedEtag} 为 null 时要求文件不存在。 */
    private WriteOutcome write(LeaseRecord record, String expectedEtag) {
        synchronized (IN_PROCESS.computeIfAbsent(file, f -> new Object())) {
            return writeLocked(record, expectedEtag);
        }
    }

    private WriteOutcome writeLocked(LeaseRecord record, String expectedEtag) {
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                byte[] current;
                try {
                    current = Files.readAllBytes(file);
                } catch (NoSuchFileException e) {
                    current = null;
                }
                if (expectedEtag == null && current != null) {
                    return new WriteOutcome.Conflict("lease file exists");
                }
                if (expectedEtag != null && (current == null || !etag(current).equals(expectedEtag))) {
                    return new WriteOutcome.Conflict(current == null ? "lease file is missing" : "lease file changed");
                }
                byte[] bytes = record.toBytes();
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE, StandardOpenOption.SYNC);
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.deleteIfExists(tmp);
                    return new WriteOutcome.Conflict("the file system cannot replace " + file + " atomically");
                }
                return new WriteOutcome.Written(etag(bytes));
            }
        } catch (IOException | RuntimeException e) {
            return new WriteOutcome.Unknown(e);
        }
    }

    static String etag(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        // 没有需要释放的资源
    }
}
