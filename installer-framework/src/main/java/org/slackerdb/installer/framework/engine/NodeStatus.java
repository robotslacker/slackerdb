package org.slackerdb.installer.framework.engine;

/** 节点状态。 */
public enum NodeStatus {
    PENDING("等待"),
    CONNECT_FAILED("连接失败"),
    CHECKED("检查通过"),
    CHECK_FAILED("检查未通过"),
    RUNNING("执行中"),
    SUCCEEDED("完成"),
    FAILED("失败（已回滚）"),
    ABORTED("已中止（已回滚）"),
    POSTCHECK_FAILED("安装后检查未通过（已回滚）"),
    SKIPPED("未执行");

    private final String label;

    NodeStatus(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public boolean isFinal() {
        return this != PENDING && this != RUNNING && this != CHECKED;
    }
}
