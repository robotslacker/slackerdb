package org.slackerdb.installer.internal.response;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 一条校验问题。
 *
 * @param path    字段路径，如 {@code deployment.nodes[2]}；整体性问题为空串
 * @param message 中文说明
 * @param kind    类别
 */
public record FieldError(String path, String message, Kind kind) {

    public enum Kind {
        /** 格式错误（YAML 语法、类型、取值范围、版本不符）：终端和 Web 都拒绝。 */
        FORMAT,
        /** 缺少必填项：终端拒绝；Web 可加载后补填。 */
        MISSING,
        /** 未知字段（多半是拼写错误）：终端拒绝；Web 忽略并警告。 */
        UNKNOWN,
        /** 产品在 {@code Action.validate()} 中给出的业务规则错误。 */
        BUSINESS
    }

    @Override
    public String toString() {
        return path == null || path.isEmpty() ? message : I18n.t("common.kv", path, message);
    }
}
