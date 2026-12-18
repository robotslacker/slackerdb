# dbflink-sinker 集群测试方案（PVE 测试环境，moraine + SILO）

状态：第 11 版（2026-12-18，加了第 9 轮）。给执行测试的同事：第 8 轮证实限制合并文件数没有用（结果文档"第 8 轮"的研发结论），现在做**"第 9 轮"**一节：放宽租约时序、维护恢复默认，在新前缀 `f6` 上跑完剩下的用例。前缀：第 4 轮及以前 `f3`，第 5–7 轮 `f4`，第 8 轮 `f5`，第 9 轮 `f6`；租约：第 3–8 轮 2 / 6 / 10 / 3 秒，第 9 轮 3 / 20 / 30 / 10 秒（续约间隔 / 降级时限 / TTL / 请求超时）。其余各节是参考。

## 第 9 轮：放宽租约时序，维护恢复默认，在新前缀 `f6` 上跑完剩下的用例

第 8 轮（结果文档"第 8 轮"）的结论：

- `MAX_COMPACTED_FILES` 限制的是一次合并**产出**的文件数（每个最大约 512 MB），不是参与合并的文件数，所以 `=10` 什么也没限住：1.55 GB 的 `sr2a` 每次都被整表重写。
- 换主的直接原因是 SILO 唯一的磁盘 sda：写入超过约 40 MB/s 时写延迟升到 0.6–1.3 秒（Flink 写入 10–18 MB/s 时不到 35 ms），合并正好以 40–55 MB/s 写。
  续约的单次请求超时 3 秒、6 秒没续上就降级，于是合并开始约 7 秒后主节点丢租约。不只是合并，任何一次全速的大写入都可能这样。

这一轮不再限制维护，而是放宽租约时序，让主节点扛得住几秒的存储延迟：

| 配置项 | 第 3–8 轮 | 第 9 轮 |
|---|---|---|
| `cluster.lease_renew_interval_ms` | 2000 | 3000 |
| `cluster.lease_demote_after_ms` | 6000 | 20000 |
| `cluster.lease_ttl_ms` | 10000 | 30000 |
| `cluster.lease_request_timeout_ms` | 3000 | 10000 |

代价是故障切换变慢：主节点被 `kill -9` 后，要约 30 秒加挂载时间才有新主（以前约 10 秒）。sinker 默认提交重试 10 次、退避最长 30 秒，覆盖得住。
维护用 slackerdb 的默认设置（`node.conf` 里不写 `lake.moraine.*`）。扩展不换，仍是 `5c99c6d7…`；退避修复 morainedb/moraine#687 仍未合并，不引入。

**0. 开始前**（driver 上）：3 台应当都停着（第 8 轮最后停掉了）。`f4`、`f5` 都不再需要，先删掉；在 SILO 上开整轮的 iostat：

```bash
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl is-active slackerdb'; done        # 都是 inactive（或 failed）
ssh root@192.168.6.17 'rm -rf /data/silo/flink/f4 /data/silo/flink/f5; ls /data/silo/flink; df -h /data/silo | tail -1'   # 没有 f4、f5、f6
ssh root@192.168.6.17 'nohup iostat -t -x 5 > /root/iostat-round9.log 2>&1 &'
mkdir -p /root/flink-test/round9
```

**1. 前缀 `f6`、默认维护、新的租约时序**：

```bash
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  ssh $h "echo \$(hostname) \$(sha256sum ~/.duckdb/extensions/v2.0.1/linux_amd64/moraine.duckdb_extension | cut -c1-16)"   # 3 台都应为 5c99c6d76a8ca0a9
  ssh $h "cp -n /opt/slackerdb/node.conf /opt/slackerdb/node.conf.round8; sed -i '/^lake\.moraine\./d; /^cluster\.lease_\(renew_interval\|demote_after\|ttl\|request_timeout\)_ms=/d; s#/flink/f5/#/flink/f6/#g' /opt/slackerdb/node.conf"
  ssh $h "printf 'cluster.lease_renew_interval_ms=3000\ncluster.lease_demote_after_ms=20000\ncluster.lease_ttl_ms=30000\ncluster.lease_request_timeout_ms=10000\n' >> /opt/slackerdb/node.conf"
  ssh $h "grep -c '/flink/f6/' /opt/slackerdb/node.conf; grep -c '^lake\.moraine\.' /opt/slackerdb/node.conf; grep '^cluster\.lease_' /opt/slackerdb/node.conf"   # 2、0，再加上面 4 行
done
sed -i 's/^P=f5 /P=f6 /' /root/flink-test/env.sh; . /root/flink-test/env.sh; echo $P   # f6
```

按第 5 轮第 1 步的顺序启动（n1 先成为主节点，再 n2、n3），然后：

```bash
ssh root@192.168.6.11 "grep 'moraine attach options' /opt/slackerdb/logs/node.log | tail -1"
# 应含 META_MAINTENANCE_MERGE_ADJACENT_FILES true，不含 MAX_COMPACTED_FILES；启动失败或日志里有 cluster.lease 相关的报错，就停下来报告
role        # 只有一台 is primary；再到 n4 上 alive，3 台都返回快照号
```

记下 `git log -1 --oneline`。

**2. 跑的用例**：与第 8 轮第 2 步相同（用例、参数、每个用例记的东西、两次 25 分钟空闲观察的命令都一样），只是：

- 表名 / sink.id 前面加 `t`：`tr2a`、`tr3a`、`tr3b`、`tb2`、`tb5`、`tb7`、`tc5`；
- 文件放在 `/root/flink-test/round9/`，空闲观察的 `N` 用 `tr2a`、`tr3a`；
- 每次空闲观察结束时，另外记下 SILO 上这 25 分钟的写延迟（`iostat` 里 sda 的 `w_await` 那一列）超过 500 ms 的次数：

  ```bash
  ssh root@192.168.6.17 "awk '\$1==\"sda\" && \$12>500 {n++} END{print n+0}' /root/iostat-round9.log"   # 整轮累计；两次观察各记一次，差值就是这一次的
  ```

**3. 判定**：与第 8 轮第 3 步相同，另外：

- 空闲观察里应当看到 `merge_adjacent_files | ran`，而且同时 `renewal overdue`、`Halting the process` 都是 0、主节点不变。这是这一轮要回答的问题：sda 写延迟升到约 1 秒时，主节点还能不能持有租约。
- 合并期间 `w_await` 超过 500 ms 是预期的，记下来就行，不算失败。
- `tb2`：每次杀主节点后到新主节点 `is primary` 的时间记下来（预期约 30–40 秒）；作业不应因此失败。

**4. 停止条件**：与第 8 轮第 4 步相同（任一台 10 分钟内 `renewal overdue` 3 次以上，或空闲观察里 `f6` 连续两次各涨 1 GB 以上）。停的时候同样把 `lake.moraine.maintenance=false` 写进 3 台的 `node.conf`，租约时序保持第 9 轮的不动，不再启动。

**5. 回退**到第 4 轮的环境：与第 8 轮第 5 步相同（`node.conf.round4` 里是第 3 轮的租约时序）。

**6. 交回**：结果放在 `poc/dbflink-sinker/results-pve-round9/`，内容同第 8 轮第 6 步（`round8` 都换成 `round9`），另加两次空闲观察的 `w_await` 计数、`tb2` 的换主耗时，以及 3 台的 `node.conf`（不含 `s3.env`）。

---

## 第 8 轮：限制每次合并的文件数，在新前缀 `f5` 上换合并后的构建跑完剩下的用例

第 7 轮（结果文档"第 7 轮"）确认了换主风暴来自自动维护：

- `merge_adjacent_files` 一次把整张表的文件合并重写（mr3a 是 104 个文件、1.35 GB），写满了 SILO，主节点自己的续约超时、进程在合并中途 halt；
- 失败或中断的维护在下一次检查（每 30 秒）就重来，没有退避；新主节点约 30 秒后开始同样的合并，约 40 秒后丢租约；
- 每次中断都留下一份没提交的重写文件，后面的清理步骤因合并失败被跳过：`f4` 的 `data` 155.7 GB，登记着的只有 4.07 GB。

已向 moraine 报告（morainedb/moraine#686）；退避的修复 morainedb/moraine#687 还在评审，**这一轮不引入**：第 8 轮要单独确认限制合并量够不够，而且这个 PR 改了目录里的维护状态格式，合并前的构建不该写进 `f5`。这一轮把每张表每次合并的文件数限制为 10 个（约 130 MB），其余维护设置不变，
看维护能不能在有数据的集群上正常完成、不再引起换主；同时换上合并后的构建（第 6 轮表格里的"新构建" `5c99c6d7…`），跑完第 6 轮没跑的用例。
`f4` 不再使用（里面约 150 GB 是遗留文件）。研发确认不再需要它：第 0 步如果 SILO 空闲不到 150 GB，先在 SILO 上 `rm -rf /data/silo/flink/f4` 再继续；空间够也可以删。

开跑说明（2026-12-18）：

- 扩展沿用 driver 上 `/root/moraine_fix` 已有的构建，不需要重新下载；3 台的 sha256 都应以 `5c99c6d76a8ca0a9` 开头。
- 顺序：sr2a、sr3a（各接 25 分钟空闲观察），然后 sr3b、sb2、sb5、sb7、sc5。
- 触发停止条件（10 分钟内 ≥ 3 次 `renewal overdue`，或 `f5` 两次各涨超过 1 GB）就停，把 3 台的 `lake.moraine.maintenance` 设成 `false`，再收集日志。
- 结果放 `results-pve-round8`，推到 gitee。

**0. 开始前**（driver 上）：3 台应当都停着（第 7 轮最后停掉了）。确认 `f5` 还不存在（第 6 轮第 3 步的对照没有做），在 SILO 上开整轮的 iostat：

```bash
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl is-active slackerdb'; done        # 都是 inactive（或 failed）
ssh root@192.168.6.17 'ls -d /data/silo/flink/f5 2>/dev/null || echo "f5 not found"; df -h /data/silo | tail -1'   # f5 not found；空闲至少 150 GB
ssh root@192.168.6.17 'nohup iostat -t -x 5 > /root/iostat-round8.log 2>&1 &'
mkdir -p /root/flink-test/round8
```

**1. 换新构建、前缀 `f5`、维护设置**：

```bash
cd /root/moraine_fix
sha256sum moraine-v2.0.1-extension-linux_amd64.zip      # 6353abf2…
unzip -o moraine-v2.0.1-extension-linux_amd64.zip moraine.duckdb_extension
sha256sum moraine.duckdb_extension                       # 5c99c6d7…
# 维护设置：与默认值相同，只多了 MAX_COMPACTED_FILES。配置了任意一个 option.MAINTENANCE_* 时默认值整组不用，所以要全部写上
cat > /root/flink-test/round8/maintenance.conf <<'EOF'
lake.moraine.option.MAINTENANCE_INTERVAL=INTERVAL '10 minutes'
lake.moraine.option.MAINTENANCE_KIND='routine'
lake.moraine.option.MAINTENANCE_AFTER_SNAPSHOTS=20000
lake.moraine.option.MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN=INTERVAL '1 hour'
lake.moraine.option.MAINTENANCE_FLUSH_INLINED_DATA=true
lake.moraine.option.MAINTENANCE_MERGE_ADJACENT_FILES=true
lake.moraine.option.MAINTENANCE_MERGE_ADJACENT_FILES_MAX_COMPACTED_FILES=10
lake.moraine.option.MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN=INTERVAL '1 hour'
EOF
E=.duckdb/extensions/v2.0.1/linux_amd64
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  ssh $h "cp -n ~/$E/moraine.duckdb_extension ~/$E/moraine.duckdb_extension.round5"    # 第 6 轮第 3 步没做，这里补上备份
  scp -q moraine.duckdb_extension $h:$E/moraine.duckdb_extension
  ssh $h "echo \$(hostname) \$(sha256sum ~/$E/moraine.duckdb_extension | cut -c1-16)"   # 3 台都应为 5c99c6d76a8ca0a9
  ssh $h "cp -n /opt/slackerdb/node.conf /opt/slackerdb/node.conf.round7; sed -i '/^lake\.moraine\./d; s#/flink/f4/#/flink/f5/#g' /opt/slackerdb/node.conf"
  ssh $h 'cat >> /opt/slackerdb/node.conf' < /root/flink-test/round8/maintenance.conf
  ssh $h "grep -c '/flink/f5/' /opt/slackerdb/node.conf; grep -c '^lake\.moraine\.' /opt/slackerdb/node.conf"   # 应为 2 和 8
done
sed -i 's/^P=f4 /P=f5 /' /root/flink-test/env.sh; . /root/flink-test/env.sh; echo $P   # f5
```

按第 5 轮第 1 步的顺序启动（n1 先成为主节点，再 n2、n3），然后：

```bash
ssh root@192.168.6.11 "grep 'moraine attach options' /opt/slackerdb/logs/node.log | tail -1"
# 应含 META_MAINTENANCE_MERGE_ADJACENT_FILES_MAX_COMPACTED_FILES 10；没有这一行、或启动日志里有 lake.moraine 相关的 WARN，就停下来报告
role        # 只有一台 is primary；再到 n4 上 alive，3 台都返回快照号
```

记下 3 台扩展的 sha256 和 `git log -1 --oneline`。

**2. 跑的用例**，都按第 4 节的固定步骤；表名 / sink.id 前面加 `s`（与第 6 轮计划相同）。前两个用例之后各做一次 **25 分钟的空闲观察**（覆盖两次以上的定期维护）：

| 顺序 | 用例 | 参数 | 表 / sink.id | 之后 |
|---|---|---|---|---|
| 1 | R2 | 同第 4 轮 R2 | `sr2a` | 空闲观察 25 分钟 |
| 2 | R3 | 同第 4 轮 R3 | `sr3a` | 空闲观察 25 分钟 |
| 3 | R3 | 同第 4 轮 R3 | `sr3b` | |
| 4 | B2 杀主节点 | 第 6 节 B2 | `sb2` | |
| 5 | B5 随机杀节点 | 第 6 节 B5 | `sb5` | |
| 6 | B7 upsert + 随机杀节点 | 第 6 节 B7 | `sb7` | |
| 7 | C5 | 第 4 轮 C5 | `sc5` | |

- 超时上限 2 小时。每个用例开始前除了第 4 节第 0 步的检查，再记一次 `size`（`f5` 的大小）。
- 每个用例结束后记下：`logs <表> | grep -c "ducklake_inlined_data"`、`logs <表> | grep -c "failed to find table entry"`（都应当是 0），
  `commit attempt N failed` 的次数，以及用例期间 3 台的 `renewal overdue` 次数（`journalctl -u slackerdb --since <用例开始时间> | grep -c 'renewal overdue'`）。
- 第一个作业跑起来后照第 4 轮第 2 步查一次 `ducklake_options`，仍应有 `data_inlining_row_limit | 0 | SCHEMA | __dbflink`。

空闲观察（sr2a、sr3a 之后各一次；`N` 设成 `sr2a` 或 `sr3a`）：

```bash
N=sr2a
T0=$(date '+%F %T'); echo "$T0" > /root/flink-test/round8/idle-$N-start.txt
for i in 1 2 3 4 5 6; do echo "$(date +%T) $(ssh root@192.168.6.17 "du -sb /data/silo/flink/$P" | cut -f1)"; [ $i -lt 6 ] && sleep 300; done | tee /root/flink-test/round8/idle-$N-size.txt
for ip in 11 12 13; do echo "192.168.6.$ip $(ssh root@192.168.6.$ip "journalctl -u slackerdb --since '$T0' | grep -c 'renewal overdue'") $(ssh root@192.168.6.$ip "journalctl -u slackerdb --since '$T0' | grep -c 'Halting the process'")"; done | tee /root/flink-test/round8/idle-$N-lease.txt
role | tee /root/flink-test/round8/idle-$N-role.txt
```

然后在 n4 上（`<主节点IP>` 用 driver 上 `primary` 的结果，`N` 同上）：

```bash
N=sr2a
U="jdbc:slackerdb://<主节点IP>:5432/lake"
check sql --url "$U" "SELECT started_at, step, status, left(detail, 300) FROM moraine_maintenance_status('lake') ORDER BY started_at DESC LIMIT 100" > maint-$N.txt
check sql --url "$U" "SELECT step, status, count(*) FROM moraine_maintenance_status('lake') GROUP BY ALL ORDER BY ALL" | tee maint-$N-summary.txt
check sql --url "$U" "SELECT table_name, file_count, file_size_bytes FROM ducklake_table_info('lake') ORDER BY file_size_bytes DESC" > live-$N.txt
```

**3. 判定**：正确性与第 4 轮第 3 步相同（verify `RESULT PASS`；有 `Row count mismatch` 或少行时按那里的步骤保留现场）。另外：

- 空闲观察里 3 台的 `renewal overdue`、`Halting the process` 都应是 0，主节点不变；`maint-$N-summary.txt` 里 `merge_adjacent_files` 应有 `ran`、没有 `failed`。
- `f5` 的大小在空闲观察里可以小幅变化（合并写新文件，1 小时后才清理旧文件），但不应持续上涨；sr3a 之后，`f5` 应不超过 `live-sr3a.txt` 合计的 2 倍再加 5 GB。
- 没有 chaos 的 sr2a、sr3a、sr3b 期间，`renewal overdue` 应当是 0；有的话照常跑完这个用例，交回时标出来。
- C5 吞吐与第 4 轮对比，低 20% 以上记下来报告，不算失败。

**4. 出现第 5 轮那样的循环就马上停**：任一台 10 分钟内 `renewal overdue` 3 次以上，或空闲观察里 `f5` 连续两次各涨 1 GB 以上：

1. 停 runner，`flink cancel` 正在跑的作业；
2. 3 台都停掉，`node.conf` 里删掉 8 行 `lake.moraine.option.MAINTENANCE_*`，换成 `lake.moraine.maintenance=false`（`sed -i '/^lake\.moraine\./d' /opt/slackerdb/node.conf; echo 'lake.moraine.maintenance=false' >> /opt/slackerdb/node.conf`）；
3. 不要再启动，交回已有的结果。

**5. 回退**到第 4 轮的环境：3 台停掉，扩展换回 `.round4`，`node.conf.round4` 拷回 `node.conf`（前缀 `f3`、默认维护），`env.sh` 的 `P` 改回 `f3`。

**6. 交回**：结果放在 `poc/dbflink-sinker/results-pve-round8/`：

- 各用例的结果（按第 8 节），`round8/` 下的 `maintenance.conf` 和两次空闲观察的 `idle-*`；
- n4 上的 `maint-*.txt`、`live-*.txt`；
- SILO 的 `/root/iostat-round8.log`（整轮）；3 台整轮的 `journalctl -u slackerdb` 和 `node.log`；
- 版本：扩展 sha256 `5c99c6d7…`、前缀 `f5`、`git log -1 --oneline`。

---

## 第 7 轮：确认换主风暴是不是自动维护引起的（只观察，不跑用例）

第 6 轮第 2 步（结果文档"第 6 轮"）：腾出 304 GB 之后，空闲的集群仍在换主，`f4` 5 分钟涨了 3 GB。研发复核：

- 每个新主节点都在**成为主节点后约 40 秒**丢掉租约（7 次依次是 41.7、41.2、40.7、38.8、39.0、40.8、40.0 秒），非常规律。
- dbserver 默认的自动维护是 `routine` 类，moraine 对这一类**每 30 秒**检查一次是否该维护；从没成功过、或上次还有剩余工作时，马上就会执行一次：
  刷写内联数据、合并小文件，对 1.5 亿行的湖是大量写入。推测的循环：成为主节点 → 约 30 秒后开始维护 → SILO 被写满负荷 → 约 10 秒后续约超时、
  降级卡住、halt → 维护写了一半的文件没人引用、留在 SILO 上（`f4` 152 GB，实际数据约 10 GB）→ 维护没完成，下一个主节点又从头做。
- 第 5 轮的时间也对得上：00:41:57 第一次成为主节点，10 分钟后的第一次定期维护约在 00:52:27，第一次续约超时在 00:52:38；在这之前 mr2a 完全正常。
- 第 5 轮复盘里"磁盘满导致空闲风暴"不成立：磁盘满是这些遗留文件造成的结果。

这一轮只做观察：看 `f4` 多出来的空间在哪里，关掉自动维护后集群是否稳定，以及维护记录。**不跑任何用例，不手工执行任何维护，不删 `f4` 里的任何文件。**
扩展仍用第 5 轮扩展（`6766d3108d180e41`，第 6 轮第 2 步装着的），前缀 `f4`。

**0. 开始前**（driver 上）：3 台应当都是停着的（第 6 轮最后停掉了），确认一下，再在 SILO 上开整轮的 iostat：

```bash
. /root/flink-test/env.sh; echo $P      # f4
for ip in 11 12 13; do h=root@192.168.6.$ip; echo "$h $(ssh $h 'systemctl is-active slackerdb') $(ssh $h 'sha256sum ~/.duckdb/extensions/v2.0.1/linux_amd64/moraine.duckdb_extension' | cut -c1-16) $(ssh $h "grep -c '/flink/f4/' /opt/slackerdb/node.conf")"; done
# 每台应为：inactive（或 failed） 6766d3108d180e41 2
ssh root@192.168.6.17 'nohup iostat -t -x 5 > /root/iostat-round7.log 2>&1 &'
mkdir -p /root/flink-test/round7
```

**1. `f4` 的空间分布**（集群停着时做）：

```bash
ssh root@192.168.6.17 'cd /data/silo/flink/f4 && df -h /data/silo | tail -1 && du -sb * && echo --- && du -sb data/*/* 2>/dev/null | sort -n | tail -30 && echo --- && echo "objects: $(find . -name xl.meta | wc -l)"' | tee /root/flink-test/round7/f4-breakdown.txt
```

第一段是 `lake`（moraine 的 catalog 存储）、`lake_sys`、`data`（表的数据文件）各占多少；第二段是 `data` 下最大的 30 个表目录。
`objects` 那一行如果是 0（SILO 的磁盘格式不同），照样交回，不影响判断。

**2. 关掉自动维护，空闲观察 30 分钟**：

```bash
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  ssh $h "cp -n /opt/slackerdb/node.conf /opt/slackerdb/node.conf.round6; grep -q '^lake.moraine.maintenance=' /opt/slackerdb/node.conf || echo 'lake.moraine.maintenance=false' >> /opt/slackerdb/node.conf; grep '^lake.moraine.maintenance=' /opt/slackerdb/node.conf"
done
# 每台应打印 lake.moraine.maintenance=false
```

按第 5 轮第 1 步的顺序启动（n1 先成为主节点，再 n2、n3），然后：

```bash
ssh root@192.168.6.11 "grep 'moraine attach options' /opt/slackerdb/logs/node.log | tail -1"
# 应为 moraine attach options: []；还含 MAINTENANCE 就停下来报告
T0=$(date '+%F %T'); echo "$T0" > /root/flink-test/round7/idle-start.txt
role        # 只有一台 is primary；再到 n4 上 alive，3 台都返回快照号
for i in 1 2 3 4 5 6 7; do echo "$(date +%T) $(ssh root@192.168.6.17 'du -sb /data/silo/flink/f4' | cut -f1)"; [ $i -lt 7 ] && sleep 300; done | tee /root/flink-test/round7/idle-f4-size.txt
for ip in 11 12 13; do echo "192.168.6.$ip $(ssh root@192.168.6.$ip "journalctl -u slackerdb --since '$T0' | grep -c 'renewal overdue'") $(ssh root@192.168.6.$ip "journalctl -u slackerdb --since '$T0' | grep -c 'Halting the process'")"; done | tee /root/flink-test/round7/idle-lease.txt
role | tee /root/flink-test/round7/idle-role.txt
```

判定：

- 3 台的 `renewal overdue`、`Halting the process` 都是 0，30 分钟里一直是同一个主节点，`f4` 的大小基本不变：**确认是自动维护引起的**，做第 3 步。
- 仍有 `renewal overdue` 或 `f4` 仍在变大：推测不成立。也做第 3 步（维护记录照样有用），然后停下交回。

**3. 维护记录和实际的数据文件**（在 n4 上，`<主节点IP>` 用 driver 上 `primary` 的结果；第 2 步换主了就用最新的主节点）：

```bash
U="jdbc:slackerdb://<主节点IP>:5432/lake"
check sql --url "$U" "SELECT started_at, step, status, left(detail, 300) FROM moraine_maintenance_status('lake') ORDER BY started_at DESC LIMIT 100" | tee maint-status.txt
check sql --url "$U" "SELECT table_name, file_count, file_size_bytes FROM ducklake_table_info('lake') ORDER BY file_size_bytes DESC" | tee live-files.txt
check sql --url "$U" "SELECT count(*), max(snapshot_id) FROM ducklake_snapshots('lake')" | tee snapshots.txt
```

`live-files.txt` 是 catalog 里还登记着的数据文件，和第 1 步 `data` 的大小对比，就知道遗留了多少没人引用的文件。

**4. 收尾**：3 台停掉；`node.conf` 里的 `lake.moraine.maintenance=false` **保留**（打开维护再启动就会回到换主循环）；SILO 上的 iostat 停掉：

```bash
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl stop slackerdb'; done
ssh root@192.168.6.17 'pkill -f "iostat -t -x 5"'
```

不要删 `f4` 里的文件，遗留文件怎么清理等研发看完结果再定。

**5. 交回**：结果放在 `poc/dbflink-sinker/results-pve-round7/`：`round7/` 下的 `f4-breakdown.txt`、`idle-start.txt`、`idle-f4-size.txt`、
`idle-lease.txt`、`idle-role.txt`；n4 上的 `maint-status.txt`、`live-files.txt`、`snapshots.txt`；SILO 的 `/root/iostat-round7.log`；
3 台自 `T0` 起的 `journalctl -u slackerdb` 和 `node.log`。

---

## 第 6 轮：先查清第 5 轮的换主风暴，再换上合并后的 moraine 构建

第 5 轮（结果文档"第 5 轮（f4 + 修复扩展）进行中"）：mr2a、mr2b、mr3a 的正确性全部通过，`ducklake_inlined_data`、`failed to find table entry` 都是 0；
但集群随后陷入持续的租约超时换主（term 涨到 401），mr3b 的 precheck 失败。研发复核的结论：

- **新扩展写得快得多**：mr2a 258 秒，第 4 轮同样的 R2a 3130 秒。SILO 的写入从约 3 MB/s 涨到 12–17 MB/s，
  磁盘忙（20% 的采样 %util > 90%，mr3a 的 iowait 90 分位 95%，第 4 轮 3%）。
- **租约和数据在同一个 SILO 上**：SILO 慢时续约超过 3 秒，主节点降级；降级时关 DuckDB 连接超过 5 秒，进程 halt、重启，再抢任期，如此循环。
- **没有负载时还在继续**：02:03 之后没有作业，每台每小时仍有约 40 次超时；04:36 起 SILO 报 `minimum free drive threshold`（磁盘满了）。
  空闲时是谁在写、为什么会写满，现有数据回答不了（空闲时段没有 SILO 的 iostat）。
- 两个变量没有分开：第 4 轮 → 第 5 轮既换了扩展（早于 v0.11.0 → v0.11.0 + 修复），也从有 4 万多个快照的 `f3` 换到了空的 `f4`。

这一轮按顺序做 4 件事：腾空间、空闲观察、对照、换合并后的构建跑完剩下的用例。**每一步的判定不满足就停下来交回，不要往下做。**

**新构建**：fork 的 `slackerdb` 分支（`e13365a9`，moraine v0.11.0 之后 36 个提交，含已合并的 #668、#669、#672、#673）的 Linux x86-64 CI 构建，
store format 仍是 16，可以直接打开 `f4`，不需要迁移。

| 项 | 值 |
| --- | --- |
| 下载 | [moraine-v2.0.1-extension-linux_amd64](https://github.com/robotslacker/moraine/actions/runs/50203122362/artifacts/17186925321)（run 50203122362，需登录 GitHub）；负责人会放到 driver 的 `/root/moraine_fix/` |
| zip 的 sha256 | `6353abf221c901a0e3968322567ac46a6243f1658874063d9d44b03ddc727d49`（198,148,892 字节） |
| 解压后 `moraine.duckdb_extension` 的 sha256 | `5c99c6d76a8ca0a940f617d5e90d250121bd71aeeb1380fa9aea55a4203485cf`（242,294,790 字节） |

新 zip 与第 5 轮的同名，放到 `/root/moraine_fix/` 后会覆盖第 5 轮的 zip；第 5 轮的扩展 3 台节点上都装着，第 3 步换下来时会备份成 `.round5`。

各扩展的简称（下面都用这些名字）：

| 简称 | sha256 前 16 位 | 是什么 | 节点上的文件 |
| --- | --- | --- | --- |
| 第 4 轮扩展 | `a00c87ed6c8c78fe` | 早于 v0.11.0，store format 14 | `moraine.duckdb_extension.round4` |
| 第 5 轮扩展 | `6766d3108d180e41` | v0.11.0 + #668、#669 | 现在装着的；第 3 步备份为 `.round5` |
| 新构建 | `5c99c6d76a8ca0a9` | 合并后的 `e13365a9` | 第 4 步装上 |

**0. 停下来**：确认没有作业在跑（n4 上 `flink list -r`），runner 已停；然后先把 3 台都停掉，止住换主循环：

```bash
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl stop slackerdb'; done
```

在 SILO 上开一个贯穿整轮的 iostat（带时间戳），整轮结束再停：

```bash
ssh root@192.168.6.17 'nohup iostat -t -x 5 > /root/iostat-round6.log 2>&1 &'
```

**1. 腾空间**（负责人做）。先记下各前缀占的空间：

```bash
ssh root@192.168.6.17 'df -h /data/silo | tail -1; du -sb /data/silo/flink/* | sort -k2' | tee /root/flink-test/silo-du-before.txt
```

`f1`、`f2` 只是留着排查用的，可以删；`f3`（第 4 轮的回退）和 `f4`（第 5 轮）先留着。
删的方法由负责人定，**不要直接删 `/data/silo` 下的目录**（见第 9 节）。删完再记一次：

```bash
ssh root@192.168.6.17 'df -h /data/silo | tail -1; du -sb /data/silo/flink/* | sort -k2' | tee /root/flink-test/silo-du-after.txt
```

判定：剩余空间至少 150 GB（3.1 节），否则不要往下做。`silo-du-before.txt` 里 `f4` 的大小一起交回：第 5 轮 3 个用例只写了 1.5 亿行，
如果 `f4` 大得多，说明空闲时有东西在不停地写。

**2. 空闲观察 30 分钟**（第 5 轮扩展，`f4`，不跑作业）。按第 5 轮第 1 步的顺序启动（n1 先，再 n2、n3），然后：

```bash
T0=$(date '+%F %T'); echo "$T0" > /root/flink-test/idle-start.txt
role        # 只有一台 is primary；再到 n4 上 alive，3 台都返回快照号
for i in 1 2 3 4 5 6; do echo "$(date +%T) $(ssh root@192.168.6.17 'du -sb /data/silo/flink/f4' | cut -f1)"; sleep 300; done | tee /root/flink-test/idle-f4-size.txt
for ip in 11 12 13; do echo "192.168.6.$ip $(ssh root@192.168.6.$ip "journalctl -u slackerdb --since '$T0' | grep -c 'renewal overdue'") $(ssh root@192.168.6.$ip "journalctl -u slackerdb --since '$T0' | grep -c 'Halting the process'")"; done | tee /root/flink-test/idle-lease.txt
```

判定：

- 3 台的 `renewal overdue`、`Halting the process` 都是 0，`f4` 的大小基本不变：空闲风暴是磁盘满引起的，做第 3 步。
- 有 `renewal overdue`，或 `f4` 在空闲时持续变大：**停下来**，3 台都停掉，交回 `idle-*.txt`、`/root/iostat-round6.log` 和 3 台
  `journalctl -u slackerdb --since "$T0"`。

**3. 对照：第 4 轮扩展 + 新前缀 `f5`**，跑一次与 mr2a 相同的用例，看"快 10 倍"和 SILO 打满是扩展带来的，还是空 catalog 带来的：

```bash
E=.duckdb/extensions/v2.0.1/linux_amd64
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl stop slackerdb'; done
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  ssh $h "cp -n ~/$E/moraine.duckdb_extension ~/$E/moraine.duckdb_extension.round5; cp ~/$E/moraine.duckdb_extension.round4 ~/$E/moraine.duckdb_extension"
  ssh $h "echo \$(hostname) \$(sha256sum ~/$E/moraine.duckdb_extension | cut -c1-16)"   # 3 台都应为 a00c87ed6c8c78fe
  ssh $h "sed -i 's#/flink/f4/#/flink/f5/#g' /opt/slackerdb/node.conf; grep -c '/flink/f5/' /opt/slackerdb/node.conf"   # 应为 2
done
sed -i 's/^P=f4 /P=f5 /' /root/flink-test/env.sh; . /root/flink-test/env.sh; echo $P   # f5
```

按第 5 轮第 1 步的顺序启动，`role` / `alive` 正常后，按第 4 节的固定步骤跑一个用例：

| 用例 | 参数 | 表 / sink.id |
|---|---|---|
| X2 | 同第 4 轮 R2（`--parallelism 8 --writers 4 --max-rows 500000`，5000 万行） | `x2a` |

记下耗时，以及用例期间 3 台的 `renewal overdue` 次数（`journalctl -u slackerdb --since <用例开始时间> | grep -c 'renewal overdue'`）。
判定不分通过与否，结果用来对比：

- 耗时接近 mr2a（258 秒）、SILO 同样打满：快和打满都是空 catalog 带来的，与扩展无关；
- 耗时接近第 4 轮 R2a（3130 秒）、SILO 不忙：是 v0.11.0 以后的扩展写得更快、更重。

做完把 3 台停掉。

**4. 换上新构建，回到 `f4`**：

```bash
cd /root/moraine_fix
sha256sum moraine-v2.0.1-extension-linux_amd64.zip      # 6353abf2…
unzip -o moraine-v2.0.1-extension-linux_amd64.zip moraine.duckdb_extension
sha256sum moraine.duckdb_extension                       # 5c99c6d7…
E=.duckdb/extensions/v2.0.1/linux_amd64
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl stop slackerdb'; done
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  scp -q moraine.duckdb_extension $h:$E/moraine.duckdb_extension
  ssh $h "echo \$(hostname) \$(sha256sum ~/$E/moraine.duckdb_extension | cut -c1-16)"   # 3 台都应为 5c99c6d76a8ca0a9
  ssh $h "sed -i 's#/flink/f5/#/flink/f4/#g' /opt/slackerdb/node.conf; grep -c '/flink/f4/' /opt/slackerdb/node.conf"   # 应为 2
done
sed -i 's/^P=f5 /P=f4 /' /root/flink-test/env.sh; . /root/flink-test/env.sh; echo $P   # f4
```

按第 5 轮第 1 步的顺序启动，`role` / `alive` 正常。n1 的 `node.log` 里出现 `migration required` 就停下来报告，不要迁移。

**5. 跑的用例**，都按第 4 节的固定步骤；表名 / sink.id 前面加 `s`，与第 5 轮区分：

| 用例 | 参数 | 次数 | 表 / sink.id | 看什么 |
|---|---|---|---|---|
| R2 | 同第 4 轮 R2 | 1 | `sr2a` | 与 mr2a、x2a 对比耗时和 SILO 负载 |
| R3 | 同第 4 轮 R3 | 2 | `sr3a`、`sr3b` | 第 5 轮 mr3a 时开始出现风暴 |
| B2 杀主节点 | 第 6 节 B2 | 1 | `sb2` | 换主时的提交冲突和重试 |
| B5 随机杀节点 | 第 6 节 B5 | 1 | `sb5` | 同上，次数更多 |
| B7 upsert + 随机杀节点 | 第 6 节 B7 | 1 | `sb7` | upsert 路径 |
| C5 | 第 4 轮 C5 | 1 | `sc5` | 吞吐 |

- 超时上限 2 小时。每个用例开始前除了第 4 节第 0 步的检查，再记一次 `size`（`f4` 的大小）。
- 每个用例结束后记下：`logs <表> | grep -c "ducklake_inlined_data"`、`logs <表> | grep -c "failed to find table entry"`（都应当是 0），
  `commit attempt N failed` 的次数，以及用例期间 3 台的 `renewal overdue` 次数。

**6. 判定**：正确性与第 4 轮第 3 步相同（verify `RESULT PASS`；有 `Row count mismatch` 或少行时按那里的步骤保留现场）。另外：

- 没有 chaos 的 R2、R3 期间，`renewal overdue` 应当是 0。有的话照常跑完这个用例，但交回时标出来，并附 SILO 同一时段的 iostat。
- precheck 失败（集群不可用）就停下来，不要重启节点去"救"，3 台停掉后交回。
- C5 吞吐与第 4 轮对比，低 20% 以上记下来报告，不算失败。

**7. 回退**：3 台停掉，扩展换回 `.round4`、`node.conf` 的前缀改回 `f3`（`sed -i 's#/flink/f4/#/flink/f3/#g'`）、`env.sh` 的 `P` 改回 `f3`。
第 4 轮扩展打不开 `f4`，所以前缀一定要一起换回。

**8. 交回**：结果放在 `poc/dbflink-sinker/results-pve-round6/`：

- `silo-du-before.txt`、`silo-du-after.txt`、`idle-start.txt`、`idle-f4-size.txt`、`idle-lease.txt`；
- `x2a` 和第 5 步各用例的结果（按第 8 节）；
- SILO 的 `/root/iostat-round6.log`（整轮），3 台整轮的 `journalctl -u slackerdb` 和 `node.log`；
- 版本：3 步各自用的扩展 sha256 和前缀。

---

## 第 5 轮：换上修复了内联缺陷的 moraine 扩展（第 4 轮全部做完之后再开始）

**第 4 轮没跑完之前不要换扩展**，否则第 4 轮的结果无法判断是哪个版本的。

第 3 轮缺行的根因已经查明，是 moraine 和 DuckLake 的两处缺陷（结果文档"第 3 轮缺行的根因"）。
这一轮换上带两处修复的扩展，看它对 sinker 有没有副作用：

- moraine#668：DuckLake 不再把错误的 catalog 缓存到某个 schema 版本下；
- moraine#669：moraine 合并并发提交时，内联表登记在提交最终拿到的 schema 版本上。新行为：如果一个提交所基于的快照已被清理（snapshot expiry），moraine 会按提交冲突拒绝它，由客户端重试。

sinker 的暂存 schema 已经关闭内联，所以这一轮**不是**在集群上验证修复本身（修复已在本地和 PR 的并发测试里验证过），
而是回归：新扩展改动了提交路径，要确认正确性、换主和吞吐都没有变差。

**扩展**：fork `poc-restapi` 分支（`0a853b2`，moraine v0.11.0 加上 #668、#669）的 Linux x86-64 CI 构建。
第 4 轮的扩展 `a00c87ed…` 早于 v0.11.0，所以这一轮换的不只是两处修复，还有 v0.11.0 本身的改动（与第 4 轮的对比要按版本升级看）。
v0.11.0 起 store format 最低是 16，而 `f3` 是第 4 轮扩展写的 format 14，新扩展会拒绝打开（`migration required: store format 14 predates this binary's minimum (16)`）。
**不要**对 `f3` 执行 `moraine_migrate`：迁移后第 4 轮的扩展就打不开 `f3` 了，回退会失去退路。第 5 轮改用新前缀 `f4`（新的 catalog、新的数据），`f3` 原样保留。

| 项 | 值 |
| --- | --- |
| 下载 | [moraine-v2.0.1-extension-linux_amd64](https://github.com/robotslacker/moraine/actions/runs/49991498972/artifacts/17087079384)（run 49991498972，需登录 GitHub）；已下载到 driver 的 `/root/moraine_fix/` |
| zip 的 sha256 | `076b37846f12eba42fa3d40e0aeef56aacab636e43eaa626514cba75fe67676e`（198,119,803 字节） |
| 解压后 `moraine.duckdb_extension` 的 sha256 | `6766d3108d180e4128424cfd4302777562da4b922ec3bf39b47bc9243f401eaf`（242,210,646 字节） |

zip 里另有 `test-support/`，不用。

**0. 第 4 轮全部结束**：没有作业在跑（Web UI 上没有 RUNNING 的作业），runner 已停。

**1. 换扩展、换前缀**（driver 上）。3 台都要换，先全部停掉，再按 3.4 节的顺序启动（n1 先成为主节点）。jar 和其余配置不变，只改 `node.conf` 里的前缀 `f3` → `f4`：

```bash
cd /root/moraine_fix
sha256sum moraine-v2.0.1-extension-linux_amd64.zip      # 076b3784…
unzip -o moraine-v2.0.1-extension-linux_amd64.zip moraine.duckdb_extension
sha256sum moraine.duckdb_extension                       # 6766d310…
E=.duckdb/extensions/v2.0.1/linux_amd64
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl stop slackerdb'; done
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  ssh $h "cp -n ~/$E/moraine.duckdb_extension ~/$E/moraine.duckdb_extension.round4"   # 留着旧扩展，需要时换回（上次已备份过，-n 不会覆盖）
  scp -q moraine.duckdb_extension $h:$E/moraine.duckdb_extension
  ssh $h "echo \$(hostname) \$(sha256sum ~/$E/moraine.duckdb_extension | cut -c1-16)"   # 3 台都应为 6766d3108d180e41
  ssh $h "cp -n /opt/slackerdb/node.conf /opt/slackerdb/node.conf.round4; sed -i 's#/flink/f3/#/flink/f4/#g' /opt/slackerdb/node.conf; grep -c '/flink/f4/' /opt/slackerdb/node.conf"   # 应为 2（ducklake_meta、ducklake_path）
done
sed -i 's/^P=f3 /P=f4 /' /root/flink-test/env.sh; . /root/flink-test/env.sh; echo $P   # f4
ssh root@192.168.6.11 'systemctl start slackerdb'
until ssh root@192.168.6.11 "grep -q 'is primary for term' /opt/slackerdb/logs/node.log"; do sleep 2; done; echo "n1 is primary"
for ip in 12 13; do ssh root@192.168.6.$ip 'systemctl start slackerdb'; sleep 30; done
role       # 只有一台 is primary；再到 n4 上执行 alive，3 台都要返回快照号
```

Flink、sinker jar、测试工具都不用动。记下 3 台扩展的 sha256 和 `git log -1 --oneline`。
n1 的 `node.log` 里如果还出现 `migration required`，说明 node.conf 没改到，停下来检查，不要迁移。
`f4` 是空的 catalog，各用例照常自己建表；`data_inlining_row_limit` 由 sinker 在第一个作业启动时设上（第 2 步检查）。

**2. 跑的用例**，都按第 4 节的固定步骤；表名 / sink.id 前面加 `m`，与以前各轮区分：

| 用例 | 参数 | 次数 | 表 / sink.id | 看什么 |
|---|---|---|---|---|
| R2 | 同第 4 轮 R2 | 2 | `mr2a`、`mr2b` | 第 3 轮出过缺行的写法 |
| R3 | 同第 4 轮 R3 | 2 | `mr3a`、`mr3b` | 同上 |
| B2 杀主节点 | 第 6 节 B2 | 1 | `mb2` | 换主时的提交冲突和重试 |
| B5 随机杀节点 | 第 6 节 B5 | 1 | `mb5` | 同上，次数更多 |
| B7 upsert + 随机杀节点 | 第 6 节 B7 | 1 | `mb7` | upsert 路径 |
| C5 | 第 4 轮 C5 | 1 | `mc5` | 吞吐与第 4 轮对比 |

- 超时上限同第 4 轮，2 小时。
- 第一个作业跑起来后，照第 4 轮第 2 步查一次 `ducklake_options`，仍应有 `data_inlining_row_limit | 0 | SCHEMA | __dbflink`。

**3. 判定**：与第 4 轮第 3 步相同，另外：

- 每个用例结束后 `logs <表> | grep -c "ducklake_inlined_data"`，应当是 0；`logs <表> | grep -c "failed to find table entry"`，也应当是 0。
- 提交重试的次数（`commit attempt N failed`）和第 4 轮同类用例对比。如果明显变多，或者出现第 6 节没列出的报错消息，把这些消息原样摘出来交回（#669 新增了"基于的快照已被清理就拒绝提交"，这类拒绝应当被重试并最终成功）。
- C5 的吞吐比第 4 轮低 20% 以上，记下来报告；不算失败。

**4. 出问题时换回旧扩展**：3 台都停掉，把 `moraine.duckdb_extension.round4` 拷回 `moraine.duckdb_extension`，
把 `node.conf.round4` 拷回 `node.conf`（前缀回到 `f3`），`env.sh` 里的 `P` 改回 `f3`，按第 1 步的顺序启动，sha256 应为第 4 轮记下的 `a00c87ed…`。
旧扩展打不开 `f4`（format 16），所以回退时前缀一定要一起换回。

**5. 交回**：按第 8 节，结果放在 `poc/dbflink-sinker/results-pve-round5/`；版本一项写明扩展 sha256 `6766d310…` 和前缀 `f4`。

---

## 第 4 轮：验证缺行修复，补齐 C5、C6

> **12:51 快照后的修订（请先看）**：第 3 轮、第 4 轮报的"节点卡住"（n12、n13、n11 停在旧 term、几小时不写日志）
> **不是卡住**。按设计，成员不会因为换主而重新加入：它经本机 REST 中转挂载主节点的 catalog，换主后中转自动连到新主，
> 成员实例照常工作，所以 node.log 里最后一条仍是 `serves as a member of term <旧值>`，之后也没有新日志。
> n13 的 3 份 jstack 证实了这一点：没有任何线程阻塞，租约线程在正常运行。
> 因此 `role` 只能用来找主节点，不能用"3 台 term 相同"判断集群是否正常。改为：
>
> 1. 在 n4 的 env.sh 末尾加上 `alive`（只需加一次）：
>
>    ```bash
>    cat >> /opt/flink-test/env.sh <<'EOF'
>    # 3 台节点各自能否经自己读到 catalog：成员经 REST 到主节点，所以 3 台都返回快照号才算集群可用
>    alive() { for ip in 11 12 13; do echo "192.168.6.$ip $(check sql --url "jdbc:slackerdb://192.168.6.$ip:5432/lake?connectTimeout=5&socketTimeout=30" "SELECT max(snapshot_id) FROM ducklake_snapshots('lake')" 2>&1 | tail -1)"; done; }
>    EOF
>    ```
>
> 2. **每个用例开始前的集群检查**（替换第 4 节第 0 步的第一条，runner 的 precheck 也照此改）：
>    driver 上 `role` 恰好一台 `is primary for term N`，且 N 是 3 台里最大的；n4 上 `alive` 3 台都打印一个数字（快照号，彼此相近即可，不要求相同），
>    间隔 30 秒做两次都满足。成员显示的 term 比主节点小是正常的。
> 3. **卡住的定义**：某台节点 `alive` 连续 2 分钟报错（连不上、超时），而进程还在。只有这时才按下面第 4 步取 jstack 再重启。
>    只是"不写日志"不算。
> 4. 重启 Flink 时旧 TaskManager 可能还在（第 4 轮部署时遇到）：`stop-cluster.sh` 之后再 `pkill -f TaskManagerRunner; pkill -f StandaloneSessionClusterEntrypoint`，
>    `jps` 确认都没了再 `start-cluster.sh`，Web UI 上 TaskManager 数应为 2。

第 3 轮的主套件已经回答了大部分问题，C 组的吞吐数据也够了（结果文档"第 3 轮完整结果的研发复核"）。
剩下的是 `C2r500000a`、`C3cp10000a` 两例各少 3、4 行。研发已在 sinker 里做了两处修复：

- 暂存 schema `__dbflink` 关闭 DuckLake 数据内联，暂存表的数据全部写成 Parquet；
- 提交时核对读回的行数，不一致就回滚、作业失败（日志 `Row count mismatch`），不再把缺行的 checkpoint 记成已提交。

dbserver 也带上了降级耗时和 halt 前线程栈的诊断（`64793730`）。

**0. 停掉第 3 轮的补跑**。C1、C2、C3 的吞吐重跑不再需要。正在跑的用例 `flink cancel` 掉，runner 停掉。

**1. 编译、部署**（driver 上）：

```bash
cd /root/slackerdb && git pull && git log --oneline -3     # 要能看到 "dbflink-sinker: never commit staged rows that cannot be read back"
mvn -q -pl dbserver,dbflink-sinker -am package -DskipTests
# 集群节点：逐台换 jar 重启，前缀、node.conf、数据都不变
for ip in 11 12 13; do
  scp -q dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar root@192.168.6.$ip:/opt/slackerdb/jlib/
done
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl restart slackerdb'; sleep 60; done
role       # 只有一台 is primary（其余成员的 term 可以比它小）；再到 n4 上执行 alive，3 台都要返回快照号
# Flink：换 sinker jar（lib 下和 /opt/flink-test 下各一份），重编测试工具，重启 Flink
scp -q dbflink-sinker/target/slackerdb-dbflink-sinker-0.2.3.jar root@192.168.6.14:/opt/flink-test/
scp -q tools/dbflink-sinker/cluster/*.java root@192.168.6.14:/opt/flink-test/
ssh root@192.168.6.14 'cd /opt/flink-test && cp slackerdb-dbflink-sinker-0.2.3.jar /opt/flink-2.3.1/lib/ \
  && rm -rf classes && mkdir -p classes && javac -proc:none -d classes -cp "/opt/flink-2.3.1/lib/*" *.java \
  && jar cf cluster-test.jar -C classes . \
  && /opt/flink-2.3.1/bin/stop-cluster.sh; pkill -f TaskManagerRunner; pkill -f StandaloneSessionClusterEntrypoint; sleep 5; jps \
  && /opt/flink-2.3.1/bin/start-cluster.sh'
```

记下 `git log -1 --oneline` 的输出。

**2. 跑的用例**，都按第 4 节的固定步骤（prepare、提交、FINISHED 后 verify），**不开 chaos**：

| 用例 | 参数 | 次数 | 表 / sink.id |
|---|---|---|---|
| R2 | 同 C2，`--max-rows 500000` | 3 | `r2a`、`r2b`、`r2c` |
| R3 | 同 C3，`--checkpoint 10000` | 3 | `r3a`、`r3b`、`r3c` |
| C5 | 第 7 节 C5（提交和 verify 都带 `--keys 5000000`） | 2 | `c5a`、`c5b` |
| C6 | 第 7 节 C6（用 `URL1`；先在 n4 上 `check sql --url "$URL1" "SELECT 1"` 确认能连） | 2 | `c6a`、`c6b` |

- 超时上限放宽到 **2 小时**：这一轮看的是正确性，第 3 轮 50M 行有时要 60 分钟以上。
- 第一个用例 prepare 之后，作业跑起来前先确认内联已对暂存 schema 关闭（在 n4 上，`<主节点IP>` 用 `primary` 的结果）：

  ```bash
  check sql --url "jdbc:slackerdb://<主节点IP>:5432/lake" \
    "SELECT option_name, value, scope, scope_entry FROM ducklake_options('lake') WHERE option_name = 'data_inlining_row_limit'"
  ```

  第一个作业跑起来之后，应当有一行 `data_inlining_row_limit | 0 | SCHEMA | __dbflink`。没有这一行就停下来报告。

**3. 判定**：

- verify `RESULT PASS`：通过。
- 作业反复失败、日志里有 `Row count mismatch`：**新加的检查拦住了缺行**，不算通过也不算丢数。马上 `flink cancel`，**不要删 `__dbflink` 下的暂存表**，交回该用例的 `logs.txt`、`exceptions.json`、3 台节点同一时段的 node.log，以及：

  ```bash
  check sql --url "jdbc:slackerdb://<主节点IP>:5432/lake" \
    "SELECT table_name, file_count, file_size_bytes FROM ducklake_table_info('lake') WHERE table_name LIKE 'stg_<表>%'"
  ```

- verify 少行而日志里没有 `Row count mismatch`：最严重，停下所有用例，按上一条收集后报告。
- 每个用例结束后都 `logs <表> | grep -c "ducklake_inlined_data"` 记一下，应当是 0。

**4. 节点卡住时先取线程栈**。"卡住"按本节开头的定义：`alive` 对这台连续 2 分钟报错、进程还在（只是不写日志不算）。**重启之前**在那台节点上：

```bash
pid=$(systemctl show -p MainPID --value slackerdb)
for i in 1 2 3; do jstack $pid > /root/jstack-$(hostname)-$(date +%H%M%S).txt; sleep 10; done
# 没有 jstack 时：kill -3 $pid，栈会写进 journalctl -u slackerdb
```

把这 3 个文件一起交回。同样，node.log 里出现 `Halting the process: detaching term …` 时，交回它前后的 node.log（新 jar 会在这之前打印 `Stopping for demotion: … took N ms` 和 `Threads at halt …`）。

**5. 采样**：`cpu` 已包含 SILO（192.168.6.17）。每个用例期间另在 SILO 上开 `iostat -x 5 > iostat-<用例>.log`，用例结束后停掉。

**6. 交回**：按第 8 节，结果放在 `poc/dbflink-sinker/results-pve-round4/`。

---

以下是第 3 版（第 3 轮）的内容，第 4 轮需要时参考。


**第 3 轮**：与第 2 轮相同，只是租约参数从默认值改为 2 / 6 / 10 / 3 秒（3.4 节），报告里注明。第 2 轮的结果见结果文档。

**第 2 轮（补跑）**：第 1 轮的结果见 [DBFLINK-SINKER-CLUSTER-RESULTS.md](DBFLINK-SINKER-CLUSTER-RESULTS.md)。
A1–A3、B1–B3 已通过，结果沿用；这一轮**只跑 B4–B8、C 组、D 组**。按第 1 轮发现的问题，本文改了这些地方：

- 3.1：开始前 SILO 至少要有 150 GB 空闲，不够就不要开始；
- 3.4：数据前缀换成新的 `f3`（`f1`、`f2` 都不再用，也先别删，留着排查）；systemd 服务加上 `Environment=HOME=/root`；
- 3.5：Flink 的 `config.yaml` 保留默认的 `env.java.opts.all`（Java 21 需要它）；
- 4：每个用例开始前先确认集群稳定、只有一个作业在跑、SILO 有空间；`prepare` 失败就不要提交作业；
  用例超时或出错时必须先停掉作业，再做下一个；
- 测试工具：`check prepare` / `check verify` 遇到集群正在换主时会自动等待重试（最多 5 分钟），
  所以要用 `git pull` 后重新编译的测试工具（3.5 节）；
- B6：`flink stop` 打印的 savepoint 路径可能是 `file:/data/...`（一个斜杠），原样传给 `-s` 即可；
- 8：不论通过与否，都交回 3 台节点整个测试期间的 `journalctl -u slackerdb`。

- 环境就是之前跑 E24 的那套 PVE 虚拟机，机器的准备见 `tools/cluster-poc/e24/RUNBOOK-PVE.md`。
- 设计见 `docs/DBFLINK-SINKER-DESIGN.md`。
- 用户手册见 `docs/zh_cn/20-flink.adoc`（Flink）和 `docs/zh_cn/17-cluster.adoc`（集群）。

## 1. 要回答的问题

到目前为止，dbflink-sinker 只在单机 dbserver 和本地 DuckLake 上测过（设计稿 §13–§15）。这次在真正的 moraine 多节点集群、S3 存储上回答四个问题：

1. **正确性**：没有故障时，追加、Flink SQL 追加、upsert 三种写法的结果是否完全正确。
2. **exactly-once**：Flink 任务失败、集群节点被杀、换主、计划内停机、savepoint 重启之后，数据是否一行不多、一行不少。
3. **吞吐**：S3 上的吞吐，以及每次提交（把暂存表并入目标表）花多少时间。这决定要不要做 P4"集群零拷贝"（让暂存文件直接变成目标表的文件，省掉一次读写）。
4. **存储**：数据写两次（暂存表一次、目标表一次）在 S3 上多占多少、多久清掉。

## 2. 机器

沿用 E24 的 8 台 Rocky Linux 9.9 虚拟机，都用 root 操作。

| IP | 名称 | 这次的角色 | 配置 |
|---|---|---|---|
| 192.168.6.11 | n1 | SlackerDB 集群节点，第一个启动，成为主节点 | 8 vCPU、32 GB |
| 192.168.6.12 | n2 | SlackerDB 集群节点 | 8 vCPU、32 GB |
| 192.168.6.13 | n3 | SlackerDB 集群节点 | 8 vCPU、32 GB |
| 192.168.6.14 | n4 | **Flink**：JobManager 和 2 个 TaskManager；提交作业、核对结果都在这台上做 | 8 vCPU、32 GB |
| 192.168.6.15、.16 | n5、n6 | 不用，确认上面没有 dbserver 在跑 | |
| 192.168.6.17 | silo | S3（SILO，RUNBOOK-PVE 第 3 节已装好），这次用新的 bucket `flink` | 4 vCPU、16 GB |
| 192.168.6.18 | driver | 编译、分发、故障注入（`chaos.sh`）、采集 CPU 和存储大小 | 4 vCPU、8 GB |

Flink 单独放在 n4，不和集群节点混用，否则 CPU 互相抢，吞吐数据没有意义。

**下面每个命令块的开头都注明在哪台机器上执行**（driver 或 n4）。

## 3. 准备环境

### 3.1 前提（E24 时已做好，这里只检查）

在 driver 上执行：

```bash
for ip in 11 12 13 14 17; do
  ssh -o BatchMode=yes root@192.168.6.$ip 'echo "$(hostname): $(java -version 2>&1 | head -1)"'
done
for ip in 11 12 13; do
  ssh root@192.168.6.$ip 'echo "$(hostname): $(ls ~/.duckdb/extensions/v2.0.1/linux_amd64/ | tr "\n" " ")"; sha256sum ~/.duckdb/extensions/v2.0.1/linux_amd64/moraine.duckdb_extension | cut -c1-16'
done
ssh root@192.168.6.17 'systemctl is-active silo; df -h /data/silo | tail -1'
mvn -v | head -1
```

逐项核对：

- **免密登录和 Java**：5 台都能免密登录，`java` 都是 21。不是的话按 RUNBOOK-PVE 第 1、2 节处理。
- **扩展**：n1–n3 的扩展目录里都有 `httpfs.duckdb_extension` 和 `moraine.duckdb_extension`，并且三台 moraine 的 sha256 相同。
  - 应为 E24 第三次上机用的 `a00c87ed…`。
  - 如果负责人另外给了新的扩展，按 RUNBOOK-PVE 第 10 节的方法换上，三台必须一致，并记下 sha256。
  - 缺 httpfs 时按 RUNBOOK-PVE 第 7 节处理。
- **SILO 和磁盘**：silo 是 `active`，`/data/silo` 剩余空间至少 150 GB，**不够就不要开始**。这次所有用例加起来，在维护清理之前最多约占 100 GB。
  - 第 1 轮开始时只有 125 GB，后来写满了：SILO 返回 `507 ... minimum free drive threshold`，连租约也写不进去，三个节点整夜反复换主（term 涨到 362），之后的用例全部作废。
- **Maven**：driver 上是 3.9.16。

**停掉 E24 留下的节点**，在 driver 上执行：

```bash
cd /root/slackerdb/tools/cluster-poc/e24 && ./e24.sh stop
for ip in 11 12 13 14 15 16; do echo "192.168.6.$ip: $(ssh root@192.168.6.$ip 'pgrep -af "dbserver|E24" | grep -v pgrep' || echo none)"; done
```

每台都应显示 `none`。

### 3.2 编译

在 driver 上执行：

```bash
cd /root/slackerdb && git pull && git log -1 --oneline
mvn -q -pl dbserver,dbflink-sinker -am package -DskipTests
ls -l dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar dbflink-sinker/target/slackerdb-dbflink-sinker-0.2.3.jar
```

- 必须用 master 最新代码，`git log` 里要能看到 `test: dbflink-sinker cluster test round 2`。更早的测试工具在换主期间 `prepare` 会直接失败；再早的构建还缺少两种提交重试，B 组会出现不该有的失败。
- 只编这两个模块，不需要 Node。
- 记下 `git log -1 --oneline` 的输出，交回结果时要用。

### 3.3 S3 凭据和 bucket

在 driver 上执行。凭据就是 E24 时设的那一组，下面用 `<S3用户>`、`<S3密码>` 表示。凭据只放在 driver 的环境变量和节点上权限为 600 的 `/opt/slackerdb/s3.env` 里（3.4 节写入），**不要写进仓库里的任何文件**：

```bash
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
curl -s -o /dev/null -w '%{http_code}\n' --aws-sigv4 "aws:amz:us-east-1:s3" \
  --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" -X PUT http://192.168.6.17:9000/flink
```

返回 `200` 表示建好了；bucket 已经存在时返回 `409`，也可以。

### 3.4 部署集群节点 n1–n3

每台节点的部署内容：

- **程序**：`/opt/slackerdb/jlib/` 下的 standalone jar；
- **配置**：`/opt/slackerdb/node.conf`；
- **服务**：systemd 服务 `slackerdb`，进程退出后自动重启。B 组靠 `kill -9` 注入故障，这一点是必须的；
- **日志**：`/opt/slackerdb/logs/node.log`。

在 driver 上执行（同一个终端里，`AWS_*` 已经 export）：

```bash
cd /root/slackerdb
P=f3        # 本轮数据在 bucket 里的前缀（第 1 轮用过 f1、f2）；要从头重来（新的 catalog、新的数据）时换成 f4、f5…
for ip in 11 12 13; do
  h=root@192.168.6.$ip
  ssh $h 'systemctl stop slackerdb 2>/dev/null; mkdir -p /opt/slackerdb/jlib /opt/slackerdb/logs; rm -f /opt/slackerdb/logs/node.log'
  scp -q dbserver/target/slackerdb-dbserver-0.2.3-standalone.jar $h:/opt/slackerdb/jlib/
  ssh $h "umask 077; printf 'AWS_ACCESS_KEY_ID=%s\nAWS_SECRET_ACCESS_KEY=%s\n' '$AWS_ACCESS_KEY_ID' '$AWS_SECRET_ACCESS_KEY' > /opt/slackerdb/s3.env"
  ssh $h 'cat > /opt/slackerdb/node.conf' <<EOF
data=lake
data_dir=:ducklake:
ducklake_meta=moraine:s3://flink/$P/lake?rest_port=18432
ducklake_path=us-east-1:http://192.168.6.17:9000/flink/$P/data/
bind=192.168.6.$ip
port=5432
threads=8
memory_limit=16GB
cluster.moraine_cache_memory=1GB
cluster.lease_renew_interval_ms=2000
cluster.lease_demote_after_ms=6000
cluster.lease_ttl_ms=10000
cluster.lease_request_timeout_ms=3000
log=CONSOLE,/opt/slackerdb/logs/node.log
log_level=INFO
EOF
  ssh $h 'cat > /etc/systemd/system/slackerdb.service' <<'EOF'
[Unit]
Description=SlackerDB node (dbflink-sinker cluster test)
After=network-online.target
[Service]
EnvironmentFile=/opt/slackerdb/s3.env
# DuckDB 在 ~/.duckdb 下找 moraine 和 httpfs 扩展；systemd 默认不设 HOME，不加这行会找不到扩展
Environment=HOME=/root
WorkingDirectory=/opt/slackerdb
ExecStart=/usr/bin/java -Xmx6g -jar /opt/slackerdb/jlib/slackerdb-dbserver-0.2.3-standalone.jar start --conf /opt/slackerdb/node.conf
Restart=always
RestartSec=2
LimitNOFILE=65536
[Install]
WantedBy=multi-user.target
EOF
  ssh $h 'systemctl daemon-reload && echo "$(hostname) deployed"'
done
```

说明：

- 密码里不要有单引号，否则上面写 `s3.env` 那一行会出错。
- 配置按用户手册第 17 章，几处取值的原因：

| 项 | 取值 | 原因 |
|---|---|---|
| `threads=8` | 等于 vCPU 数 | 默认值按内存算只有 2 个线程，提交时的 `INSERT ... SELECT` 会很慢（E24 诊断） |
| `-Xmx6g` | | 服务端把每次 COPY 的数据整个放在堆里：写入子任务数 × 64 MB，8 个写入子任务就是 512 MB |
| `memory_limit=16GB`、`moraine_cache_memory=1GB` | | 进程内存上限约 6 + 16 + 1 + 0.3 ≈ 23 GB，低于 32 GB 的 80% |
| 租约参数 | 续约 2 s / 降级 6 s / 租约 10 s / 单次请求 3 s（默认是 1 / 3 / 5 / 1 秒） | 第 2 轮用默认值时，写入负载下 SILO 的小对象请求超过 1 秒，主节点反复续约超时（用户手册 17 章"对象存储繁忙"一节）。这组值能容忍连续一两次慢请求，换主约 12–20 秒 |
| 自动维护 | 默认（每 10 分钟，过期 1 小时前的快照） | D 组要观察它，所以**不要**像 E24 那样关掉 |

**启动**：先启动 n1，等它成为主节点，再启动 n2、n3。在 driver 上执行：

```bash
ssh root@192.168.6.11 'systemctl enable --now slackerdb'
until ssh root@192.168.6.11 "grep -q 'is primary for term' /opt/slackerdb/logs/node.log"; do sleep 2; done; echo "n1 is primary"
for ip in 12 13; do ssh root@192.168.6.$ip 'systemctl enable --now slackerdb'; done
for ip in 12 13; do until ssh root@192.168.6.$ip "grep -q 'serves as a member of term' /opt/slackerdb/logs/node.log"; do sleep 2; done; echo "192.168.6.$ip joined"; done
```

超过 2 分钟还没有输出时，看那台节点的日志：`ssh root@192.168.6.11 tail -50 /opt/slackerdb/logs/node.log`。常见原因有：

- 凭据错；
- bucket 不存在；
- 连不上 silo；
- 缺 httpfs。

**谁是主节点**：用 3.7 节的 `role` 查。每台显示的是它最近一次的身份，例如：

....
192.168.6.11 is primary for term 1
192.168.6.12 serves as a member of term 1
192.168.6.13 serves as a member of term 1
....

显示 `leaves term N` 时，表示这台刚交出主节点，还没重新加入。

注意：每台显示的是**它自己最近一次**成为主节点或加入的 term。换主后成员不会重新加入（REST 中转自动连到新主），所以成员的 term 可以一直比主节点小，日志里也不会再有新的一行，这是正常的。集群是否可用用 3.7 节的 `alive` 查。

### 3.5 部署 Flink（n4）

**在 driver 上**，把 sinker jar 和测试工具发到 n4：

```bash
cd /root/slackerdb
ssh root@192.168.6.14 'mkdir -p /opt/flink-test'
scp -q dbflink-sinker/target/slackerdb-dbflink-sinker-0.2.3.jar root@192.168.6.14:/opt/flink-test/
scp -q -r tools/dbflink-sinker/cluster/*.java root@192.168.6.14:/opt/flink-test/
```

**在 n4 上**（`ssh root@192.168.6.14`），安装 Flink 2.3.1：

```bash
dnf install -y java-21-openjdk-devel        # 编译测试工具要用 javac
cd /opt
curl -fLO https://archive.apache.org/dist/flink/flink-2.3.1/flink-2.3.1-bin-scala_2.12.tgz
curl -fLO https://archive.apache.org/dist/flink/flink-2.3.1/flink-2.3.1-bin-scala_2.12.tgz.sha512
sha512sum -c flink-2.3.1-bin-scala_2.12.tgz.sha512     # OK
tar -xzf flink-2.3.1-bin-scala_2.12.tgz
cp /opt/flink-test/slackerdb-dbflink-sinker-0.2.3.jar /opt/flink-2.3.1/lib/
mkdir -p /data/flink/checkpoints /data/flink/savepoints
```

`sha512sum -c` 报格式错误时，用 `sha512sum flink-2.3.1-bin-scala_2.12.tgz` 算出来，与 `.sha512` 文件里的值人工比对。

先备份原来的 `conf/config.yaml`，再整个换成下面的内容。原文件里的 `env.java.opts.all`（一串 `--add-opens`）要保留：
少了它，Java 21 上 `flink run` 会报 `InaccessibleObjectException ... java.util`（第 1 轮遇到过）。

```bash
cd /opt/flink-2.3.1
cp conf/config.yaml conf/config.yaml.orig
# 从原文件取出默认的 JVM 参数；它可能写成 env.java.opts.all: …，也可能写成嵌套的 env: / java: / opts: / all: …
ALL=$(grep -E '^[[:space:]]*(env\.java\.opts\.)?all:' conf/config.yaml.orig | head -1 | sed -E 's/^[[:space:]]*(env\.java\.opts\.)?all:[[:space:]]*//')
echo "$ALL" | grep -q 'add-opens=java.base/java.util' && echo "JVM 参数 OK" || echo "没取到默认 JVM 参数，停下来问负责人"
cat > conf/config.yaml <<EOF
env.java.opts.all: $ALL
jobmanager.rpc.address: localhost
jobmanager.rpc.port: 6123
jobmanager.bind-host: localhost
jobmanager.memory.process.size: 2g
taskmanager.bind-host: localhost
taskmanager.host: localhost
taskmanager.numberOfTaskSlots: 8
taskmanager.memory.process.size: 8g
parallelism.default: 4
rest.address: localhost
rest.bind-address: 0.0.0.0
execution.checkpointing.dir: file:///data/flink/checkpoints
execution.checkpointing.savepoint-dir: file:///data/flink/savepoints
EOF
```

- `rest.bind-address: 0.0.0.0`：让 driver 也能访问 Web UI 和 REST 接口（`http://192.168.6.14:8081`）。
- 重启策略不用配：开启了 checkpoint 时默认是 exponential-delay，无限次重试，初始等 1 秒，最长 60 秒。
- 内存：2 个 TaskManager 各 8 GB，加 JobManager 2 GB，共 18 GB。

启动 JobManager 和**两个** TaskManager。B1 要杀掉其中一个，作业要能用另一个继续运行：

```bash
bin/start-cluster.sh
bin/taskmanager.sh start
sleep 10; curl -s http://localhost:8081/overview; echo
```

输出里应有 `"taskmanagers":2`、`"slots-total":16`。

**编译测试工具**（在 n4 上）：

```bash
cd /opt/flink-test
mkdir -p classes && javac -proc:none -d classes -cp "/opt/flink-2.3.1/lib/*" *.java && jar cf cluster-test.jar -C classes .
```

工具有三个：

- `ClusterJob`：Flink 作业。数据源是 id 1..N 的序列（`fromSequence`，恢复时 exactly-once），每个 id 生成一行固定的值，所以写完后可以精确核对。
- `ClusterCheck`：建表、作业结束后核对，也能执行任意 SQL。
- `chaos.sh`：按随机时间杀集群节点，在 driver 上用（`/root/slackerdb/tools/dbflink-sinker/cluster/chaos.sh`）。

**在 n4 上写一个环境文件**，以后每开一个终端都先 `cd /opt/flink-test && . ./env.sh`，n4 上的命令都在这个目录下执行：

```bash
cat > /opt/flink-test/env.sh <<'EOF'
export FLINK_HOME=/opt/flink-2.3.1
export SINKER=/opt/flink-test/slackerdb-dbflink-sinker-0.2.3.jar
export CT=/opt/flink-test/cluster-test.jar
export URL='jdbc:slackerdb://192.168.6.11:5432,192.168.6.12:5432,192.168.6.13:5432/lake?loadBalanceHosts=true&connectTimeout=5&socketTimeout=300'
check() { java -Xmx8g -cp "$SINKER:$CT" ClusterCheck "$@"; }
job()   { "$FLINK_HOME/bin/flink" run -d -c ClusterJob "$CT" "$@"; }
dur()   { curl -s "http://localhost:8081/jobs/$1" | grep -o '"duration":[0-9]*'; }
logs()  { grep -h "dbflink-sinker \[$1\]" "$FLINK_HOME"/log/flink-*-taskexecutor-*.log; }
EOF
cd /opt/flink-test && . ./env.sh
```

- `loadBalanceHosts=true` 让各个写入子任务分散连到 3 台节点。
- `socketTimeout=300`：节点被冻结时，连接要靠这个超时才会断开；300 秒比任何一次提交都长。

### 3.6 冒烟测试

在 n4 上执行：

```bash
cd /opt/flink-test && . ./env.sh
check sql --url "$URL" "SELECT 1 AS ok"
check prepare --url "$URL" --mode append --table smoke --sink-id smoke
job --url "$URL" --mode append --table smoke --sink-id smoke --rows 1000000
# 等 Web UI（http://192.168.6.14:8081）上作业变成 FINISHED，约半分钟
check verify --url "$URL" --mode append --table smoke --sink-id smoke --rows 1000000
logs smoke
```

预期：

- `verify` 最后一行是 `RESULT PASS`；
- `logs` 显示若干行 `committed … rows into ct.smoke in N ms`。

冒烟测试不过，先别做后面的用例，把输出交回。

### 3.7 driver 上的工作目录和命令

driver 上的输出都放在 `/root/flink-test`。在 driver 上写一个环境文件，以后每开一个终端都先 `. /root/flink-test/env.sh`：

```bash
mkdir -p /root/flink-test
cat > /root/flink-test/env.sh <<'EOF'
cd /root/flink-test
P=f3     # 与 3.4 节部署时用的前缀相同
CHAOS=/root/slackerdb/tools/dbflink-sinker/cluster/chaos.sh
# 3 台节点各自最近一次的身份（成员换主后不重新加入，term 可能比主节点小；可用性用 n4 上的 alive 查）
role() { for ip in 11 12 13; do echo "192.168.6.$ip $(ssh root@192.168.6.$ip "grep -hoE '(is primary for|serves as a member of|leaves) term [0-9]+' /opt/slackerdb/logs/node.log | tail -1")"; done; }
# 当前主节点的 IP
primary() { role | awk '/is primary/ {print $1}'; }
# 每 5 秒记录 n1–n4 的 CPU，用法：cpu > cpu-c1w4a.log，用例结束后 Ctrl-C
cpu() { while true; do for ip in 11 12 13 14 17; do echo "$(date +%T) 192.168.6.$ip $(ssh root@192.168.6.$ip "top -bn1 | grep '^%Cpu'")"; done; sleep 5; done; }
# 本轮数据在 SILO 上占的空间（字节）
size() { ssh root@192.168.6.17 "du -sb /data/silo/flink/$P" | cut -f1; }
EOF
. /root/flink-test/env.sh
role
```

`role` 应显示 n1 是主节点、n2 和 n3 是成员。

## 4. 每个用例的固定步骤

以下都在 n4 的 `/opt/flink-test` 目录下执行，先 `cd /opt/flink-test && . ./env.sh`。

0. **开始前的检查**（第 1 轮因为没做这几步，一个用例的失败拖垮了后面所有用例）：
   - 在 driver 上 `role`：恰好一台 `is primary for term N`，N 是 3 台里最大的；在 n4 上 `alive`：3 台都返回快照号（定义见第 4 轮开头）。
     连续执行两次、间隔 30 秒都满足。成员的 term 比主节点小是正常的，不要求相同。
     不满足就等，5 分钟还不满足就停下来，把 3 台节点的日志交回。
   - 在 n4 上 `$FLINK_HOME/bin/flink list -r`：没有正在运行的作业。有的话先 `flink cancel <JobID>`。
   - 在 driver 上 `ssh root@192.168.6.17 'df -h /data/silo | tail -1'`：空闲少于 50 GB 就停下来。
1. **建表**：`check prepare --url "$URL" --mode <模式> --table <表> --sink-id <id>`
   - 在 schema `ct` 下重建目标表，并清掉这个 sink.id 以前的提交记录。
   - 集群正在换主时会打印 `retry attempt …` 并自动等待，最多 5 分钟（`--wait` 秒数可改）。
   - **最后一行必须是 `prepared ct.<表> …`**，否则不要提交作业：表没建出来，作业会因为 `Target table … does not exist` 无限重启（第 1 轮 B4 就是这样失败的）。
   - **每个用例都用新的表名和 sink.id**，表名和 sink.id 都只用小写字母、数字和下划线。
2. **提交作业**：`job --url "$URL" --mode <模式> --table <表> --sink-id <id> --rows <N> [其他参数]`，记下输出的 JobID。
3. **等作业结束**：Web UI 上作业状态变成 FINISHED。
   - 超过预计时间的 3 倍（没有预计时间的按 1 小时）还没结束，就算这个用例失败：先按第 8 节第 4 项保留现场、取日志，
     然后**一定要 `flink cancel <JobID>`**，再做下一个用例。留着它反复重启，会继续写 S3、拖慢集群。
4. **核对**：`check verify --url "$URL" --mode <模式> --table <表> --sink-id <id> --rows <N> [--keys K]`
   - 最后一行必须是 `RESULT PASS`。
   - 核对的内容有：总行数、去重后的 id 数、各列的和、每行内容与 id 是否一致、有没有遗留暂存表、状态表里记录的行数。
5. **取作业耗时**：`dur <JobID> | tee -a <用例>-dur.txt`，单位毫秒。吞吐 = N ÷ 耗时。
6. **取提交日志**：`logs <sink.id>`。日志里有三种行：
   - `committed … rows … in N ms`：每个 checkpoint 一行，N 是提交耗时；
   - `commit attempt … failed, retrying`：提交失败后重试；
   - `drops leftover staging table`：恢复时清理遗留的暂存表。

每个用例的输出都保存下来，例如 `check verify ... | tee a1-verify.txt`、`logs a1 > a1-logs.txt`。

`job` 的参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--mode` | 必填 | `append`（DataStream API）、`sql-append`（Flink SQL）、`upsert`（Flink SQL `GROUP BY id % keys` 写进带主键的表） |
| `--rows` | 必填 | 生成 id 1..N |
| `--parallelism` | 4 | 数据源的并行度 |
| `--writers` | 与 parallelism 相同 | 写入子任务数（`sink.parallelism`） |
| `--rate` | 0（不限） | 每秒总行数。故障用例要限速，让作业运行足够长 |
| `--checkpoint` | 10000 | checkpoint 间隔，毫秒 |
| `--keys` | 1000 | upsert 的主键个数 |
| `--max-rows` / `--max-bytes` | 连接器默认（500000 / 64 MB） | 缓冲大小 |

`check verify` 的 `--rows`、`--keys` 必须与 `job` 用的相同。

## 5. A 组：无故障的正确性

| 用例 | 表 / sink.id | 作业参数 | verify |
|---|---|---|---|
| A1 追加 | `a1` | `--mode append --rows 20000000` | `--mode append --rows 20000000` |
| A2 SQL 追加 | `a2` | `--mode sql-append --rows 20000000` | `--mode sql-append --rows 20000000` |
| A3 upsert | `a3` | `--mode upsert --rows 20000000 --keys 1000` | `--mode upsert --rows 20000000 --keys 1000` |

例：

```bash
check prepare --url "$URL" --mode append --table a1 --sink-id a1
job --url "$URL" --mode append --table a1 --sink-id a1 --rows 20000000
# FINISHED 之后
check verify --url "$URL" --mode append --table a1 --sink-id a1 --rows 20000000 | tee a1-verify.txt
```

预期：

- 三个用例都是 `RESULT PASS`。
- A3 的 `info` 行里 staged rows 远小于 2000 万。同一个主键在一个缓冲里只写最后一次，每个 checkpoint 约为 写入子任务数 × 1000。
- 作业运行期间执行下面的语句，应该只看到当前 checkpoint 的暂存表；作业结束后，`stg_` 开头的表一张都没有：

  ```bash
  check sql --url "$URL" "SELECT table_name FROM information_schema.tables WHERE table_schema = '__dbflink'"
  ```

## 6. B 组：故障与 exactly-once

B 组的作业都要限速，让作业运行 5 分钟以上。故障注入完、集群恢复后，等作业自己跑到 FINISHED，再 verify。

- 作业在 n4 上提交和核对；
- 故障在 driver 上注入（B1 除外，B1 在 n4 上）；
- 注入前后各在 driver 上执行一次 `role | tee -a <用例>-role.log`。

**预期的正常现象**（不算失败，但要记录）：

- **作业重启**：写入子任务连接的节点被杀，或者这个节点正在换主时，COPY 失败，**整个作业重启**，在 Web UI 的 Exceptions 页能看到。这是设计如此：COPY 结果未知时，在写入端重试可能把同一批数据写两次，所以改由 Flink 从最近的 checkpoint 恢复。
- **提交重试**：日志里有 `commit attempt N failed, retrying in … ms`。常见的 SQLSTATE 是 `08006`、`57P03`、`25006`、`40003`、`40001`，或者消息里有 `Failed to commit`。
- **清理暂存表**：作业恢复时，日志里可能出现 `drops leftover staging table`。

**算失败的情况**：

- verify 不是 `RESULT PASS`，例如重复、缺行，或者留下了暂存表；
- 集群恢复后，作业 10 分钟内仍然没有回到 RUNNING；
- 日志里有 `Staging table … is missing and was never committed`；
- 作业因 `failed to commit … after N attempt(s)` 失败后，恢复时仍然失败。

| 用例 | 表 / sink.id | 作业参数 | 故障注入 |
|---|---|---|---|
| B1 杀 TaskManager | `b1` | `--mode append --rows 30000000 --rate 100000` | 见下文 |
| B2 杀主节点 | `b2` | 同上 | 见下文 |
| B3 杀成员节点 | `b3` | 同上 | 见下文 |
| B4 计划内停主 | `b4` | 同上 | 见下文 |
| B5 随机杀节点 | `b5` | `--mode append --rows 200000000 --rate 100000 --checkpoint 30000`（约 35 分钟） | `chaos.sh`，`ROUNDS=15 MIN=60 MAX=150` |
| B5b 提交中途杀节点 | `b5b` | `--mode append --rows 300000000 --checkpoint 60000`（不限速） | `chaos.sh`，`ROUNDS=10 MIN=60 MAX=150` |
| B6 savepoint 重启 | `b6` | `--mode append --rows 30000000 --rate 100000` | 见下文 |
| B7 upsert + 随机杀节点 | `b7` | `--mode upsert --rows 100000000 --rate 100000 --keys 100000` | `chaos.sh`，`ROUNDS=10 MIN=60 MAX=120`；verify 加 `--keys 100000` |
| B8 同时杀 Flink 和主节点 | `b8` | 同 B1 | 见下文 |

各用例的故障注入：

- **B1**（在 n4 上）：作业运行约 1 分钟后，杀掉最新启动的那个 TaskManager。作业在另一个 TaskManager 上恢复后，再补回一个：

  ```bash
  pkill -9 -n -f 'TaskManagerRunne[r]'
  # 作业恢复 RUNNING 后
  $FLINK_HOME/bin/taskmanager.sh start
  ```

- **B2**（在 driver 上）：杀**当前**主节点，每隔约 1 分钟一次，共 3 次。每次都要重新查主节点是谁，因为换主后是另一台：

  ```bash
  p=$(primary); echo "kill primary $p"; ssh root@$p "pkill -9 -f 'slackerdb-dbserve[r]'"
  ```

- **B3**（在 driver 上）：用 `role` 找一个成员节点（不是主节点的那台），`ssh root@<成员IP> "pkill -9 -f 'slackerdb-dbserve[r]'"`，每隔约 1 分钟一次，共 3 次。
- **B4**（在 driver 上）：计划内停止主节点，30 秒后再启动，共 2 次：

  ```bash
  p=$(primary); ssh root@$p 'systemctl stop slackerdb'; sleep 30; ssh root@$p 'systemctl start slackerdb'
  ```

- **B5、B5b、B7**（在 driver 上）：

  ```bash
  NODES="root@192.168.6.11 root@192.168.6.12 root@192.168.6.13" ROUNDS=15 MIN=60 MAX=150 $CHAOS | tee b5-chaos.log
  ```

  - `ROUNDS`、`MIN`、`MAX` 按上表改。
  - `chaos.sh` 每轮随机挑一台节点 `kill -9`，由 systemd 在 2 秒后重启进程。它的输出（每次杀了哪台、什么时间）要交回。
  - B5b 不限速、checkpoint 间隔 60 秒，每次提交要并入几千万行、持续数秒，所以随机注入的故障有很大概率落在提交过程中。

- **B8**（在 driver 上）：同一时刻杀一个 TaskManager 和主节点：

  ```bash
  p=$(primary); ssh root@192.168.6.14 "pkill -9 -n -f 'TaskManagerRunne[r]'" & ssh root@$p "pkill -9 -f 'slackerdb-dbserve[r]'"; wait
  # 作业恢复后，在 n4 上补回 TaskManager：$FLINK_HOME/bin/taskmanager.sh start
  ```

**B6 的步骤**（在 n4 上）：

```bash
check prepare --url "$URL" --mode append --table b6 --sink-id b6
job --url "$URL" --mode append --table b6 --sink-id b6 --rows 30000000 --rate 100000
# 约 1 分钟后：停止作业并做 savepoint，输出里有 savepoint 的路径。
# 先确认作业是 RUNNING，并且最近一次重启之后至少完成过一次 checkpoint（Web UI 的 Checkpoints 页）；
# 作业正在重启时 Flink 会拒绝，报 "Could not stop with a savepoint ... is not being executed at the moment"（第 3 轮 B6）。
# 遇到这个报错就等 30 秒再试，最多 3 次；这不算用例失败，记下次数即可
$FLINK_HOME/bin/flink stop --savepointPath file:///data/flink/savepoints <JobID>
# 输出的最后一行是 "Savepoint completed. Path: file:/data/flink/savepoints/savepoint-…"；
# 路径可能只有一个斜杠（file:/…），原样复制给下面的 -s
check sql --url "$URL" "SELECT count(*) FROM ct.b6"        # 记下行数，应小于 3000 万
# 从 savepoint 重启，参数必须与第一次相同
$FLINK_HOME/bin/flink run -d -s <savepoint 路径> -c ClusterJob $CT --url "$URL" --mode append --table b6 --sink-id b6 --rows 30000000 --rate 100000
# FINISHED 之后照常 verify
```

再用表和 sink.id `b6b` 完整做一遍。第二次从 savepoint 重启时加 `--writers 2`（缩容，其余参数不变），verify 仍须 PASS。

**每个 B 用例要记录**：

- 故障注入的时间点，以及注入前后的 `role` 输出；
- 作业重启次数（Web UI 的 Exceptions 页或 Overview 页）；
- 每次从故障到作业恢复 RUNNING 用了多久；
- verify 的完整输出；
- `logs <sink.id>` 的输出。

## 7. C 组与 D 组：吞吐和存储

C 组每个用例跑 2 遍取平均。每个用例开始前，在 driver 上记一次 `size`，并开着 `cpu > cpu-<用例>.log`，用例结束后停掉。

| 用例 | 作业参数 | 记录 |
|---|---|---|
| C1 写入子任务数 | `--mode append --rows 50000000 --parallelism 8 --writers 1`，再分别用 2、4、8 | 吞吐；各节点 CPU；提交耗时（`in N ms`）的中位数和最大值 |
| C2 缓冲大小 | `--mode append --rows 50000000 --parallelism 8 --writers 4`，`--max-rows` 分别为 100000、500000（默认）、1000000 | 吞吐 |
| C3 checkpoint 间隔 | `--mode append --rows 50000000 --parallelism 8 --writers 4`，`--checkpoint` 分别为 10000、30000、60000 | 吞吐；提交耗时；目标表的数据文件个数（见下） |
| C4 upsert 热点主键 | `--mode upsert --rows 20000000 --keys 1000 --writers 4` | 每秒变更数 = rows ÷ 耗时 |
| C5 upsert 分散主键 | `--mode upsert --rows 20000000 --keys 5000000 --writers 4`（verify 加 `--keys 5000000`） | 同上。每个主键 4 次变更，大多不在同一个缓冲里 |
| C6 只连一个节点 | 同 C1 的 `--writers 4`，但用下面的 `URL1` | 吞吐；与 C1 对比 |

- 表和 sink.id 用 `c1w1a`、`c1w1b`（C1、1 个写入子任务、第 1 遍和第 2 遍）这样的名字，每次都不一样。
- C 组的作业都不限速，同样要 verify。
- C6 用的 `URL1` 只连成员节点 n2，没有 `loadBalanceHosts`，在 n4 上定义：

  ```bash
  URL1='jdbc:slackerdb://192.168.6.12:5432/lake?connectTimeout=5&socketTimeout=300'
  ```

**数据文件的个数和大小**，连到主节点查（在 n4 上执行，`<主节点IP>` 用 driver 上 `primary` 的结果）：

```bash
check sql --url "jdbc:slackerdb://<主节点IP>:5432/lake" \
  "SELECT table_name, file_count, file_size_bytes, delete_file_count, delete_file_size_bytes FROM ducklake_table_info('lake') WHERE table_name = '<表>'"
```

**D 组：存储随时间的变化**。C1 全部跑完后**不再写入**，持续观察 90 分钟：

1. 在 driver 上每 10 分钟记录一次 `size`：

   ```bash
   for i in $(seq 0 9); do echo "$(date +%T) $(size)"; sleep 600; done | tee d-size.log
   ```

2. 同时每 10 分钟在 n4 上查一次主节点的维护记录：

   ```bash
   check sql --url "jdbc:slackerdb://<主节点IP>:5432/lake" \
     "SELECT started_at, step, status, left(detail, 200) FROM moraine_maintenance_status('lake') ORDER BY started_at DESC LIMIT 20"
   ```

3. 记录下面三个大小：

   | 时间点 | 记录的大小 |
   |---|---|
   | 写入刚结束 | S1：`d-size.log` 的第一行 |
   | 写入结束 90 分钟后 | S2：`d-size.log` 的最后一行 |
   | 目标表本身 | 上面 `ducklake_table_info` 查询的 `file_size_bytes`，C1 各表相加 |

预期：

- S2 接近目标表本身的大小；
- S1 − S2 大约等于写入期间暂存表的数据量，按设计接近目标表的大小。

## 8. 交回的结果

在 n4 和 driver 上各打一个包交回（第 1 轮那样把整理过的结果提交到 `poc/dbflink-sinker/results-pve*/` 也可以，但不要提交凭据）：

```bash
# n4：/opt/flink-test 下的输出，加上 Flink 的日志
cd /opt/flink-test && tar -czf /root/flink-test-n4-$(date +%Y%m%d).tgz --exclude=classes . /opt/flink-2.3.1/log
# driver：/root/flink-test 下的输出，加上 3 台节点的日志
cd /root/flink-test && for ip in 11 12 13; do
  scp -q root@192.168.6.$ip:/opt/slackerdb/logs/node.log node-$ip.log
  ssh root@192.168.6.$ip "journalctl -u slackerdb --since '<本轮开始时间>' --no-pager" > journal-$ip.log
done
tar -czf /root/flink-test-driver-$(date +%Y%m%d).tgz -C /root flink-test
```

包里要有：

1. **版本**：3.2 节记下的 `git log -1 --oneline`、moraine 扩展的 sha256，以及任何改过的配置项。
2. **结果总表**，每个用例一行：

   | 用例 | 行数 | 写入子任务数 | 耗时 (s) | 吞吐 (行/秒) | 提交耗时 中位数/最大 (ms) | 重启次数 | verify |
   |---|---|---|---|---|---|---|---|
   | A1 | 2000 万 | 4 | | | | 0 | PASS |

3. **每个用例的原始输出**：
   - verify 的输出；
   - `logs <sink.id>` 的输出；
   - B 组还要 chaos.log 或手工注入的时间记录，以及 `role` 的输出；
   - C 组还要 CPU 日志。
   - 每台节点的 `journal-<ip>.log` 和 `node-<ip>.log`，**不论用例是否通过**。第 1 轮 A2 没有注入故障，n3 却拒绝过连接，
     要靠这两份日志查出它为什么退出或重启。
4. **出问题时的完整日志**：某个用例 verify 失败，或者作业恢复不了时，交回：
   - n4 上 `$FLINK_HOME/log` 整个目录（JobManager 和 TaskManager 的日志）；
   - 3 台节点的 `/opt/slackerdb/logs/node.log`，以及 `journalctl -u slackerdb --since "<开始时间>"` 的输出（含 `[LEASE]` 行）；
   - 出问题后执行下面两条语句的结果：

     ```bash
     check sql --url "$URL" "SELECT table_name FROM information_schema.tables WHERE table_schema = '__dbflink'" \
                            "SELECT * FROM \"__dbflink\".\"ckpt_<sink.id>\" ORDER BY committed_at"
     ```

   **出问题后先别删表**，留着现场。
5. **D 组**：`d-size.log` 和每次的维护记录。

## 9. 收尾

全部做完、结果交回之后，按下面的顺序收尾：

```bash
# n4：删测试表，停 Flink
check sql --url "$URL" "DROP SCHEMA ct CASCADE" "DROP SCHEMA \"__dbflink\" CASCADE"
$FLINK_HOME/bin/stop-cluster.sh; pkill -f TaskManagerRunner

# driver：停掉并禁用集群节点的服务
for ip in 11 12 13; do ssh root@192.168.6.$ip 'systemctl disable --now slackerdb'; done
```

bucket `flink` 里的数据先留着。要腾空间时找负责人，**不要直接删 silo 上 `/data/silo` 里的目录**。
