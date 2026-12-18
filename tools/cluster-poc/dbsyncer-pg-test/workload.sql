-- pgbench 自定义脚本（docs/DBSYNCER-PG-TEST.md）：pgbench -n -f workload.sql -c 8 -j 2 -R 100 --max-tries=10 -T 秒数 app
-- 每个客户端只动 id ≡ client_id (mod 8) 的行，不同客户端之间没有主键冲突；死锁由 --max-tries 重试。
\set id 8 * random(0, 24999) + :client_id + 1
\set mid 8 * random(0, 4999) + :client_id + 1
\set k random(0, 999)
\set op random(1, 11)
\if :op = 1
INSERT INTO ts.orders VALUES (:id, 'i' || :k, :k, 1, NULL) ON CONFLICT (id) DO UPDATE SET n = ts.orders.n + 1;
\elif :op = 2
UPDATE ts.orders SET amount = amount + 1, n = n + 1 WHERE id = :id;
\elif :op = 3
DELETE FROM ts.orders WHERE id = :id;
\elif :op = 4
UPDATE ts.orders SET id = id + 1000000 WHERE id = :id AND NOT EXISTS (SELECT 1 FROM ts.orders WHERE id = :id + 1000000);
\elif :op = 5
UPDATE ts.orders SET n = n + 1 WHERE id BETWEEN :id AND :id + 40;
\elif :op = 6
UPDATE ts.orders SET note = (SELECT string_agg(md5(random()::text), '') FROM generate_series(1, 300)) WHERE id = :id;
\elif :op = 7
BEGIN;
INSERT INTO ts.orders VALUES (:id, 'tx', 0, 0, NULL) ON CONFLICT (id) DO NOTHING;
UPDATE ts.orders SET customer = 'tx2' WHERE id = :id;
INSERT INTO ts.events VALUES (:k, 'tx');
UPDATE ts.metrics SET v = v + 1 WHERE id = :mid;
COMMIT;
\elif :op = 8
INSERT INTO ts.events VALUES (:k, 'n' || (:k % 7));
\elif :op = 9
UPDATE ts.events SET v = v || '+' WHERE ctid = (SELECT ctid FROM ts.events WHERE k = :k LIMIT 1);
\elif :op = 10
DELETE FROM ts.events WHERE ctid = (SELECT ctid FROM ts.events WHERE k = :k LIMIT 1);
\else
INSERT INTO ts.metrics SELECT :mid, :mid % 4, 0 WHERE NOT EXISTS (SELECT 1 FROM ts.metrics WHERE id = :mid);
UPDATE ts.metrics SET part = (part + 1) % 4, v = v + 1 WHERE id = :mid;
\endif
