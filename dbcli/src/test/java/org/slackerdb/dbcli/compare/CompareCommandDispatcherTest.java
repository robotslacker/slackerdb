package org.slackerdb.dbcli.compare;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbcli.common.CommandOutcome;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CompareCommandDispatcher} 的契约测试（M2）：七个 action、选项/规则的累积状态、
 * 四类错误文案与非 UTF-8 编码拒绝。
 *
 * <p>IR 形状照 {@code SqlIrVisitor.visitCompare} 的产出手写（{@code action}" + " {@code compareOptions}/
 * {@code source}/{@code target}/{@code targetFile}/{@code referenceFile}），不依赖 ANTLR。</p>
 *
 * <p><b>四类错误文案</b>：{@code ERROR: File <f> does not exist!}、{@code Unknown compare algorithm [ZZZ]}、
 * {@code unknown compare option [bogus]} 在下面各有用例；第四类
 * {@code Missed line number. Bad compare result. [<row>]} 由 {@link CompareReporter#reassemble} 抛出
 * （本进程自己组装报告行，IR 层面无法喂进畸形行），其逐字断言在
 * {@code CompareReporterTest#malformedReportLine}，分派器只负责把它转成 {@link CommandOutcome.Error}。</p>
 */
class CompareCommandDispatcherTest {

    private static final List<String> WORK = List.of("Hello", "ChinA", "Russia", "America");
    private static final List<String> REF = List.of("Hello", "China", "America", "France");
    private static final String CONTRACT_DIF =
            "      1 Hello\r\n      2 ChinA\r\n-     3 Russia\r\n      4 America\r\n+     4 France\r\n";

    private static Map<String, Object> ir(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put(String.valueOf(pairs[index]), pairs[index + 1]);
        }
        return map;
    }

    private static Path write(Path dir, String name, List<String> lines) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        return file;
    }

    private static String firstError(List<CommandOutcome> outcomes) {
        for (CommandOutcome outcome : outcomes) {
            if (outcome instanceof CommandOutcome.Error error) {
                return error.message();
            }
        }
        return null;
    }

    private static CommandOutcome.Table firstTable(List<CommandOutcome> outcomes) {
        for (CommandOutcome outcome : outcomes) {
            if (outcome instanceof CommandOutcome.Table table) {
                return table;
            }
        }
        return null;
    }

    private static List<String> statusTexts(List<CommandOutcome> outcomes) {
        List<String> texts = new ArrayList<>();
        for (CommandOutcome outcome : outcomes) {
            if (outcome instanceof CommandOutcome.Status status) {
                texts.add(status.text());
            }
        }
        return texts;
    }

    private static Map<String, Object> compareIr() {
        return ir("action", "compare", "targetFile", "work.txt", "referenceFile", "ref.txt");
    }

    // ------------------------------------------------------------------ 选项与规则的累积

    @Test
    @DisplayName("set 是累加：只覆盖给到的键，之前的 SET 不被清掉")
    void setAccumulates(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);

        assertEquals(List.of(new CommandOutcome.Status(null)),
                dispatcher.execute(ir("action", "set", "compareOptions", ir("case", true))));
        assertTrue(dispatcher.options().caseSensitive());

        dispatcher.execute(ir("action", "set", "compareOptions", ir("mask", true, "algorithm", "myers")));
        assertTrue(dispatcher.options().caseSensitive(), "上一次 SET 的 case 仍然生效（set 累加）");
        assertTrue(dispatcher.options().mask());
        assertEquals("myers", dispatcher.options().algorithm());

        // trim 名实相符：SET TRIM ⇒ 剥离首尾空白
        dispatcher.execute(ir("action", "set", "compareOptions", ir("trim", true)));
        assertTrue(dispatcher.options().ignoreHeadTailBlank(), "IR trim=true（SET TRIM）⇒ 剥离首尾空白");
    }

    @Test
    @DisplayName("reset：8 个选项回默认值 + 清空所有 mask/skip 规则，输出一条无状态结果")
    void resetClearsEverything(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        dispatcher.execute(ir("action", "set", "compareOptions", ir("case", true, "output", List.of("diffFile"))));
        dispatcher.execute(ir("action", "skip", "source", "cc*dd"));
        dispatcher.execute(ir("action", "mask", "source", "\"ee ff\"", "target", "\"hh kk\""));

        assertEquals(List.of(new CommandOutcome.Status(null)), dispatcher.execute(ir("action", "reset")));
        assertFalse(dispatcher.options().caseSensitive());
        assertEquals(List.of("console"), dispatcher.options().output());
        assertEquals(0, dispatcher.rules().skipRuleCount(), "RESET 清空 skip 规则");
        assertEquals(0, dispatcher.rules().maskRuleCount(), "RESET 清空 mask 规则");
    }

    @Test
    @DisplayName("skip 去重 / noskip 删除；mask 同一 source 保留第一次 / nomask 删除")
    void rulesAccumulate(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);

        dispatcher.execute(ir("action", "skip", "source", "cc*dd"));
        dispatcher.execute(ir("action", "skip", "source", "cc*dd"));
        assertEquals(1, dispatcher.rules().skipRuleCount(), "skip 去重");
        dispatcher.execute(ir("action", "noskip", "source", "cc*dd"));
        assertEquals(0, dispatcher.rules().skipRuleCount());

        // 决策 20：MASKLINE 的语义就是"把 source 匹配到的内容换成 target"，分派器会把
        // source/target 的引号剥掉（期望值里就没有引号了）
        dispatcher.execute(ir("action", "mask", "source", "\"ee ff\"", "target", "\"hh kk\""));
        dispatcher.execute(ir("action", "mask", "source", "\"ee ff\"", "target", "\"zz zz\""));
        assertEquals(1, dispatcher.rules().maskRuleCount());
        assertEquals("ee ff", dispatcher.rules().maskRules().get(0).source(), "引号被剥掉");
        assertEquals("hh kk", dispatcher.rules().maskRules().get(0).target(), "重复声明保留第一次");
        assertEquals("hh kk", dispatcher.rules().applyMask("ee ff"),
                "规则真的生效：ee ff → hh kk");
        dispatcher.execute(ir("action", "nomask", "source", "\"ee ff\""));
        assertEquals(0, dispatcher.rules().maskRuleCount());
    }

    @Test
    @DisplayName("非法正则：给出可读错误（不静默判为不匹配；决策 20）")
    void invalidPatternIsReported(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        assertEquals("invalid pattern [[]: Unclosed character class",
                firstError(dispatcher.execute(ir("action", "skip", "source", "["))));
        assertEquals(0, dispatcher.rules().skipRuleCount(), "非法规则不入集合");
    }

    // ------------------------------------------------------------------ SET 打印（契约 docs/dbcli-compare-spec.md §6.1）

    @Test
    @DisplayName("SET 无参：打印当前设置 + Skiplines/Masklines 三张表（标题用 Status 行表示）")
    void setWithoutOptionsPrintsSettings(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        List<CommandOutcome> settings = dispatcher.execute(ir("action", "set", "compareOptions", ir()));

        assertEquals("Current compare settings:", ((CommandOutcome.Status) settings.get(0)).text());
        CommandOutcome.Table options = (CommandOutcome.Table) settings.get(1);
        assertEquals(List.of("Option", "Current value", "Default value"), options.headers());
        // 与规范 §6.1 的样例有两处刻意不同，依据如下（决策 20：语义正确 + 可解释）：
        //   output 行恒为列表形态：本实现的 CompareOptions 把 output 统一建模成 list，
        //   故默认值是 ['console'] 而不是 console（不复制"初值是字符串、SET 之后变列表"的类型不稳定）。
        //   algorithm 行是 auto/auto，与规范样例的 auto/AUTO 只差大小写：本实现没有
        //   COMPARE_DEFAULT_METHOD 这个配置项——决策 16 不做配置文件——默认值就是 auto。
        //   trim 行是 True/True：默认剥离首尾空白，开关名与字段名同义。
        assertEquals(List.of(
                List.<Object>of("algorithm", "auto", "auto"),
                List.<Object>of("output", "['console']", "['console']"),
                List.<Object>of("mask", "False", "False"),
                List.<Object>of("case", "False", "False"),
                List.<Object>of("igblank", "False", "False"),
                List.<Object>of("trim", "True", "True"),
                List.<Object>of("workEncoding", "utf-8", "utf-8"),
                List.<Object>of("refEncoding", "utf-8", "utf-8")), options.rows());
        assertEquals(2, settings.size(), "没有规则时不打印 Skiplines/Masklines");

        dispatcher.execute(ir("action", "set", "compareOptions", ir("output", List.of("console", "diffFile"))));
        dispatcher.execute(ir("action", "skip", "source", "cc*dd"));
        dispatcher.execute(ir("action", "mask", "source", "\"ee ff\"", "target", "\"hh kk\""));
        List<CommandOutcome> full = dispatcher.execute(ir("action", "set"));

        assertEquals(6, full.size(), "选项表 + Skiplines + Masklines（各带一行标题）");
        assertEquals("output", ((CommandOutcome.Table) full.get(1)).rows().get(1).get(0));
        // 列表的显示形态（规范 §6.1 的 Current value 列）
        assertEquals("['console', 'diffFile']", ((CommandOutcome.Table) full.get(1)).rows().get(1).get(1));
        assertEquals("Skiplines:", ((CommandOutcome.Status) full.get(2)).text());
        assertEquals(List.of(List.<Object>of("cc*dd")), ((CommandOutcome.Table) full.get(3)).rows());
        assertEquals(List.of("SkipPattern"), ((CommandOutcome.Table) full.get(3)).headers());
        assertEquals("Masklines:", ((CommandOutcome.Status) full.get(4)).text());
        // 决策 20：引号已在登记时剥掉（MASKLINE 的 source/target 就是去引号后的正则）
        assertEquals(List.<Object>of("ee ff", "hh kk"), ((CommandOutcome.Table) full.get(5)).rows().get(0));
    }

    @Test
    @DisplayName("未知 compare 选项：先报未知、再输出空结果；已处理的合法键仍然生效（部分生效语义）")
    void unknownCompareOption(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        List<CommandOutcome> outcomes = dispatcher.execute(
                ir("action", "set", "compareOptions", ir("case", true, "bogus", "1")));

        assertEquals(new CommandOutcome.Error("unknown compare option [bogus]"), outcomes.get(0));
        assertEquals(new CommandOutcome.Status(null), outcomes.get(1));
        assertTrue(dispatcher.options().caseSensitive(), "bogus 之前的合法键已经生效");
    }

    // ------------------------------------------------------------------ compare

    @Test
    @DisplayName("compare：console rows + .dif + .html；相对路径基于构造时的工作目录（契约 §8）")
    void compareWritesReports(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", REF);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        dispatcher.execute(ir("action", "set",
                "compareOptions", ir("output", List.of("console", "diffFile", "htmlFile"))));

        List<CommandOutcome> outcomes = dispatcher.execute(compareIr());
        assertEquals(2, outcomes.size(), "差异表 + 状态行");
        CommandOutcome.Table table = (CommandOutcome.Table) outcomes.get(0);
        assertEquals(List.of("#", "work line#", "ref line#", "content"), table.headers());
        assertEquals(List.of(
                List.<Object>of("-", "     3", "", "Russia"),
                List.<Object>of("+", "", "     4", "France")), table.rows());
        assertEquals(new CommandOutcome.Status("Compare failed."), outcomes.get(1),
                "Compare failed. 不是 error（errorCode 记 0）");

        // 相对路径 work.txt 落在 workingDirectory 里，故 .dif/.html 也在那里（不是 JVM 的 cwd）
        assertEquals(CONTRACT_DIF, Files.readString(dir.resolve("work.dif"), StandardCharsets.UTF_8));
        assertTrue(Files.exists(dir.resolve("work.html")));
    }

    @Test
    @DisplayName("两侧相同：只有一条 Compare successful. 状态行，且不写 .dif/.html")
    void compareSuccess(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", WORK);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        dispatcher.execute(ir("action", "set", "compareOptions", ir("output", List.of("console", "diffFile"))));

        assertEquals(List.of(new CommandOutcome.Status("Compare successful.")), dispatcher.execute(compareIr()));
        assertFalse(Files.exists(dir.resolve("work.dif")));
    }

    @Test
    @DisplayName("未选 console：差异表是**空行列表**、表头仍在（契约 §6.5）")
    void compareWithoutConsole(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", REF);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        dispatcher.execute(ir("action", "set", "compareOptions", ir("output", List.of("diffFile"))));

        List<CommandOutcome> outcomes = dispatcher.execute(compareIr());
        CommandOutcome.Table table = (CommandOutcome.Table) outcomes.get(0);
        assertEquals(List.of("#", "work line#", "ref line#", "content"), table.headers());
        assertEquals(List.of(), table.rows(), "未选 console 时 rows 是空列表，不是 null");
        assertEquals(new CommandOutcome.Status("Compare failed."), outcomes.get(1));
    }

    @Test
    @DisplayName("同一行 _COMPARE 上临时指定 OUTPUT 生效（用本次请求的选项快照，不读累计状态）")
    void perRequestOutputWins(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", REF);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        dispatcher.execute(ir("action", "set", "compareOptions", ir("output", List.of("diffFile"))));

        List<CommandOutcome> outcomes = dispatcher.execute(ir("action", "compare", "targetFile", "work.txt",
                "referenceFile", "ref.txt", "compareOptions", ir("output", List.of("console"))));

        assertEquals(2, outcomes.size(), "本行指定 console ⇒ 有差异表");
        assertEquals(2, ((CommandOutcome.Table) outcomes.get(0)).rows().size());
        assertFalse(Files.exists(dir.resolve("work.dif")), "本行没要 diffFile ⇒ 不该写文件");
    }

    @Test
    @DisplayName("本行 MASK：是一次性选项，不污染累计状态（用的是当前选项的副本）")
    void perRequestOptionsDoNotLeak(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", List.of("id=2 ts=999"));
        write(dir, "ref.txt", List.of("id=\\d+ ts=\\d+"));
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);

        assertEquals(List.of(new CommandOutcome.Status("Compare successful.")), dispatcher.execute(
                ir("action", "compare", "targetFile", "work.txt", "referenceFile", "ref.txt",
                        "compareOptions", ir("mask", true))), "开 mask 后参考行当正则，两边相等");
        assertFalse(dispatcher.options().mask(), "一次性选项不进累计状态");
        assertEquals(new CommandOutcome.Status("Compare failed."), dispatcher.execute(compareIr()).get(1),
                "没有 mask 时这两行不相等");
    }

    // ------------------------------------------------------------------ 四类错误文案

    @Test
    @DisplayName("文件不存在：ERROR: File <f> does not exist!（先 targetFile 后 referenceFile；引号不剥离）")
    void missingFiles(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", REF);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);

        assertEquals(List.of(new CommandOutcome.Error("ERROR: File nosuchwork.txt does not exist!")),
                dispatcher.execute(ir("action", "compare", "targetFile", "nosuchwork.txt",
                        "referenceFile", "ref.txt")));
        assertEquals("ERROR: File nosuchref.txt does not exist!", firstError(dispatcher.execute(
                ir("action", "compare", "targetFile", "work.txt", "referenceFile", "nosuchref.txt"))));
        assertEquals("ERROR: File nosuchwork.txt does not exist!", firstError(dispatcher.execute(
                ir("action", "compare", "targetFile", "nosuchwork.txt", "referenceFile", "nosuchref.txt"))),
                "两个都不存在时报第 1 个");
        // 规范 §8：引号是路径的一部分、不会被剥离，因此同样报文件不存在
        assertEquals("ERROR: File \"work.txt\" does not exist!", firstError(dispatcher.execute(
                ir("action", "compare", "targetFile", "\"work.txt\"", "referenceFile", "ref.txt"))));
    }

    @Test
    @DisplayName("未知算法：Unknown compare algorithm [<大写>]（先查文件、再按大写名分派算法）")
    void unknownAlgorithm(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", REF);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);

        assertEquals(new CommandOutcome.Error("Unknown compare algorithm [ZZZ]"), dispatcher.execute(
                ir("action", "compare", "targetFile", "work.txt", "referenceFile", "ref.txt",
                        "compareOptions", ir("algorithm", "ZZZ"))).get(0));
        // 累计状态里写坏也一样；大小写无关地报大写
        dispatcher.execute(ir("action", "set", "compareOptions", ir("algorithm", "zzz")));
        assertEquals("Unknown compare algorithm [ZZZ]", firstError(dispatcher.execute(compareIr())));
        // 四个合法名（含 AUTO）不报错
        for (String algorithm : List.of("auto", "lcs", "myers", "difflib")) {
            dispatcher.execute(ir("action", "set", "compareOptions", ir("algorithm", algorithm)));
            assertEquals(new CommandOutcome.Status("Compare failed."),
                    dispatcher.execute(compareIr()).get(1), algorithm + " 应当被接受");
        }
    }

    // ------------------------------------------------------------------ 决策 19

    @Test
    @DisplayName("决策 19：非 UTF-8 编码在 set 与 compare 两处都被明确拒绝，改回 UTF-8 能恢复")
    void nonUtf8EncodingRejected(@TempDir Path dir) throws IOException {
        write(dir, "work.txt", WORK);
        write(dir, "ref.txt", REF);
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);

        List<CommandOutcome> outcomes = dispatcher.execute(
                ir("action", "set", "compareOptions", ir("workEncoding", "GBK")));
        assertEquals(new CommandOutcome.Error("dbcli only supports UTF-8, but compare option [workEncoding] = [GBK]"
                + " was requested (decision 19)."), outcomes.get(0));
        assertEquals(new CommandOutcome.Status(null), outcomes.get(1), "报错之后仍然输出空结果");
        assertEquals("dbcli only supports UTF-8, but compare option [workEncoding] = [GBK]"
                + " was requested (decision 19).", firstError(dispatcher.execute(compareIr())),
                "累计状态里的非 UTF-8 在 compare 时同样拒绝（不会按 UTF-8 读成乱码还报成功）");

        // 本行一次性指定也一样（先 reset 清掉累计的 GBK，才能单独验 refEncoding）
        dispatcher.execute(ir("action", "reset"));
        assertEquals("dbcli only supports UTF-8, but compare option [refEncoding] = [gb18030]"
                + " was requested (decision 19).", firstError(dispatcher.execute(
                ir("action", "compare", "targetFile", "work.txt", "referenceFile", "ref.txt",
                        "compareOptions", ir("refEncoding", "gb18030")))));

        // 改回 UTF-8（含 utf8 简写）不再报错，compare 也能正常跑
        assertEquals(List.of(new CommandOutcome.Status(null)), dispatcher.execute(
                ir("action", "set", "compareOptions", ir("workEncoding", "utf-8", "refEncoding", "utf8"))));
        assertEquals(new CommandOutcome.Status("Compare failed."), dispatcher.execute(compareIr()).get(1));
    }

    // ------------------------------------------------------------------ 其它

    @Test
    @DisplayName("未知 action：明确报错（不静默什么都不输出；与 _SSH 分派器一致）")
    void unknownAction(@TempDir Path dir) {
        CompareCommandDispatcher dispatcher = new CompareCommandDispatcher(dir);
        assertEquals(List.of(new CommandOutcome.Error("Unsupported compare action [bogus]")),
                dispatcher.execute(ir("action", "bogus")));
    }
}
