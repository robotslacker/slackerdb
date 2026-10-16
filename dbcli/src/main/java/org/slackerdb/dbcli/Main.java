package org.slackerdb.dbcli;

import picocli.CommandLine;

/**
 * dbcli 进程入口。
 *
 * <p>只做三件事：构造命令树、执行、把退出码交给操作系统。所有业务逻辑都在 {@link Cli} 及其子命令里，
 * 这样 Main 不需要随功能演进反复改动（测试也只需针对 Cli，不必启动进程）。</p>
 *
 * <p>退出码语义（见 docs/dbcli-design.md §3.7）：正常 0、脚本 {@code _EXIT n} 返回 n、
 * {@code _WHENEVER ERROR EXIT n} 返回 n、有错误则 1、<b>未捕获异常 255</b>
 * （picocli 的解析错误由框架映射为非 0）。255 由下面的异常处理器落地：引擎自己会把
 * 可预期的失败收敛成"错误 + 退出码"，真正冒到这里的只有实现缺陷，因此给它一个与其它退出码
 * 都不冲突的值，便于一眼区分。</p>
 */
public final class Main {

    /** 未捕获异常的进程退出码（§3.7）。 */
    private static final int EXIT_UNCAUGHT_EXCEPTION = 255;

    private Main() {
    }

    public static void main(String[] args) {
        CommandLine commandLine = new CommandLine(new Cli());
        commandLine.setCaseInsensitiveEnumValuesAllowed(true);
        commandLine.setExecutionExceptionHandler((failure, cmd, parseResult) -> {
            cmd.getErr().println("ERROR: uncaught exception: " + failure);
            failure.printStackTrace(cmd.getErr());
            cmd.getErr().flush();
            return EXIT_UNCAUGHT_EXCEPTION;
        });
        System.exit(commandLine.execute(args));
    }
}
