package org.slackerdb.installer.internal.step;

import org.slackerdb.installer.internal.engine.PlanContext;

/**
 * 一个原子操作。
 *
 * <p>规则：</p>
 * <ol>
 *   <li>幂等：重复执行结果一致。</li>
 *   <li>只通过 {@link StepContext} 操作目标机（{@code files()}、{@code target()}、{@code privileged(...)}），
 *       不直接用 {@code java.nio.file.Files}。</li>
 *   <li>新建的东西交给 {@code ctx.files()}，框架自动记账、失败时清理。</li>
 *   <li>需要 root 的命令用 {@code ctx.privileged(...)}：没有权限时框架写入 root 脚本，不算失败。</li>
 *   <li>失败抛 {@link StepException}，消息写清“哪里错、怎么修”。</li>
 * </ol>
 */
public abstract class Step {

    /** 步骤 id，如 {@code demo.conf}；测试中的故障注入用它定位。 */
    public abstract String id();

    /** 一句人能看懂的话，出现在计划预览和日志中。不要访问目标机。 */
    public abstract String describe(PlanContext ctx);

    public abstract void execute(StepContext ctx);

    /** 全部节点都完成前面的步骤后才开始；有节点失败时其余节点也不再继续。 */
    public boolean waitsForAllNodes() {
        return false;
    }

    @Override
    public String toString() {
        return id();
    }
}
