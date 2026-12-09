# 静默崩溃 `0xC0000409` 的 minidump（2026-12-09）

这两个文件是第三轮 Windows 复测（`7297573` + `d264c76c`）E 轮里两次 `0xC0000409` 的
Windows 自动转储，原路径 `C:\Users\<user>\AppData\Local\CrashDumps\`：

| 文件 | 大小 | 崩溃时间 | PID | 对应节点 |
| --- | --- | --- | --- | --- |
| `java.exe.8212.dmp` | 9.31 MB | 2026-12-09 11:01:16 | 0x2014 = 8212 | c（E 轮 pause #51 之后，降级约 4 秒） |
| `java.exe.9004.dmp` | 9.61 MB | 2026-12-09 11:34:06 | 0x232C = 9004 | a（E 轮 pause #83 之后，降级约 4 秒） |

WER 事件日志（Application / Event ID 1000）对两次崩溃给出的定位完全相同：

```
Faulting application name: java.exe, version: 21.0.10.0
Faulting module name: moraine.duckdb_extension, version: 0.0.0.0
Exception code: 0xc0000409
Fault offset: 0x0000000004319a5d
```

- 崩溃上下文：主节点被暂停 9 秒 → 恢复 → 已被新主取代（`lost term: writer fenced`）→ 约 4–5 秒后进程退出；
  维护开启；节点 `.out` 里没有 hs_err、没有 panic 输出。
- 第二轮 E 的两次同因崩溃（02:50:20 `java.exe.21436.dmp`、03:26:11 `java.exe.16620.dmp`）也在本机
  `%LOCALAPPDATA%\CrashDumps`，没有提交（同样的 0xC0000409，转储更大，需要可以再取）。
- 这两个是 **minidump**（约 9.5 MB），不是完整转储；完整转储设置（`DumpType=2`）已经验证可用，
  下一次崩溃会写到 `C:\Work\dumps`。

## 怎么用

- 需要 WinDbg / cdb：`cdb -z java.exe.8212.dmp -c "!analyze -v; ~*kb; q"`。
  本机没有装调试器；`0x4319a5d` 是相对 `moraine.duckdb_extension` 基址的偏移。
- 上下文和 WER 事件摘录另见同目录的 `../crash-wer.txt`，结论见
  `docs/CLUSTER-POC-WINDOWS-RETEST3.md` 第 6 节。
