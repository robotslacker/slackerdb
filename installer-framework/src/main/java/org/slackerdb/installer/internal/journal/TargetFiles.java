package org.slackerdb.installer.internal.journal;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.PathKind;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetException;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 步骤使用的文件操作（{@code StepContext.files()}）：新建的对象自动记入 Journal，删除时遵守数据红线。
 *
 * <p>PRE 阶段的检查拿到的是只读实例，任何写操作都会抛异常。</p>
 */
public final class TargetFiles {

    private final Target target;
    private final Journal journal;
    private final boolean readOnly;

    public TargetFiles(Target target, Journal journal, boolean readOnly) {
        this.target = target;
        this.journal = journal;
        this.readOnly = readOnly;
    }

    private void writable() {
        if (readOnly) {
            throw new IllegalStateException(I18n.t("files.readOnlyPhase"));
        }
    }

    public boolean exists(String path) {
        return target.exists(path);
    }

    public boolean isDirectory(String path) {
        return target.isDirectory(path);
    }

    public String read(String path) {
        return target.readText(path);
    }

    /**
     * 确保目录存在；新建的每一级目录都记入 Journal。{@link PathKind#DATA} 会登记为受保护路径（无论是否新建）。
     */
    public void mkdirs(String path, PathKind kind) {
        writable();
        String p = TargetPaths.normalize(path);
        if (kind == PathKind.DATA) {
            journal.protect(p);
        }
        if (target.isDirectory(p)) {
            return;
        }
        if (target.exists(p)) {
            throw new TargetException(I18n.t("files.notDirectory", target.name(), p));
        }
        Deque<String> missing = new ArrayDeque<>();
        String cur = p;
        while (cur != null && !target.exists(cur)) {
            missing.push(cur);
            cur = TargetPaths.parent(cur);
        }
        target.mkdirs(p);
        while (!missing.isEmpty()) {
            journal.createdDir(missing.pop());
        }
    }

    /** 登记数据路径（不创建）。 */
    public void protect(String path) {
        journal.protect(path);
    }

    /**
     * 写文本文件。
     *
     * @return 是否实际写入（CREATE_ONLY 且已存在时为 false）
     */
    public boolean write(String path, String content, WritePolicy policy) {
        writable();
        boolean exists = target.exists(path);
        if (exists) {
            switch (policy) {
                case CREATE_ONLY -> {
                    return false;
                }
                case FAIL_IF_EXISTS -> throw new TargetException(I18n.t("files.exists", target.name(), path));
                case OVERWRITE -> {
                    // 继续写入
                }
            }
        }
        String parent = TargetPaths.parent(path);
        if (parent != null) {
            mkdirs(parent, PathKind.PROGRAM);
        }
        if (exists) {
            // 覆盖已有文件时保留旧内容，失败回滚时恢复（R1：撤销本次修改的内容）。
            // 只备份文本：写入接口本身就是文本；二进制覆盖由 copy 负责，目前不回滚。
            String old;
            try {
                old = target.readText(path);
            } catch (RuntimeException e) {
                old = null;
            }
            if (old != null) {
                String previous = old;
                journal.customUndo(I18n.t("journal.restore", path), () -> target.writeText(path, previous));
            }
        }
        target.writeText(path, content);
        if (!exists) {
            journal.createdFile(path);
        }
        return true;
    }

    /** 复制目标机上的文件。 */
    public void copy(String from, String to, WritePolicy policy) {
        writable();
        boolean exists = target.exists(to);
        if (exists && policy == WritePolicy.CREATE_ONLY) {
            return;
        }
        if (exists && policy == WritePolicy.FAIL_IF_EXISTS) {
            throw new TargetException(I18n.t("files.exists", target.name(), to));
        }
        String parent = TargetPaths.parent(to);
        if (parent != null) {
            mkdirs(parent, PathKind.PROGRAM);
        }
        target.copy(from, to);
        if (!exists) {
            journal.createdFile(to);
        }
    }

    /** 删除文件；拒绝删除受保护路径。 */
    public void delete(String path) {
        writable();
        if (journal.touchesProtected(path)) {
            throw new TargetException(I18n.t("files.refuseDeleteData", path));
        }
        target.delete(path);
    }

    /** 移动（如把实例配置移到 .dropped/）；拒绝移动受保护路径。 */
    public void move(String from, String to) {
        writable();
        if (journal.touchesProtected(from)) {
            throw new TargetException(I18n.t("files.refuseMoveData", from));
        }
        target.move(from, to);
    }
}
