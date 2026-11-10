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
 * 三目录模型的 CLI 行为：`_START`/`_JOB` 跟着调用脚本走、相对写路径落 WORK/OUTPUT、
 * `_COMPARE` 产物直接在 OUTPUT 根、入口脚本不能预置在 WORK。
 */
class CliDirectoryModelTest {

    @TempDir
    Path tempDir;

    private record Result(String out, int exitCode) {
    }

    private Result run(String... args) throws Exception {
        Cli cli = new Cli();
        cli.setStdin(new ByteArrayInputStream(new byte[0]));
        StringWriter out = new StringWriter();
        CommandLine commandLine = new CommandLine(cli);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(out, true));
        String[] withDirs = new String[args.length + 6];
        withDirs[0] = "--home_dir";
        withDirs[1] = tempDir.toString();
        withDirs[2] = "--work_dir";
        withDirs[3] = tempDir.resolve("work").toString();
        withDirs[4] = "--output_dir";
        withDirs[5] = tempDir.resolve("output").toString();
        System.arraycopy(args, 0, withDirs, 6, args.length);
        int exitCode = commandLine.execute(withDirs);
        return new Result(out.toString(), exitCode);
    }

    private Path script(String relative, String text) throws Exception {
        Path file = tempDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    @DisplayName("_START：sub/a.sql 里的 b.sql 命中 sub/b.sql（不需要 HOME 指向 sub）")
    void startResolvesBesideTheCallingScript() throws Exception {
        script("sub/b.sql", "_ECHO t\nbeside-ok\necho off\n");
        Path a = script("sub/a.sql", "_START b.sql\n");

        Result result = run("--execute", a.toString());

        assertEquals(0, result.exitCode, result.out);
        assertTrue(result.out.contains("beside-ok"), result.out);
    }

    @Test
    @DisplayName("_JOB thread：script=b.sql 命中定义脚本目录 sub/b.sql，.out 落 OUTPUT/jobs")
    void threadJobResolvesBesideTheDefiningScript() throws Exception {
        script("sub/b.sql", "_ECHO t\njob-beside-ok\necho off\n");
        Path a = script("sub/a.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE J script=b.sql mode=thread
                _JOB START J
                _JOB WAIT J
                """);

        Result result = run("--execute", a.toString());

        assertEquals(0, result.exitCode, result.out);
        String jobOut = Files.readString(tempDir.resolve("output").resolve("jobs").resolve("J.out"),
                StandardCharsets.UTF_8);
        assertTrue(jobOut.contains("job-beside-ok"), jobOut);
    }

    @Test
    @DisplayName("_JOB process：父进程把 sub/b.sql 解析成绝对路径交给子进程")
    void processJobResolvesBesideTheDefiningScript() throws Exception {
        script("sub/b.sql", "_ECHO t\nprocess-beside-ok\necho off\n");
        Path a = script("sub/a.sql", """
                _JOB JOBMANAGER ON
                _JOB CREATE J script=b.sql mode=process
                _JOB START J
                _JOB WAIT J
                """);

        Result result = run("--execute", a.toString());

        assertEquals(0, result.exitCode, result.out);
        String jobOut = Files.readString(tempDir.resolve("output").resolve("jobs").resolve("J.out"),
                StandardCharsets.UTF_8);
        assertTrue(jobOut.contains("process-beside-ok"), jobOut);
    }

    @Test
    @DisplayName("相对写路径：_SPOOL 落 WORK，--logfile 落 OUTPUT")
    void relativeWritesUseWorkAndOutput() throws Exception {
        Path a = script("io.sql", """
                _SPOOL spool.txt
                _ECHO t
                hello
                echo off
                _SPOOL OFF
                """);

        Result result = run("--execute", a.toString(), "--logfile", "logs/run.log");

        assertEquals(0, result.exitCode, result.out);
        assertTrue(Files.exists(tempDir.resolve("work").resolve("spool.txt")), "spool 落 WORK");
        assertTrue(Files.exists(tempDir.resolve("output").resolve("logs").resolve("run.log")),
                "--logfile 相对 OUTPUT");
    }

    @Test
    @DisplayName("_COMPARE 产物直接在 OUTPUT/<目标基名>，没有 compare 子目录")
    void compareArtifactsLiveDirectlyUnderOutput() throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "a\nb\n", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("b.txt"), "a\nX\n", StandardCharsets.UTF_8);
        Path a = script("compare.sql", "_COMPARE a.txt b.txt\n");

        Result result = run("--execute", a.toString());

        assertEquals(0, result.exitCode, result.out);
        assertTrue(Files.exists(tempDir.resolve("output").resolve("a.dif")), "OUTPUT/a.dif");
        assertFalse(Files.exists(tempDir.resolve("output").resolve("compare")),
                "不应创建 compare 子目录");
    }

    @Test
    @DisplayName("_JOB 的 script 也能命中运行期生成到 WORK 的临时脚本")
    void runtimeJobScriptGeneratedInWorkIsFound() throws Exception {
        Path a = script("temp-job.sql", """
                _SET FEEDBACK OFF
                _SET ECHO OFF
                _SPOOL tmp-job.sql
                _ECHO t
                select 1
                echo off
                _SPOOL OFF
                _JOB JOBMANAGER ON
                _JOB CREATE TMP script=tmp-job.sql mode=thread
                _JOB START TMP
                _JOB WAIT TMP
                """);

        Result result = run("--execute", a.toString());

        assertEquals(0, result.exitCode, result.out);
        String jobOut = Files.readString(tempDir.resolve("output").resolve("jobs").resolve("TMP.out"),
                StandardCharsets.UTF_8);
        assertFalse(jobOut.contains("does not exist"), jobOut);
    }

    @Test
    @DisplayName("运行期生成到 WORK 的脚本：_START 能命中，且子进程不清掉它")
    void runtimeScriptGeneratedInWorkIsFound() throws Exception {
        Path a = script("temp-child.sql", """
                _SET FEEDBACK OFF
                _SET ECHO OFF
                _SPOOL tmp-child.sql
                _ECHO t
                select 1
                echo off
                _SPOOL OFF
                _START tmp-child.sql
                """);

        Result result = run("--execute", a.toString());

        assertEquals(0, result.exitCode, result.out);
    }

    @Test
    @DisplayName("入口脚本预置在 WORK：启动清空前拒绝（退出 2）")
    void entryScriptInsideWorkIsRejected() throws Exception {
        Path work = Files.createDirectories(tempDir.resolve("work"));
        Path entry = work.resolve("a.sql");
        Files.writeString(entry, "_ECHO t\nx\necho off\n", StandardCharsets.UTF_8);

        Result result = run("--execute", entry.toString());

        assertEquals(2, result.exitCode, result.out);
        assertTrue(result.out.contains("is inside the work/output directory"), result.out);
    }
}
