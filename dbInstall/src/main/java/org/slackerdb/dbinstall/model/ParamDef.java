package org.slackerdb.dbinstall.model;

import org.slackerdb.dbinstall.DbType;

import java.util.List;

/**
 * parameters.yaml 中的一项：dbserver.conf 的一个键及其校验规则。
 *
 * @param key        dbserver.conf 的键
 * @param mutability readonly / restart / online
 * @param type       string / int / bool / size / choice
 * @param choices    type=choice 时的取值
 * @param min        type=int 时的下限（可以为 null）
 * @param max        type=int 时的上限（可以为 null）
 * @param appliesTo  只对这些类型有效；为空表示全部
 * @param advanced   放在“高级参数”中，可以不填
 */
public record ParamDef(String key, String mutability, String type, List<String> choices, Integer min, Integer max,
                       List<String> appliesTo, boolean advanced) {

    public boolean isReadOnly() {
        return "readonly".equals(mutability);
    }

    public boolean needsRestart() {
        return "restart".equals(mutability);
    }

    public boolean appliesTo(DbType t) {
        return appliesTo == null || appliesTo.isEmpty() || appliesTo.contains(t.value());
    }
}
