package org.slackerdb.cluster.lease;

/**
 * 当前主节点，供 StandBy 转发使用。
 *
 * @param term    任期
 * @param holder  主节点 ID
 * @param address 主节点 PG 地址
 */
public record LeaderInfo(long term, String holder, String address) {
}
