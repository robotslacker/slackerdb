# M0 S3 一致性探针结果（Windows · SILO · 2026-12-08）
# S3 conformance probe

- endpoint: http://127.0.0.1:9000
- bucket: m0-probe, prefix: m0-conformance/4dbbdf23-ca27-451f-976e-6db263f1a7de/
- rounds: 100

| ID | ����� | ���� | ʵ�� | ���� |
| --- | --- | --- | --- | --- |
| C1 | If-None-Match: * �����¶��� | 200������ ETag | HTTP 200 | PASS |
| C2 | If-None-Match: * �����Ѵ��ڶ��� | 412��object_store Ҳ���� 304�������ݲ��� | HTTP 412 PreconditionFailed������=original | PASS |
| C3 | If-Match ��ǰ ETag ���� | 200���� ETag ��� ETag ��ͬ | HTTP 200 | PASS |
| C4 | If-Match ���� ETag ���� | 412�����ݲ��� | HTTP 412 PreconditionFailed������=v2 | PASS |
| C5 | If-Match �����ڵĶ��� | 404 �� 412���Ҷ����Բ����� | HTTP 404 NoSuchKey������=false | PASS |
| C6 | �������� + �û�Ԫ���ݶ��� | HEAD ����ͬһ�� put id | HTTP 200������=991d8075-94a7-4d74-9607-a7be17d147cf | PASS |
| C7 | PUT / HEAD / GET �� ETag һ�� | ������ͬ | put="6654c734ccab8f440ff0825eb443dc7f" head="6654c734ccab8f440ff0825eb443dc7f" get="6654c734ccab8f440ff0825eb443dc7f" | PASS |
| C8 | GET If-None-Match ��ǰ ETag | 304����ѡ�Ż��� | HTTP 304 | PASS |
| C9 | ��ͻ���д�����100 �Σ� | 0 �ζ�����ֵ | 0 �ζ�����ֵ | PASS |
| C10 | ���������� LIST��100 �Σ� | ÿ�ζ����г��¶��� | 0 ��δ�г� | PASS |
| C11 | ɾ�������������� | 200 | HTTP 200 | PASS |
| C12 | If-Match ����������100 �� �� 8 ��д�ߣ� | ÿ��ǡ�� 1 ���ɹ������ݵ���Ӯ�� | ��Ӯ����Ӯ�ҵ�����=0�����ݲ���=0��ʧ����״̬��={412=700} | PASS |
| C13 | If-None-Match ����������100 �� �� 8 ��д�ߣ� | ÿ��ǡ�� 1 ���ɹ������ݵ���Ӯ�� | ��Ӯ����Ӯ�ҵ�����=0�����ݲ���=0��ʧ����״̬��={412=700} | PASS |
| C14 | ���� If-Match �����ӳ٣�200 �Σ� | ��¼ | p50=17.3ms p99=53.8ms max=86.7ms | INFO |

RESULT: PASS
