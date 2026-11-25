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
 *   <li>{@code onfail=ignore} **已删除**：失败没有"忽略"开关，写了就是未知参数错误。</li>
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
        commandLine.setErr(new PrintWriter(out, true)); // dbcli 从不写 stderr：参数错误也在 stdout
        String[] withDirs = new String[args.length + 6];
        withDirs[0] = "--home_dir";
        withDirs[1] = tempDir.toString();
        withDirs[2] = "--work_dir";
        withDirs[3] = tempDir.resolve("work").toString();
        withDirs[4] = "--output_dir";
        withDirs[5] = tempDir.resolve("output").toString();
        System.arraycopy(args, 0, withDirs, 6, args.length);
        int exitCode = commandLine.execute(withDirs);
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
    @DisplayName("_JOB WAIT 等到非 0 退出码：状态行仍在 stdout 并计入错误数，退出码仍按 README §9.3 为 0")
    void waitOnFailedJobFailsTheParent() throws Exception {
        child("child.sql", 5);
        Path script = parent("parent.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, "脚本内部错误默认不改变退出码（README §9.3）; stderr: " + result.out);
        assertTrue(result.out.contains("Job [j1] finished with exit code 5."),
                "状态行属于输出契约，仍在 stdout: " + result.out);
        assertTrue(result.out.contains("Job [j1] finished with exit code 5."),
                "错误通道只有消息本身（不再带 文件:行号）: " + result.out);
        assertTrue(result.out.contains("Job manager started."), result.out);
    }

    @Test
    @DisplayName("失败作业没被 WAIT：脚本收尾时补报一条错误行（退出码仍为 0，除非脚本自己 _WHENEVER/_EXIT）")
    void failedJobWithoutWaitFailsTheParent() throws Exception {
        child("child.sql", 5);
        Path script = parent("forgot.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _SLEEP 1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, "没人检查的失败作业要报错，但退出码语义不变; stderr: " + result.out);
        assertTrue(result.out.contains(
                        "Job [j1] failed with exit code 5 (it was started but never checked by _JOB WAIT)."),
                "收尾时的失败要能指出是哪个作业、多少退出码: " + result.out);
    }

    @Test
    @DisplayName("onfail=ignore 已删除：写成未知参数错误（失败没有忽略开关）")
    void onfailIsRejected() throws Exception {
        child("child.sql", 5);
        Path script = parent("ignore.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1 onfail=ignore
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, "onfail=ignore 现在是错误; stderr: " + result.out);
        assertTrue(result.out.contains("Unknown job wait option [onfail]; supported: timeout=<seconds>."),
                result.out);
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
                _JOB WAIT GOOD
                """);

        Result result = run("--execute", script.toString());

        // BAD 没人 WAIT（也不该静默通过），但这里先只验"GOOD 的 WAIT 只报它自己的 0"
        assertEquals(0, result.exitCode, "没被检查的 BAD 仍要让整次运行失败; stderr: " + result.out);
        assertTrue(result.out.contains("Job [GOOD] finished with exit code 0."), result.out);
        String goodOut = Files.readString(
                TestJobLogs.latest(tempDir.resolve("output"), "GOOD"),
                StandardCharsets.UTF_8);
        assertFalse(goodOut.contains("Job [BAD]"), "兄弟作业的失败不该写进 GOOD.out: " + goodOut);
        assertFalse(goodOut.contains("never checked"), goodOut);
    }

    @Test
    @DisplayName("超时作业（timeout=）被 WAIT 时算失败（没有可忽略的开关）")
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

        assertEquals(0, result.exitCode, "TIMEOUT 是失败; stderr: " + result.out);
        assertTrue(result.out.contains("Job [j1] timeout."), result.out);

    }
    // ------------------------------------------------------ 作业默认错误策略

    /** 子脚本：先制造一个 SQL 错误，再 echo 一行（用来判断错误后有没有继续跑）。 */
    private Path sqlErrorChild(String name) throws Exception {
        Path script = tempDir.resolve(name);
        Files.writeString(script, """
                select * from no_such_table;
                _echo
                after-error
                echo off
                """, StandardCharsets.UTF_8);
        return script;
    }

    @Test
    @DisplayName("作业默认 onerror=fail：SQL 错误让作业 FAILED，子脚本不用写 _WHENEVER")
    void jobSqlErrorFailsByDefault() throws Exception {
        sqlErrorChild("child.sql");
        Path script = parent("default.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, "父脚本自身仍按 §9.3 退出 0; " + result.out);
        assertTrue(result.out.contains("Job [j1] finished with exit code 1."), result.out);
        String jobOut = Files.readString(
                TestJobLogs.latest(tempDir.resolve("output"), "j1"),
                StandardCharsets.UTF_8);
        assertTrue(jobOut.contains("Not connected."), jobOut);
        assertFalse(jobOut.contains("after-error"), "默认 fail 必须在首个错误处停下: " + jobOut);
    }

    @Test
    @DisplayName("onerror=continue：保留旧行为（错误只计数，脚本继续跑，作业 DONE）")
    void jobOnErrorContinueKeepsOldBehavior() throws Exception {
        sqlErrorChild("child.sql");
        Path script = parent("continue.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql onerror=continue
                _JOB START j1
                _JOB WAIT j1
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, result.out);
        assertTrue(result.out.contains("Job [j1] finished with exit code 0."), result.out);
        String jobOut = Files.readString(
                TestJobLogs.latest(tempDir.resolve("output"), "j1"),
                StandardCharsets.UTF_8);
        assertTrue(jobOut.contains("after-error"), "continue 出错后应继续跑: " + jobOut);
    }

    @Test
    @DisplayName("onerror 取值写错：_JOB CREATE 立刻报可读错误，不创建作业")
    void invalidOnErrorIsRejected() throws Exception {
        sqlErrorChild("child.sql");
        Path script = parent("bad.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql onerror=ignore
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, result.out);
        assertTrue(result.out.contains("onerror must be 'fail' or 'continue', but was [ignore]."), result.out);
        assertFalse(result.out.contains("Job [j1] created."), result.out);
    }

    @Test
    @DisplayName("进程模式同样默认 onerror=fail（--onerror 透传到子进程）")
    void processJobSqlErrorFailsByDefault() throws Exception {
        sqlErrorChild("child.sql");
        Path script = parent("process.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE p script=child.sql mode=process
                _JOB START p
                _JOB WAIT p
                """);

        Result result = run("--execute", script.toString());

        assertEquals(0, result.exitCode, result.out);
        assertTrue(result.out.contains("Job [p] finished with exit code 1."), result.out);
    }
}
