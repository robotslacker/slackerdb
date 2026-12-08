-- duckdb -unsigned < repro.sql   (run from an empty directory; the lake goes to ./lake)
LOAD 'moraine';  -- or LOAD '<path to moraine.duckdb_extension>'

-- 1. A backlog: 20,000 commits with maintenance off.
ATTACH 'ducklake:moraine:lake/catalog' AS pre (DATA_PATH 'lake/data/');
CREATE TABLE pre.t(i INT);
COPY (SELECT 'INSERT INTO pre.t VALUES (1);' FROM range(20000)) TO 'inserts-pre.sql' (HEADER false, QUOTE '');
.read inserts-pre.sql
DETACH pre;

-- 2. Reattach with routine maintenance: every 3 s, expire snapshots older than 2 s.
ATTACH 'ducklake:moraine:lake/catalog' AS lake (DATA_PATH 'lake/data/',
    META_MAINTENANCE_KIND 'routine',
    META_MAINTENANCE_INTERVAL INTERVAL '3 seconds',
    META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN INTERVAL '2 seconds');

-- 3. Keep committing (one row per transaction, back to back) while maintenance runs.
COPY (SELECT 'INSERT INTO lake.t VALUES (1);' FROM range(3000)) TO 'inserts-lake.sql' (HEADER false, QUOTE '');
.read inserts-lake.sql

-- 4. Snapshots are not reclaimed, and every expiry pass failed.
SELECT count(*) AS snapshots, min(snapshot_id) AS oldest_snapshot_id FROM ducklake_snapshots('lake');
SELECT started_at, status, left(detail, 160) AS detail
FROM moraine_maintenance_status('lake') WHERE step = 'expire_snapshots' ORDER BY started_at;
