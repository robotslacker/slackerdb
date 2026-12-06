package org.slackerdb.installer.framework.engine;

/**
 * 动作的展示信息（Web 首页按 {@code group} 分组列出）。
 *
 * @param displayName        名称，如“全新安装”
 * @param group              分组，如“部署”“数据库管理”
 * @param description        一句话说明
 * @param requiresDeployment 是否基于一个已有部署（加节点、管理数据库等）：
 *                           Web 向导会自动加上“部署信息”页，要求先加载当前部署的响应文件
 */
public record ActionInfo(String displayName, String group, String description, boolean requiresDeployment) {

    public ActionInfo(String displayName, String group, String description) {
        this(displayName, group, description, false);
    }

    public ActionInfo requiringDeployment() {
        return new ActionInfo(displayName, group, description, true);
    }
}
