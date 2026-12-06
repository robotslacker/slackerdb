package org.slackerdb.installer.framework.journal;

/** 写文件时目标已存在的处理方式。 */
public enum WritePolicy {
    /** 已存在就跳过（保证可重复执行时不覆盖用户改过的配置）。 */
    CREATE_ONLY,
    /** 覆盖。 */
    OVERWRITE,
    /** 已存在就报错。 */
    FAIL_IF_EXISTS
}
