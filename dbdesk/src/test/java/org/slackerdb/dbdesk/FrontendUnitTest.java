package org.slackerdb.dbdesk;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 前端纯逻辑单测（{@code src/test/frontend/*.test.ts}）随 {@code mvn test} 一起跑。
 *
 * <p>用 node 自带的 {@code node:test} + 类型擦除（node ≥ 23.6），不引入 Vitest 等新依赖（离线包与
 * npm min-release-age 都更省事）。node 优先用 Vaadin 下载的 {@code ~/.vaadin/node-v*}，其次 PATH；
 * 都没有或版本太老时跳过（不算失败）。</p>
 */
class FrontendUnitTest {

    private static final Path TESTS = Path.of("src", "test", "frontend");

    @Test
    void frontendLogicTestsPass() throws IOException, InterruptedException {
        Optional<Path> node = findNode();
        Assumptions.assumeTrue(node.isPresent(), "node >= 23.6 not found; skipping frontend unit tests");

        List<String> command = new ArrayList<>(List.of(node.get().toString(),
                "--import", TESTS.resolve("ts-hooks.mjs").toUri().toString(), "--test", "--test-reporter=tap"));
        try (Stream<Path> files = Files.list(TESTS)) {
            files.filter(p -> p.getFileName().toString().endsWith(".test.ts")).sorted()
                    .forEach(p -> command.add(p.toString()));
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "node test timed out");
        System.out.println(output.lines().filter(line -> line.matches("# (tests|pass|fail) .*")).reduce((a, b) -> a + "\n" + b).orElse(""));
        assertEquals(0, process.exitValue(), output);
    }

    static Optional<Path> findNode() {
        List<Path> candidates = new ArrayList<>();
        Path vaadin = Path.of(System.getProperty("user.home"), ".vaadin");
        if (Files.isDirectory(vaadin)) {
            try (Stream<Path> dirs = Files.list(vaadin)) {
                dirs.filter(p -> p.getFileName().toString().startsWith("node-v"))
                        .sorted(Comparator.comparingInt((Path p) -> versionOf(p)).reversed())
                        .forEach(dir -> {
                            candidates.add(dir.resolve("bin").resolve("node"));
                            candidates.add(dir.resolve("node.exe"));
                        });
            } catch (IOException ignored) {
                // 继续找 PATH
            }
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String entry : path.split(java.io.File.pathSeparator)) {
                candidates.add(Path.of(entry, "node"));
                candidates.add(Path.of(entry, "node.exe"));
            }
        }
        return candidates.stream().filter(Files::isExecutable).filter(FrontendUnitTest::recentEnough).findFirst();
    }

    private static boolean recentEnough(Path node) {
        try {
            Process process = new ProcessBuilder(node.toString(), "--version").redirectErrorStream(true).start();
            String version = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            process.waitFor(10, TimeUnit.SECONDS);
            return versionOf(version) >= 23_006;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** "v24.21.0" / "node-v24.21.0" → 24021（主版本 × 1000 + 次版本）。 */
    private static int versionOf(Path dir) {
        return versionOf(dir.getFileName().toString());
    }

    private static int versionOf(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("v(\\d+)\\.(\\d+)").matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) * 1000 + Integer.parseInt(m.group(2)) : 0;
    }
}
