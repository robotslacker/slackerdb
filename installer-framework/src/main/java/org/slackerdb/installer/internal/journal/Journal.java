package org.slackerdb.installer.internal.journal;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * 一个节点一次运行的 Journal（F-JNL-01..04）：只记录本次<b>新建</b>的对象，失败时逆序撤销。
 *
 * <p><b>数据红线</b>（框架写死，应用层无法关闭）：登记为数据的路径，以及包含数据路径的目录，
 * 永远不会被删除；删除目录前必须确认它是本次 Journal 记录的新建目录。</p>
 */
public final class Journal {

    /** 撤销服务注册的回调（由引擎提供：调用对应的 ServiceManager）。 */
    @FunctionalInterface
    public interface ServiceUndo {
        void unregister(String serviceName, String managerId);
    }

    private final List<JournalEntry> entries = new ArrayList<>();
    private final List<String> protectedPaths = new ArrayList<>();
    private final List<String> knownServices = new ArrayList<>();
    private final java.util.Map<JournalEntry, Runnable> undos = new java.util.IdentityHashMap<>();

    public synchronized void createdDir(String path) {
        entries.add(new JournalEntry(JournalEntry.Kind.CREATED_DIR, TargetPaths.normalize(path), null, Instant.now()));
    }

    public synchronized void createdFile(String path) {
        entries.add(new JournalEntry(JournalEntry.Kind.CREATED_FILE, TargetPaths.normalize(path), null, Instant.now()));
    }

    public synchronized void registeredService(String name, String managerId) {
        entries.add(new JournalEntry(JournalEntry.Kind.REGISTERED_SERVICE, name, managerId, Instant.now()));
    }

    /**
     * 记下“本安装目录对应一个服务”（无论本次是否真正注册成功：没有权限时注册命令在 root 脚本里，之后才会执行）。
     * 只用于生成 {@code .install/services} 供卸载使用，失败回滚时不会据此注销。
     */
    public synchronized void knownService(String name, String managerId) {
        String ref = name + " " + managerId;
        if (!knownServices.contains(ref)) {
            knownServices.add(ref);
        }
    }

    public synchronized List<String> knownServices() {
        return List.copyOf(knownServices);
    }

    /** 登记一项自定义撤销：失败回滚时按逆序调用。 */
    public synchronized void customUndo(String description, Runnable undo) {
        JournalEntry e = new JournalEntry(JournalEntry.Kind.CUSTOM_UNDO, description, null, Instant.now());
        entries.add(e);
        undos.put(e, undo);
    }

    /** 登记数据路径（受保护）。 */
    public synchronized void protect(String path) {
        String p = TargetPaths.normalize(path);
        if (!protectedPaths.contains(p)) {
            protectedPaths.add(p);
            entries.add(new JournalEntry(JournalEntry.Kind.PROTECTED, p, null, Instant.now()));
        }
    }

    /** 额外的受保护路径（例如节点上已有安装登记过的数据目录）。 */
    public synchronized void protectAll(Collection<String> paths) {
        paths.forEach(this::protect);
    }

    public synchronized List<String> protectedPaths() {
        return List.copyOf(protectedPaths);
    }

    /** 删除 {@code path} 是否会触及受保护路径（路径本身受保护，或包含受保护路径）。 */
    public synchronized boolean touchesProtected(String path) {
        for (String p : protectedPaths) {
            if (TargetPaths.isSameOrUnder(path, p) || TargetPaths.isSameOrUnder(p, path)) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean isCreatedDir(String path) {
        String n = TargetPaths.normalize(path);
        return entries.stream().anyMatch(e -> e.kind() == JournalEntry.Kind.CREATED_DIR && e.target().equals(n));
    }

    public synchronized List<JournalEntry> entries() {
        return List.copyOf(entries);
    }

    public synchronized boolean isEmpty() {
        return entries.isEmpty();
    }

    public synchronized String render() {
        StringBuilder sb = new StringBuilder();
        for (JournalEntry e : entries) {
            sb.append(e.render()).append('\n');
        }
        return sb.toString();
    }

    /**
     * 逆序撤销本次新建的对象。单项失败不会中断其余撤销，失败信息写入 {@code log}。
     *
     * @return 未能撤销的项数
     */
    public int rollback(Target target, ServiceUndo services, Consumer<String> log) {
        List<JournalEntry> list;
        synchronized (this) {
            list = new ArrayList<>(entries);
        }
        int failures = 0;
        for (int i = list.size() - 1; i >= 0; i--) {
            JournalEntry e = list.get(i);
            try {
                switch (e.kind()) {
                    case REGISTERED_SERVICE -> {
                        services.unregister(e.target(), e.detail());
                        log.accept(I18n.t("journal.serviceRemoved", e.target()));
                    }
                    case CREATED_FILE -> {
                        if (touchesProtected(e.target())) {
                            log.accept(I18n.t("journal.skipProtected", e.target()));
                        } else if (target.exists(e.target())) {
                            target.delete(e.target());
                            log.accept(I18n.t("journal.fileDeleted", e.target()));
                        }
                    }
                    case CREATED_DIR -> {
                        if (touchesProtected(e.target())) {
                            if (target.isDirectory(e.target())) {
                                deleteKeepingProtected(target, e.target(), log);
                            }
                            log.accept(I18n.t("journal.dirHasData", e.target()));
                        } else if (target.exists(e.target())) {
                            target.deleteRecursive(e.target());
                            log.accept(I18n.t("journal.dirDeleted", e.target()));
                        }
                    }
                    case CUSTOM_UNDO -> {
                        Runnable r;
                        synchronized (this) {
                            r = undos.get(e);
                        }
                        if (r != null) {
                            r.run();
                            log.accept(I18n.t("journal.undone", e.target()));
                        }
                    }
                    case PROTECTED -> {
                        // 只登记，不做任何操作
                    }
                }
            } catch (RuntimeException ex) {
                failures++;
                log.accept(I18n.t("journal.undoFailed", e.kind(), e.target(), ex.getMessage()));
            }
        }
        return failures;
    }

    /**
     * 删除目录内容，但保留受保护路径及其上级目录。用于“目录里混有数据目录”的情况。
     * 受保护路径本身及其下的内容一律不动。
     */
    public void deleteKeepingProtected(Target target, String dir, Consumer<String> log) {
        String d = TargetPaths.normalize(dir);
        if (isProtectedItself(d)) {
            return;
        }
        if (!touchesProtected(d)) {
            target.deleteRecursive(d);
            return;
        }
        for (String child : target.list(d)) {
            String c = TargetPaths.join(d, child);
            if (isProtectedItself(c)) {
                log.accept(I18n.t("journal.keepData", c));
            } else if (touchesProtected(c)) {
                if (target.isDirectory(c)) {
                    deleteKeepingProtected(target, c, log);
                }
            } else {
                target.deleteRecursive(c);
            }
        }
    }

    /** 路径本身受保护，或位于受保护路径之下。 */
    private synchronized boolean isProtectedItself(String path) {
        for (String p : protectedPaths) {
            if (TargetPaths.isSameOrUnder(path, p)) {
                return true;
            }
        }
        return false;
    }
}
