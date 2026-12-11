# S3 一致性探针

moraine 集群（`docs/CLUSTER-POC-DESIGN.md`）的正确性依赖对象存储的几条语义：

- 条件写：租约用 If-Match / If-None-Match，SlateDB 的 manifest 和 WAL 也用；
- 用户元数据：SlateDB 用它识别「写成功但响应丢失」；
- 强一致的写后读与 LIST。

**换用任何 S3 兼容存储（包括 AWS S3）之前，先用这个程序检查一遍。**

它是独立工程，不属于 SlackerDB 的 Maven reactor。SDK 的自动重试被关掉，看到的是存储的原始响应。

## 运行

```bash
cd tools/cluster-poc/s3-conformance && mvn -q package
S3_ENDPOINT=http://<主机>:<端口> S3_BUCKET=<桶> \
AWS_ACCESS_KEY_ID=<AK> AWS_SECRET_ACCESS_KEY=<SK> \
  java -jar target/s3-conformance-0.1.0.jar
```

| 环境变量 | 说明 |
| --- | --- |
| `S3_BUCKET` | 必填；程序只在 `m0-conformance/<随机 UUID>/` 前缀下读写 |
| `S3_ENDPOINT` | S3 兼容存储地址；AWS S3 留空 |
| `AWS_REGION` | 默认 `us-east-1` |
| `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` | 凭据 |
| `S3_PATH_STYLE` | 默认 `true` |
| `S3_CREATE_BUCKET` | `true` 时桶不存在就创建 |
| `PROBE_ROUNDS` | 并发竞争的轮数，默认 100 |

## 结果

最后一行是 `RESULT: PASS` 或 `RESULT: FAIL`。

| 检查项 | 内容 | 不通过意味着什么 |
| --- | --- | --- |
| C1–C5 | If-None-Match 创建、If-Match 更新，以及各自的冲突情况 | 不能用于集群：两个节点可能同时赢得租约 |
| C6 | 条件创建时写入的用户元数据能读回 | SlateDB 无法识别「写成功但响应丢失」 |
| C7 | PUT、HEAD、GET 返回的 ETag 一致 | 条件更新会误判 |
| C8 | GET If-None-Match 返回 304 | 可选优化，只记录 |
| C9、C10 | 跨客户端写后读、创建后立即 LIST | 不是强一致，新主可能读到旧的 catalog |
| C11 | 删除后再条件创建 | 租约重建失败 |
| C12、C13 | 多个写者并发 If-Match 更新 / If-None-Match 创建，每轮恰好一个成功 | 不能用于集群 |
| C14 | 串行条件写的延迟 | 只记录。p99 明显超过 1 秒时，租约续约（1 秒超时）会不稳定 |

PoC 的结果：SILO 在 Mac 和 Windows 上 C1–C13 全部通过，C14 的 p99 为几十毫秒。AWS S3 未实测。
