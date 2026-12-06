package org.slackerdb.installer.framework.response;

import org.slackerdb.installer.framework.engine.Action;

import java.util.List;

/**
 * 加载响应文件的结果（F-RSP-09）。
 *
 * @param action      动作；action 字段缺失或未知时为 null
 * @param spec        绑定后的模型；格式严重错误（YAML 语法、版本、动作）时为 null
 * @param problems    全部问题（按类别区分）
 * @param filledCount 文件中出现的非空值个数（Web 显示“已带入 N 项”）
 */
public record LoadResult(Action<?> action, ActionSpec spec, ValidationErrors problems, int filledCount) {

    public List<FieldError> format() {
        return problems.of(FieldError.Kind.FORMAT);
    }

    public List<FieldError> missing() {
        return problems.of(FieldError.Kind.MISSING);
    }

    public List<FieldError> unknown() {
        return problems.of(FieldError.Kind.UNKNOWN);
    }

    public List<FieldError> business() {
        return problems.of(FieldError.Kind.BUSINESS);
    }

    public boolean isComplete() {
        return spec != null && missing().isEmpty();
    }

    /** 终端模式：必须没有任何问题。 */
    public boolean canRunHeadless() {
        return spec != null && problems.isEmpty();
    }

    /** Web：只要没有格式错误就能加载（缺项补填，未知字段忽略）。 */
    public boolean canLoadInWeb() {
        return spec != null && format().isEmpty();
    }
}
