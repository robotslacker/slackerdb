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
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 作业日志的命名/保留策略（面向事后排查）：
 *
 * <pre>
 *   OUTPUT/jobs/&lt;yyyyMMdd-HHmmss&gt;-&lt;runId&gt;/&lt;scope&gt;/&lt;job&gt;.&lt;attempt&gt;.out
 * </pre>
 *
 * <p>本轮测试锁住两件事：同一作业的重复 START 不覆盖（001/002），以及下一轮清 OUTPUT 时
 * 上一轮的 {@code jobs/<run>} 仍然保留。{@code _JOB SHOW} 的 run/log 两列已在
 * {@code JobCommandDispatcherTest} 锁住表头；这里再确认它能指出最新的 attempt。</p>
 */
class CliJobLogsTest {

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
        commandLine.setErr(new PrintWriter(out, true)); // dbcli 从不写 stderr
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

    private Path jobDirectory() {
        return tempDir.resolve("output").resolve("jobs").resolve("root").resolve("j1");
    }

    private static Set<String> outFiles(Path directory) throws Exception {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".out"))
                    .collect(Collectors.toSet());
        }
    }

    private static String runLabelOf(String fileName) {
        return fileName.replaceFirst("\\.\\d{3}\\.out$", "");
    }

    @Test
    @DisplayName("目录稳定（root/j1），轮次/attempt 只进文件名；root 下一轮清空旧 OUTPUT")
    void attemptsAndRoundsGetSeparateFiles() throws Exception {
        Files.writeString(tempDir.resolve("child.sql"), "_EXIT 0\n", StandardCharsets.UTF_8);
        Path parent = tempDir.resolve("parent.sql");
        Files.writeString(parent, """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1
                _JOB SET j1 script=child.sql
                _JOB START j1
                _JOB WAIT j1
                _JOB SHOW
                """, StandardCharsets.UTF_8);

        Result first = run("--execute", parent.toString());

        assertEquals(0, first.exitCode, first.out);
        for (String column : List.of("run", "attempt", "dir")) {
            assertTrue(first.out.contains(column), "SHOW 应给出 " + column + " 列: " + first.out);
        }
        Set<String> firstFiles = outFiles(jobDirectory());
        assertEquals(2, firstFiles.size(), "两次 START 应有两份日志: " + firstFiles);
        String attempt1 = firstFiles.stream()
                .filter(name -> name.endsWith(".001.out")).findFirst().orElseThrow();
        String attempt2 = firstFiles.stream()
                .filter(name -> name.endsWith(".002.out")).findFirst().orElseThrow();
        assertEquals(runLabelOf(attempt1), runLabelOf(attempt2),
                "同一轮的两次 attempt 应共享 run 标签");
        List<String> index = Files.readAllLines(
                tempDir.resolve("output").resolve("jobs").resolve("index.tsv"),
                StandardCharsets.UTF_8);
        assertEquals(4, index.size(), "两次 START/END 应各有一行: " + index);
        assertTrue(index.stream().anyMatch(line -> line.startsWith("START\t") && line.contains("\tj1\t001\t")),
                "index.tsv 应有 attempt 001 的 START: " + index);
        assertTrue(index.stream().anyMatch(line -> line.startsWith("END\t") && line.contains("\tDONE\t0\t")),
                "index.tsv 应有 DONE/0 的 END: " + index);

        Result second = run("--execute", parent.toString());

        assertEquals(0, second.exitCode, second.out);
        Set<String> secondFiles = outFiles(jobDirectory());
        assertEquals(2, secondFiles.size(), "root 清空 OUTPUT 后只应剩本轮两份日志: " + secondFiles);
        assertTrue(Collections.disjoint(firstFiles, secondFiles),
                "上一轮的作业日志必须被清掉: first=" + firstFiles + ", second=" + secondFiles);
        assertEquals(4, Files.readAllLines(
                        tempDir.resolve("output").resolve("jobs").resolve("index.tsv"),
                        StandardCharsets.UTF_8).size(),
                "index.tsv 只应包含当前运行: 4 行");
    }

    @Test
    @DisplayName("_JOB CREATE 不提前创建 OUTPUT/jobs（日志按需创建）")
    void createDoesNotCreateJobDirectories() throws Exception {
        Files.writeString(tempDir.resolve("child.sql"), "_EXIT 0\n", StandardCharsets.UTF_8);
        Path parent = tempDir.resolve("create-only.sql");
        Files.writeString(parent, """
                _JOB JOBMANAGER ON
                _JOB CREATE j1 script=child.sql
                """, StandardCharsets.UTF_8);

        Result result = run("--execute", parent.toString());

        assertEquals(0, result.exitCode, result.out);
        assertFalse(Files.exists(tempDir.resolve("output").resolve("jobs")),
                "没有 START 就不该创建作业日志目录");
    }
}
