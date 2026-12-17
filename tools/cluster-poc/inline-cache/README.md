# DuckLake 内联数据缓存污染的复现程序

分析见 [`docs/DUCKLAKE-INLINE-CACHE-BUG.md`](../../../docs/DUCKLAKE-INLINE-CACHE-BUG.md)。两个程序都是单文件 Java，
只依赖 DuckDB JDBC 2.0.1.0 和 moraine 扩展（`MORAINE_EXT`，默认 `~/work/moraine/build/release/extension/moraine/moraine.duckdb_extension`），
不需要 S3、不需要 dbserver。

```bash
J=~/.m2/repository/org/duckdb/duckdb_jdbc/2.0.1.0/duckdb_jdbc-2.0.1.0.jar

# 确定性复现：一条连接、无并发；每个读阶段都是新进程（缓存为空）。duckdb = DuckLake 自带的 DuckDB 元数据库
D=$(mktemp -d)
java -cp $J InlineCacheRepro.java $D duckdb write
java -cp $J InlineCacheRepro.java $D duckdb b@4     # 正确：[0, 1, 2]
java -cp $J InlineCacheRepro.java $D duckdb a,b@4   # 错误：Table with name b does not exist at version 4!

# 并发复现：moraine 主节点 + REST 成员，仿 dbflink-sinker 的暂存与提交
java -cp $J InlineCacheLoad.java $(mktemp -d) 10 member 0    # 静默少尾行
java -cp $J InlineCacheLoad.java $(mktemp -d) 10 primary 0   # Cannot open file "ducklake_inlined_data_*"
java -cp $J InlineCacheLoad.java $(mktemp -d) 10 member 500  # 每 500 ms 刷写一次内联数据
```

`InlineCacheLoad` 发现行数不符时回滚该轮，打印这张暂存表的诊断：同一事务/新连接的读数、`ducklake_table`、
`ducklake_inlined_data_tables`、`ducklake_schema_versions`、数据文件，以及在元数据库里逐个版本探测
`ducklake_inlined_data_<表>_<版本>` 的结果。

`experiment-catalog.diff` 是验证根因用的试验性修改（对 moraine 构建目录里打过补丁的 DuckLake 源码），不是正式修复。
