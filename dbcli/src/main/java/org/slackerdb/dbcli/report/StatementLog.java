package org.slackerdb.dbcli.report;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 语句级执行日志（{@code --logfile}）：每次运行把"引擎执行过的每一条语句"按 TSV 落一行，
 * 用于排查与回归对照。
 *
 * <h2>为什么与 stdout 分离</h2>
 * <p>stdout 是要被 {@code _COMPARE} 与 golden 夹具**逐字节比对**的数据通道
 * （docs/dbcli-design.md §3.7）；把序号、状态、耗时混进去就没法比了。因此日志只写文件，
 * stdout 仍只放数据。日志文件按 UTF-8 写出、每次运行**截断重建**（它是"本次运行"的记录）。</p>
 *
 * <h2>列定义（v1，固定列 + TSV + LF 行尾）</h2>
 * <pre>
 *   #dbcli-log-v1<TAB>seq<TAB>type<TAB>text<TAB>status<TAB>errorCode<TAB>elapsedMs
 *   1            SELECT  select 1  OK     0  3
 * </pre>
 * <table border="1">
 *   <caption>列含义</caption>
 *   <tr><th>列</th><th>含义</th></tr>
 *   <tr><td>{@code seq}</td><td>1 基序号，按"语句被交给引擎"的顺序递增（{@code _START} 的子脚本继续编号）</td></tr>
 *   <tr><td>{@code type}</td><td>语句类型：IR 的 {@code name}（如 {@code SELECT}/{@code ASSERT}/{@code SPOOL}）；
 *       连 IR 都没生成时取原文第一个词的大写形式</td></tr>
 *   <tr><td>{@code text}</td><td>实际交给分析器/执行层的命令文本（变量已替换）；单行化转义见下</td></tr>
 *   <tr><td>{@code status}</td><td>{@code OK} / {@code ERROR}</td></tr>
 *   <tr><td>{@code errorCode}</td><td>0 成功；1 失败；-1 分析器内部异常（只在分析阶段出现）</td></tr>
 *   <tr><td>{@code elapsedMs}</td><td><b>最后列，且是唯一天然变化的列</b>：该语句的执行耗时（毫秒）；
 *       {@code --no-logfile-timing} 时写 {@code -}（这样两次运行的日志可以逐字节比对）</td></tr>
 * </table>
 *
 * <h2>单行化转义</h2>
 * <p>一条语句占一行，因此 {@code text} 里的 {@code \} → {@code \\}、{@code TAB} → {@code \t}、
 * {@code CR} → {@code \r}、{@code LF} → {@code \n}（先转义再截断，转义后超过
 * {@value #MAX_TEXT_CHARS} 个字符时截断并补 {@code ...}）。</p>
 *
 * <h2>"交互式 = 批处理"</h2>
 * <p>日志由 {@code ScriptRunner} 在**唯一的执行路径**上记录，控制台与批处理共用同一条路径，
 * 因此同一脚本两种跑法的日志内容逐字节相同（把 {@code elapsedMs} 关掉即可直接比对）。</p>
 */
public final class StatementLog implements AutoCloseable {

    /** 日志文件的第一行：格式标识 + 列名（固定常量，便于逐字节比对与自描述）。 */
    public static final String HEADER =
            "#dbcli-log-v1\tseq\ttype\ttext\tstatus\terrorCode\telapsedMs";

    /** {@code status} 列的取值。 */
    public static final String OK = "OK";
    public static final String ERROR = "ERROR";

    /** 耗时不可用（{@code --no-logfile-timing}，或该条记录不进执行阶段）时的占位。 */
    public static final String NO_TIMING = "-";

    /** {@code text} 列的截断长度（转义之后的字符数）。 */
    public static final int MAX_TEXT_CHARS = 200;

    private final Writer writer;
    private final boolean timing;
    private int sequence;

    private StatementLog(Writer writer, boolean timing) {
        this.writer = writer;
        this.timing = timing;
    }

    /** 不记录任何东西的日志（没有 {@code --logfile} 时的默认值）。 */
    public static StatementLog disabled() {
        return new StatementLog(null, true);
    }

    /**
     * 打开一个日志文件（截断重建）。
     *
     * @param file   目标文件（相对路径由调用方按工作目录解析好）
     * @param timing 是否记录耗时列（{@code false} 时该列固定为 {@code -}）
     * @throws IOException 目录不存在或文件写不了（消息可直接打印）
     */
    public static StatementLog open(Path file, boolean timing) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            throw new IOException("directory [" + parent + "] does not exist");
        }
        Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        StatementLog log = new StatementLog(writer, timing);
        log.write(HEADER);
        return log;
    }

    /** 写到内存/任意 {@link Writer}（单测用；调用方负责关闭 {@code writer}）。 */
    public static StatementLog toWriter(Writer writer, boolean timing) {
        StatementLog log = new StatementLog(writer, timing);
        log.write(HEADER);
        return log;
    }

    public boolean isEnabled() {
        return writer != null;
    }

    public boolean isTiming() {
        return timing;
    }

    /**
     * 记一条语句。
     *
     * @param type         语句类型（IR 的 {@code name}，或原文第一个词）
     * @param text         命令原文（内部换行/制表符会被转义，超长会截断）
     * @param status       {@link #OK} / {@link #ERROR}
     * @param errorCode    0 成功 / 1 失败 / -1 分析器内部异常
     * @param elapsedMillis 执行耗时（毫秒）；{@code < 0} 表示"没有测量"（写 {@link #NO_TIMING}）
     */
    public void record(String type, String text, String status, int errorCode, long elapsedMillis) {
        if (writer == null) {
            return;
        }
        sequence++;
        write(sequence + "\t"
                + oneLine(type) + "\t"
                + oneLine(text) + "\t"
                + oneLine(status) + "\t"
                + errorCode + "\t"
                + (timing && elapsedMillis >= 0 ? String.valueOf(elapsedMillis) : NO_TIMING));
    }

    /** 当前已记录的条数（单测与自检用）。 */
    public int sequence() {
        return sequence;
    }

    @Override
    public void close() {
        if (writer == null) {
            return;
        }
        try {
            writer.flush();
            writer.close();
        } catch (IOException ignored) {
            // 日志写不进去无法补救：它不影响脚本结果，也不该改变退出码
        }
    }

    private void write(String line) {
        try {
            writer.write(line);
            writer.write('\n');
            writer.flush();
        } catch (IOException ignored) {
            // 同上：日志是旁路产物，写失败不改变脚本结果
        }
    }

    /** 单行化 + 截断（见类注释的转义表）。包可见是为了让单测直接验证列文本。 */
    static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            switch (character) {
                case '\\' -> escaped.append("\\\\");
                case '\t' -> escaped.append("\\t");
                case '\r' -> escaped.append("\\r");
                case '\n' -> escaped.append("\\n");
                default -> escaped.append(character);
            }
        }
        if (escaped.length() <= MAX_TEXT_CHARS) {
            return escaped.toString();
        }
        // 先转义再截断：截断点一定落在"行内"，不会切出半个转义序列以外的麻烦
        return escaped.substring(0, MAX_TEXT_CHARS) + "...";
    }
}
