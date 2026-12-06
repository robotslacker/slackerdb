package org.slackerdb.installer.framework.service;

/** 服务状态。 */
public enum ServiceStatus {
    RUNNING("运行中"),
    STOPPED("已停止"),
    FAILED("异常"),
    NOT_INSTALLED("未注册"),
    UNKNOWN("未知");

    private final String label;

    ServiceStatus(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
