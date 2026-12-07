# S3 conformance probe

- endpoint: http://127.0.0.1:9000
- bucket: m0-probe, prefix: m0-conformance/5e0a23b1-7d0e-432f-af58-8d7e60bdab1e/
- rounds: 100

| ID | 检查项 | 期望 | 实际 | 结论 |
| --- | --- | --- | --- | --- |
| C1 | If-None-Match: * 创建新对象 | 200，返回 ETag | HTTP 200 | PASS |
| C2 | If-None-Match: * 覆盖已存在对象 | 412（object_store 也接受 304），内容不变 | HTTP 412 PreconditionFailed，内容=original | PASS |
| C3 | If-Match 当前 ETag 更新 | 200，新 ETag 与旧 ETag 不同 | HTTP 200 | PASS |
| C4 | If-Match 过期 ETag 更新 | 412，内容不变 | HTTP 412 PreconditionFailed，内容=v2 | PASS |
| C5 | If-Match 不存在的对象 | 404 或 412，且对象仍不存在 | HTTP 404 NoSuchKey，存在=false | PASS |
| C6 | 条件创建 + 用户元数据读回 | HEAD 返回同一个 put id | HTTP 200，读回=b4afe722-1754-4ace-8ac2-4375db06e05a | PASS |
| C7 | PUT / HEAD / GET 的 ETag 一致 | 三者相同 | put="6654c734ccab8f440ff0825eb443dc7f" head="6654c734ccab8f440ff0825eb443dc7f" get="6654c734ccab8f440ff0825eb443dc7f" | PASS |
| C8 | GET If-None-Match 当前 ETag | 304（可选优化） | HTTP 304 | PASS |
| C9 | 跨客户端写后读（100 次） | 0 次读到旧值 | 0 次读到旧值 | PASS |
| C10 | 创建后立即 LIST（100 次） | 每次都能列出新对象 | 0 次未列出 | PASS |
| C11 | 删除后再条件创建 | 200 | HTTP 200 | PASS |
| C12 | If-Match 并发竞争（100 轮 × 8 个写者） | 每轮恰好 1 个成功，内容等于赢家 | 多赢或无赢家的轮数=0，内容不符=0，失败者状态码={412=700} | PASS |
| C13 | If-None-Match 并发创建（100 轮 × 8 个写者） | 每轮恰好 1 个成功，内容等于赢家 | 多赢或无赢家的轮数=0，内容不符=0，失败者状态码={412=700} | PASS |
| C14 | 串行 If-Match 更新延迟（200 次） | 记录 | p50=0.7ms p99=2.7ms max=3.4ms | INFO |

RESULT: PASS
