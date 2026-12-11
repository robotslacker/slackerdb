-- 诊断「挂载 lake」这段为什么慢：对一个已有的 lake 做一次 ATTACH，统计它发了哪些 S3 请求，
-- 并列出每个子空间的 L0 SST 和 sorted run 数。
--
-- 用法（Windows PowerShell，先停掉这个 lake 的所有节点，否则 ATTACH 会把主节点 fence 掉）：
--   $env:MORAINE_LOG='debug'
--   duckdb.exe -unsigned -cmd "LOAD httpfs; LOAD 'C:/Work/slackerdb/.tools/moraine-ext/moraine.duckdb_extension';" `
--     -cmd "CREATE SECRET s (TYPE s3, KEY_ID '<key>', SECRET '<secret>', ENDPOINT '127.0.0.1:9000', URL_STYLE 'path', USE_SSL false, REGION 'us-east-1');" `
--     -cmd "SET VARIABLE lake_url = 'ducklake:moraine:s3://m0-probe/m4-1796731046/lake';" `
--     -f tools/cluster-poc/chaos/attach-diagnose.sql > attach-diagnose.out
-- 直连 SILO（9000），不要经过 Toxiproxy（19100），两种各跑一次更好。

CALL enable_logging(level => 'debug', storage => 'memory');
.timer on
ATTACH getvariable('lake_url') AS lake;
.timer off

-- 挂载期间的 S3 请求，按操作和对象种类分组（compacted = SST，wal = WAL，manifest = 清单）。
SELECT regexp_extract(message, 'object-store ([A-Z]+)', 1) AS op,
       regexp_extract(message, 'path=[^/]+/[^/]+/([a-z_]+)/', 1) AS kind,
       count(*) AS requests
FROM duckdb_logs
WHERE type = 'moraine' AND message LIKE '%object-store%attempt%'
GROUP BY ALL ORDER BY requests DESC;

-- 挂载的 info 日志：看 `opened catalog read-write (... elapsed_ms=N)` 的总耗时、`writer_open_ms` 和预热了多少数据段。
-- 这里的时间戳是日志被取出的时间，不是事件发生的时间，耗时以消息里的 *_ms 为准。
SELECT strftime(timestamp, '%H:%M:%S.%g') AS at, left(message, 160) AS message
FROM duckdb_logs
WHERE type = 'moraine' AND log_level = 'INFO'
ORDER BY timestamp;

-- 每个子空间的 L0 SST 和 sorted run 数（Mac 上空闲时：L0 4 个，sorted run 1–4 个）。
SELECT subspace, bytes, l0_ssts, sorted_runs, sorted_run_ssts, store_wal_bytes
FROM moraine_store_census('lake');
