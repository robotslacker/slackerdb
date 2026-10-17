package org.slackerdb.dbcli.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 结果渲染的**字节级契约**：格式（table / vertical / csv）与值渲染（{@link CellRenderer}）。
 *
 * <p>这些文本会直接进 golden 比对（{@code --ref}），所以每一条都逐字节断言；换一个空格都算破坏契约。</p>
 */
class ResultRenderersTest {

    private static final List<String> HEADERS = List.of("id", "name");
    private static final List<String> TYPES = List.of("INTEGER", "VARCHAR");

    private static List<List<Object>> rows() {
        return List.of(
                List.of(1, "alice"),
                List.of(2, "bob"));
    }

    // ------------------------------------------------------------------ CSV

    @Test
    @DisplayName("CSV：带表头、逗号分隔、LF；--no-header 去掉第一行")
    void csvWithAndWithoutHeader() {
        RenderOptions withHeader = new RenderOptions(RenderOptions.Format.CSV, true, "<null>", 0);
        assertEquals(List.of("id,name", "1,alice", "2,bob"),
                ResultRenderers.render(withHeader, HEADERS, TYPES, rows()));

        RenderOptions noHeader = new RenderOptions(RenderOptions.Format.CSV, false, "<null>", 0);
        assertEquals(List.of("1,alice", "2,bob"),
                ResultRenderers.render(noHeader, HEADERS, TYPES, rows()));
    }

    @Test
    @DisplayName("CSV 转义：逗号/引号/换行加引号，内部引号写成两个")
    void csvQuotesWhenNeeded() {
        List<List<Object>> tricky = List.of(List.of(1, "a,b"), List.of(2, "he said \"hi\""),
                List.of(3, "line1\nline2"));
        RenderOptions options = new RenderOptions(RenderOptions.Format.CSV, true, "<null>", 0);

        assertEquals(List.of("id,name", "1,\"a,b\"", "2,\"he said \"\"hi\"\"\"", "3,\"line1\nline2\""),
                ResultRenderers.render(options, HEADERS, TYPES, tricky));
    }

    @Test
    @DisplayName("CSV 的 NULL 用 --null 的文本；默认 <null>")
    void csvUsesTheNullText() {
        List<List<Object>> withNull = List.of(java.util.Arrays.asList(1, null));

        assertEquals(List.of("id,name", "1,<null>"),
                ResultRenderers.render(new RenderOptions(RenderOptions.Format.CSV, true, "<null>", 0),
                        HEADERS, TYPES, withNull));
        assertEquals(List.of("id,name", "1,"),
                ResultRenderers.render(new RenderOptions(RenderOptions.Format.CSV, true, "", 0),
                        HEADERS, TYPES, withNull),
                "空的 NULL 文本就是一个空字段（CSV 里 a,,b 与 a,\"\",b 等价，无需加引号）");
    }

    @Test
    @DisplayName("CSV 不截断：--max-col-width 只作用于给人看的格式")
    void csvIsNeverTruncated() {
        List<List<Object>> longCell = List.of(List.of(1, "abcdefghij"));
        RenderOptions options = new RenderOptions(RenderOptions.Format.CSV, false, "<null>", 3);

        assertEquals(List.of("1,abcdefghij"),
                ResultRenderers.render(options, HEADERS, TYPES, longCell));
    }

    // ------------------------------------------------------------- vertical

    @Test
    @DisplayName("vertical：一条记录一个块，字段名左对齐，块间空行")
    void verticalFormat() {
        RenderOptions options = new RenderOptions(RenderOptions.Format.VERTICAL, true, "<null>", 0);

        assertEquals(List.of(
                        "-[ RECORD 1 ]",
                        "id   | 1",
                        "name | alice",
                        "",
                        "-[ RECORD 2 ]",
                        "id   | 2",
                        "name | bob"),
                ResultRenderers.render(options, HEADERS, TYPES, rows()));
    }

    @Test
    @DisplayName("vertical：NULL 文本原样（不截断），数据按显示宽度截断")
    void verticalNullAndTruncation() {
        List<List<Object>> data = List.of(java.util.Arrays.asList(1, null),
                List.of(2, "abcdefghij"));
        RenderOptions options = new RenderOptions(RenderOptions.Format.VERTICAL, true, "<null>", 4);

        assertEquals(List.of(
                        "-[ RECORD 1 ]",
                        "id   | 1",
                        "name | <null>",
                        "",
                        "-[ RECORD 2 ]",
                        "id   | 2",
                        "name | abcd…"),
                ResultRenderers.render(options, HEADERS, TYPES, data));
    }

    // ---------------------------------------------------------------- table

    @Test
    @DisplayName("table：默认与既有渲染完全一致（--format 默认值不能改变任何字节）")
    void tableDefaultsMatchTheLegacyRenderer() {
        RenderOptions options = RenderOptions.defaults();

        assertEquals(SqlTableRenderer.renderTab(HEADERS, TYPES, rows(), 0),
                ResultRenderers.render(options, HEADERS, TYPES, rows()));
    }

    @Test
    @DisplayName("table：--no-header 只省表头与分割线，边框与行号仍在；--null 与截断生效（NULL 文本不截断）")
    void tableOptions() {
        List<List<Object>> data = List.of(java.util.Arrays.asList(1, null));
        RenderOptions noHeader = new RenderOptions(RenderOptions.Format.TABLE, false, "<null>", 0);

        assertEquals(List.of(
                        "+--------+----+--------+",
                        "|      1 | 1  | <null> |",
                        "+--------+----+--------+"),
                ResultRenderers.render(noHeader, List.of("id", "name"), null, data));

        RenderOptions truncated = new RenderOptions(RenderOptions.Format.TABLE, false, "N/A", 3);
        assertEquals(List.of(
                        "+--------+----+------+",
                        "|      1 | 1  | abc… |",
                        "+--------+----+------+"),
                ResultRenderers.render(truncated, List.of("id", "name"), null,
                        List.of(java.util.Arrays.asList(1, "abcdef"))));
    }

    // ---------------------------------------------------------- CellRenderer

    @Test
    @DisplayName("CellRenderer：BigDecimal/Double 不用科学计数法，BigInteger 原样")
    void numbersArePlain() {
        assertEquals("10000000000", CellRenderer.render(new BigDecimal("1E+10")));
        assertEquals("1.50", CellRenderer.render(new BigDecimal("1.50")));
        assertEquals("10000000000", CellRenderer.render(1.0E10));
        assertEquals("123456789012345678901234567890",
                CellRenderer.render(new BigInteger("123456789012345678901234567890")));
    }

    @Test
    @DisplayName("CellRenderer：时间按固定格式；带时区的归一为 UTC 并带 Z")
    void temporalsAreStable() {
        assertEquals("2026-10-18 09:30:01",
                CellRenderer.render(LocalDateTime.of(2026, 10, 18, 9, 30, 1)));
        assertEquals("2026-10-18 09:30:01.250",
                CellRenderer.render(LocalDateTime.of(2026, 10, 18, 9, 30, 1, 250_000_000)));
        assertEquals("2026-10-18",
                CellRenderer.render(LocalDate.of(2026, 10, 18)));
        assertEquals("2026-10-18 09:30:01Z",
                CellRenderer.render(Instant.parse("2026-10-18T09:30:01Z")));
        assertEquals("2026-10-18 01:30:01Z",
                CellRenderer.render(OffsetDateTime.of(2026, 10, 18, 9, 30, 1, 0,
                        ZoneOffset.ofHours(8))),
                "带时区的值归一为 UTC");
    }

    @Test
    @DisplayName("CellRenderer：byte[] 打十六进制与长度，不出现 [B@")
    void bytesRenderAsHex() {
        String text = CellRenderer.render("ab".getBytes(StandardCharsets.UTF_8));
        assertEquals("0x6162(2 bytes)", text);
    }

    @Test
    @DisplayName("CellRenderer：截断按显示宽度（CJK 算两列）")
    void truncationCountsDisplayColumns() {
        assertEquals("abc…", CellRenderer.truncate("abcdef", 3));
        assertEquals("中文", CellRenderer.truncate("中文", 4), "刚好放得下就不截");
        assertEquals("中…", CellRenderer.truncate("中文", 3));
        assertEquals("abcdef", CellRenderer.truncate("abcdef", 0), "0 = 不截断");
    }
}
