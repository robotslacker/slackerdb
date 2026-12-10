# E24 诊断汇总

```
9fdf71aa poc: e24 diag for the member latency and the full-scan CPU
```

```
8
BIOS Model name:                         pc-i440fx-10.1
               total        used        free      shared  buff/cache   available
Mem:              31           1          28           0           2          29
```

## A：短查询，主节点 n1 与成员 n2（单线程，毫秒）

### threads-8

| 查询 | n1 p50 | n2 p50 | 差 | n1 均值 | n2 均值 | 差 |
| --- | --- | --- | --- | --- | --- | --- |
| select1 | 1.8 | 2.0 | 0.2 | 1.9 | 2.0 | 0.1 |
| dim | 6.5 | 19.6 | 13.1 | 6.6 | 19.9 | 13.2 |
| point | 19.6 | 36.8 | 17.2 | 19.8 | 37.0 | 17.2 |
| point_txn | 17.5 | 25.6 | 8.1 | 17.8 | 25.8 | 7.9 |
| range | 30.1 | 46.8 | 16.7 | 30.5 | 47.3 | 16.8 |
| join | 96.2 | 126.3 | 30.1 | 96.6 | 126.5 | 29.8 |

成员 n2 跑各类查询时，主节点 REST 端口上的请求（服务端耗时不含网络往返）：

```
REST requests seen on port 18432: 2401

case        queries  REST req/query  server ms/query  per endpoint: count/query, server ms (mean), response KB (mean)
select1         200            0.00             0.00  
dim             200            4.00            13.81  /v1/lake/snapshots/latest 2.00, 0.58 ms, 0.2 KB; /v1/lake/tables/1/scan 2.00, 6.33 ms, 6.3 KB
point           200            4.00            21.36  /v1/lake/snapshots/latest 2.00, 0.67 ms, 0.2 KB; /v1/lake/tables/2/scan 2.00, 10.00 ms, 21.2 KB
point_txn       200            1.00            12.26  /v1/lake/tables/2/scan 1.00, 12.26 ms, 6.2 KB
range            50            4.00            22.65  /v1/lake/snapshots/latest 2.00, 0.82 ms, 0.2 KB; /v1/lake/tables/2/scan 2.00, 10.50 ms, 21.2 KB
join             50            6.00            35.02  /v1/lake/snapshots/latest 2.00, 0.83 ms, 0.2 KB; /v1/lake/tables/1/scan 2.00, 6.80 ms, 6.3 KB; /v1/lake/tables/2/scan 2.00, 9.88 ms, 21.5 KB
```

### threads-default

| 查询 | n1 p50 | n2 p50 | 差 | n1 均值 | n2 均值 | 差 |
| --- | --- | --- | --- | --- | --- | --- |
| select1 | 1.8 | 1.8 | 0.0 | 1.9 | 1.8 | -0.0 |
| dim | 6.5 | 19.3 | 12.8 | 6.6 | 19.4 | 12.8 |
| point | 19.7 | 35.7 | 16.0 | 19.6 | 35.8 | 16.2 |
| point_txn | 17.1 | 24.6 | 7.5 | 17.1 | 24.6 | 7.5 |
| range | 39.2 | 55.3 | 16.1 | 39.7 | 57.9 | 18.2 |
| join | 176.7 | 204.2 | 27.5 | 177.0 | 204.6 | 27.5 |

成员 n2 跑各类查询时，主节点 REST 端口上的请求（服务端耗时不含网络往返）：

```
REST requests seen on port 18432: 2401

case        queries  REST req/query  server ms/query  per endpoint: count/query, server ms (mean), response KB (mean)
select1         200            0.00             0.00  
dim             200            4.00            13.61  /v1/lake/snapshots/latest 2.00, 0.59 ms, 0.2 KB; /v1/lake/tables/1/scan 2.00, 6.21 ms, 6.3 KB
point           200            4.00            20.96  /v1/lake/snapshots/latest 2.00, 0.68 ms, 0.2 KB; /v1/lake/tables/2/scan 2.00, 9.80 ms, 21.2 KB
point_txn       200            1.00            11.80  /v1/lake/tables/2/scan 1.00, 11.80 ms, 6.2 KB
range            50            4.00            21.22  /v1/lake/snapshots/latest 2.00, 0.71 ms, 0.2 KB; /v1/lake/tables/2/scan 2.00, 9.90 ms, 21.3 KB
join             50            6.00            33.87  /v1/lake/snapshots/latest 2.00, 0.79 ms, 0.2 KB; /v1/lake/tables/1/scan 2.00, 6.55 ms, 6.3 KB; /v1/lake/tables/2/scan 2.00, 9.60 ms, 21.5 KB
```

## B：全表聚合

主节点 n1 上 c 个连接同时跑；CPU 为 n1 整机，测量期间每秒采样。

| 线程设置 | 并发 | 每条 p50 秒 | 吞吐 条/秒 | CPU 忙 % | iowait % | steal % |
| --- | --- | --- | --- | --- | --- | --- |
| 8 | 1 | 5.82 | 0.166 | 87 | 0 | 0 |
| 8 | 2 | 10.89 | 0.169 | 93 | 0 | 0 |
| 8 | 4 | 20.37 | 0.169 | 95 | 0 | 0 |
| 8 | 8 | 31.31 | 0.169 | 97 | 0 | 0 |
| 8 | 1（成员 n2） | 5.78 | 0.167 | - | - | - |
| default | 1 | 12.33 | 0.080 | 25 | 0 | 0 |
| default | 2 | 16.18 | 0.114 | 36 | 0 | 0 |
| default | 4 | 22.87 | 0.151 | 56 | 0 | 0 |
| default | 8 | 42.45 | 0.169 | 92 | 0 | 0 |
| default | 1（成员 n2） | 12.17 | 0.081 | - | - | - |

threads-8 时 n1 的 DuckDB 设置：

```
-- SELECT name, value FROM duckdb_settings() WHERE name IN ('threads', 'external_threads', 'memory_limit', 'max_memory', 'enable_external_file_cache', 'enable_object_cache', 'enable_http_metadata_cache', 'preserve_insertion_order', 'worker_threads') ORDER BY 1
enable_external_file_cache	true
enable_http_metadata_cache	false
external_threads	1
max_memory	18.6 GiB
memory_limit	18.6 GiB
preserve_insertion_order	true
threads	8
worker_threads	8
-- 18 ms

-- SELECT version()
v2.0.1
-- 4 ms
```

threads-default 时 n1 的 DuckDB 设置：

```
-- SELECT name, value FROM duckdb_settings() WHERE name IN ('threads', 'external_threads', 'memory_limit', 'max_memory', 'enable_external_file_cache', 'enable_object_cache', 'enable_http_metadata_cache', 'preserve_insertion_order', 'worker_threads') ORDER BY 1
enable_external_file_cache	true
enable_http_metadata_cache	false
external_threads	1
max_memory	18.6 GiB
memory_limit	18.6 GiB
preserve_insertion_order	true
threads	2
worker_threads	2
-- 18 ms

-- SELECT version()
v2.0.1
-- 4 ms
```

## B 基线：不经 dbserver / DuckLake，n1 上直接用 DuckDB 读同一批 Parquet

| 来源 | threads | 文件数 | 三次耗时（秒） |
| --- | --- | --- | --- |
| disk | 2 | 120 | 12.41, 12.39, 12.32 |
| disk | 8 | 120 | 6.02, 6.01, 6.02 |
| s3 | 2 | 120 | 13.70, 12.29, 12.27 |
| s3 | 8 | 120 | 7.62, 5.79, 5.79 |

执行计划（EXPLAIN ANALYZE）见各 threads-*/explain-n1.txt、explain-n2.txt；线程级 top 见 threads-*/top-c*.txt。
