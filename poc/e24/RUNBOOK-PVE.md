# E24 执行手册：PVE 测试环境

本文写给执行测试的 Linux 同事，按顺序照做即可。测试目的和原理见 [README.md](README.md)。

## 0. 机器

8 台都是 Rocky Linux 9.9 虚拟机，完全用于测试，可以随意处理；`yum`/`dnf` 可用，root 用户可以免密登录。

| IP | 名称 | 角色 | 配置 |
| --- | --- | --- | --- |
| 192.168.6.11 | n1 | dbserver 节点，启动时成为主节点 | 8 vCPU、32 GB |
| 192.168.6.12 | n2 | dbserver 节点 | 8 vCPU、32 GB |
| 192.168.6.13 | n3 | dbserver 节点 | 8 vCPU、32 GB |
| 192.168.6.14 | n4 | dbserver 节点 | 8 vCPU、32 GB |
| 192.168.6.15 | n5 | dbserver 节点 | 8 vCPU、32 GB |
| 192.168.6.16 | n6 | dbserver 节点 | 8 vCPU、32 GB |
| 192.168.6.17 | silo | S3 兼容存储（SILO），数据盘在 SSD 上 | 4 vCPU、16 GB |
| 192.168.6.18 | driver | 控制机：编译、发布、压测、汇总，**以下命令除第 3 节外都在这台上执行** | 4 vCPU、8 GB |

PVE 宿主机的 CPU 绑定、NUMA 和网卡设置已经做好（见 README 第 2 节），不用再动。

## 1. driver 能免密登录其他 7 台

在 driver 上执行：

```bash
for ip in 11 12 13 14 15 16 17; do ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new root@192.168.6.$ip hostname; done
```

7 台都打印出主机名才算通过。若要求输入密码：

```bash
[ -f ~/.ssh/id_ed25519 ] || ssh-keygen -t ed25519 -N '' -f ~/.ssh/id_ed25519
for ip in 11 12 13 14 15 16 17; do ssh-copy-id root@192.168.6.$ip; done
```

## 2. 安装软件

**节点和 silo（在 driver 上批量执行）：**

```bash
for ip in 11 12 13 14 15 16 17; do
  ssh root@192.168.6.$ip 'dnf install -y java-21-openjdk-headless iproute procps-ng iputils curl tar chrony \
    && systemctl disable --now firewalld 2>/dev/null; systemctl enable --now chronyd; java -version 2>&1 | head -1'
done
```

每台最后都应打印 `openjdk version "21...`。这里把 firewalld 关掉了：节点之间要用 5432（PG）和 18432（REST）端口，所有机器要访问 silo 的 9000 端口。测试机这样处理最省事。

**driver 自己：**

```bash
dnf install -y java-21-openjdk-devel git python3 bc curl tar iputils chrony
systemctl disable --now firewalld 2>/dev/null; systemctl enable --now chronyd
java -version 2>&1 | head -1        # 必须是 21；装了多个 JDK 时用 alternatives --config java 选 21
```

**`java` 找不到时**（这批 Rocky 9.9 虚拟机上遇到过：`java_sdk_21` 的链接不完整，`/usr/bin/java` 解析不到），直接把 alternatives 指向真实的 JDK，在 driver 和每台节点上执行：

```bash
j=$(ls -d /usr/lib/jvm/java-21-openjdk-21*/ | head -1)
alternatives --install /usr/bin/java java ${j}bin/java 2100 && alternatives --set java ${j}bin/java
[ -x ${j}bin/javac ] && alternatives --install /usr/bin/javac javac ${j}bin/javac 2100 && alternatives --set javac ${j}bin/javac
java -version 2>&1 | head -1
```

**curl 要换成 8.x**：Rocky 9 自带的 curl 7.76 用 `--aws-sigv4` 访问 SILO 会被拒绝（`headers present ... not signed`）。`check` 的带宽测试和第 3 节建 bucket 都要用它。在 driver 上装静态版，再发到 6 台节点：

```bash
mkdir -p /root/curl8 && cd /root/curl8
curl -fLO https://github.com/stunnel/static-curl/releases/download/8.24.0/curl-linux-x86_64-musl-8.24.0.tar.xz
tar -xJf curl-linux-x86_64-musl-8.24.0.tar.xz && grep ' curl$' SHA256SUMS | sha256sum -c      # curl: OK
install -m 755 curl /usr/local/bin/curl && hash -r && curl -V | head -1                          # curl 8.24.0
for ip in 11 12 13 14 15 16; do scp /usr/local/bin/curl root@192.168.6.$ip:/usr/local/bin/curl; done
```

`/usr/local/bin` 在 PATH 里排在 `/usr/bin` 前面，装好后 `curl` 就是 8.24。

**Maven 必须是 3.9.16**（项目的 enforcer 规则要求恰好这个版本，dnf 里的版本不行）：

```bash
cd /opt
curl -fLO https://archive.apache.org/dist/maven/maven-3/3.9.16/binaries/apache-maven-3.9.16-bin.tar.gz
echo "831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6  apache-maven-3.9.16-bin.tar.gz" | sha512sum -c
tar -xzf apache-maven-3.9.16-bin.tar.gz
echo 'export PATH=/opt/apache-maven-3.9.16/bin:$PATH' > /etc/profile.d/maven.sh && . /etc/profile.d/maven.sh
mvn -v | head -1                    # Apache Maven 3.9.16
```

driver 编译时要从 Maven Central 下载依赖，需要能上外网。

## 3. 在 silo 上启动 SILO

登录 192.168.6.17。用户名和密码由你自己定，下面以 `<S3用户>`、`<S3密码>` 表示（密码至少 8 位）。它们只用于这套测试存储，**不要写进任何提交的文件**。

```bash
mkdir -p /opt/silo /data/silo && cd /opt/silo
curl -fLO https://github.com/pgsty/silo/releases/download/RELEASE.2026-12-07T07-00-00Z/silo_20261207070000.0.0_linux_amd64.tar.gz
curl -fLO https://github.com/pgsty/silo/releases/download/RELEASE.2026-12-07T07-00-00Z/silo_20261207070000.0.0_checksums.txt
grep '_linux_amd64.tar.gz$' silo_20261207070000.0.0_checksums.txt | sha256sum -c      # OK
tar -xzf silo_20261207070000.0.0_linux_amd64.tar.gz
ls -l /opt/silo                     # 应有可执行文件 silo

cat > /etc/systemd/system/silo.service <<'EOF'
[Unit]
Description=SILO (S3) for E24
After=network-online.target
[Service]
Environment=MINIO_ROOT_USER=<S3用户>
Environment=MINIO_ROOT_PASSWORD=<S3密码>
ExecStart=/opt/silo/silo server /data/silo --address 0.0.0.0:9000 --console-address 0.0.0.0:9001
Restart=always
LimitNOFILE=65536
[Install]
WantedBy=multi-user.target
EOF
chmod 600 /etc/systemd/system/silo.service
systemctl daemon-reload && systemctl enable --now silo
sleep 3; curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:9000/minio/health/live    # 200
```

`/data/silo` 在根盘上，根盘就是 SSD。

回到 driver，建 bucket `e24`：

```bash
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
curl -s -o /dev/null -w '%{http_code}\n' --aws-sigv4 "aws:amz:us-east-1:s3" --user "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" -X PUT http://192.168.6.17:9000/e24      # 200
```

## 4. moraine 扩展

用 fork `poc-restapi` 分支（`fc54755`）的 Linux x86-64 CI 构建：

| 项 | 值 |
| --- | --- |
| 下载 | [moraine-v2.0.1-extension-linux_amd64](https://github.com/robotslacker/moraine/actions/runs/48494336340/artifacts/16377179589)（run 48494336340，需登录 GitHub，保留到 2027-03-10） |
| zip 的 sha256 | `2781905cf0ed89fed811041a8e5d0fa4da82f3d298407e0a054499770214d2f3` |
| 解压后 `moraine.duckdb_extension` 的 sha256 | `57eb7f58fcb3abc881e29406211c398f847e4cd28d615e439bd48e6d2a1a7556`（241,314,566 字节） |

zip 里还有一个 `test-support/` 目录，是 CI 自用的，不用管。把 zip 传到 driver 后：

```bash
mkdir -p /root/e24 && cd /root/e24
unzip -o moraine-v2.0.1-extension-linux_amd64.zip moraine.duckdb_extension
sha256sum moraine.duckdb_extension      # 57eb7f58fcb3abc881e29406211c398f847e4cd28d615e439bd48e6d2a1a7556
```

`unzip` 没装的话：`dnf install -y unzip`。

## 5. 取代码、填配置

在 driver 上：

```bash
cd /root && git clone -b poc-restapi https://gitee.com/RobotSlacker/slackerdb.git
cd /root/slackerdb/poc/e24
cp hosts.pve hosts                  # 这套环境的机器清单，不用改
cp e24.env.example e24.env
sed -i -e 's|^BUCKET=.*|BUCKET=e24|' -e 's|^PREFIX=.*|PREFIX=e24-1|' \
       -e 's|^MORAINE_EXT=.*|MORAINE_EXT=/root/e24/moraine.duckdb_extension|' e24.env
grep -vE '^\s*(#|$)' e24.env        # 核对
```

`e24.env` 里其他参数保持默认：每节点 4 个并发、`MEMORY_LIMIT=20GB`、`JOPTS=-Xmx4g`。

**以下每次新开终端都要先执行**（凭据只放在环境变量里）：

```bash
cd /root/slackerdb/poc/e24
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
```

## 6. 检查

```bash
./e24.sh check
```

约 2 分钟。会检查每台节点的 CPU、内存、Java、磁盘和到 silo 的延迟，并让 6 台节点同时从 silo 下载 1 GB，测带宽。最后的 `verdict` 部分：

- 有 `FAIL`：先处理。常见原因是 Java 不是 21，或者某台机器连不上；
- `WARN`：照提示处理，或记录下来；
- 预期是 `OK: REST connection limit of the primary (32) covers 6 nodes x 4 threads`，S3 带宽是每秒几百 MB 以上。

**把 `results/check.txt` 交给负责人确认后，再继续第 7 节。**

## 7. 执行

```bash
./e24.sh deploy                     # 编译并把运行包、扩展、凭据发到 6 台节点，并给节点装好 httpfs；第一次要下载依赖，约 5–10 分钟
./e24.sh load 600000000             # 写入 6 亿行；最后打印 facts 的大小，应约 9–10 GB
nohup ./e24.sh run rest 1,2,3,4,5,6 > run-rest.log 2>&1 &
```

- REST 模式约 45 分钟：启动加预热约 4 分钟，6 个规模各约 5.5 分钟。
- 看进度：`tail -f run-rest.log`，每个规模结束时有一行 `rest n=K: "qps": ..., errors 0`。
- 可以断开 SSH，任务在后台继续。

`deploy` 会检查每台节点的 DuckDB 扩展目录（`~/.duckdb/extensions/v2.0.1/linux_amd64/`）里有没有 httpfs，没有就在节点上从 extensions.duckdb.org 下载。节点不能上外网时，先在 driver 上下载并解压 `https://extensions.duckdb.org/v2.0.1/linux_amd64/httpfs.duckdb_extension.gz`，在 `e24.env` 里写 `HTTPFS_EXT=<解压后的文件>`，`deploy` 会把它复制过去。

REST 跑完后，再跑转发模式对照（约 25 分钟）并汇总：

```bash
nohup ./e24.sh run forward 1,3,6 > run-forward.log 2>&1 &
# 跑完后
./e24.sh report                     # 生成 results/report.md
```

**中途要停：** `pkill -f e24.sh; pkill -f E24Load; ./e24.sh stop`

**查看状态：** `./e24.sh status` 列出各节点是否在运行、谁是主节点、谁是成员。

## 8. 交回

```bash
cd /root/slackerdb/poc/e24
tar -czf /root/e24-results-$(date +%Y%m%d).tgz results run-*.log
```

把这个 tgz 交给负责人。也可以直接提交到仓库：

```bash
mkdir -p results-pve && cp -r results/* run-*.log results-pve/ && rm -f results-pve/bundle.tgz results-pve/driver.cp
git add results-pve && git commit -m "e24: PVE results" && git push origin HEAD:poc-restapi
```

## 9. 诊断复测（第二次上机）

第一次的结果留下两个问题，这一节专门查它们：

- **A：成员上的短查询比主节点慢约 30 ms。** 在主节点上抓 REST 端口的包，看成员每条查询发了哪些请求、主节点各处理了多久。
- **B：全表聚合 25 秒，而 CPU 只用到 64%。** dbserver 默认的 DuckDB 线程数是「系统内存 80% 的 GB 数 ÷ 10」，32 GB 的节点只有 2 个线程。分别用默认值和 `threads=8` 各测一遍，再在同一台机器上脱离 dbserver，直接用 DuckDB 读同一批 Parquet 做对照。

只用 n1（主节点）和 n2（成员），数据沿用第一次写入的 6 亿行，不用重新 `load`。

**准备**（在 driver 上）：

```bash
cd /root/slackerdb && git pull                      # 取最新的脚本
ssh root@192.168.6.11 'dnf install -y tcpdump'      # 抓包只在 n1 上
cd poc/e24
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
./e24.sh deploy                                     # 代码有更新，重新发布
```

`e24.env` 和 `hosts` 不用改。

**执行**，约 40 分钟：

```bash
nohup ./e24.sh diag > diag.log 2>&1 &
tail -f diag.log
```

| 步骤 | 内容 | 约用时 |
| --- | --- | --- |
| 启动、预热 | 以默认线程数起 n1、n2，各跑两次全表聚合，把数据读进缓存 | 3 分钟 |
| A | n1、n2 各自单线程跑 6 类短查询，每类 200 次；跑 n2 时在 n1 上抓包 | 2 分钟 |
| B | n1 上 1、2、4、8 个连接同时跑全表聚合，每秒采一次 CPU；n2 单独跑一次 | 10 分钟 |
| | 改成 `threads=8`，重启集群，重复上面三步 | 10 分钟 |
| 基线 | 停掉集群，在 n1 上直接用 DuckDB 读这批 Parquet：先从 S3 读，再复制到本地盘（约 9 GB）读；线程数分别为 2 和 8 | 10 分钟 |

结束时屏幕上会打印汇总，同时写到 `results/diag/summary.md`。n1 上的本地副本会自动删掉。

**交回**：

```bash
mkdir -p results-pve/diag && cp -r results/diag/* results-pve/diag/ && cp diag.log results-pve/diag/
git add results-pve/diag && git commit -m "e24: PVE diag" && git push origin HEAD:poc-restapi
```

抓包文件 `rest.pcap` 只抓了包头（每包 256 字节），一般只有几 MB，可以一起提交；超过 50 MB 就别提交了，在说明里注明。

## 10. 补丁 0017 复测（第三次上机）

第二次诊断查出：成员每条查询除了真正带过滤的 scan 请求，还会多发一次不带过滤的 scan，主节点为它返回整张表的文件列表（见 `results-pve/diag/ANALYSIS.md`）。补丁 0017 去掉了这次请求（上游 duckdb/ducklake#2029，moraine PR #630）。这一节换上带 0017 的扩展，只重跑第 9 节的 A 部分，与上次的 `threads-8` 结果对比。

数据、`hosts`、`e24.env` 都沿用，不用重新 `load`。只用 n1、n2。

**换扩展**：用 fork `poc-restapi` 分支（`8fb6dcc`）的 Linux x86-64 CI 构建：

| 项 | 值 |
| --- | --- |
| 下载 | [moraine-v2.0.1-extension-linux_amd64](https://github.com/robotslacker/moraine/actions/runs/48566162861/artifacts/16416349104)（run 48566162861，需登录 GitHub，保留到 2027-03-10） |
| zip 的 sha256 | `62ec7c28ba408d73aa3de86528bd090b105ab48fdc2fa62928d81adc8f961fe4` |
| 解压后 `moraine.duckdb_extension` 的 sha256 | `a00c87ed6c8c78fe1daf7d0524592a233bbdc7d6007ce6a84a23a3ca2af02c63`（241,314,566 字节，与旧包大小相同，以 sha256 为准） |

把 zip 传到 driver 后，覆盖第 4 节解压出的旧扩展（`e24.env` 里的 `MORAINE_EXT` 指向的就是它）：

```bash
cd /root/e24
mv moraine.duckdb_extension moraine.duckdb_extension.fc54755      # 留着旧包，需要时可换回
unzip -o moraine-v2.0.1-extension-linux_amd64.zip moraine.duckdb_extension
sha256sum moraine.duckdb_extension      # a00c87ed6c8c78fe1daf7d0524592a233bbdc7d6007ce6a84a23a3ca2af02c63
```

**准备**（在 driver 上）：

```bash
cd /root/slackerdb && git pull                      # 取最新的脚本
cd poc/e24
export AWS_ACCESS_KEY_ID='<S3用户>' AWS_SECRET_ACCESS_KEY='<S3密码>'
./e24.sh stop                                       # 确认没有节点还在跑旧扩展
./e24.sh deploy                                     # 把新扩展发到各节点；日志里会打印扩展的 sha256，应为 a00c87ed…
```

**执行**，约 10 分钟：

```bash
DIAG_THREADS=8 DIAG_CONC=1 DIAG_BASELINE=0 nohup ./e24.sh diag > diag.log 2>&1 &
tail -f diag.log
```

- `DIAG_THREADS=8`：只测 `threads=8` 一种设置，和上次的 `threads-8` 一组对比。
- `DIAG_CONC=1`：全表聚合只跑单连接一组，做个对照。
- `DIAG_BASELINE=0`：不做脱离 dbserver 的 DuckDB 基线（上次已经测过，与补丁无关）。汇总里基线一节会显示「无结果」，正常。

**预期**：`summary.md` 的 A 部分里，成员 n2 每条查询的 REST 请求数下降：

| 查询 | 上次 REST req/query | 预期 | 少掉的 |
| --- | --- | --- | --- |
| dim、point、range | 4 | 3 | 一次不带过滤的 `tables/*/scan` |
| join | 6 | 4 | 两张表各一次 |
| point_txn | 1 | 1 | 显式事务里本来就只有一次 |

n2 的 p50 相应变小，n1 不应有变化。如果请求数没变，先看 `summary.md` 开头记下的 n1 上扩展的 sha256，应为 `a00c87ed…`。

**交回**（放到 `diag-0017`，不覆盖上次的 `diag`）：

```bash
mkdir -p results-pve/diag-0017 && cp -r results/diag/* results-pve/diag-0017/ && cp diag.log results-pve/diag-0017/
git add results-pve/diag-0017 && git commit -m "e24: PVE diag with DuckLake patch 0017" && git push origin HEAD:poc-restapi
```

`rest.pcap` 的处理同第 9 节。

## 11. 常见问题

| 现象 | 处理 |
| --- | --- |
| `mvn` 报 `RequireMavenVersion` | Maven 不是 3.9.16，按第 2 节安装，并确认 `which mvn` 指向 `/opt/apache-maven-3.9.16` |
| `mvn` 报 `RequireJavaVersion` 或编译错误 `release 21` | driver 的 Java 不是 21：`alternatives --config java`、`alternatives --config javac` 都选 21 |
| `check` 里某台的 java 显示 `none` | 那台没装 Java 或 `/usr/bin/java` 解析不到，按第 2 节处理 |
| `check` 报 `upload failed`，或建 bucket 返回 400/403 并提到 `not signed` | curl 太旧，按第 2 节装 curl 8.24 |
| `deploy` 报 `cannot download httpfs` | 节点上不了外网，按第 7 节设 `HTTPFS_EXT` |
| `diag` 汇总里 A 节写着 `no capture` | n1 上没装 tcpdump 或没有 root 权限；A 的延迟表照样有效，只是缺少 REST 请求的拆分 |
| 节点日志里 attach 一直失败，提到 httpfs | 同上，httpfs 没装到节点上 |
| `n1 did not become primary in 120 s` | 看 `ssh root@192.168.6.11 tail -50 /opt/e24/nodes/n1/node.out`：凭据错、bucket 不存在、连不上 silo 是最常见的原因 |
| `no 'serves as a member' in 120 s` | 看那台节点的 `/opt/e24/nodes/<id>/node.log`。成员连不上主节点的 18432 端口时，日志里有 `does not serve REST at ...` |
| `load` 很慢（每批超过 1 分钟） | 看 silo 的磁盘和 CPU：`ssh root@192.168.6.17 top`；交回时注明 |
| 结果里有错误（`errors` 不为 0） | `results/report.md` 末尾列出了最后一次的错误原文，连同 `results/` 一起交回 |
