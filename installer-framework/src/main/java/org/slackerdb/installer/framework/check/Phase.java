package org.slackerdb.installer.framework.check;

/** 检查阶段。 */
public enum Phase {
    /** 执行前：全部节点通过才开始改动；不允许修改目标机。 */
    PRE,
    /** 步骤执行完成后：需要用到已安装程序的检查；失败视为该节点失败并回滚。 */
    POST
}
