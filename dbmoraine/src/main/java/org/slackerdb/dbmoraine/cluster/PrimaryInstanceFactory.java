package org.slackerdb.dbmoraine.cluster;

import java.util.List;
import java.util.function.BooleanSupplier;

/** 为一个任期新建实例（尚未启动）。由 dbserver 提供。 */
@FunctionalInterface
public interface PrimaryInstanceFactory {

    /**
     * @param preAttachSql 挂载 catalog 之前、以自动提交执行的语句（加载 moraine、创建 S3 secret）；含凭据，不得记日志
     * @param writeGate    每条会开始执行的前端报文之前调用；返回 false 时以 FATAL 57P03 断开连接
     */
    PrimaryInstance create(List<String> preAttachSql, BooleanSupplier writeGate);
}
