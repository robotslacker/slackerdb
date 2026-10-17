package org.slackerdb.dbcli.engine;

import org.slackerdb.dbcli.sql.RenderOptions;
import org.slackerdb.dbcli.sql.ResultRenderers;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 脚本输出的**唯一**出口：脚本执行期间所有字节都从这里出去，别处不再碰 {@code System.out}/{@code System.err}。
 *
 * <h2>流分离纪律</h2>
 * <ul>
 *   <li>{@link #printData(String)} → <b>stdout</b>（数据行：查询结果、{@code _ECHO} 的文本、表头边框…），
 *       同时写 spool；stdout 是要被 {@code _COMPARE} 与 golden 夹具**逐字节比对**的产物，
 *       所以状态行、错误、日志都不得混进来；</li>
 *   <li>{@link #printStatus(String)} → <b>stdout</b>（状态行也是输出契约的一部分，例如
 *       {@code Assert successful.}/{@code Compare failed.}/{@code 2 rows selected.}），同时写 spool；</li>
 *   <li>{@link #printError(String)} → <b>stderr</b>，<b>不写 spool</b>。理由：spool 文件是"数据通道"
 *       （常被直接拿去 {@code _COMPARE}），错误是控制流信号（决定 {@code _WHENEVER ERROR} 与退出码），
 *       把它写进数据文件会让"数据里有没有错误文本"变成比对结果的一部分，反而不可解释；
 *       错误另有 stderr 与 logback 日志两条可见路径。</li>
 *   <li>{@link #printTable} 用 {@link SqlTableRenderer} 渲染后按数据行输出（表格是数据）。</li>
 * </ul>
 *
 * <h2>spool（{@code _SPOOL}）</h2>
 * <p>tee 语义：数据与状态行**同时**写 stdout 与 spool 文件；spool 行尾固定 {@code "\n"}
 * （不随平台变化，便于比对）；文件按 UTF-8 写出、打开时截断。</p>
 *
 * <h2>输出 tee（{@code --logfile} 与 {@code --reference}）</h2>
 * <p>与 spool 同一条 tee 路径、但由**命令行选项**在整次运行期间打开（见 {@link #startTee} /
 * {@link #addTee}）：{@code --logfile} 因此拿到"与 stdout 相同的内容"（这就是它的定义），
 * {@code --reference} 则把这份字节留给 {@code report.ReferenceReport} 做 golden 比对。
 * 它**只镜像 stdout 的数据/状态行**（错误走 stderr，本来就不在 stdout 里），
 * 并且**不改动 stdout 的任何字节** —— 不给这两个选项时的输出逐字节不变。</p>
 */
public final class ScriptOutput implements AutoCloseable {

    private final PrintWriter out;
    private final PrintWriter err;

    /** {@code --silent}：只留数据，状态行不打印（错误照旧走 stderr）。 */
    private final boolean silent;

    /** 全部输出操作的串行化锁：主线程与控制台/子脚本的所有写入都从这里过。 */
    private final Object writeLock = new Object();

    private Path spoolFile;
    private Writer spoolWriter;

    /** spool 之外额外的 tee 目标（{@code --reference}；通常是 0 或 1 个）。 */
    private final List<Writer> teeWriters = new ArrayList<>();
    private Path teeFile;

    /** 结果集的输出格式（{@code --format} 家族）；默认就是今天的表格。 */
    private RenderOptions renderOptions = RenderOptions.defaults();

    /** {@code --timing}：每条语句执行后在 stderr 打印一行耗时（stdout/log 保持干净）。 */
    private boolean timing;

    /**
     * 机器可读模式（{@code --format csv}）：**不打印状态行**。
     *
     * <p>为什么不是复用 {@code --silent}：两者的意图不同——{@code --silent} 是"人不想看状态"，
     * 数据里可能仍有期望的状态；机器可读模式是"stdout 必须是可解析的数据"，因此状态行一律让路。
     * 错误仍然走 stderr、退出码不变，所以失败不会被吞掉。</p>
     */
    private boolean machineReadable;

    public ScriptOutput(PrintWriter out, PrintWriter err) {
        this(out, err, false);
    }

    public ScriptOutput(PrintWriter out, PrintWriter err, boolean silent) {
        this.out = out;
        this.err = err;
        this.silent = silent;
    }

    /** 设置结果集的输出格式（{@code --format}/{@code --no-header}/{@code --null}/{@code --max-col-width}）。 */
    public void setRenderOptions(RenderOptions renderOptions) {
        this.renderOptions = renderOptions == null ? RenderOptions.defaults() : renderOptions;
    }

    /** 当前输出格式（供引擎判断是否需要在表格外补空行等）。 */
    public RenderOptions renderOptions() {
        return renderOptions;
    }

    /** {@code --timing}：语句耗时是否打到 stderr。 */
    public void setTiming(boolean timing) {
        this.timing = timing;
    }

    public boolean isTiming() {
        return timing;
    }

    /**
     * 机器可读模式：stdout 只放可解析的数据（{@code --format csv} 自动开启）。
     *
     * <p>状态行会被丢弃；错误与退出码不受影响（错误本来就在 stderr）。</p>
     */
    public void setMachineReadable(boolean machineReadable) {
        this.machineReadable = machineReadable;
    }

    public boolean isMachineReadable() {
        return machineReadable;
    }

    /**
     * 诊断行：只走 **stderr**，不进 spool/tee（它不是数据，不能让 golden 因耗时抖动而红）。
     *
     * <p>目前用于 {@code --timing}；与 {@link #printError} 的区别只是语义（这不是错误），
     * 两者都写同一个流。</p>
     */
    public void printDiagnostic(String line) {
        if (line == null) {
            return;
        }
        writeLine(err, line);
    }

    /** 是否处于 {@code --silent}（只输出数据）。 */
    public boolean isSilent() {
        return silent;
    }

    /** 数据行：stdout + spool。 */
    public void printData(String line) {
        if (line == null) {
            return;
        }
        synchronized (writeLock) {
            writeLine(out, line);
            writeSpool(line);
            writeTee(line);
        }
    }

    /**
     * 状态行：stdout + spool（{@code --silent} 与机器可读模式不打印）。
     *
     * <p>{@code --format csv} 会打开机器可读模式：状态行（{@code 2 rows selected.}、
     * {@code Assert successful.}、{@code Compare failed.}…）不再进 stdout，否则导出文件无法被
     * CSV 解析。失败仍会经 stderr 与退出码表达（见 {@code ScriptRunner.dispatch}/{@code reportError}）。</p>
     *
     * @param line 可为 null（表示"本命令无输出"，见 {@code CommandOutcome.Status}）
     */
    public void printStatus(String line) {
        if (line == null || silent || machineReadable) {
            return;
        }
        synchronized (writeLock) {
            writeLine(out, line);
            writeSpool(line);
            writeTee(line);
        }
    }

    /**
     * 结果集：用 {@link SqlTableRenderer} 渲染成数据行。
     *
     * @param columnTypes 列类型名，可为 null（全部按字符串左对齐；{@code _COMPARE}/{@code _SSH}
     *                    的表格就是这种）
     */
    public void printTable(List<String> headers, List<String> columnTypes, List<List<Object>> rows) {
        if (headers == null) {
            return;
        }
        for (String line : ResultRenderers.render(renderOptions, headers, columnTypes,
                rows == null ? List.of() : rows)) {
            printData(line);
        }
    }

    /** 错误行：只走 stderr（见类注释：不写 spool）。 */
    public void printError(String message) {
        if (message == null) {
            return;
        }
        writeLine(err, message);
    }

    /**
     * 写一行：行尾固定 {@code "\n"}。
     *
     * <p>为什么不用 {@code println}：平台的换行符（Windows 是 {@code \r\n}）会让"同一脚本在两个
     * 平台上跑出的 stdout"不一样，而 stdout 是要被逐字节比对的产物；固定 LF 之后 spool 文件与
     * stdout 也逐字节一致。</p>
     */
    private static void writeLine(PrintWriter writer, String line) {
        writer.print(line);
        writer.print('\n');
        writer.flush();
    }

    /**
     * 开始 spool（tee）。
     *
     * @throws IOException 文件打不开（引擎转成"可读错误 + 计错误数"）
     */
    public void startSpool(Path file) throws IOException {
        stopSpool();
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            throw new IOException("directory [" + parent + "] does not exist");
        }
        spoolWriter = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        spoolFile = file;
    }

    /** 停止 spool（幂等）。 */
    public void stopSpool() {
        if (spoolWriter == null) {
            spoolFile = null;
            return;
        }
        try {
            spoolWriter.flush();
            spoolWriter.close();
        } catch (IOException ignored) {
            // 关不掉也无法补救；文件内容已经落盘的部分仍然可用
        }
        spoolWriter = null;
        spoolFile = null;
    }

    public boolean isSpooling() {
        return spoolWriter != null;
    }

    /** 当前 spool 文件（未 spool 时为 null）。 */
    public Path spoolFile() {
        return spoolFile;
    }

    /**
     * 开始把 stdout 的数据/状态行 tee 到文件（{@code --logfile} / {@code --reference} 用；
     * 重复调用先停掉上一个）。
     *
     * <p>与 spool 的区别：spool 是**脚本**在运行中控制的，tee 是**命令行**在整次运行期间控制的；
     * 两者的写入口是同一条（见类注释）。行尾同样固定 {@code "\n"}、UTF-8、打开即截断。</p>
     *
     * @throws IOException 文件打不开（命令行层转成"可读错误 + 退出 1"）
     */
    public void startTee(Path file) throws IOException {
        synchronized (writeLock) {
            stopTee();
            openTee(file);
        }
    }

    /**
     * 再加一个 tee 目标（{@code --logfile} 与 {@code --reference} 同时给出时用）：
     * 两个文件都会拿到与 stdout 相同的字节。
     *
     * @throws IOException 文件打不开
     */
    public void addTee(Path file) throws IOException {
        synchronized (writeLock) {
            openTee(file);
        }
    }

    private void openTee(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            throw new IOException("directory [" + parent + "] does not exist");
        }
        Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        teeWriters.add(writer);
        teeFile = file;
    }

    /**
     * 停止 tee 并落盘（幂等）：调用返回之后文件内容就是"这次运行已产出的全部 stdout 字节"，
     * 可以安全地读回来做比对。
     */
    public void stopTee() {
        synchronized (writeLock) {
            for (Writer writer : teeWriters) {
                try {
                    writer.flush();
                    writer.close();
                } catch (IOException ignored) {
                    // 关不掉无法补救；已经落盘的部分仍然可用
                }
            }
            teeWriters.clear();
            teeFile = null;
        }
    }

    public boolean isTeeing() {
        synchronized (writeLock) {
            return !teeWriters.isEmpty();
        }
    }

    /** 当前 tee 文件（未 tee 时为 null）。 */
    public Path teeFile() {
        synchronized (writeLock) {
            return teeFile;
        }
    }

    /** 收尾：停 spool/tee 并刷新两个流（进程退出前必须调用，否则最后几行可能没落盘）。 */
    @Override
    public void close() {
        stopTee();
        stopSpool();
        out.flush();
        err.flush();
    }

    private void writeSpool(String line) {
        if (spoolWriter == null) {
            return;
        }
        try {
            spoolWriter.write(line);
            spoolWriter.write('\n');
            spoolWriter.flush();
        } catch (IOException spoolFailed) {
            // spool 失败不改变脚本结果：把它当错误打到 stderr，并停掉 spool（避免每行都报一次）
            printError("ERROR: cannot write spool file [" + spoolFile + "]: " + spoolFailed.getMessage());
            stopSpool();
        }
    }

    /**
     * 写 tee 目标（{@code --logfile} / {@code --reference}）。
     *
     * <p>写失败**不改变脚本结果**（与 spool 同一取舍）：把错误打到 stderr 并停掉全部 tee，
     * 让命令行层在收尾时报"拿不到实际输出"，而不是让脚本因为一个旁路文件失败。</p>
     */
    private void writeTee(String line) {
        if (teeWriters.isEmpty()) {
            return;
        }
        try {
            for (Writer writer : teeWriters) {
                writer.write(line);
                writer.write('\n');
                writer.flush();
            }
        } catch (IOException teeFailed) {
            printError("ERROR: cannot write the output file [" + teeFile + "]: "
                    + teeFailed.getMessage());
            stopTee();
        }
    }
}
