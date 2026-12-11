package org.slackerdb.dbmoraine.lease;

import com.alibaba.fastjson2.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 租约对象的内容，即 S3 上 {@code lease.json} 的一个版本。
 *
 * <p>对象里不存时间戳：是否过期由每个节点用本机单调时钟判断「同一版本已经见了多久」，
 * 因此节点之间不需要时钟同步。
 *
 * @param cluster    集群名，防止误用其他集群的租约对象
 * @param term       任期，每次换主加一
 * @param holder     持有者节点 ID
 * @param address    持有者的 PG 地址（host:port），StandBy 据此转发
 * @param renewCount 本任期内的续约次数
 * @param ttlMillis  持有者使用的租约超时，供观察者参考
 * @param writeId    本次写入的唯一 ID：写入结果未知时，重读对象比对它即可判断那次写入是否生效
 * @param released   持有者已主动交出租约，观察者无需等待超时即可竞选
 * @param confirmed  持有者已在本任期确认成为主节点（挂载完成）。下一任据此判断上一任的挂载是否成功
 * @param attachLimitMillis 本任期允许的挂载时间；0 表示旧版本写入、未记录
 * @param restAddress 持有者 REST 服务的地址（host:port），{@code cluster.mode=rest} 时其他节点据此挂载；
 *                    空串表示不提供（forward 模式或旧版本写入）
 * @param build      持有者的构建标识（DuckDB 版本与 moraine 扩展文件的摘要），{@code cluster.mode=rest} 时写入；
 *                   成员与它不一致时不加入。空串表示未记录（forward 模式或旧版本写入）
 */
public record LeaseRecord(
        String cluster,
        long term,
        String holder,
        String address,
        long renewCount,
        long ttlMillis,
        String writeId,
        boolean released,
        boolean confirmed,
        long attachLimitMillis,
        String restAddress,
        String build) {

    /** 不带构建标识的记录。 */
    public LeaseRecord(String cluster, long term, String holder, String address, long renewCount, long ttlMillis,
                       String writeId, boolean released, boolean confirmed, long attachLimitMillis,
                       String restAddress) {
        this(cluster, term, holder, address, renewCount, ttlMillis, writeId, released, confirmed, attachLimitMillis,
                restAddress, "");
    }

    /** 不带 REST 地址的记录。 */
    public LeaseRecord(String cluster, long term, String holder, String address, long renewCount, long ttlMillis,
                       String writeId, boolean released, boolean confirmed, long attachLimitMillis) {
        this(cluster, term, holder, address, renewCount, ttlMillis, writeId, released, confirmed, attachLimitMillis, "");
    }

    /** 不带挂载信息的记录（旧格式、测试）。 */
    public LeaseRecord(String cluster, long term, String holder, String address,
                       long renewCount, long ttlMillis, String writeId, boolean released) {
        this(cluster, term, holder, address, renewCount, ttlMillis, writeId, released, false, 0);
    }

    public LeaseRecord {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(address, "address");
        Objects.requireNonNull(writeId, "writeId");
        Objects.requireNonNull(restAddress, "restAddress");
        Objects.requireNonNull(build, "build");
        if (term < 1) {
            throw new IllegalArgumentException("term must be positive: " + term);
        }
    }

    /** 序列化为 JSON 字节。 */
    public byte[] toBytes() {
        JSONObject json = new JSONObject();
        json.put("cluster", cluster);
        json.put("term", term);
        json.put("holder", holder);
        json.put("address", address);
        json.put("renew_count", renewCount);
        json.put("ttl_ms", ttlMillis);
        json.put("write_id", writeId);
        json.put("released", released);
        json.put("confirmed", confirmed);
        json.put("attach_limit_ms", attachLimitMillis);
        if (!restAddress.isEmpty()) {
            json.put("rest_address", restAddress);
        }
        if (!build.isEmpty()) {
            json.put("build", build);
        }
        return json.toJSONString().getBytes(StandardCharsets.UTF_8);
    }

    /** 从 JSON 字节解析；内容不完整或格式错误时抛出 {@link IllegalArgumentException}。 */
    public static LeaseRecord fromBytes(byte[] bytes) {
        JSONObject json;
        try {
            json = JSONObject.parseObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("lease object is not valid JSON", e);
        }
        if (json == null) {
            throw new IllegalArgumentException("lease object is empty");
        }
        for (String field : new String[]{"cluster", "term", "holder", "address", "write_id"}) {
            if (!json.containsKey(field)) {
                throw new IllegalArgumentException("lease object misses field " + field);
            }
        }
        return new LeaseRecord(
                json.getString("cluster"),
                json.getLongValue("term"),
                json.getString("holder"),
                json.getString("address"),
                json.getLongValue("renew_count"),
                json.getLongValue("ttl_ms"),
                json.getString("write_id"),
                json.getBooleanValue("released"),
                json.getBooleanValue("confirmed"),
                json.getLongValue("attach_limit_ms"),
                json.containsKey("rest_address") ? json.getString("rest_address") : "",
                json.containsKey("build") ? json.getString("build") : "");
    }
}
