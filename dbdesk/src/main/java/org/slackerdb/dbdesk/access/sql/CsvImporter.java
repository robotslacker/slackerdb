package org.slackerdb.dbdesk.access.sql;

import org.slackerdb.dbdesk.access.JdbcDrivers;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * CSV → 表 导入（AP 库最常见的落地方式）。
 *
 * <p>设计取舍：</p>
 * <ul>
 *   <li><b>流式读、批量写</b>：一行一行解析、攒满 {@code batchSize} 行就 {@code executeBatch}，
 *       内存只跟批大小有关；</li>
 *   <li><b>错误分两种策略</b>：{@code stopOnError=true} 立刻停（默认，适合"要么全进要么不进"）；
 *       否则跳过坏行继续，并把前 N 条错误带回给界面；</li>
 *   <li><b>整批一个事务</b>：提交由调用方控制（这里默认自动提交，按批提交，失败只丢当前批）；</li>
 *   <li><b>可取消</b>：{@code cancelled} 在每批之间检查，取消后已经写入的批次保留（界面要如实说明）。</li>
 * </ul>
 *
 * <p>CSV 解析是自己写的 RFC 4180 子集：支持引号包裹、双引号转义、字段内换行、CRLF/LF。
 * 不引第三方库，是因为规则就这么多，而依赖越少这个模块越好移植。</p>
 */
public final class CsvImporter {

    /** 解析/写入选项。 */
    public record Options(char delimiter, boolean header, String nullText, int batchSize,
                          boolean stopOnError, Charset charset) {

        public static Options defaults() {
            return new Options(',', true, "", 1_000, true, StandardCharsets.UTF_8);
        }
    }

    /** 一条坏行。 */
    public record RowError(long line, String message) {
    }

    /** 导入结果。 */
    public record ImportResult(long imported, long failed, long elapsedMillis, boolean cancelled,
                               List<RowError> errors) {

        public static ImportResult empty() {
            return new ImportResult(0, 0, 0, false, List.of());
        }
    }

    private static final int MAX_ERRORS_KEPT = 20;

    private CsvImporter() {
    }

    /**
     * 把 CSV 导入到 {@code table} 的 {@code targetColumns}（按位置对应）。
     *
     * @param targetColumns 目标列名，顺序与 CSV 列一致；{@code null} 的项表示忽略该 CSV 列
     */
    public static ImportResult importInto(String jdbcUrl, String table, List<String> targetColumns,
                                          Path csv, Options options, BooleanSupplier cancelled)
            throws SQLException, IOException {
        JdbcDrivers.ensureLoaded();
        long start = System.nanoTime();
        long imported = 0;
        long failed = 0;
        boolean wasCancelled = false;
        List<RowError> errors = new ArrayList<>();

        try (Connection connection = DriverManager.getConnection(jdbcUrl, "", "");
             BufferedReader reader = new BufferedReader(Files.newBufferedReader(csv, options.charset()))) {

            List<Integer> mapped = new ArrayList<>();
            for (int i = 0; i < targetColumns.size(); i++) {
                if (targetColumns.get(i) != null && !targetColumns.get(i).isBlank()) {
                    mapped.add(i);
                }
            }
            if (mapped.isEmpty()) {
                throw new IllegalArgumentException("至少要映射一列");
            }

            String insertSql = "INSERT INTO " + table + " ("
                    + String.join(", ", mapped.stream().map(targetColumns::get).toList())
                    + ") VALUES (" + String.join(", ", java.util.Collections.nCopies(mapped.size(), "?")) + ")";

            CsvReader csvReader = new CsvReader(reader, options.delimiter());
            List<String> row = csvReader.next(); // 表头（或第一行数据）
            if (options.header() && row != null) {
                row = csvReader.next();
            }

            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(insertSql)) {
                int pending = 0;
                long line = options.header() ? 2 : 1;
                while (row != null) {
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        wasCancelled = true;
                        break;
                    }
                    try {
                        for (int i = 0; i < mapped.size(); i++) {
                            int csvIndex = mapped.get(i);
                            String raw = csvIndex < row.size() ? row.get(csvIndex) : null;
                            statement.setObject(i + 1, toValue(raw, options));
                        }
                        // 逐行执行，**不用 addBatch**：① 批量执行时错误要等 executeBatch 才暴露，
                        // 拿不到"第几行错"；② autocommit 下 JDBC 批量本身不是原子的（坏值之前的好行会先提交）。
                        // 逐行才能精确定位、精确跳过，也让 stopOnError 能走单事务。
                        // （服务端批处理曾有一条"坏值导致连接被静默关闭"的缺陷，已在 2026-10-22 修复，
                        //   见 dbdesk-docs/pgwire-batch-eof-analysis.md；这里的取舍与那个缺陷无关。）
                        imported += statement.executeUpdate();
                        pending++;
                        if (!options.stopOnError()) {
                            // 跳过模式：每行独立提交 —— 坏行只丢它自己，不会连累同批的好行
                            connection.commit();
                            pending = 0;
                        } else if (pending >= Math.max(1, options.batchSize())) {
                            // 严格模式：按批提交（但仍在同一个"出错就整体回滚"的语义下由调用方决定）
                            connection.commit();
                            pending = 0;
                        }
                    } catch (Exception e) {
                        failed++;
                        if (errors.size() < MAX_ERRORS_KEPT) {
                            errors.add(new RowError(line, messageOf(e)));
                        }
                        if (options.stopOnError()) {
                            connection.rollback();
                            throw new SQLException("第 " + line + " 行导入失败：" + messageOf(e), e);
                        }
                        // 跳过模式：本行已失败，没有未提交的"好行"要救（每行都已提交）
                        safeRollback(connection);
                        pending = 0;
                    }
                    row = csvReader.next();
                    line++;
                }
                if (pending > 0) {
                    connection.commit();
                }
            } catch (SQLException | RuntimeException e) {
                safeRollback(connection);
                throw e;
            }
        }

        long elapsed = (System.nanoTime() - start) / 1_000_000;
        return new ImportResult(imported, failed, elapsed, wasCancelled, List.copyOf(errors));
    }

    /** 预览：返回表头（若有）与前 {@code limit} 行，供映射界面用。 */
    public static List<List<String>> preview(Path csv, Options options, int limit) throws IOException {
        List<List<String>> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(Files.newBufferedReader(csv, options.charset()))) {
            CsvReader csvReader = new CsvReader(reader, options.delimiter());
            List<String> row;
            while (rows.size() < limit && (row = csvReader.next()) != null) {
                rows.add(List.copyOf(row));
            }
        }
        return rows;
    }

    // ========== 内部 ==========

    private static long flush(PreparedStatement statement) throws SQLException {
        int[] results = statement.executeBatch();
        long ok = 0;
        for (int r : results) {
            if (r >= 0 || r == java.sql.Statement.SUCCESS_NO_INFO) {
                ok++;
            }
        }
        return ok;
    }

    private static void safeRollback(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // 回滚失败也没别的办法；原始异常更重要
        }
    }

    /** 空串按 {@code nullText} 约定转 NULL；其余按目标列类型尽力转换，转不了就交给驱动报错。 */
    private static Object toValue(String raw, Options options) {
        if (raw == null) {
            return null;
        }
        if (options.nullText() != null && !options.nullText().isEmpty() && raw.equals(options.nullText())) {
            return null;
        }
        if (raw.isEmpty() && (options.nullText() == null || options.nullText().isEmpty())) {
            return null;
        }
        return raw;
    }

    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /** RFC 4180 子集：引号、双引号转义、字段内换行、CRLF/LF。 */
    static final class CsvReader {
        private final BufferedReader reader;
        private final char delimiter;
        private int pushedBack = -2; // -2 表示没有回推

        CsvReader(BufferedReader reader, char delimiter) {
            this.reader = reader;
            this.delimiter = delimiter;
        }

        /** 读一行；文件结束返回 null。 */
        List<String> next() throws IOException {
            List<String> fields = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean inQuotes = false;
            boolean any = false;
            int c = read();
            if (c == -1) {
                return null;
            }
            while (c != -1) {
                any = true;
                if (inQuotes) {
                    if (c == '"') {
                        int next = read();
                        if (next == '"') {
                            field.append('"');
                            c = read();
                        } else {
                            inQuotes = false;
                            c = next;
                        }
                    } else {
                        field.append((char) c);
                        c = read();
                    }
                } else {
                    if (c == '"' && field.isEmpty()) {
                        inQuotes = true;
                        c = read();
                    } else if (c == delimiter) {
                        fields.add(field.toString());
                        field.setLength(0);
                        c = read();
                    } else if (c == '\n') {
                        // 不能在这里预读下一个字符：会把下一行的首字符吃掉（实测：每行首字段变成空）
                        break;
                    } else if (c == '\r') {
                        int next = read();
                        if (next != '\n') {
                            pushedBack = next;
                        }
                        break;
                    } else {
                        field.append((char) c);
                        c = read();
                    }
                }
            }
            fields.add(field.toString());
            return any ? fields : null;
        }

        private int read() throws IOException {
            if (pushedBack != -2) {
                int value = pushedBack;
                pushedBack = -2;
                return value;
            }
            return reader.read();
        }
    }

    /** 目标列类型名（用于界面提示；转换本身交给驱动）。 */
    public static String describeType(String typeName) {
        return typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
    }
}
