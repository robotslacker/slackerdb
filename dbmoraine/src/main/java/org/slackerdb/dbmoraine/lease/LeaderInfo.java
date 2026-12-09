package org.slackerdb.dbmoraine.lease;

/**
 * 当前主节点，供 StandBy 转发使用。
 *
 * @param term    任期
 * @param holder  主节点 ID
 * @param address 主节点 PG 地址
 * @param renewedAgoMillis 本节点最近一次看到租约换版本（即主节点续约）距今多久；主节点自己为 0。
 *                         主节点在正常续约时它小于续约间隔加一次读取间隔，主节点停摆后它一直增长到租约超时。
 */
public record LeaderInfo(long term, String holder, String address, long renewedAgoMillis) {

    /** 刚续过约的主节点。 */
    public LeaderInfo(long term, String holder, String address) {
        this(term, holder, address, 0);
    }
}
