package org.slackerdb.dbcli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 生产作业日志落在 {@code OUTPUT/jobs/<run>/<scope>/<job>.<attempt>.out}；测试只关心
 * "某个作业最近一次执行的日志"，不关心 run/attempt 的具体编号。
 *
 * <p>选择规则：文件名匹配 {@code <job>.<3 位 attempt>.out}，先按父目录（run 目录名含时间戳）
 * 再按文件名取最大。这样同一测试里重复跑同一作业（attempt 递增）或重复跑整轮（run 目录不同）
 * 都能拿到最新一份。</p>
 */
final class TestJobLogs {

    private TestJobLogs() {
    }

    static Path latest(Path output, String jobName) throws IOException {
        Path root = output.resolve("jobs");
        try (Stream<Path> files = Files.walk(root)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".out"))
                    .filter(path -> path.getParent() != null
                            && path.getParent().getFileName().toString().equals(jobName))
                    .max(Comparator.comparing(Path::toString))
                    .orElseThrow(() -> new AssertionError(
                            "No job log [" + jobName + "] under [" + root + "]"));
        }
    }
}
