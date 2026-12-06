package org.slackerdb.installer.framework.target;

/** 目标机上路径的用途；{@link #DATA} 受数据红线保护，任何情况下都不会被框架删除。 */
public enum PathKind {
    PROGRAM,
    CONFIG,
    DATA,
    LOG,
    TEMP
}
