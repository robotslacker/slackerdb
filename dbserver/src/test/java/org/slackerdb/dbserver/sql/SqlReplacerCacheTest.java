package org.slackerdb.dbserver.sql;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * H4 回归：SQL 改写结果缓存必须是<b>线程安全且有界</b>的。
 *
 * <p>改造前用的是 {@code common.utils.LRUCache}（未加同步、且 {@code accessOrder=true} 的
 * {@code LinkedHashMap}）。实测：单线程下它遵守 1000 条上限；但 8 线程并发访问时，
 * 淘汰逻辑失效，缓存涨到 <b>4768</b> 条——即"有界"这个前提在并发下根本不成立，
 * 长跑的服务会随不同 SQL 的累积而无界增长。</p>
 *
 * <p>本用例并发写入远超容量的不同 SQL，然后断言缓存规模没有超出上限。</p>
 */
public class SqlReplacerCacheTest {

    private static DBInstance newInstance() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(-1);
        cfg.setData("cachetest");
        cfg.setData_dir(":memory:");
        cfg.setLog_level("INFO");
        DBInstance dbInstance = new DBInstance(cfg);
        dbInstance.logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("cachetest");
        SQLReplacer.load(dbInstance);
        return dbInstance;
    }

    @Test
    void cacheStaysBoundedUnderConcurrentChurn() throws Exception {
        DBInstance dbInstance = newInstance();
        SQLReplacer.replacedSqlCacheInvalidateAll();

        final long maxEntries = SQLReplacer.REPLACED_SQL_CACHE_MAX_ENTRIES;
        // 并发写入远超容量上限的不同 SQL：容量约束必须始终成立
        final int threads = 8;
        final int perThread = 4000;          // 合计 32000 条 >> 10000
        final AtomicInteger errors = new AtomicInteger();
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int seed = t;
            workers[t] = new Thread(() -> {
                try {
                    for (int i = 0; i < perThread; i++) {
                        String sql = "SELECT * FROM pg_catalog.pg_type WHERE typname = 'c_" + seed + "_" + i + "'";
                        SQLReplacer.replaceSQL(dbInstance, sql);
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                }
            });
        }
        for (Thread w : workers) {
            w.start();
        }
        for (Thread w : workers) {
            w.join();
        }
        assert errors.get() == 0 : "并发写入缓存时抛出异常";

        long size = SQLReplacer.replacedSqlCacheEstimatedSize();
        assert size <= maxEntries
                : "缓存超出容量上限：size=" + size + " max=" + maxEntries;
        // 同时也确实塞进去了足够多的条目（否则这条断言没有意义）
        assert size > maxEntries / 2
                : "缓存条目过少(" + size + ")，用例可能没有真正压到容量上限";
    }

    /**
     * 重复 {@code load()} 后，之前缓存的改写结果必须失效——否则换了规则却仍返回旧结果。
     */
    @Test
    void loadInvalidatesCachedRewrites() throws Exception {
        DBInstance dbInstance = newInstance();
        SQLReplacer.replacedSqlCacheInvalidateAll();

        String in = "SELECT * FROM pg_catalog.pg_roles";
        String first = SQLReplacer.replaceSQL(dbInstance, in);
        assert "SELECT * FROM memory.duck_catalog.pg_roles".equals(first) : "意外的改写结果: " + first;

        SQLReplacer.load(dbInstance);
        assert SQLReplacer.replacedSqlCacheEstimatedSize() == 0
                : "load() 之后缓存没有被清空";

        String second = SQLReplacer.replaceSQL(dbInstance, in);
        assert first.equals(second) : "重新 load 后改写结果发生变化: " + second;
    }
}
