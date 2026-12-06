package org.slackerdb.installer.framework.service;

import org.slackerdb.installer.framework.engine.NodeContext;
import org.slackerdb.installer.framework.step.StepContext;
import org.slackerdb.installer.framework.target.Platform;

/**
 * 服务托管方式（F-SVC-01）。内置 systemd 与 WinSW；新增托管方式实现本接口并 {@code registry.serviceManager(...)}。
 *
 * <p>实现中所有需要 root/管理员的命令都必须走 {@code ctx.privileged(...)}：有权限时立即执行，
 * 没有权限时框架写入 root 脚本，最后统一列给用户。立即执行成功的注册要记入 Journal
 * （{@code ctx.journal().registeredService(name, id())}），失败时框架据此注销。</p>
 */
public interface ServiceManager {

    /** 标识，如 {@code systemd}、{@code winsw}；记录在 Journal 中。 */
    String id();

    boolean supports(Platform platform);

    /** 注册服务：存在则更新，不存在则创建。 */
    void install(StepContext ctx, ServiceSpec spec);

    void uninstall(StepContext ctx, String name);

    /** 启动；已在运行时重启，使新配置生效。 */
    void start(StepContext ctx, String name);

    void stop(StepContext ctx, String name);

    ServiceStatus status(NodeContext ctx, String name);

    /** 最近的服务日志（健康检查失败时附在报告里）；取不到时返回空串。 */
    default String recentLog(NodeContext ctx, String name, int lines) {
        return "";
    }
}
