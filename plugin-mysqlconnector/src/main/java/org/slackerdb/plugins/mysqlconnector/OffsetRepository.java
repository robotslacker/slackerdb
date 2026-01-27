package org.slackerdb.plugins.mysqlconnector;

public class OffsetRepository {
    // 这里的 DataSource 建议从你的主程序传入
    public static String getOffset(String engineName) {
        // SQL: SELECT offset_data FROM sync_offsets WHERE id = ?
        // 返回 JSON 字符串
        return null;
    }

    public static void saveOffset(String engineName, String json) {
        // SQL: REPLACE INTO sync_offsets (id, offset_data) VALUES (?, ?)
    }
}
