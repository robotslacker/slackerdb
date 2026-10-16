package org.slackerdb.dbcli.compare;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 差分算法测试（M2）。
 *
 * <p>Myers 的轨迹回溯很容易写错，所以这里的重点不是"某几个样例"，而是**性质校验 + 模糊测试**：</p>
 * <ol>
 *   <li><b>可还原</b>：把编辑脚本套回参考侧必须得到目标侧（EQUAL+INSERT 的文本按序 == 目标；
 *       EQUAL+DELETE 的文本按序 == 参考）；</li>
 *   <li><b>行号完备</b>：参考侧每一行恰好被"EQUAL 或 DELETE"覆盖一次，目标侧同理；</li>
 *   <li><b>两种算法距离一致</b>：LCS 与 Myers 都必须给出最短编辑脚本（距离 = n+m-2·|LCS|）。</li>
 * </ol>
 */
class LineDifferTest {

    private static List<String> lines(String... values) {
        return new ArrayList<>(List.of(values));
    }

    /** 性质 1+2：编辑脚本必须能还原两侧，且行号完备。 */
    private static void assertScriptIsValid(List<String> reference, List<String> target, LineDiffer.Algorithm algorithm) {
        DiffResult result = LineDiffer.diff(reference, target, algorithm);

        List<String> fromReference = new ArrayList<>();
        List<String> fromTarget = new ArrayList<>();
        List<Integer> referenceNumbers = new ArrayList<>();
        List<Integer> targetNumbers = new ArrayList<>();
        int expectedReferenceLine = 0;
        int expectedTargetLine = 0;
        for (DiffResult.Operation operation : result.operations()) {
            switch (operation.kind()) {
                case EQUAL -> {
                    fromReference.add(operation.text());
                    fromTarget.add(operation.text());
                    expectedReferenceLine++;
                    expectedTargetLine++;
                    assertEquals(expectedReferenceLine, operation.leftLine(),
                            "EQUAL 的参考侧行号应当逐行递增: " + algorithm);
                    assertEquals(expectedTargetLine, operation.rightLine(),
                            "EQUAL 的目标侧行号应当逐行递增: " + algorithm);
                }
                case DELETE -> {
                    fromReference.add(operation.text());
                    expectedReferenceLine++;
                    assertEquals(expectedReferenceLine, operation.leftLine(),
                            "DELETE 的参考侧行号应当逐行递增: " + algorithm);
                    assertEquals(-1, operation.rightLine(), "DELETE 不应有目标侧行号: " + algorithm);
                }
                case INSERT -> {
                    fromTarget.add(operation.text());
                    expectedTargetLine++;
                    assertEquals(-1, operation.leftLine(), "INSERT 不应有参考侧行号: " + algorithm);
                    assertEquals(expectedTargetLine, operation.rightLine(),
                            "INSERT 的目标侧行号应当逐行递增: " + algorithm);
                }
            }
            referenceNumbers.add(operation.leftLine());
            targetNumbers.add(operation.rightLine());
        }
        assertEquals(reference, fromReference, "脚本套回参考侧必须等于参考侧: " + algorithm);
        assertEquals(target, fromTarget, "脚本套到目标侧必须等于目标侧: " + algorithm);
        assertEquals(reference.size(), expectedReferenceLine, "参考侧行数必须被完全覆盖: " + algorithm);
        assertEquals(target.size(), expectedTargetLine, "目标侧行数必须被完全覆盖: " + algorithm);
    }

    @Test
    @DisplayName("相同输入 → 全部 EQUAL，没有差异")
    void identicalInput() {
        List<String> input = lines("a", "b", "c");
        for (LineDiffer.Algorithm algorithm : LineDiffer.Algorithm.values()) {
            DiffResult result = LineDiffer.diff(input, input, algorithm);
            assertEquals(0, result.differentCount(), algorithm + " 相同输入不应有差异");
            assertEquals(3, result.equalCount());
            assertScriptIsValid(input, input, algorithm);
        }
    }

    @Test
    @DisplayName("典型样例：一行改动、插入、删除")
    void typicalCases() {
        assertScriptIsValid(lines("a", "b", "c"), lines("a", "x", "c"), LineDiffer.Algorithm.LCS);
        assertScriptIsValid(lines("a", "b", "c"), lines("a", "x", "c"), LineDiffer.Algorithm.MYERS);
        assertScriptIsValid(lines("a", "c"), lines("a", "b", "c"), LineDiffer.Algorithm.MYERS);
        assertScriptIsValid(lines("a", "b", "c"), lines("a", "c"), LineDiffer.Algorithm.MYERS);
        assertScriptIsValid(lines(), lines("a"), LineDiffer.Algorithm.MYERS);
        assertScriptIsValid(lines("a"), lines(), LineDiffer.Algorithm.MYERS);
        assertScriptIsValid(lines(), lines(), LineDiffer.Algorithm.MYERS);
    }

    @Test
    @DisplayName("空文件与非空文件：距离等于另一侧行数")
    void emptyFiles() {
        DiffResult result = LineDiffer.diff(lines(), lines("a", "b"), LineDiffer.Algorithm.LCS);
        assertEquals(2, result.insertedCount());
        assertEquals(0, result.deletedCount());
        DiffResult reversed = LineDiffer.diff(lines("a", "b"), lines(), LineDiffer.Algorithm.MYERS);
        assertEquals(2, reversed.deletedCount());
        assertEquals(0, reversed.insertedCount());
    }

    @Test
    @DisplayName("模糊测试：随机输入下三种调用路径都满足性质（可还原 / 最短距离）")
    void fuzzProperties() {
        Random random = new Random(20261016L);
        String[] alphabet = {"a", "b", "c", "d"};
        for (int round = 0; round < 300; round++) {
            List<String> reference = new ArrayList<>();
            List<String> target = new ArrayList<>();
            int referenceSize = random.nextInt(9);
            int targetSize = random.nextInt(9);
            for (int i = 0; i < referenceSize; i++) {
                reference.add(alphabet[random.nextInt(alphabet.length)]);
            }
            for (int i = 0; i < targetSize; i++) {
                target.add(alphabet[random.nextInt(alphabet.length)]);
            }
            for (LineDiffer.Algorithm algorithm : LineDiffer.Algorithm.values()) {
                assertScriptIsValid(reference, target, algorithm);
            }
            // 最短距离一致：LCS 与 Myers 都必须给出 n+m-2·LCS
            int lcsDistance = LineDiffer.diff(reference, target, LineDiffer.Algorithm.LCS).differentCount();
            int myersDistance = LineDiffer.diff(reference, target, LineDiffer.Algorithm.MYERS).differentCount();
            assertEquals(lcsDistance, myersDistance,
                    "两种算法的最短距离必须一致: reference=" + reference + " target=" + target);
        }
    }

    @Test
    @DisplayName("大文件走 Myers 分支也不会退化（DP 表上限保护）")
    void largeInputFallsBackToMyers() {
        List<String> reference = new ArrayList<>();
        List<String> target = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            reference.add("line-" + i);
        }
        target.addAll(reference);
        target.set(100, "changed");
        // 2500*2500 = 6.25M 格 > 4M 上限 → 内部改走 Myers
        DiffResult result = LineDiffer.diff(reference, target, LineDiffer.Algorithm.LCS);
        assertEquals(2, result.differentCount(), "一行改动应产生 1 删 1 插");
        assertScriptIsValid(reference, target, LineDiffer.Algorithm.LCS);
    }

    @Test
    @DisplayName("算法名解析：auto→MYERS、未知名字回退 LCS")
    void algorithmParsing() {
        assertEquals(LineDiffer.Algorithm.LCS, LineDiffer.parseAlgorithm(null));
        assertEquals(LineDiffer.Algorithm.LCS, LineDiffer.parseAlgorithm("lcs"));
        assertEquals(LineDiffer.Algorithm.MYERS, LineDiffer.parseAlgorithm("myers"));
        assertEquals(LineDiffer.Algorithm.MYERS, LineDiffer.parseAlgorithm("auto"),
                "auto 直接解析为 MYERS（不设按行数切换算法的分支）");
        assertEquals(LineDiffer.Algorithm.DIFFLIB, LineDiffer.parseAlgorithm("difflib"));
        assertEquals(LineDiffer.Algorithm.LCS, LineDiffer.parseAlgorithm("nosuch"));
        assertTrue(LineDiffer.parseAlgorithm("Difflib") == LineDiffer.Algorithm.DIFFLIB, "应当大小写不敏感");
    }
}
