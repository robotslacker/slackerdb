# hash-compare

dbsharding 的 shuffle 用 DuckDB 的 `hash()` 给数据分区。集群里的节点可以是不同的平台，所以同一个值在每个平台上必须得到同一个 hash 值，否则同一个键会被分到不同的分区，Join 和聚合的结果就会出错。

这个工具通过 SlackerDB 使用的 DuckDB JDBC 驱动（`duckdb_jdbc` 2.0.1.0，一个 jar 里带了各平台的本地库）计算一批值的 `hash()`，每一组输出一个摘要。在不同的机器上运行，逐行比较输出即可。

## 运行

需要 Java 17 或更高版本，不需要编译：

```
java -cp duckdb_jdbc-2.0.1.0.jar HashCompare.java hash_cases.sql out
```

`duckdb_jdbc-2.0.1.0.jar` 可以用 SlackerDB 安装目录里的那个，也可以从 Maven Central 下载。运行约 2 秒，输出写到标准输出，每个值的明细写到 `out/cases.csv`（两个平台不一致时用它找出具体是哪个值）。

## 覆盖的值

* 各种宽度的整数、无符号整数、HUGEINT、BOOLEAN；各种物理宽度的 DECIMAL。
* FLOAT、DOUBLE，包括 `0.0` / `-0.0`、`NaN` / `-NaN`、正负无穷、最小的非规格化数。
* VARCHAR（空串、12 字节以内和以上的字符串、中文、emoji、1000 字节长串）、NOCASE 排序规则、BLOB、BIT、UUID、ENUM。
* DATE、TIME、TIMETZ、各种精度的 TIMESTAMP、TIMESTAMPTZ、INTERVAL。
* LIST、ARRAY、STRUCT、MAP、UNION，以及其中的 NULL。
* 多列组合键 `hash(a, b)`。
* 批量：BIGINT、INTEGER、VARCHAR、DOUBLE、DECIMAL、DATE、TIMESTAMP、UUID、组合键，共 680 万个值；`parts16` 行是按 `hash % 16` 分成 16 个分区后各分区行数的摘要。

## 参考输出

见 docs/DBSHARDING-DESIGN.md §15.4。`os=` 和 `platform=` 两行因平台而不同，其余各行必须完全相同。
