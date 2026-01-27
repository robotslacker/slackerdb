package org.slackerdb.plugins.mysqlconnector;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.lmax.disruptor.EventHandler;

public class TransactionHandler implements EventHandler<BinlogEvent> {

    @Override
    public void onEvent(BinlogEvent event, long sequence, boolean endOfBatch) throws Exception {
        String rawJson = event.getValue();
        if (rawJson == null || rawJson.isEmpty()) return;

        // 1. FastJSON2 解析根节点
        JSONObject root = JSON.parseObject(rawJson);

        // 获取 payload。Debezium 关掉 schemas 后，payload 是核心数据节点
        JSONObject payload = root.getJSONObject("payload");
        if (payload == null) return;

        // 2. 识别事务元数据 (Transaction Metadata)
        // 注意：事务开启/结束消息的 payload 中含有 "status" 字段
        if (payload.containsKey("status")) {
            String status = payload.getString("status");
            String txId = payload.getString("id");
            if ("BEGIN".equals(status)) {
                System.out.println(">>> [事务开始] TXID: " + txId);
            } else if ("END".equals(status)) {
                System.out.println("<<< [事务提交] TXID: " + txId);
            }
            return;
        }

        // 3. 识别数据变更 (DML)
        // 数据变更消息的 payload 中含有 "op" 字段 (c: insert, u: update, d: delete)
        if (payload.containsKey("op")) {
            String op = payload.getString("op");
            JSONObject source = payload.getJSONObject("source");
            String db = source.getString("db");
            String table = source.getString("table");

            System.out.print("变更事件: [" + op + "] " + db + "." + table);

            // 拿到变更后的全量数据
            JSONObject after = payload.getJSONObject("after");
            if (after != null) {
                // 这里建议打印关键 ID 字段，便于你 Day 2 调试
                System.out.println(" -> 捕获到数据: " + after.toJSONString());
            } else {
                // DELETE 操作没有 after，只有 before
                System.out.println(" -> (Delete 操作)");
            }
        }
    }
}