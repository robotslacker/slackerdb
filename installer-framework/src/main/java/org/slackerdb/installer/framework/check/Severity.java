package org.slackerdb.installer.framework.check;

/** 检查级别。 */
public enum Severity {
    /** 继续执行一定会失败或会损坏数据：阻断。 */
    ERROR,
    /** 能装上，但性能或稳定性受影响：提示，可在响应文件中豁免。 */
    WARN,
    /** 仅告知。 */
    INFO
}
