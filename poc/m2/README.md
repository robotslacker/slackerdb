# M2：dbserver 集群模式端到端测试

两个 dbserver 节点 + S3 兼容存储（SILO）+ moraine catalog。脚本先让 a 成为主节点、b 为 StandBy，
客户端每 100 ms 经 JDBC 多主机串自动提交插入一行，期间：

1. `kill -9` 主节点 a，b 接管；
2. 重启 a，a 以 StandBy 加入；
3. `SIGSTOP` 主节点 b 9 秒，a 接管；`SIGCONT` 后 b 自我降级。

最后对账：确认成功（OK）的行必须存在，确定失败（FAIL：57P03 / 25006 / 未连上）的行必须不存在，
结果未知（UNKNOWN：连接中断、40003）的行两者皆可。

```bash
mvn -q -pl dbmoraine,dbserver -am install -DskipTests
mvn -q -pl dbserver dependency:build-classpath -Dmdep.outputFile=/tmp/dbserver.cp
export CP="$PWD/../../dbserver/target/classes:$(cat /tmp/dbserver.cp)"
export MORAINE_EXT=<moraine.duckdb_extension 路径>
export AWS_ACCESS_KEY_ID=<key> AWS_SECRET_ACCESS_KEY=<secret>
# 可选：S3_ENDPOINT（默认 http://127.0.0.1:9000）、S3_BUCKET（默认 m0-probe）、WORK（输出目录）
./run-e2e.sh
```

DuckDB 的 `httpfs` 扩展需已安装（`~/.duckdb/extensions/v2.0.1/<platform>/`）；集群模式启动时会 `LOAD httpfs`。
Windows 上用 Git Bash 运行，`kill -STOP` 不可用时跳过第 3 步。

节点配置模板见 `node.conf.template`，集群参数说明见
`dbserver/src/main/java/org/slackerdb/dbserver/cluster/ClusterConfig.java`。
