# M3：StandBy 转发端到端测试

三个 dbserver 节点 + S3 兼容存储（SILO）+ moraine catalog。客户端连到 StandBy 时，整条连接被转发到主节点。

脚本先让 a 成为主节点、b 与 c 为 StandBy，然后：

1. 测 `SELECT 1` 往返延迟：直连主节点 a，以及经 StandBy b 转发；
2. 三个写者每 100 ms 自动提交插入一行：两个分别固定连 a、c（所连节点是 StandBy 时全部经转发），一个用多主机串；
3. `kill -9` 主节点 a，b 或 c 接管；重启 a，a 以 StandBy 加入；
4. `SIGSTOP` 现任主节点 9 秒，另一个节点接管；a、c 中落选的一个仍是 StandBy，会因任期变化断开连向旧主的连接；`SIGCONT` 后旧主自我降级。

最后对每个写者分别对账：确认成功（OK）的行必须存在，确定失败（FAIL：57P03 / 25006 / 未连上）的行必须不存在，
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

前置条件与 M2 相同（见 `poc/m2/README.md`）。脚本兼容 macOS 自带的 bash 3.2；Windows 上用 Git Bash 运行，`kill -STOP` 不可用时跳过第 4 步。
