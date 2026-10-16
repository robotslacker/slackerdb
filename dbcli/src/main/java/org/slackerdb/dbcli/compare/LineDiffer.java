package org.slackerdb.dbcli.compare;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;

/**
 * 行级差分算法。
 *
 * <p>三种算法名与 {@code SET ALGORITHM LCS|MYERS|DIFFLIB} 对应；就"最终编辑脚本"而言，
 * {@link Algorithm#LCS} 与 {@link Algorithm#MYERS} 是**同一语义的两种实现**（最短编辑脚本），
 * 差别在复杂度：LCS 是 O(n·m) 时间/空间的动态规划，Myers 是 O((n+m)·d) 的贪心（差异少时快得多）。
 * {@link Algorithm#DIFFLIB} 保留算法名，用 LCS 实现（Java 没有标准库级的 SequenceMatcher 等价物）。</p>
 *
 * <p><b>相等语义是参数</b>（{@link BiPredicate}）：{@code _COMPARE} 需要"参考行当正则"这种
 * 非对称比较，所以算法本身不假设 {@code String.equals}。默认重载用整串相等。</p>
 *
 * <p>大文件保护：LCS 的 DP 表在 n·m 过大时会被拒绝（改用 Myers），避免测试机 OOM。</p>
 */
public final class LineDiffer {

    /** LCS 动态规划允许的最大矩阵规模（约 4M 格 ≈ 16MB int）。 */
    private static final long MAX_DP_CELLS = 4_000_000L;

    public enum Algorithm {
        LCS,
        MYERS,
        DIFFLIB
    }

    private LineDiffer() {
    }

    public static Algorithm parseAlgorithm(String name) {
        if (name == null) {
            return Algorithm.LCS;
        }
        return switch (name.toLowerCase(java.util.Locale.ROOT)) {
            // AUTO 直接选 MYERS：MYERS 尊重 mask/case/trim，且在大小输入上都比 LCS 省内存；
            // 不设"超过阈值就换算法"的分支，避免同一份输入因行数不同而改变比对结果
            case "auto", "myers" -> Algorithm.MYERS;
            case "difflib" -> Algorithm.DIFFLIB;
            default -> Algorithm.LCS;
        };
    }

    /** 用整串相等比较。 */
    public static DiffResult diff(List<String> reference, List<String> target, Algorithm algorithm) {
        return diff(reference, target, algorithm, String::equals);
    }

    /**
     * 计算差分。
     *
     * @param reference 参考侧行
     * @param target    目标侧行
     * @param algorithm 算法
     * @param equal     相等判定：{@code test(referenceLine, targetLine)}；参考侧在前（mask 需要这个方向）
     */
    public static DiffResult diff(List<String> reference, List<String> target, Algorithm algorithm,
                                  BiPredicate<String, String> equal) {
        if (algorithm == Algorithm.MYERS) {
            return myers(reference, target, equal);
        }
        long cells = (long) reference.size() * (long) target.size();
        if (cells > MAX_DP_CELLS) {
            return myers(reference, target, equal);
        }
        return lcs(reference, target, equal);
    }

    // ------------------------------------------------------------------ LCS

    /** 经典 LCS 动态规划 + 回溯。 */
    static DiffResult lcs(List<String> reference, List<String> target, BiPredicate<String, String> equal) {
        int n = reference.size();
        int m = target.size();
        int[][] lcsLength = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                if (equal.test(reference.get(i), target.get(j))) {
                    lcsLength[i][j] = lcsLength[i + 1][j + 1] + 1;
                } else {
                    lcsLength[i][j] = Math.max(lcsLength[i + 1][j], lcsLength[i][j + 1]);
                }
            }
        }
        List<DiffResult.Operation> operations = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (equal.test(reference.get(i), target.get(j))) {
                operations.add(new DiffResult.Operation(DiffResult.Kind.EQUAL, i + 1, j + 1, reference.get(i)));
                i++;
                j++;
            } else if (lcsLength[i + 1][j] >= lcsLength[i][j + 1]) {
                operations.add(new DiffResult.Operation(DiffResult.Kind.DELETE, i + 1, -1, reference.get(i)));
                i++;
            } else {
                operations.add(new DiffResult.Operation(DiffResult.Kind.INSERT, -1, j + 1, target.get(j)));
                j++;
            }
        }
        while (i < n) {
            operations.add(new DiffResult.Operation(DiffResult.Kind.DELETE, i + 1, -1, reference.get(i)));
            i++;
        }
        while (j < m) {
            operations.add(new DiffResult.Operation(DiffResult.Kind.INSERT, -1, j + 1, target.get(j)));
            j++;
        }
        return new DiffResult(operations);
    }

    // ------------------------------------------------------------------ Myers

    /**
     * Myers 的 O((n+m)·d) 贪心算法（带轨迹回溯）。
     *
     * <p>实现要点：{@code v[k]} 记录对角线 k 上走到的最远 x；每一轮 d 保存 {@code v} 的快照，
     * 回溯时按快照反推出编辑脚本。</p>
     */
    static DiffResult myers(List<String> reference, List<String> target, BiPredicate<String, String> equal) {
        int n = reference.size();
        int m = target.size();
        int max = n + m;
        if (max == 0) {
            return new DiffResult(new ArrayList<>());
        }
        List<int[]> trace = new ArrayList<>();
        int[] v = new int[2 * max + 1];
        int offset = max;
        int foundD = -1;
        for (int d = 0; d <= max; d++) {
            int[] snapshot = v.clone();
            trace.add(snapshot);
            for (int k = -d; k <= d; k += 2) {
                int x;
                if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    x = v[offset + k + 1];
                } else {
                    x = v[offset + k - 1] + 1;
                }
                int y = x - k;
                while (x < n && y < m && equal.test(reference.get(x), target.get(y))) {
                    x++;
                    y++;
                }
                v[offset + k] = x;
                if (x >= n && y >= m) {
                    foundD = d;
                    break;
                }
            }
            if (foundD >= 0) {
                break;
            }
        }
        // 回溯：从 (n, m) 沿轨迹倒推
        List<DiffResult.Operation> reverse = new ArrayList<>();
        int x = n;
        int y = m;
        for (int d = foundD; d > 0; d--) {
            int[] previous = trace.get(d);
            int k = x - y;
            int previousK;
            if (k == -d || (k != d && previous[offset + k - 1] < previous[offset + k + 1])) {
                previousK = k + 1;
            } else {
                previousK = k - 1;
            }
            int previousX = previous[offset + previousK];
            int previousY = previousX - previousK;
            // 先记录"走过的对角线"（相等行）
            while (x > previousX && y > previousY) {
                reverse.add(new DiffResult.Operation(DiffResult.Kind.EQUAL, x, y, reference.get(x - 1)));
                x--;
                y--;
            }
            if (x == previousX) {
                // 向下走 = 插入 target 的一行
                reverse.add(new DiffResult.Operation(DiffResult.Kind.INSERT, -1, y, target.get(y - 1)));
                y--;
            } else {
                // 向右走 = 删除 reference 的一行
                reverse.add(new DiffResult.Operation(DiffResult.Kind.DELETE, x, -1, reference.get(x - 1)));
                x--;
            }
        }
        while (x > 0 && y > 0 && equal.test(reference.get(x - 1), target.get(y - 1))) {
            reverse.add(new DiffResult.Operation(DiffResult.Kind.EQUAL, x, y, reference.get(x - 1)));
            x--;
            y--;
        }
        while (x > 0) {
            reverse.add(new DiffResult.Operation(DiffResult.Kind.DELETE, x, -1, reference.get(x - 1)));
            x--;
        }
        while (y > 0) {
            reverse.add(new DiffResult.Operation(DiffResult.Kind.INSERT, -1, y, target.get(y - 1)));
            y--;
        }
        java.util.Collections.reverse(reverse);
        return new DiffResult(reverse);
    }
}
