| 场景 | # | 探针 | 尝试 | 失败 | 第一次成功 (ms) | 恢复后仍失败 | 最后一次失败 (ms) | 失败的 SQLSTATE |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| crash-stay-down | 1 | 直连 | 250 | 20 | 5784 | 0 | 2083 | {'08001': 20} |
| crash-stay-down | 1 | dbproxy | 283 | 80 | 5658 | 28 | 11366 | {'SLACKERDB-00023': 80} |
| crash-stay-down | 2 | 直连 | 251 | 21 | 5386 | 0 | 5254 | {'57P03': 18, '08001': 3} |
| crash-stay-down | 2 | dbproxy | 279 | 88 | 5576 | 37 | 13332 | {'SLACKERDB-00023': 88} |
| crash-stay-down | 3 | 直连 | 253 | 29 | 5706 | 0 | 5575 | {'57P03': 29} |
| crash-stay-down | 3 | dbproxy | 278 | 88 | 5995 | 32 | 12697 | {'SLACKERDB-00023': 88} |
| crash-stay-down | 4 | 直连 | 249 | 22 | 5639 | 0 | 4833 | {'08001': 22} |
| crash-stay-down | 4 | dbproxy | 278 | 87 | 5639 | 35 | 13452 | {'SLACKERDB-00023': 87} |
| crash-stay-down | 5 | 直连 | 249 | 23 | 5594 | 0 | 5353 | {'08001': 23} |
| crash-stay-down | 5 | dbproxy | 277 | 90 | 5824 | 36 | 13425 | {'SLACKERDB-00023': 90} |
| crash-stay-down | 6 | 直连 | 257 | 26 | 5415 | 0 | 5219 | {'57P03': 1, '08001': 25} |
| crash-stay-down | 6 | dbproxy | 282 | 87 | 5415 | 37 | 13159 | {'SLACKERDB-00023': 87} |
| crash-stay-down | 7 | 直连 | 250 | 24 | 5728 | 0 | 5583 | {'57P03': 24} |
| crash-stay-down | 7 | dbproxy | 278 | 82 | 5831 | 29 | 12476 | {'SLACKERDB-00023': 82} |
| crash-stay-down | 8 | 直连 | 252 | 24 | 5408 | 0 | 5242 | {'57P03': 18, '08001': 6} |
| crash-stay-down | 8 | dbproxy | 278 | 88 | 5685 | 36 | 13216 | {'SLACKERDB-00023': 88} |
| crash-stay-down | 9 | 直连 | 253 | 32 | 6358 | 0 | 6117 | {'08001': 32} |
| crash-stay-down | 9 | dbproxy | 280 | 58 | 6294 | 0 | 6142 | {'SLACKERDB-00023': 58} |
| crash-stay-down | 10 | 直连 | 50 | 27 | 6056 | 0 | 5774 | {'57P03': 27} |
| crash-stay-down | 10 | dbproxy | 79 | 68 | 6283 | 9 | 8182 | {'SLACKERDB-00023': 68} |

| 场景 | 探针 | 尝试 | 失败 | 恢复后仍失败 | 最后一次失败 max (ms) | 失败的 SQLSTATE |
| --- | --- | --- | --- | --- | --- | --- |
| crash-stay-down | 直连 | 2314 | 248 | 0 | 6117 | {'08001': 131, '57P03': 117} |
| crash-stay-down | dbproxy | 2592 | 816 | 279 | 13452 | {'SLACKERDB-00023': 816} |
