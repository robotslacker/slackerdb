CREATE TABLE l.t(id INT, v VARCHAR);
INSERT INTO l.t SELECT i, 'a' FROM range(1, 301) r(i);
BEGIN;
-- a few new rows: inlined
INSERT INTO l.t VALUES (1001, 'x'), (1002, 'x'), (1003, 'x');
-- delete one of them
DELETE FROM l.t WHERE id = 1001;
-- many new rows: a data file
INSERT INTO l.t SELECT i, 'y' FROM range(2001, 2044) r(i);
COMMIT;
SELECT rowid, id FROM l.t WHERE id IN (1002, 1003, 2001) ORDER BY id;
SELECT next_row_id FROM __ducklake_metadata_l.ducklake_table_stats;
