# dbflink-sinker P0：SQL 能力验证

结果与结论见 `docs/DBFLINK-SINKER-DESIGN.md` §8。

| 程序 | 内容 |
|---|---|
| `P0.java` | COPY、暂存表并入事务与回滚、MERGE 多分支、ON CONFLICT、并发 append/MERGE（参数 `withPk`：单机传 `true`，DuckLake 传 `false`） |
| `P1.java` | 并发冲突：key 不相交的 DELETE+INSERT、UPDATE；同一行 UPDATE；append 与 DELETE 并发 |
| `P2.java` | binary COPY 往返；4 个 writer 并发建暂存表并 COPY，同时全局提交上一 checkpoint |

注意：`P0.java` 最后一项"并发 UPDATE 行不相交"只有一个线程匹配到行，结论以 `P1.java` 为准。

## 运行

先起一个 dbserver（单机：`data_dir=<目录>`；DuckLake：`data_dir=:ducklake:`、`ducklake_meta=<本地文件>`、`ducklake_path=<目录>`），然后：

```
java -cp dbdriver/target/slackerdb-dbdriver-0.2.4.jar tools/dbflink-sinker/p0/P0.java jdbc:slackerdb://127.0.0.1:<port>/<db> true
java -cp dbdriver/target/slackerdb-dbdriver-0.2.4.jar tools/dbflink-sinker/p0/P1.java jdbc:slackerdb://127.0.0.1:<port>/<db>
java -cp dbdriver/target/slackerdb-dbdriver-0.2.4.jar tools/dbflink-sinker/p0/P2.java jdbc:slackerdb://127.0.0.1:<port>/<db>
# upsert 提交 SQL（P2 前）：最后一个参数为 true 时目标表带主键（只适用于单机）
java -cp dbdriver/target/slackerdb-dbdriver-0.2.4.jar tools/dbflink-sinker/p0/Upsert.java jdbc:slackerdb://127.0.0.1:<port>/<db> true
```

每个程序都会 DROP 并重建自己用的表，请在空库上运行。
