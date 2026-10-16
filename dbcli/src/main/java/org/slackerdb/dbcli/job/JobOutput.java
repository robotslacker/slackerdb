package org.slackerdb.dbcli.job;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 一个作业的**输出目标**：作业自己的 stdout / stderr。
 *
 * <h2>为什么必须是文件而不是父进程的 stdout</h2>
 * <p>并发作业共享一个 JVM，如果都往父脚本的 stdout 写，行就会交错，父脚本的输出也不再是"父脚本的产出"。
 * 因此每个作业的 stdout/stderr 落到 {@code <日志目录>/<作业名>.out} 与 {@code .err}：
 * 数据与状态行走 {@code .out}，错误走 {@code .err}，与"进程内输出隔离"是同一条纪律。</p>
 *
 * <p>打开即截断（与 {@code ProcessBuilder.redirectOutput} 的语义一致）：重复启动同名作业不会看到上次的残留。</p>
 */
public final class JobOutput implements AutoCloseable {

    private final PrintWriter stdout;
    private final PrintWriter stderr;
    private final Path stdoutFile;
    private final Path stderrFile;

    private JobOutput(PrintWriter stdout, PrintWriter stderr, Path stdoutFile, Path stderrFile) {
        this.stdout = stdout;
        this.stderr = stderr;
        this.stdoutFile = stdoutFile;
        this.stderrFile = stderrFile;
    }

    /**
     * 打开作业的两个输出文件（UTF-8、截断）。
     *
     * @throws IOException 目录不存在或文件打不开（调用方转成"作业启动失败"）
     */
    public static JobOutput open(Path stdoutFile, Path stderrFile) throws IOException {
        PrintWriter out = new PrintWriter(Files.newBufferedWriter(stdoutFile, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE));
        try {
            PrintWriter err = new PrintWriter(Files.newBufferedWriter(stderrFile, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE));
            return new JobOutput(out, err, stdoutFile, stderrFile);
        } catch (IOException errorFileFailed) {
            // 第二个文件打不开时不能把第一个writer漏在外面
            out.close();
            throw errorFileFailed;
        }
    }

    /**
     * 丢弃型输出（**进程模式**用）：什么也不写。
     *
     * <p>为什么需要它：进程模式里 {@code <作业名>.out/.err} 由**子进程自己**重定向写入，
     * 父进程如果也打开这两个文件就会同时持有写句柄——Windows 上子进程的重定向会打不开（共享冲突）。
     * 于是父进程拿一个丢弃型目标：它只用来承接"作业线程抛异常"这类可读错误，而那些错误
     * 在进程模式下由执行体自己追加到 {@code .err}（见 {@code ProcessJobExecutor}）。</p>
     */
    public static JobOutput discard(Path stdoutFile, Path stderrFile) {
        return new JobOutput(new PrintWriter(Writer.nullWriter(), true),
                new PrintWriter(Writer.nullWriter(), true), stdoutFile, stderrFile);
    }

    /** 作业的数据/状态行目标（{@code <作业名>.out}）。 */
    public PrintWriter stdout() {
        return stdout;
    }

    /** 作业的错误目标（{@code <作业名>.err}）。 */
    public PrintWriter stderr() {
        return stderr;
    }

    public Path stdoutFile() {
        return stdoutFile;
    }

    public Path stderrFile() {
        return stderrFile;
    }

    /** 落盘并关闭（幂等；关不掉不抛：作业的收尾不该因为文件问题而改变结论）。 */
    @Override
    public void close() {
        closeQuietly(stdout);
        closeQuietly(stderr);
    }

    private static void closeQuietly(PrintWriter writer) {
        if (writer == null) {
            return;
        }
        try {
            writer.flush();
            writer.close();
        } catch (RuntimeException ignored) {
            // 见方法注释
        }
    }
}
