package org.slackerdb.installer.framework.engine;

import org.slackerdb.installer.framework.response.ActionSpec;
import org.slackerdb.installer.framework.response.ValidationErrors;

/**
 * 一件完整的事（安装、加节点、创建数据库……）。一个响应文件对应一个动作。
 *
 * <p>动作只做两件事：{@link #validate} 业务校验，{@link #plan} 生成检查与步骤。
 * 连接、执行顺序、并行、回滚、日志都由引擎负责。</p>
 *
 * @param <S> 该动作的响应文件模型
 */
public interface Action<S extends ActionSpec> {

    /** 响应文件中 {@code action} 字段的取值，如 {@code install}。 */
    String name();

    ActionInfo info();

    Class<S> specType();

    /**
     * 跨字段业务规则。只在格式与完整性校验都通过后调用，可以假设必填字段都有值。
     */
    default void validate(S spec, ValidationErrors errors) {
    }

    /** 生成计划：要做的检查和步骤。在连接节点之前调用（预演与摘要页也用它），不要访问目标机。 */
    Plan plan(S spec, PlanContext ctx);

    /**
     * 执行完成后，如果部署拓扑变了（加减节点），返回更新后的模型；框架写出 {@code <原名>.new.yaml}。
     * 返回 null 表示不需要更新。
     */
    default S updatedSpec(S spec, RunReport report) {
        return null;
    }
}
