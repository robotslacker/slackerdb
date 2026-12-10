#!/usr/bin/env python3
"""E24 诊断：解析主节点 REST 端口上的抓包，统计成员每类查询发了哪些 REST 请求、主节点处理多久、回了多少字节。

用法：pcap_rest.py <rest.pcap> <rest_port> <member-probe.json> > rest.txt

抓包在主节点上（tcpdump -s 256 -w），所以"服务端耗时"= 主节点收到请求最后一个包到发出响应第一个包，不含网络往返。
只依赖标准库；支持以太网、Linux cooked（SLL / SLL2）两种链路头。
"""
import json
import struct
import sys
from collections import defaultdict


def packets(path):
    with open(path, 'rb') as f:
        head = f.read(24)
        magic = struct.unpack('<I', head[:4])[0]
        if magic in (0xa1b2c3d4, 0xa1b23c4d):
            end = '<'
        else:
            end = '>'
            magic = struct.unpack('>I', head[:4])[0]
        nano = magic == 0xa1b23c4d
        linktype = struct.unpack(end + 'I', head[20:24])[0]
        while True:
            h = f.read(16)
            if len(h) < 16:
                return
            sec, frac, incl, _orig = struct.unpack(end + 'IIII', h)
            data = f.read(incl)
            t = sec + frac / (1e9 if nano else 1e6)
            if linktype == 1:        # Ethernet
                off, proto = 14, struct.unpack('>H', data[12:14])[0]
                if proto == 0x8100:
                    off, proto = 18, struct.unpack('>H', data[16:18])[0]
            elif linktype == 113:    # Linux cooked v1
                off, proto = 16, struct.unpack('>H', data[14:16])[0]
            elif linktype == 276:    # Linux cooked v2
                off, proto = 20, struct.unpack('>H', data[0:2])[0]
            else:
                sys.exit(f'unsupported link type {linktype}')
            if proto != 0x0800 or len(data) < off + 20:
                continue
            ip = data[off:]
            ihl = (ip[0] & 0x0f) * 4
            total = struct.unpack('>H', ip[2:4])[0]
            if ip[9] != 6:
                continue
            src = '.'.join(map(str, ip[12:16]))
            dst = '.'.join(map(str, ip[16:20]))
            tcp = ip[ihl:]
            sport, dport = struct.unpack('>HH', tcp[:4])
            thl = (tcp[12] >> 4) * 4
            plen = total - ihl - thl
            if plen <= 0:
                continue
            yield t, src, sport, dst, dport, plen, tcp[thl:]


def main():
    pcap, port, probe = sys.argv[1], int(sys.argv[2]), sys.argv[3]
    reqs = []        # 每个请求：[t_first, t_last_req_pkt, path, t_resp_first, t_resp_last, resp_bytes]
    open_req = {}    # 连接 -> 当前请求
    for t, src, sport, dst, dport, plen, payload in packets(pcap):
        if dport == port:
            conn = (src, sport)
            if payload[:5] in (b'POST ', b'GET /'):
                line = payload.split(b'\r\n', 1)[0].decode('latin-1')
                path = line.split(' ')[1].split('?')[0] if ' ' in line else line
                r = [t, t, path, None, None, 0]
                reqs.append(r)
                open_req[conn] = r
            elif conn in open_req and open_req[conn][3] is None:
                open_req[conn][1] = t
        elif sport == port:
            r = open_req.get((dst, dport))
            if r is None:
                continue
            if r[3] is None:
                r[3] = t
            r[4] = t
            r[5] += plen
    cases = json.load(open(probe))['cases']
    print(f'REST requests seen on port {port}: {len(reqs)}\n')
    print('case        queries  REST req/query  server ms/query  per endpoint: count/query, server ms (mean), response KB (mean)')
    for name, c in cases.items():
        lo, hi, n = c['from_ms'] / 1000, c['to_ms'] / 1000, c['count']
        mine = [r for r in reqs if lo <= r[0] <= hi and r[3] is not None]
        per = defaultdict(list)
        for r in mine:
            per[r[2]].append(r)
        server = sum(r[3] - r[1] for r in mine) * 1000
        parts = []
        for path, rs in sorted(per.items()):
            ms = sum(r[3] - r[1] for r in rs) * 1000 / len(rs)
            kb = sum(r[5] for r in rs) / len(rs) / 1024
            parts.append(f'{path} {len(rs) / n:.2f}, {ms:.2f} ms, {kb:.1f} KB')
        print(f'{name:<11} {n:>7}  {len(mine) / n:>14.2f}  {server / n:>15.2f}  ' + '; '.join(parts))


if __name__ == '__main__':
    main()
