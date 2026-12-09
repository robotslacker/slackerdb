# M0 预检

集群 PoC 的第一阶段（见 `docs/CLUSTER-POC-DESIGN.md`）。不写 SlackerDB 代码，只回答三个问题：

1. moraine 在 S3 兼容存储上挂载、提交要多久；
2. S3 中断时，挂载和提交会不会无限等待、能不能取消、恢复后结果是什么；
3. 方案依赖的 S3 语义（条件写、元数据、强一致）在本地存储和 AWS S3 上是否一致。

本目录在 `poc/cluster` 分支上，不进入 master，也不属于 SlackerDB 的 Maven reactor。

## 内容

| 路径 | 用途 |
| --- | --- |
| `../../tools/s3-conformance/`（已移出） | S3 一致性探针（AWS SDK v2）：条件写、并发竞争、元数据、写后读、LIST 一致性。可对任意 S3 兼容存储或 AWS S3 运行 |
| `moraine-probe/` | moraine 探针（DuckDB JDBC 2.0.1.0）：挂载与提交耗时、fencing、S3 中断（Toxiproxy 注入） |
| `results-*.md` | 每次运行的原始输出，文件名标明平台与存储 |

## 环境

| 组件 | 版本 | 获取 |
| --- | --- | --- |
| 本地 S3 | SILO RELEASE.2026-12-07T07-00-00Z（MinIO 的维护分支，AGPLv3） | <https://github.com/pgsty/silo/releases>：`silo_*_darwin_arm64.tar.gz`、`silo_*_windows_amd64.zip`，下载后核对 `checksums.txt` |
| 故障注入 | Toxiproxy 2.13.0 | Mac：`brew install toxiproxy`；Windows：<https://github.com/Shopify/toxiproxy/releases> 的 `toxiproxy-server-windows-amd64.exe` |
| JDK / Maven | 21 / 3.9 | 与 SlackerDB 相同 |
| moraine 扩展 | moraine 克隆（`~/work/moraine`）中的 `build/release/extension/moraine/moraine.duckdb_extension` | 在克隆中执行 `cargo xtask build-extension`；Windows 见 `docs/moraine/WINDOWS-BUILD.md` |
| DuckDB httpfs | v2.0.1 官方扩展 | 第一次运行前用 DuckDB CLI 执行 `INSTALL httpfs;` |

MinIO 不再可用：开源仓库已归档，官方二进制下载返回 410；Homebrew 中最后一个版本（2025-10-15）在当前 macOS 上启动即崩溃（go-m1cpu 段错误）。

## 运行

先启动存储与 Toxiproxy（Windows 上把命令换成对应的 `.exe`，环境变量用 `set` / `$env:`）：

```bash
MINIO_ROOT_USER=m0admin MINIO_ROOT_PASSWORD=m0secret123 \
  silo server <数据目录> --address 127.0.0.1:9000 --console-address 127.0.0.1:9001
toxiproxy-server -host 127.0.0.1 -port 8474
```

S3 一致性探针：

```bash
cd ../../tools/s3-conformance && mvn -q package   # 已移到 tools/s3-conformance
S3_ENDPOINT=http://127.0.0.1:9000 S3_BUCKET=m0-probe S3_CREATE_BUCKET=true \
AWS_ACCESS_KEY_ID=m0admin AWS_SECRET_ACCESS_KEY=m0secret123 \
  java -jar target/s3-conformance-0.1.0.jar
```

moraine 探针（参数为场景名，缺省全部运行，约 5 分钟）：

```bash
cd moraine-probe && mvn -q package
MORAINE_EXT=<moraine.duckdb_extension 的绝对路径> S3_ENDPOINT=http://127.0.0.1:9000 S3_BUCKET=m0-probe \
AWS_ACCESS_KEY_ID=m0admin AWS_SECRET_ACCESS_KEY=m0secret123 \
  java -jar target/moraine-probe-0.1.0.jar [timing timing-latency fence outage-commit-refuse outage-commit-blackhole outage-attach-blackhole stale-commit]
```

注意：DuckDB S3 secret 的 `ENDPOINT` 必须写成带协议的 `http://host:port`。不带协议（DuckDB 的惯用写法）会让 moraine 内部 panic，并使整个 DuckDB 实例失效（见设计文档「M0 结果」）。

## 对 AWS S3 的运行

暂不进行。两个探针都支持 AWS：去掉 `S3_ENDPOINT`，设置 `AWS_REGION` 和真实凭证即可；结果另存为 `results-<平台>-aws-*.md`。
