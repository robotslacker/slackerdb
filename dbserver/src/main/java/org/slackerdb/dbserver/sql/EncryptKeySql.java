package org.slackerdb.dbserver.sql;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 设置加密实例密钥的语句：{@code ALTER DATABASE <name> SET ENCRYPT KEY <key>}。
 *
 * <p>密钥可以是裸词（字母、数字、下划线），也可以是单引号字符串（内部的单引号写成两个），
 * 后者允许任意字符。密钥之后只能有分号和空白：否则 {@code my-key} 会被悄悄截断成 {@code my}，
 * 库就用一个用户不知道的密钥加了密。</p>
 *
 * @param database 语句里写的库名
 * @param key      去掉引号并还原转义之后的密钥
 */
public record EncryptKeySql(String database, String key) {

    private static final Pattern PATTERN = Pattern.compile(
            "(?i)alter\\s+database\\s+(\\w+)\\s+set\\s+encrypt\\s+key\\s+(?:(\\w+)|'((?:[^']|'')++)')\\s*;?\\s*$");

    /** 不是（格式正确的）设置密钥语句时返回 null。 */
    public static EncryptKeySql parse(String sql) {
        if (sql == null) {
            return null;
        }
        Matcher matcher = PATTERN.matcher(sql);
        if (!matcher.find()) {
            return null;
        }
        String key = matcher.group(2) != null ? matcher.group(2) : matcher.group(3).replace("''", "'");
        return new EncryptKeySql(matcher.group(1), key);
    }

    /** 不输出密钥，避免被记进日志。 */
    @Override
    public String toString() {
        return "EncryptKeySql[database=" + database + "]";
    }
}
