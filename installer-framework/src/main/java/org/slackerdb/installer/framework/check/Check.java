package org.slackerdb.installer.framework.check;

/**
 * 一项环境检查（F-CHK-01）。在每个节点上执行一次。
 *
 * <p>级别的选择：继续执行一定失败或会损坏数据用 ERROR；能装但有隐患用 WARN（可在响应文件中豁免）；只是告知用 INFO。
 * PRE 阶段不允许修改目标机；需要已安装程序才能做的检查放在 POST 阶段。</p>
 */
public interface Check {

    /** 检查 id，如 {@code disk.space}；响应文件 {@code checks.override} 用它豁免。同一 id 可以出现多次（不同参数）。 */
    String id();

    /** 一句话说明，显示在检查结果中。 */
    default String description() {
        return id();
    }

    default Phase phase() {
        return Phase.PRE;
    }

    Severity severity();

    /** 是否适用于当前节点/动作；不适用的检查不执行也不显示。 */
    default boolean appliesTo(CheckContext ctx) {
        return true;
    }

    CheckResult run(CheckContext ctx);
}
