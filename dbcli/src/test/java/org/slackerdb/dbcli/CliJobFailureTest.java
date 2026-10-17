package org.slackerdb.dbcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子作业失败必须让**父脚本**失败。
 *
 * <p>这是"结果可信"的核心一条：数据库测试最常见的写法是"父脚本并行拉起若干测试脚本、最后汇总"。
 * 如果子作业以非 0 退出码结束而父进程仍然 {@code exit 0}，CI 会把一次失败判成通过——
 * 那比没有测试更糟。本节锁住三条路径：</p>
 * <ol>
 *   <li>{@code _JOB WAIT} 等到的失败作业 → 退出码非 0（{@code CommandOutcome.Failure}）；</li>
 *   <li>作业跑失败了但脚本**忘了 WAIT** → 收尾时补算一次失败（{@code JobManager.hasUnacknowledgedFailures()}）；</li>
 *   <li>显式写 {@code onfail=ignore} → 退回正常状态行，退出码 0（"我知道它会失败"）。</li>
 * </ol>
 */
class CliJobFailureTest {

    @TempDir
    Path tempDir;

    private record Result(String out, String err, int exitCode) {
    }

    private Result run(String... args) {
        Cli cli = new Cli();
        cli.setStdin(new ByteArrayInputStream(new byte[0]));
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = new CommandLine(cli);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        int exitCode = commandLine.execute(args);
        return new Result(out.toString(), err.toString(), exitCode);
    }

    /** 子脚本：以固定退出码结束（不碰数据库）。 */
    private Path child(String name, int exitCode) throws Exception {
        Path script = tempDir.resolve(name);
        Files.writeString(script, "_EXIT " + exitCode + "\n", StandardCharsets.UTF_8);
        return script;
    }

    private Path parent(String name, String content) throws Exception {
        Path script = tempDir.resolve(name);
        Files.writeString(script, content, StandardCharsets.UTF_8);
        return script;
    }

    @Test
    @DisplayName("_JOB WAIT 等到非 0 退出码：父脚本退出 1，状态行仍在 stdout，stderr 带位置")
    void waitOnFailedJobFailsTheParent() throws Exception {
        child("child.sql", 5);
        Path script = parent("parent.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(1, result.exitCode, "子作业失败必须让父脚本失败; stderr: " + result.err);
        assertTrue(result.out.contains("Job [j1] finished with exit code 5."),
                "状态行属于输出契约，仍在 stdout: " + result.out);
        assertTrue(result.err.contains("parent.sql:4: Job [j1] finished with exit code 5."),
                "错误通道要带位置: " + result.err);
        assertTrue(result.out.contains("Job manager started."), result.out);
    }

    @Test
    @DisplayName("失败作业没被 WAIT：脚本收尾时补算一次失败，退出码 1（stderr 说明原因）")
    void failedJobWithoutWaitFailsTheParent() throws Exception {
        child("child.sql", 5);
        Path script = parent("forgot.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _SLEEP 1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(1, result.exitCode, "没人检查的失败作业不能静默通过; stderr: " + result.err);
        assertTrue(result.err.contains(
                        "Job [j1] failed with exit code 5 (it was started but never checked by _JOB WAIT)."),
                "收尾时的失败要能指出是哪个作业、多少退出码: " + result.err);
    }

    @Test
    @DisplayName("onfail=ignore：同一个失败作业只是状态行，退出码 0")
    void onfailIgnoreKeepsTheRunSuccessful() throws Exception {
        child("child.sql", 5);
        Path script = parent("ignore.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1 onfail=ignore
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, "onfail=ignore 不该让脚本失败; stderr: " + result.err);
        assertTrue(result.out.contains("Job [j1] finished with exit code 5."), result.out);
        assertFalse(result.err.contains("exit code 5"), "ignored 的失败不该进错误通道: " + result.err);
    }

    @Test
    @DisplayName("兄弟作业失败不污染成功作业：它的 WAIT 仍报 exit code 0，.err 里没有别人的失败")
    void siblingFailureDoesNotLeakIntoAHealthyJob() throws Exception {
        child("bad.sql", 3);
        child("good.sql", 0);
        Path script = parent("siblings.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE BAD script=bad.sql
                _JOB CREATE GOOD script=good.sql
                _JOB START BAD
                _JOB START GOOD
                _JOB WAIT GOOD onfail=error
                _JOB WAIT BAD onfail=ignore
                """);

        Result result = run("--execute", script.toString());

        // BAD 的失败被 onfail=ignore 吃掉 ⇒ 整次运行成功；GOOD 的 WAIT 必须报它自己的 0
        assertEquals(0, result.exitCode, "两个作业的结论都已被显式处理; stderr: " + result.err);
        assertTrue(result.out.contains("Job [GOOD] finished with exit code 0."), result.out);
        String goodErr = Files.readString(tempDir.resolve("GOOD.err"), StandardCharsets.UTF_8);
        assertFalse(goodErr.contains("Job [BAD]"), "兄弟作业的失败不该写进 GOOD.err: " + goodErr);
        assertFalse(goodErr.contains("never checked"), goodErr);
    }

    @Test
    @DisplayName("超时作业（timeout=）被 WAIT 时也算失败；onfail=ignore 时可忽略")
    void timedOutJobCanFailOrBeIgnored() throws Exception {
        Path slow = tempDir.resolve("slow.sql");
        // 线程模式下超时是协作式的：_SLEEP 分段睡，停止请求一到就收尾（不是"睡满 5 秒"）
        Files.writeString(slow, "_SLEEP 5\n", StandardCharsets.UTF_8);
        Path script = parent("timeout.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=slow.sql timeout=0.05
                _JOB START j1
                _JOB WAIT j1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(1, result.exitCode, "TIMEOUT 是失败; stderr: " + result.err);
        assertTrue(result.err.contains("Job [j1] timeout."), result.err);

        Path ignored = parent("timeout-ok.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j2 script=slow.sql timeout=0.05
                _JOB START j2
                _JOB WAIT j2 onfail=ignore
                """);
        Result ignoredResult = run("--execute", ignored.toString());

        assertEquals(0, ignoredResult.exitCode, "ignored 的超时不该失败; stderr: " + ignoredResult.err);
        assertTrue(ignoredResult.out.contains("Job [j2] timeout."), ignoredResult.out);
    }
}
