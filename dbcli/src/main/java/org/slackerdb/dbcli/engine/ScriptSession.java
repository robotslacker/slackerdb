package org.slackerdb.dbcli.engine;

import java.nio.file.Path;
import java.util.List;

/**
 * 一次"逐行喂入"的脚本执行会话：**批处理与交互式控制台共用的唯一入口**。
 *
 * <h2>为什么要有它</h2>
 * <p>交互式与批处理必须行为一致。
 * 最省事也最可靠的做法不是写两套行为再对齐，而是让两条路**共用同一段状态机**：
 * 本类持有"累积缓冲"，{@link ScriptRunner} 负责"一条候选语句 → 执行"。
 * 批处理（{@link ScriptRunner#runFile}/{@link ScriptRunner#runText}）把整个脚本文本按行喂进来，
 * 控制台（{@code repl.InteractiveConsole}）把用户敲的每一行喂进来——两者的语句切分、
 * 变量替换、错误文案、退出码、{@code --logfile} 记录因此天然一致。</p>
 *
 * <h2>一行多条语句怎么切</h2>
 * <p>{@code select 1; select 2;} 这类输入按"顶层 {@code ;}"切分（见 {@link StatementSplitter}），
 * 但切分只是**候选**：依次把"到第 i 个 {@code ;} 为止的前缀"交给分析器，第一个被判定
 * {@code isFinished=true} 的前缀才被消费并执行；一个都不接受（例如
 * {@code create procedure p() begin select 1; end;} 里那个 {@code ;}）时，退回
 * "整段当一条语句"，于是多行语句、{@code /} 收尾的块、
 * {@code {% %}} 断言、{@code _echo … echo off} 块都不会被切坏。
 * 末尾不完整的一段留在缓冲里继续累积（控制台据此给出续行提示）。</p>
 *
 * <h2>EOF 时缓冲里还剩东西</h2>
 * <p>{@link #finish()} 把它交给 {@link ScriptRunner#finishPending}，按"解析失败"处理：
 * {@code _} 开头的命令报一条 {@code Incomplete command [...]}，其余原样送数据库执行
 * （看到的是数据库的错误，未连接时是 {@code Not connected.}）。本类不再自己拼
 * "脚本结尾不完整"那类解析层文案。</p>
 */
public final class ScriptSession implements AutoCloseable {

    private final ScriptRunner runner;
    private final ScriptContext context;

    /** 进入本会话之前的 {@code ARGVn}（{@code _START} 子脚本用；退出时恢复）。 */
    private final List<String> previousArgv;

    private final StringBuilder buffer = new StringBuilder();

    /** 已经喂入的物理行数（1 基计数：喂完第一行后为 1）。 */
    private int fedLines;

    /** 缓冲里这条语句的起始行号（语句跨行时，位置仍是它的第一行）。 */
    private int statementStartLine = 1;

    private boolean closed;

    ScriptSession(ScriptRunner runner, ScriptContext context, String scriptName, Path scriptFile,
                  List<String> argv) {
        this(runner, context, scriptName, scriptFile, argv, true);
    }

    /**
     * @param located 本会话是否参与错误定位（交互式控制台为 false，见 {@link ScriptContext#enterScript}）
     */
    ScriptSession(ScriptRunner runner, ScriptContext context, String scriptName, Path scriptFile,
                  List<String> argv, boolean located) {
        this.runner = runner;
        this.context = context;
        this.previousArgv = context.variables().argv();
        context.variables().setArgv(argv == null ? List.of() : List.copyOf(argv));
        context.enterScript(scriptName, scriptFile, located);
    }

    /** 喂入一行（不含行尾）。语句已经写过 {@code _EXIT} 时后续输入被忽略。 */
    public void feedLine(String line) {
        // 行号在**任何**早退之前推进：被跳过的注释行/空行仍然是文件里的一行，
        // 否则后面每条错误的行号都会比真实行号小
        fedLines = fedLines + 1;
        if (context.exitRequested()) {
            return;
        }
        if (buffer.length() == 0) {
            String stripped = line.strip();
            // 注释与空行只在"语句之外"被跳过（语句内部的行原样保留）
            if (stripped.isEmpty() || stripped.startsWith("--") || stripped.startsWith("#")) {
                return;
            }
            statementStartLine = fedLines;
        }
        if (buffer.length() > 0) {
            buffer.append('\n');
        }
        buffer.append(line);
        processBuffer();
    }

    /** 喂入一段文本（按 {@code CRLF}/{@code LF} 切行；空行也照喂，由 {@link #feedLine} 决定是否跳过）。 */
    public void feedText(String text) {
        for (String line : Utf8Text.splitLines(text == null ? "" : text)) {
            feedLine(line);
        }
    }

    /** 缓冲里是否还有"没写完的语句"（控制台据此切换续行提示）。 */
    public boolean isIncomplete() {
        return buffer.length() > 0;
    }

    /** 丢弃没写完的缓冲（控制台的 Ctrl-C：取消当前这条输入）。 */
    public void reset() {
        buffer.setLength(0);
    }

    /**
     * 输入结束：缓冲里还有没写完的语句时，按"解析失败"处理 ——
     * {@code _} 开头的命令报一条 {@code Incomplete command [...]}，其余原样送执行层；
     * 而不是静默丢掉，也不再打印任何解析层文案。
     *
     * <p>已经请求退出（{@code _EXIT}）时不处理——那时剩下的输入本来就不该被执行。</p>
     */
    public void finish() {
        if (context.exitRequested() || buffer.length() == 0) {
            return;
        }
        context.setCurrentLine(statementStartLine);
        runner.finishPending(buffer.toString());
        buffer.setLength(0);
    }

    /** 退出会话：出栈脚本名/文件、恢复 {@code ARGVn}（幂等）。 */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        context.leaveScript();
        context.variables().setArgv(previousArgv);
    }

    // -------------------------------------------------------------- 语句切分/推进

    /**
     * 处理一次累积：能消费多少条就消费多少条。
     *
     * <p>用循环而不是递归：一行里塞几百条语句时递归会变成栈深度问题。</p>
     */
    private void processBuffer() {
        while (buffer.length() > 0) {
            String raw = buffer.toString();
            if (raw.isBlank()) {
                buffer.setLength(0);
                return;
            }
            if (context.exitRequested()) {
                // _EXIT/_QUIT（或 _WHENEVER ERROR EXIT）要求立刻收尾：同一行里剩下的语句不再执行
                buffer.setLength(0);
                return;
            }
            // 错误定位：这一段候选文本的"位置"是它第一行在脚本里的行号
            context.setCurrentLine(statementStartLine);
            boolean consumed = false;
            for (Integer end : StatementSplitter.topLevelSemicolons(raw)) {
                if (runner.executeStatement(raw.substring(0, end))) {
                    consume(end);
                    consumed = true;
                    break;
                }
            }
            if (consumed) {
                continue;
            }
            // 没有任何前缀是完整语句：整段交出去（不全则继续累积）
            if (runner.executeStatement(raw)) {
                buffer.setLength(0);
            }
            return;
        }
    }

    /** 消费缓冲的前 {@code end} 个字符：把剩下的内容（若还有效）留在缓冲里。 */
    private void consume(int end) {
        String rest = buffer.substring(end);
        // 余下文本开头的换行不属于任何语句：去掉
        String kept = rest.substring(leadingNewlines(rest));
        // 同一行里塞了多条语句时，下一条的起始行要跟着被消费掉的换行一起前进
        statementStartLine = statementStartLine + newlinesIn(buffer, end);
        buffer.setLength(0);
        if (StatementSplitter.isBlankOrCommentOnly(kept)) {
            return;
        }
        buffer.append(kept);
    }

    private static int newlinesIn(CharSequence text, int end) {
        int count = 0;
        for (int index = 0; index < end; index++) {
            if (text.charAt(index) == '\n') {
                count++;
            }
        }
        return count;
    }

    private static int leadingNewlines(String text) {
        int count = 0;
        while (count < text.length() && text.charAt(count) == '\n') {
            count++;
        }
        return count;
    }
}
