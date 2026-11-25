package org.slackerdb.dbcli.embed;

import org.slackerdb.dbcli.common.DbcliPaths;
import org.slackerdb.dbcli.compare.LineRules;
import org.slackerdb.dbcli.engine.ScriptContext;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.engine.ScriptRunner;
import org.slackerdb.dbcli.engine.ScriptStoppedException;
import org.slackerdb.dbcli.engine.StopSignal;
import org.slackerdb.dbcli.engine.VariableResolver;
import org.slackerdb.dbcli.job.JobDatabase;
import org.slackerdb.dbcli.sql.JdbcSqlExecutor;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * dbcli 脚本的**嵌入入口**：给"在别的进程里跑一段 dbcli 脚本"的宿主用（dbserver 的
 * {@code DBCLI} 调度任务就是这样一个宿主）。
 *
 * <p>它与 {@code dbcli --execute <file>} 走同一条执行路径：同一套语句切分、
 * {@code _SET}/{@code _WHENEVER}/{@code _START}/{@code _ASSERT} 语义与输出格式；
 * 区别只在"谁来提供输入输出、谁来要求停止"。因此这里是 dbcli 唯一承诺稳定的编程接口，
 * {@code engine}/{@code sql} 包里的类仍然是内部实现。</p>
 *
 * <h2>职责边界</h2>
 * <ul>
 *   <li>本类只负责"跑脚本"：连接（{@code logon}，等价 {@code --logon}）、变量、工作目录、
 *       输出、可选的数据输出文件（{@code --logfile} 的 tee）、准备脚本（{@code --profile}）、
 *       协作式停止；</li>
 *   <li><b>不包含</b>调度概念（重试、任务历史、超时判定）与 CLI 概念（daemon、pidfile、
 *       {@code --ref} 的 golden 比对收尾）——那些留在调用方；</li>
 *   <li>输出只写调用方给的 writer，不碰 {@code System.out}/{@code System.err}。</li>
 * </ul>
 *
 * <h2>退出码</h2>
 * <p>与 CLI 完全一致：只有脚本里的显式 {@code _EXIT n} / {@code _WHENEVER ERROR FAIL} / {@code EXIT n} 会改变退出码；
 * 脚本内部发生过的错误只计数（见 {@link Result#errorCount()}）。</p>
 *
 * <h2>停止</h2>
 * <p>停止是协作式的：{@code stopRequested} 变真后，引擎在下一条语句前停下（{@code _SLEEP}/{@code _HOST}
 * 会提前醒来），并通过 {@link Request#onCancelReady} 注册的回调取消正在执行的 SQL。
 * 被停掉时抛出 {@link StoppedException}（与"脚本失败"区分开）。</p>
 */
public final class DbcliRunner {

    private DbcliRunner() {
    }

    /**
     * 一次脚本运行的输入。
     *
     * <p>{@code script} 与 {@code scriptText} 二选一：文件用于 {@code --execute <file>}，
     * 文本用于 stdin / 内联脚本（{@code scriptName} 作为报错与断言里的显示名）。</p>
     */
    public record Request(
            Path script,
            String scriptText,
            String scriptName,
            Path workingDirectory,
            DbcliPaths paths,
            Map<String, String> sessionVariables,
            Map<String, String> localVariables,
            String logon,
            Map<String, String> variables,
            List<Path> profiles,
            Path logFile,
            PrintWriter out,
            PrintWriter err,
            BooleanSupplier stopRequested,
            Consumer<Runnable> onCancelReady,
            boolean abortOnLogonFailure,
            boolean cleanDirectories,
            String errorPolicy) {

        public static Builder builder() {
            return new Builder();
        }

        /** 链式构造器：字段多，且大部分是可选的。 */
        public static final class Builder {
            private Path script;
            private String scriptText;
            private String scriptName;
            private Path workingDirectory;
            private DbcliPaths paths;
            private Map<String, String> sessionVariables = Map.of();
            private Map<String, String> localVariables = Map.of();
            private String logon;
            private Map<String, String> variables = Map.of();
            private final List<Path> profiles = new ArrayList<>();
            private Path logFile;
            private PrintWriter out;
            private PrintWriter err;
            private BooleanSupplier stopRequested;
            private Consumer<Runnable> onCancelReady;
            private boolean abortOnLogonFailure;
            private boolean cleanDirectories;
            /** 主脚本错误策略（{@code fail|continue}；默认 continue）。 */
            private String errorPolicy = "continue";

            public Builder script(Path script) {
                this.script = script;
                return this;
            }

            public Builder scriptText(String scriptText, String scriptName) {
                this.scriptText = scriptText;
                this.scriptName = scriptName;
                return this;
            }

            public Builder workingDirectory(Path workingDirectory) {
                this.workingDirectory = workingDirectory;
                return this;
            }

            /** 本次运行的三目录；不传时用 workingDirectory 造一个兼容目录（测试/旧调用）。 */
            public Builder paths(DbcliPaths paths) {
                this.paths = paths;
                return this;
            }

            /** fork 子 job 时传入的 SESSION 快照（默认空）。 */
            public Builder sessionVariables(Map<String, String> sessionVariables) {
                this.sessionVariables = sessionVariables == null ? Map.of()
                        : new LinkedHashMap<>(sessionVariables);
                return this;
            }

            /** LOCAL 初始变量（进程作业的作业参数；默认空）。 */
            public Builder localVariables(Map<String, String> localVariables) {
                this.localVariables = localVariables == null ? Map.of()
                        : new LinkedHashMap<>(localVariables);
                return this;
            }

            public Builder logon(String logon) {
                this.logon = logon;
                return this;
            }

            public Builder variables(Map<String, String> variables) {
                this.variables = variables == null ? Map.of() : new LinkedHashMap<>(variables);
                return this;
            }

            public Builder profile(Path profile) {
                if (profile != null) {
                    this.profiles.add(profile);
                }
                return this;
            }

            public Builder logFile(Path logFile) {
                this.logFile = logFile;
                return this;
            }

            public Builder out(PrintWriter out) {
                this.out = out;
                return this;
            }

            public Builder err(PrintWriter err) {
                this.err = err;
                return this;
            }

            public Builder stopRequested(BooleanSupplier stopRequested) {
                this.stopRequested = stopRequested;
                return this;
            }

            public Builder onCancelReady(Consumer<Runnable> onCancelReady) {
                this.onCancelReady = onCancelReady;
                return this;
            }

            /**
             * {@code logon} 失败时是否立即结束（不继续跑脚本）。
             *
             * <p>CLI 的 {@code --logon} 语义是"失败只计数、退出码仍是 0"，因此默认 {@code false}；
             * 调度任务把它设为 {@code true}：连不上库的脚本跑下去只会产生一串 "Not connected."。</p>
             */
            public Builder abortOnLogonFailure(boolean abortOnLogonFailure) {
                this.abortOnLogonFailure = abortOnLogonFailure;
                return this;
            }

            /**
             * 嵌入运行是否按 root 规则清空 WORK/OUTPUT（默认 false：宿主目录可能含别的任务）。
             * CLI 自己已清空，不会打开它；调度器共享 runDir 时保持 false。
             */
            public Builder cleanDirectories(boolean cleanDirectories) {
                this.cleanDirectories = cleanDirectories;
                return this;
            }

            /**
             * 主脚本错误策略：{@code fail}（首个错误以 1 结束）或 {@code continue}（默认；只计数）。
             *
             * <p>与 CLI 的 {@code --onerror}、作业的 {@code onerror=} 同一口径。</p>
             */
            public Builder errorPolicy(String errorPolicy) {
                this.errorPolicy = errorPolicy;
                return this;
            }

            public Request build() {
                return new Request(script, scriptText, scriptName, workingDirectory, paths,
                        sessionVariables, localVariables, logon, variables,
                        List.copyOf(profiles), logFile, out, err, stopRequested, onCancelReady,
                        abortOnLogonFailure, cleanDirectories, errorPolicy);
            }
        }
    }

    /**
     * 运行结果。
     *
     * @param exitCode      dbcli 语义的退出码
     * @param errorCount    脚本内部累计的错误数（不改退出码；调用方可用它做告警）
     * @param compareRules  {@code _COMPARE} 的 mask/skip 规则（{@code --ref} 的收尾要用）
     * @param logonFailed   预连接（{@code logon}）是否失败；CLI 不据此改变退出码，
     *                      但嵌入方（调度任务）应把它当失败
     */
    public record Result(int exitCode, int errorCount, LineRules compareRules, boolean logonFailed) {
    }

    /** 用法/环境错误（脚本不存在、连接串非法、日志文件不可写等）。脚本业务失败只走退出码。 */
    public static class DbcliException extends Exception {
        private static final long serialVersionUID = 1L;

        public DbcliException(String message) {
            super(message);
        }

        public DbcliException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 脚本被 {@link Request#stopRequested} 停掉（不是失败，也不是脚本自己的退出码）。 */
    public static final class StoppedException extends DbcliException {
        private static final long serialVersionUID = 1L;

        public StoppedException(Throwable cause) {
            super("script stopped", cause);
        }
    }

    /**
     * 运行一次脚本。
     *
     * @return 退出码与统计
     * @throws DbcliException   用法/环境错误，或被 {@link Request#stopRequested} 停掉
     */
    public static Result run(Request request) throws DbcliException {
        validate(request);

        Path script = request.script();
        Path requestedDirectory = request.workingDirectory() != null
                ? request.workingDirectory()
                : (script != null && script.getParent() != null
                        ? script.getParent() : Path.of("").toAbsolutePath());
        DbcliPaths paths = request.paths() != null
                ? request.paths() : DbcliPaths.forDirectory(requestedDirectory);
        Path workingDirectory = paths.work();
        Path logFileTarget;
        try {
            logFileTarget = request.logFile() == null ? null
                    : paths.outputFile(request.logFile().toString());
        } catch (RuntimeException cannotPrepareOutput) {
            // OUTPUT 按需创建：建不出来/锁不上时给一行可读错误（DbcliException 的既有约定）
            throw new DbcliException(cannotPrepareOutput.getMessage(), cannotPrepareOutput);
        }
        String scriptName = request.scriptName() != null && !request.scriptName().isBlank()
                ? request.scriptName()
                : (script != null && script.getFileName() != null
                        ? script.getFileName().toString() : "<script>");
        BooleanSupplier stop = request.stopRequested() == null ? () -> false : request.stopRequested();
        StopSignal signal = stop::getAsBoolean;

        boolean prepare = request.cleanDirectories();
        if (prepare) {
            try {
                paths.prepareRun(true);
            } catch (DbcliPaths.DirectoryException cannotPrepare) {
                throw new DbcliException(cannotPrepare.getMessage(), cannotPrepare);
            }
        }
        if (request.paths() != null) {
            try {
                JobDatabase.ensure(paths);
            } catch (RuntimeException cannotInitialize) {
                if (prepare) {
                    paths.close();
                }
                throw new DbcliException(cannotInitialize.getMessage(), cannotInitialize);
            }
        }
        try {
        try (JdbcSqlExecutor sql = new JdbcSqlExecutor();
             ScriptOutput output = new ScriptOutput(request.out(), request.err())) {
            if (request.onCancelReady() != null) {
                request.onCancelReady().accept(sql::cancelCurrentStatement);
            }
            if (logFileTarget != null) {
                try {
                    output.startTee(logFileTarget);
                } catch (IOException teeFailed) {
                    throw new DbcliException("Cannot write the log file [" + logFileTarget + "]: "
                            + teeFailed.getMessage(), teeFailed);
                }
            }
            try (ScriptContext context = new ScriptContext(sql, output,
                    new VariableResolver(request.variables(), request.sessionVariables(),
                            request.localVariables(), paths.globalVariables()), paths)) {
                ScriptRunner runner = new ScriptRunner(context, signal);

                if ("fail".equalsIgnoreCase(request.errorPolicy())) {
                    context.setWhenever(new ScriptContext.Whenever("error", "fail", 1));
                }

                // 与 --logon 同一条路径：一行 _connect（多行在 validate 里已拒掉）
                if (request.logon() != null) {
                    int errorsBefore = context.errorCount();
                    int connectCode = runner.runText("_connect " + request.logon(), "<logon>", List.of());
                    boolean logonFailed = context.errorCount() > errorsBefore;
                    if (logonFailed && request.abortOnLogonFailure()) {
                        return new Result(connectCode, context.errorCount(),
                                context.dispatcher().compareRules(), true);
                    }
                    if (connectCode != 0) {
                        return new Result(connectCode, context.errorCount(),
                                context.dispatcher().compareRules(), logonFailed);
                    }
                }
                for (Path profile : request.profiles()) {
                    int errorsBefore = context.errorCount();
                    runner.runFile(profile, List.of());
                    if (context.exitRequested() || context.errorCount() > errorsBefore) {
                        return result(context, context.finalExitCode());
                    }
                }
                if (context.exitRequested()) {
                    return result(context, context.finalExitCode());
                }
                // 主脚本退出前要等所有作业自然结束（见 ScriptContext#waitForJobsOnExit）。
                // profile/--logon 在这之前执行，故意不打开：它们拉起的后台作业属于主脚本。
                context.setWaitForJobsOnExit(true);
                int code = script != null
                        ? runner.runFile(script, List.of())
                        : runner.runText(request.scriptText(), scriptName, List.of());
                return result(context, code);
            } finally {
                output.stopTee();
            }
        } catch (ScriptStoppedException stopped) {
            throw new StoppedException(stopped);
        }
        } finally {
            if (prepare) {
                paths.close();
            }
        }
    }

    private static Result result(ScriptContext context, int exitCode) {
        return new Result(exitCode, context.errorCount(), context.dispatcher().compareRules(), false);
    }

    private static void validate(Request request) throws DbcliException {
        if (request.out() == null || request.err() == null) {
            throw new DbcliException("out/err writers are required");
        }
        boolean hasScript = request.script() != null;
        boolean hasText = request.scriptText() != null;
        if (hasScript == hasText) {
            throw new DbcliException("exactly one of script / scriptText must be provided");
        }
        if (hasScript) {
            if (!Files.isRegularFile(request.script())) {
                throw new DbcliException("Script file [" + request.script() + "] does not exist.");
            }
        }
        if (request.logon() != null && (request.logon().contains("\n") || request.logon().contains("\r"))) {
            throw new DbcliException("Invalid --logon value: it must be a single line.");
        }
        for (Path profile : request.profiles()) {
            if (!Files.isRegularFile(profile)) {
                throw new DbcliException("Profile script [" + profile + "] does not exist.");
            }
        }
        if (request.errorPolicy() != null && !request.errorPolicy().isBlank()
                && !request.errorPolicy().equalsIgnoreCase("fail")
                && !request.errorPolicy().equalsIgnoreCase("continue")) {
            throw new DbcliException("Invalid --onerror [" + request.errorPolicy()
                    + "]: expected fail or continue.");
        }
    }
}
