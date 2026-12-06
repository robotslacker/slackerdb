package org.slackerdb.installer.framework.response;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/** 一组校验问题，按字段路径记录，一次列出全部。 */
public final class ValidationErrors {

    private final List<FieldError> errors = new ArrayList<>();

    /** 业务规则错误（产品在 {@code Action.validate()} 中调用）。 */
    public ValidationErrors add(String path, String message) {
        return add(path, message, FieldError.Kind.BUSINESS);
    }

    public ValidationErrors add(String path, String message, FieldError.Kind kind) {
        errors.add(new FieldError(path == null ? "" : path, message, kind));
        return this;
    }

    public ValidationErrors addAll(ValidationErrors other) {
        errors.addAll(other.errors);
        return this;
    }

    public ValidationErrors addAll(Collection<FieldError> other) {
        errors.addAll(other);
        return this;
    }

    public boolean isEmpty() {
        return errors.isEmpty();
    }

    public int size() {
        return errors.size();
    }

    public List<FieldError> all() {
        return List.copyOf(errors);
    }

    public List<FieldError> of(FieldError.Kind kind) {
        return errors.stream().filter(e -> e.kind() == kind).toList();
    }

    public boolean has(FieldError.Kind kind) {
        return errors.stream().anyMatch(e -> e.kind() == kind);
    }

    public List<FieldError> matching(Predicate<FieldError> filter) {
        return errors.stream().filter(filter).toList();
    }

    /** 路径等于 {@code prefix} 或位于其下的问题（Web 页面据此把错误显示到自己的字段上）。 */
    public List<FieldError> under(String prefix) {
        return errors.stream().filter(e -> pathUnder(e.path(), prefix)).toList();
    }

    public static boolean pathUnder(String path, String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return true;
        }
        return path.equals(prefix) || path.startsWith(prefix + ".") || path.startsWith(prefix + "[");
    }

    /** 每行一条，用于终端输出。 */
    public String render(String indent) {
        StringBuilder sb = new StringBuilder();
        for (FieldError e : errors) {
            sb.append(indent).append(e).append('\n');
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return render("");
    }
}
