-- hash() values that sharding partitions by. Every platform must produce the same rows.
-- Each case: a section, a label, the value as text, hash(value), and hash(value) % 16 (a shuffle partition).
CREATE TABLE cases (section VARCHAR, label VARCHAR, v VARCHAR, h UBIGINT, p UBIGINT);

-- integers
INSERT INTO cases SELECT 'int', 'TINYINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-128'::TINYINT), ('-1'::TINYINT), (0::TINYINT), (1::TINYINT), (127::TINYINT), (NULL::TINYINT)) t(x);
INSERT INTO cases SELECT 'int', 'SMALLINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-32768'::SMALLINT), (0::SMALLINT), (32767::SMALLINT)) t(x);
INSERT INTO cases SELECT 'int', 'INTEGER', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-2147483648'::INTEGER), ('-1'::INTEGER), (0::INTEGER), (1::INTEGER), (2147483647::INTEGER), (NULL::INTEGER)) t(x);
INSERT INTO cases SELECT 'int', 'BIGINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-9223372036854775808'::BIGINT), ('-1'::BIGINT), (0::BIGINT), (1::BIGINT), (42::BIGINT), (9223372036854775807::BIGINT), (NULL::BIGINT)) t(x);
INSERT INTO cases SELECT 'int', 'HUGEINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-170141183460469231731687303715884105728'::HUGEINT), (0::HUGEINT), ('170141183460469231731687303715884105727'::HUGEINT)) t(x);
INSERT INTO cases SELECT 'int', 'UTINYINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0::UTINYINT), (255::UTINYINT)) t(x);
INSERT INTO cases SELECT 'int', 'USMALLINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0::USMALLINT), (65535::USMALLINT)) t(x);
INSERT INTO cases SELECT 'int', 'UINTEGER', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0::UINTEGER), (4294967295::UINTEGER)) t(x);
INSERT INTO cases SELECT 'int', 'UBIGINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0::UBIGINT), (18446744073709551615::UBIGINT)) t(x);
INSERT INTO cases SELECT 'int', 'UHUGEINT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0::UHUGEINT), ('340282366920938463463374607431768211455'::UHUGEINT)) t(x);
INSERT INTO cases SELECT 'int', 'BOOLEAN', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (true), (false), (NULL::BOOLEAN)) t(x);

-- decimals of every physical width
INSERT INTO cases SELECT 'decimal', 'DECIMAL(4,2)', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-99.99'::DECIMAL(4,2)), (0::DECIMAL(4,2)), (12.34::DECIMAL(4,2))) t(x);
INSERT INTO cases SELECT 'decimal', 'DECIMAL(9,3)', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-999999.999'::DECIMAL(9,3)), (1.5::DECIMAL(9,3))) t(x);
INSERT INTO cases SELECT 'decimal', 'DECIMAL(18,4)', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-12345678901234.5678'::DECIMAL(18,4)), (0.0001::DECIMAL(18,4))) t(x);
INSERT INTO cases SELECT 'decimal', 'DECIMAL(38,10)', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('-1234567890123456789012345678.0123456789'::DECIMAL(38,10)), (0::DECIMAL(38,10))) t(x);

-- floating point, including the values that differ only in bits
INSERT INTO cases SELECT 'float', 'FLOAT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0.0::FLOAT), ('-0.0'::FLOAT), (1.5::FLOAT), ('-3.4e38'::FLOAT), ('nan'::FLOAT), ('inf'::FLOAT), ('-inf'::FLOAT), (1.17549435e-38::FLOAT)) t(x);
INSERT INTO cases SELECT 'float', 'DOUBLE', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (0.0::DOUBLE), ('-0.0'::DOUBLE), (0.1::DOUBLE), (1e308::DOUBLE), ('-1e-308'::DOUBLE), ('nan'::DOUBLE), ('-nan'::DOUBLE), ('inf'::DOUBLE), ('-inf'::DOUBLE), (4.9e-324::DOUBLE), (NULL::DOUBLE)) t(x);

-- strings and binary: inlined (<= 12 bytes) and pointer strings, Unicode, embedded NUL
INSERT INTO cases SELECT 'string', 'VARCHAR', x, hash(x), hash(x) % 16 FROM (VALUES (''), ('a'), ('abc'), ('123456789012'), ('1234567890123'), ('中文字符串'), ('😀 emoji'), ('Ünïcödé'), (repeat('x', 1000)), (NULL::VARCHAR)) t(x);
INSERT INTO cases SELECT 'string', 'VARCHAR NOCASE', x, hash(x COLLATE NOCASE), hash(x COLLATE NOCASE) % 16 FROM (VALUES ('Abc'), ('abc')) t(x);
INSERT INTO cases SELECT 'string', 'BLOB', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (''::BLOB), ('\x00\x01\xFF'::BLOB), ('a\x00b'::BLOB)) t(x);
INSERT INTO cases SELECT 'string', 'BIT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('0101'::BIT), ('1'::BIT)) t(x);
INSERT INTO cases SELECT 'string', 'UUID', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('00000000-0000-0000-0000-000000000000'::UUID), ('a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'::UUID), ('ffffffff-ffff-ffff-ffff-ffffffffffff'::UUID)) t(x);
INSERT INTO cases SELECT 'string', 'ENUM', x::VARCHAR, hash(x), hash(x) % 16 FROM (SELECT unnest(['red', 'green', 'blue'])::ENUM('red', 'green', 'blue') AS x);

-- dates and times
INSERT INTO cases SELECT 'time', 'DATE', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('1970-01-01'::DATE), ('0001-01-01'::DATE), ('2026-12-13'::DATE), ('infinity'::DATE), ('-infinity'::DATE)) t(x);
INSERT INTO cases SELECT 'time', 'TIME', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('00:00:00'::TIME), ('23:59:59.999999'::TIME)) t(x);
INSERT INTO cases SELECT 'time', 'TIMETZ', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('12:00:00+08'::TIMETZ), ('12:00:00-05'::TIMETZ)) t(x);
INSERT INTO cases SELECT 'time', 'TIMESTAMP', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('2026-12-13 10:20:30.123456'::TIMESTAMP), ('1900-01-01'::TIMESTAMP), ('infinity'::TIMESTAMP)) t(x);
INSERT INTO cases SELECT 'time', 'TIMESTAMP_S', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('2026-12-13 10:20:30'::TIMESTAMP_S)) t(x);
INSERT INTO cases SELECT 'time', 'TIMESTAMP_MS', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('2026-12-13 10:20:30.123'::TIMESTAMP_MS)) t(x);
INSERT INTO cases SELECT 'time', 'TIMESTAMP_NS', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('2026-12-13 10:20:30.123456789'::TIMESTAMP_NS)) t(x);
-- the text of a TIMESTAMPTZ depends on the session time zone, so it is shown as epoch microseconds
INSERT INTO cases SELECT 'time', 'TIMESTAMPTZ', epoch_us(x)::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ('2026-12-13 10:20:30.123456+00'::TIMESTAMPTZ), ('2026-12-13 10:20:30.123456+08'::TIMESTAMPTZ)) t(x);
INSERT INTO cases SELECT 'time', 'INTERVAL', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (INTERVAL 1 DAY), (INTERVAL 24 HOUR), (INTERVAL 1 MONTH), (INTERVAL 30 DAY), (INTERVAL '1 year 2 months 3 days 04:05:06.789')) t(x);

-- nested types
INSERT INTO cases SELECT 'nested', 'LIST', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ([]::INTEGER[]), ([1, 2, 3]), ([1, NULL, 3]), (NULL::INTEGER[])) t(x);
INSERT INTO cases SELECT 'nested', 'VARCHAR[]', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (['a', 'b']), (['', NULL])) t(x);
INSERT INTO cases SELECT 'nested', 'INTEGER[3]', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ([1, 2, 3]::INTEGER[3]), ([0, NULL, -1]::INTEGER[3])) t(x);
INSERT INTO cases SELECT 'nested', 'DOUBLE[2]', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ([0.5, '-0.0']::DOUBLE[2])) t(x);
INSERT INTO cases SELECT 'nested', 'STRUCT', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES ({'a': 1, 'b': 'x'}), ({'a': NULL, 'b': NULL})) t(x);
INSERT INTO cases SELECT 'nested', 'MAP', x::VARCHAR, hash(x), hash(x) % 16 FROM (VALUES (MAP {'k1': 1, 'k2': 2}), (MAP {}::MAP(VARCHAR, INTEGER))) t(x);
INSERT INTO cases SELECT 'nested', 'UNION', x::VARCHAR, hash(x), hash(x) % 16 FROM (SELECT union_value(i := 5)::UNION(i INTEGER, s VARCHAR) UNION ALL SELECT union_value(s := 'five')::UNION(i INTEGER, s VARCHAR)) t(x);

-- composite keys: hash of several columns, as a multi-column GROUP BY or JOIN key partitions
INSERT INTO cases SELECT 'multi', 'hash(BIGINT, VARCHAR)', a::VARCHAR || '|' || coalesce(b, 'NULL'), hash(a, b), hash(a, b) % 16 FROM (VALUES (1::BIGINT, 'x'), (1::BIGINT, NULL), (NULL::BIGINT, 'x')) t(a, b);
INSERT INTO cases SELECT 'multi', 'hash(DATE, INTEGER, DOUBLE)', a::VARCHAR || '|' || b || '|' || c, hash(a, b, c), hash(a, b, c) % 16 FROM (VALUES ('2026-01-01'::DATE, 7, 0.25::DOUBLE)) t(a, b, c);

-- bulk: many values of the common key types, compared as one digest each
CREATE TABLE bulk AS
          SELECT 'BIGINT' AS label, i, hash(i::BIGINT) AS h FROM range(1000000) t(i)
UNION ALL SELECT 'INTEGER', i, hash((i - 500000)::INTEGER) FROM range(1000000) t(i)
UNION ALL SELECT 'VARCHAR', i, hash('key-' || i) FROM range(1000000) t(i)
UNION ALL SELECT 'VARCHAR long', i, hash(repeat(i::VARCHAR, 5) || 'suffix') FROM range(200000) t(i)
UNION ALL SELECT 'DOUBLE', i, hash(i / 7.0) FROM range(1000000) t(i)
UNION ALL SELECT 'DECIMAL(18,2)', i, hash((i / 100)::DECIMAL(18,2)) FROM range(1000000) t(i)
UNION ALL SELECT 'DATE', i, hash(DATE '1970-01-01' + i::INTEGER) FROM range(200000) t(i)
UNION ALL SELECT 'TIMESTAMP', i, hash(TIMESTAMP '2000-01-01' + i * INTERVAL 1 SECOND) FROM range(200000) t(i)
UNION ALL SELECT 'UUID', i, hash(md5(i::VARCHAR)::UUID) FROM range(200000) t(i)
UNION ALL SELECT 'hash(BIGINT, VARCHAR)', i, hash(i, 'c' || (i % 1000)) FROM range(1000000) t(i);
