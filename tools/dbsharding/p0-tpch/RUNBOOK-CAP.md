# 执行手册：共享存储并发上限测试（PVE）

本文写给执行测试的同事，按顺序照做即可。所有命令都在 **driver（192.168.6.18）** 上执行。预计总耗时约 1～1.5 小时，其中需要人守着的只有第 1～3 节（约 15 分钟）。

## 这次测什么

上次 SF100 测试中，6 个 worker 同时冷扫描时，SILO 的小对象请求卡到 15 秒，主节点续约租约超时、自行降级，所有连接都被断开。当时是临时把租约超时改大（15 / 60 / 30 秒）才跑完的。

这次相反：**用默认的租约时序**（请求超时 1 秒、续约间隔 1 秒、3 秒没续约成功就降级、TTL 5 秒），改为限制 sharding 同时访问 SILO 的 worker 数（`CONCURRENCY`），看限制到多少时集群不再降级，以及限制带来的变慢有多少。

另外每 0.5 秒有一个探针对 SILO 写一个小对象再读回（和租约续约是同一种请求），记录延迟。**探针的最大延迟低于 1000 毫秒、主节点没有降级，就算通过。**

背景见设计文档 `docs/DBSHARDING-DESIGN.md` §5.7、§15.7，工具说明见同目录 `README.md` §2.5。

## 0. 前提

* 上次 SF100 的环境原样保留：6 台节点、SILO、`e24.env`、`hosts` 都不用动；SILO 上 `PREFIX=tpch100` 的数据还在，**不需要重新 load**。
* 带 0018 补丁的 moraine 扩展还是上次那个（sha256 前 16 位 `7e7ba92ecd01a2f0`）。

## 1. 撤掉上次的临时租约补丁

上次为了跑完测试，手工改过三个文件。这次必须恢复成仓库里的版本，否则测的还是 15 / 60 / 30 秒的租约时序，测不出并发上限的效果。

```bash
cd /root/slackerdb
git status --short
```

如果列出了下面三个文件（`M` 开头），把它们恢复：

```bash
git checkout -- dbmoraine/src/main/java/org/slackerdb/dbmoraine/cluster/ClusterNode.java \
    dbmoraine/src/main/java/org/slackerdb/dbmoraine/lease/LeaseConfig.java \
    tools/cluster-poc/e24/e24.sh
```

再执行一次 `git status --short`：上面三个文件不应再出现（`results/` 之类的未跟踪目录可以忽略）。如果还有别的文件被改过，先停下来告诉我们。

## 2. 取最新代码、重新部署

```bash
cd /root/slackerdb
git checkout master && git pull
git log --oneline -1                      # 记下这一行，下面的检查要用
cd tools/cluster-poc/e24
export AWS_ACCESS_KEY_ID=<SILO 的 key> AWS_SECRET_ACCESS_KEY=<SILO 的 secret>
./e24.sh deploy
```

检查：

* `deploy` 最后对每台节点打印一行 `deployed to ...`，里面的提交号应与上面 `git log --oneline -1` 的相同，扩展 sha256 前 16 位应为 `7e7ba92ecd01a2f0`。
* 租约时序不要设置，用默认值。下面这条命令应当**没有输出**；有输出就在 `e24.env` 里把这些行注释掉（行首加 `#`）：

```bash
grep -n '^LEASE_' /root/slackerdb/tools/cluster-poc/e24/e24.env
```

* `PREFIX` 应为 `tpch100`：

```bash
grep -n '^PREFIX=' /root/slackerdb/tools/cluster-poc/e24/e24.env
```

## 3. 在 SILO 上记录网卡和 CPU

为了确认上次测到的约 120 MB/s 瓶颈是网卡还是 SILO 的 CPU，测试期间在 SILO 上每 5 秒记录一次网卡流量和 CPU。先看网卡速率：

```bash
ssh root@192.168.6.17 'for i in /sys/class/net/*; do echo "$(basename $i) $(cat $i/speed 2>/dev/null) Mb/s"; done; nproc'
```

把输出记下来，一起发回。然后开始后台记录：

```bash
ssh root@192.168.6.17 'nohup sh -c "while :; do echo \"== \$(date +%F\ %T)\"; cat /proc/net/dev; head -1 /proc/stat; cat /proc/loadavg; sleep 5; done" > /tmp/silo-sample.log 2>&1 & echo $! > /tmp/silo-sample.pid'
ssh root@192.168.6.17 'sleep 6; tail -3 /tmp/silo-sample.log'     # 应当看到 == 时间 开头的行
```

## 4. 执行测试

按并发上限 2、3、4、6 各跑一轮，每轮都会重启集群。`6` 等于不限，预计会复现降级，所以放在最后。

```bash
cd /root/slackerdb/tools/dbsharding/p0-tpch
export AWS_ACCESS_KEY_ID=<SILO 的 key> AWS_SECRET_ACCESS_KEY=<SILO 的 secret>
nohup sh -c 'for c in 2 3 4 6; do echo "== CONCURRENCY=$c $(date +%T)"; CONCURRENCY=$c QUERIES=Q1,Q18,QD WORKERS=6 REPS=2 ./tpch.sh run > cap$c.out 2>&1; done; echo "== done $(date +%T)"' > cap.out 2>&1 &
tail -f cap.out
```

* 每轮先跑单机基线（用来核对结果），再用 6 个 worker 跑 Q1、Q18、QD 各 2 次：第 1 次是冷数据（最容易打满 SILO），第 2 次是热数据。每轮约 10～20 分钟，4 轮共约 1 小时。
* 看某一轮的进度：`tail -f cap2.out`（换成对应的数字）。每条 sharded 记录行末有 `storage p50 .. ms / max .. ms`，就是探针测到的延迟。
* **`CONCURRENCY=6` 这一轮出现 `ERROR`、`connection closed` 是预期内的**（这正是要拿到的"不限时"对照），不用处理，脚本会自动停掉集群。
* 如果前三轮（2、3、4）也出现主节点降级或大量 `ERROR`，也照常跑完，不用重试，结果里会体现出来。

`cap.out` 打印 `== done` 后，执行第 5 节。

## 5. 停止 SILO 记录、打包发回

```bash
ssh root@192.168.6.17 'kill $(cat /tmp/silo-sample.pid)'
scp root@192.168.6.17:/tmp/silo-sample.log /root/slackerdb/tools/dbsharding/p0-tpch/results/
cd /root/slackerdb/tools/dbsharding/p0-tpch
cp cap*.out results/
./tpch.sh pack
```

把 `results.tgz` 和第 3 节记下的网卡速率一起发回。`results.tgz` 里有：

* `tpch-*.md`：每轮一个汇总表，最后一张 "Storage latency" 表是探针延迟；
* `tpch-*.csv`、`tpch-*.probe.csv`：每次执行、每次探针请求的明细；
* `run-*.n?.warn.log`：各节点日志里的告警和错误，主节点降级会记成 `leaves term ...: renewal overdue`；
* `cap*.out`、`silo-sample.log`：执行输出和 SILO 的网卡、CPU 记录。

## 6. 发回时请顺便说明

* 第 1 节是否找到并恢复了那三个文件；
* 哪几轮出现了 `ERROR` 或主节点降级（看 `cap*.out` 和 `run-*.n1.warn.log` 里的 `leaves term`）；
* 测试期间 PVE 上是否有其他负载。

## 常见问题

| 现象 | 处理 |
|---|---|
| `git pull` 报本地修改冲突 | 第 1 节没做完：再看 `git status --short`，恢复列出的文件后重试 |
| `tpch.sh run` 一开始就报 `AWS_ACCESS_KEY_ID` | 当前终端没有 export 凭据，按第 4 节先 export |
| `n1 did not become primary in 120 s` | 上一轮的租约还没过期（默认 5 秒，通常不会出现）；等 1 分钟重跑该轮：`CONCURRENCY=<该轮的数> QUERIES=Q1,Q18,QD WORKERS=6 REPS=2 ./tpch.sh run > cap<该轮的数>.out 2>&1` |
| 汇总表里没有 "Storage latency" 表 | 探针没启动，看 `cap*.out` 里 `storage probe` 开头的行，把它一起发回 |
| SILO 磁盘满 | 每次执行后 shuffle 文件会自动删除；如果中途中断过，执行 `./tpch.sh clean` 再继续 |
