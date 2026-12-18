-- dbsyncer PostgreSQL 测试机用例的源库对象（docs/DBSYNCER-PG-TEST.md）。在库 app 里以超级用户执行，可重复执行。
-- 三张表：有主键表（含超过 TOAST 阈值的大字段）、无主键表（有重复行）、分区表（按 part 分 4 个分区）。
DROP SCHEMA IF EXISTS ts CASCADE;
CREATE SCHEMA ts;

CREATE TABLE ts.orders (id INT PRIMARY KEY, customer TEXT, amount NUMERIC(12,2), n INT, note TEXT);
INSERT INTO ts.orders
SELECT g, 'c' || (g % 97), g * 1.25, 0,
       CASE WHEN g % 10 = 0 THEN (SELECT string_agg(md5(g::text || i::text), '') FROM generate_series(1, 300) i) END
FROM generate_series(1, 200000) g;

CREATE TABLE ts.events (k INT, v TEXT);
INSERT INTO ts.events SELECT g % 1000, 'e' || (g % 7) FROM generate_series(1, 20000) g;
ALTER TABLE ts.events REPLICA IDENTITY FULL;

CREATE TABLE ts.metrics (id INT, part INT, v INT, PRIMARY KEY (id, part)) PARTITION BY LIST (part);
CREATE TABLE ts.metrics_0 PARTITION OF ts.metrics FOR VALUES IN (0);
CREATE TABLE ts.metrics_1 PARTITION OF ts.metrics FOR VALUES IN (1);
CREATE TABLE ts.metrics_2 PARTITION OF ts.metrics FOR VALUES IN (2);
CREATE TABLE ts.metrics_3 PARTITION OF ts.metrics FOR VALUES IN (3);
INSERT INTO ts.metrics SELECT g, g % 4, 0 FROM generate_series(1, 40000) g;

-- 同步账号只读：publication 由这里（DBA）建好，按分区根表发布
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sync_user') THEN
    CREATE ROLE sync_user LOGIN REPLICATION PASSWORD 'sync_pass_123';
  END IF;
END $$;
GRANT USAGE ON SCHEMA ts TO sync_user;
GRANT SELECT ON ALL TABLES IN SCHEMA ts TO sync_user;
GRANT pg_read_all_stats TO sync_user;
DROP PUBLICATION IF EXISTS sync_pub;
CREATE PUBLICATION sync_pub FOR TABLES IN SCHEMA ts WITH (publish_via_partition_root = true);
ANALYZE;
