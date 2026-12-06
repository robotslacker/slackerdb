package org.slackerdb.installer.framework.engine;

/** 执行阶段（顺序固定，F-ENG-03）。 */
public enum RunPhase {
    VALIDATE("校验响应文件"),
    PLAN("生成计划"),
    CONNECT("连接节点"),
    PRECHECK("安装前检查"),
    EXECUTE("执行"),
    POSTCHECK("安装后检查"),
    FINISH("完成");

    private final String label;

    RunPhase(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
