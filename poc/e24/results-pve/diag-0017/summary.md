# E24 诊断汇总

```
a97a02d3 poc: e24 runbook: re-test with DuckLake patch 0017 on PVE
moraine extension on 192.168.6.11: a00c87ed6c8c78fe1daf7d0524592a233bbdc7d6007ce6a84a23a3ca2af02c63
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
| select1 | 1.8 | 1.7 | -0.1 | 1.9 | 1.8 | -0.1 |
| dim | 6.5 | 13.1 | 6.6 | 6.5 | 13.2 | 6.7 |
| point | 19.5 | 28.4 | 8.9 | 19.7 | 28.7 | 9.0 |
| point_txn | 17.4 | 25.2 | 7.8 | 17.7 | 25.4 | 7.7 |
| range | 30.0 | 37.6 | 7.6 | 30.6 | 38.1 | 7.5 |
| join | 95.8 | 110.4 | 14.6 | 96.3 | 111.2 | 14.9 |

成员 n2 跑各类查询时，主节点 REST 端口上的请求（服务端耗时不含网络往返）：

```
REST requests seen on port 18432: 1825

case        queries  REST req/query  server ms/query  per endpoint: count/query, server ms (mean), response KB (mean)
select1         200            0.00             0.00  
dim             200            3.00             8.05  /v1/lake/snapshots/latest 2.00, 0.58 ms, 0.2 KB; /v1/lake/tables/1/scan 1.00, 6.89 ms, 6.5 KB
point           200            3.00            13.91  /v1/lake/snapshots/latest 2.00, 0.68 ms, 0.2 KB; /v1/lake/tables/2/scan 1.00, 12.56 ms, 6.8 KB
point_txn       200            1.00            12.12  /v1/lake/tables/2/scan 1.00, 12.12 ms, 6.2 KB
range            50            3.00            14.44  /v1/lake/snapshots/latest 2.00, 0.80 ms, 0.2 KB; /v1/lake/tables/2/scan 1.00, 12.83 ms, 6.6 KB
join             50            4.00            21.64  /v1/lake/snapshots/latest 2.00, 0.84 ms, 0.2 KB; /v1/lake/tables/1/scan 1.00, 7.42 ms, 6.5 KB; /v1/lake/tables/2/scan 1.00, 12.53 ms, 7.1 KB
```

## B：全表聚合

主节点 n1 上 c 个连接同时跑；CPU 为 n1 整机，测量期间每秒采样。

| 线程设置 | 并发 | 每条 p50 秒 | 吞吐 条/秒 | CPU 忙 % | iowait % | steal % |
| --- | --- | --- | --- | --- | --- | --- |
| 8 | 1 | 5.83 | 0.165 | 87 | 0 | 0 |
| 8 | 1（成员 n2） | 5.77 | 0.167 | - | - | - |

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
-- 16 ms

-- SELECT version()
v2.0.1
-- 4 ms
```

## B 基线：不经 dbserver / DuckLake，n1 上直接用 DuckDB 读同一批 Parquet

（无结果，见 local-*.out）

执行计划（EXPLAIN ANALYZE）见各 threads-*/explain-n1.txt、explain-n2.txt；线程级 top 见 threads-*/top-c*.txt。
