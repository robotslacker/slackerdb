package org.slackerdb.dbcli.sql;

/**
 * 结果输出的格式选项（{@code --format} 家族）。
 *
 * <p>这些选项只影响**怎么打印**，不影响查询与数据本身：同一个脚本换一个格式，数据库看到的东西完全相同。</p>
 *
 * @param format      输出格式（默认 {@link Format#TABLE}）
 * @param header      是否打印表头（{@code --no-header} 关闭；竖排本身没有表头行，忽略此位）
 * @param nullText    NULL 的显示文本（默认 {@code <null>}）
 * @param maxColWidth 单元格最大显示宽度（0 = 不限；**只作用于给人看的格式**（table / vertical）——
 *                    CSV 是导出格式，截断会毁数据）
 */
public record RenderOptions(Format format, boolean header, String nullText, int maxColWidth) {

    /** 输出格式：三种。 */
    public enum Format {
        /** 今天的默认表格（带边框与行号列）。 */
        TABLE,
        /** 竖排：一行一条记录（psql 的 {@code \x} 风格），适合宽表。 */
        VERTICAL,
        /** RFC4180 子集的 CSV（逗号分隔、必要处加引号、LF 行尾）。 */
        CSV
    }

    /** 默认：今天的表格、带表头、{@code <null>}、不截断。 */
    public static RenderOptions defaults() {
        return new RenderOptions(Format.TABLE, true, "<null>", 0);
    }

    /**
     * 解析 {@code --format} 的取值（大小写不敏感）。
     *
     * @throws IllegalArgumentException 不认识的格式（调用方转成用法错误，并给出合法取值）
     */
    public static Format parseFormat(String value) {
        if (value == null || value.isBlank()) {
            return Format.TABLE;
        }
        return switch (value.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "table" -> Format.TABLE;
            case "vertical" -> Format.VERTICAL;
            case "csv" -> Format.CSV;
            default -> throw new IllegalArgumentException(value);
        };
    }

    /** 所有合法格式名（错误提示用）。 */
    public static String validFormats() {
        return "table|vertical|csv";
    }
}
