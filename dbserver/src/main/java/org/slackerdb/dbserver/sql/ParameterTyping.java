package org.slackerdb.dbserver.sql;

import org.slackerdb.dbserver.entity.PostgresTypeOids;

import java.sql.Connection;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 预备语句里 DuckDB 推断不出类型的参数，用客户端在 Parse 里声明的类型补上。
 *
 * <p>两种情况需要补：</p>
 * <ul>
 *   <li>{@code id = ANY ($1)}：DuckDB 不知道 {@code $1} 是列表，绑定文本后报
 *       {@code UNNEST() can only be applied to lists}；</li>
 *   <li>{@code SELECT $1, $2}：有一个参数类型未知时，DuckDB 执行前给出的结果列是<b>一列</b>
 *       {@code unknown}，与实际发出的列数、类型都对不上，客户端报协议错误或把布尔值当成文本。</li>
 * </ul>
 *
 * <p>其余语句一律不动：DuckDB 自己能推断时，它的结果比客户端的声明更贴近列类型。</p>
 */
public final class ParameterTyping {

    private static final Pattern ANY_PARAMETER = Pattern.compile(
            "\\b(?:any|all|some)\\s*\\(\\s*\\$(\\d+)\\s*\\)", Pattern.CASE_INSENSITIVE);

    /** DuckDB 的报错：Cannot compare values of type INTEGER and VARCHAR in IN/ANY/ALL clause */
    private static final Pattern LIST_TYPE_MISMATCH = Pattern.compile(
            "Cannot compare values of type (.+?) and VARCHAR in IN/ANY/ALL");

    /** 字符串、带引号的标识符、注释、dollar 引用整段跳过；组 1 = 没有显式转换的参数序号。 */
    private static final Pattern PARAMETER = Pattern.compile(
            "'(?:[^']|'')*+'|\"[^\"]*+\"|--[^\\n]*+|/\\*.*?\\*/|\\$([A-Za-z_]\\w*)?\\$.*?\\$\\1\\$"
                    + "|\\$(\\d+)(?!\\d)(?!\\s*::)", Pattern.DOTALL);

    private ParameterTyping() {
    }

    /** @param sql 实际交给 DuckDB 的文本（可能补了类型转换） */
    public record Prepared(PreparedStatement statement, String sql) {
    }

    /**
     * 等价于 {@code connection.prepareStatement(sql)}，必要时补参数类型。
     *
     * @param declaredOids 客户端声明的参数类型，可为 null；0 或缺少的表示未声明
     */
    public static Prepared prepare(Connection connection, String sql, int[] declaredOids) throws SQLException {
        if (sql.indexOf('$') < 0) {
            return new Prepared(connection.prepareStatement(sql), sql);
        }
        Prepared first = prepareWithArrays(connection, sql, declaredOids);
        PreparedStatement statement = first.statement();
        String typed = first.sql();
        try {
            if (resultColumnsKnown(statement, typed)) {
                return new Prepared(statement, typed);
            }
            // 先只补客户端声明过的；还不够再把没声明的按文本处理（PG 对 unknown 的做法）
            Map<Integer, String> casts = new HashMap<>();
            for (boolean undeclaredAsText : new boolean[]{false, true}) {
                collectUnresolved(statement, declaredOids, undeclaredAsText, casts);
                Prepared retried = casts.isEmpty() ? null : retry(connection, typed, casts);
                if (retried != null) {
                    statement.close();
                    return retried;
                }
            }
            return new Prepared(statement, typed);
        } catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    /** 补了类型之后仍然不行就返回 null，由调用方退回原语句。 */
    private static Prepared retry(Connection connection, String sql, Map<Integer, String> casts) {
        String typed = addCasts(sql, casts::get);
        PreparedStatement statement = null;
        try {
            statement = connection.prepareStatement(typed);
            if (resultColumnsKnown(statement, typed)) {
                return new Prepared(statement, typed);
            }
            statement.close();
        } catch (SQLException e) {
            closeQuietly(statement);
        }
        return null;
    }

    private static void closeQuietly(PreparedStatement statement) {
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException ignored) {
                // 这只是试探用的语句
            }
        }
    }

    private static boolean resultColumnsKnown(PreparedStatement statement, String sql) throws SQLException {
        if (statement.getParameterMetaData().getParameterCount() == 0 || !DescribeHandler.returnsResultSet(sql)) {
            return true;
        }
        ResultSetMetaData metaData = statement.getMetaData();
        if (metaData == null) {
            return true;
        }
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
            if ("UNKNOWN".equalsIgnoreCase(metaData.getColumnTypeName(i))) {
                return false;
            }
        }
        return true;
    }

    private static void collectUnresolved(PreparedStatement statement, int[] declaredOids,
                                          boolean undeclaredAsText, Map<Integer, String> casts) throws SQLException {
        ParameterMetaData metaData = statement.getParameterMetaData();
        for (int i = 1; i <= metaData.getParameterCount(); i++) {
            String inferred = metaData.getParameterTypeName(i);
            if (inferred != null && !inferred.isEmpty() && !inferred.equalsIgnoreCase("INVALID")
                    && !inferred.equalsIgnoreCase("UNKNOWN")) {
                continue;
            }
            String declared = declaredTypeName(declaredOids, i);
            if (declared != null) {
                casts.put(i, declared);
            } else if (undeclaredAsText) {
                casts.put(i, "VARCHAR");
            }
        }
    }

    private static String declaredTypeName(int[] declaredOids, int parameterIndex) {
        if (declaredOids == null || parameterIndex > declaredOids.length || declaredOids[parameterIndex - 1] == 0) {
            return null;
        }
        return PostgresTypeOids.duckDbTypeNameOf(declaredOids[parameterIndex - 1]);
    }

    /**
     * {@code ANY ($1)} → {@code ANY ($1::INTEGER[])}。
     *
     * <p>没有声明数组类型时（psycopg3 传空列表、JDBC 传字符串）先按 {@code VARCHAR[]}；DuckDB 不允许
     * 整数等类型与文本列表比较，此时按它报出的左侧类型重试，相当于 PG 用左操作数推断 unknown。</p>
     */
    private static Prepared prepareWithArrays(Connection connection, String sql, int[] declaredOids)
            throws SQLException {
        Map<Integer, String> casts = new HashMap<>();
        Set<Integer> undeclared = new LinkedHashSet<>();
        Matcher any = ANY_PARAMETER.matcher(sql);
        while (any.find()) {
            int index = Integer.parseInt(any.group(1));
            String declared = declaredTypeName(declaredOids, index);
            boolean isArray = declared != null && declared.endsWith("[]");
            casts.put(index, isArray ? declared : "VARCHAR[]");
            if (!isArray) {
                undeclared.add(index);
            }
        }
        String typed = casts.isEmpty() ? sql : addCasts(sql, casts::get);
        SQLException failure;
        try {
            return new Prepared(connection.prepareStatement(typed), typed);
        } catch (SQLException e) {
            failure = e;
        }
        String leftType = typeComparedWithText(failure);
        for (int index : undeclared) {
            if (leftType == null) {
                break;
            }
            casts.put(index, leftType + "[]");
            typed = addCasts(sql, casts::get);
            try {
                return new Prepared(connection.prepareStatement(typed), typed);
            } catch (SQLException e) {
                String next = typeComparedWithText(e);
                if (next == null) {
                    // 出错的不是这个参数：它比较的就是文本
                    casts.put(index, "VARCHAR[]");
                } else {
                    leftType = next;
                }
            }
        }
        throw failure;
    }

    private static String typeComparedWithText(SQLException e) {
        Matcher mismatch = LIST_TYPE_MISMATCH.matcher(String.valueOf(e.getMessage()));
        return mismatch.find() ? mismatch.group(1).replace("_LITERAL", "") : null;
    }

    private static String addCasts(String sql, IntFunction<String> typeOf) {
        return PARAMETER.matcher(sql).replaceAll(match -> {
            String type = match.group(2) == null ? null : typeOf.apply(Integer.parseInt(match.group(2)));
            return Matcher.quoteReplacement(type == null ? match.group() : match.group() + "::" + type);
        });
    }
}
