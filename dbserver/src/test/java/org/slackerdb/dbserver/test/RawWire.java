package org.slackerdb.dbserver.test;

import org.slackerdb.dbserver.server.DBInstance;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** 最小的线协议客户端：测试直接断言报文，不经过任何驱动。 */
final class RawWire implements AutoCloseable {

    record Message(char type, byte[] body) {
    }

    record Reply(List<Message> messages) {
        String types() {
            return messages.stream().map(m -> String.valueOf(m.type)).collect(Collectors.joining());
        }

        List<byte[]> raw(char type) {
            return messages.stream().filter(m -> m.type == type).map(Message::body).collect(Collectors.toList());
        }

        List<String> copyData() {
            return raw('d').stream().map(b -> new String(b, StandardCharsets.UTF_8)).collect(Collectors.toList());
        }

        List<String> columns() {
            List<String> columns = new ArrayList<>();
            java.nio.ByteBuffer body = java.nio.ByteBuffer.wrap(raw('T').get(0));
            int count = body.getShort();
            for (int i = 0; i < count; i++) {
                StringBuilder name = new StringBuilder();
                for (byte b = body.get(); b != 0; b = body.get()) {
                    name.append((char) b);
                }
                body.getInt();
                body.getShort();
                columns.add(name + ":" + body.getInt());
                body.position(body.position() + 8);
            }
            return columns;
        }

        List<String> row() {
            return rows().get(0);
        }

        /** 文本格式的全部 DataRow。 */
        List<List<String>> rows() {
            return raw('D').stream().map(Reply::decodeRow).collect(Collectors.toList());
        }

        private static List<String> decodeRow(byte[] row) {
            java.nio.ByteBuffer body = java.nio.ByteBuffer.wrap(row);
            List<String> values = new ArrayList<>();
            int count = body.getShort();
            for (int i = 0; i < count; i++) {
                int length = body.getInt();
                if (length < 0) {
                    values.add(null);
                    continue;
                }
                byte[] value = new byte[length];
                body.get(value);
                values.add(new String(value, StandardCharsets.UTF_8));
            }
            return values;
        }
    }

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;

    RawWire(DBInstance instance) throws Exception {
        socket = new Socket("127.0.0.1", instance.serverConfiguration.getPort());
        socket.setSoTimeout(20_000);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        out = new DataOutputStream(socket.getOutputStream());
        byte[] startup = ("user\0u\0database\0" + instance.serverConfiguration.getData() + "\0\0").getBytes(StandardCharsets.UTF_8);
        out.writeInt(8 + startup.length);
        out.writeInt(196608);
        out.write(startup);
        while (true) {
            Message message = read();
            if (message.type == 'R' && message.body[3] != 0) {
                send('p', new byte[]{0});
            } else if (message.type == 'Z') {
                return;
            }
        }
    }

    void send(char type, byte[] body) throws Exception {
        out.write(type);
        out.writeInt(4 + body.length);
        out.write(body);
        out.flush();
    }

    private Message read() throws Exception {
        char type = (char) in.readByte();
        byte[] body = new byte[in.readInt() - 4];
        in.readFully(body);
        return new Message(type, body);
    }

    /** 读到 ReadyForQuery，或服务器开始等 COPY 数据为止。 */
    Reply readUntilReady() throws Exception {
        List<Message> messages = new ArrayList<>();
        do {
            messages.add(read());
        } while ("ZG".indexOf(messages.get(messages.size() - 1).type) < 0);
        return new Reply(messages);
    }

    Reply query(String sql) throws Exception {
        send('Q', (sql + "\0").getBytes(StandardCharsets.UTF_8));
        return readUntilReady();
    }

    /** Parse / Bind（全文本）/ Describe 门户 / Execute / Sync，与 psycopg3 的 PQsendQueryParams 相同。 */
    Reply extended(String sql, int[] oids, String... parameters) throws Exception {
        byte[][] values = new byte[parameters.length][];
        for (int i = 0; i < values.length; i++) {
            values[i] = parameters[i].getBytes(StandardCharsets.UTF_8);
        }
        return extended(sql, oids, 0, values);
    }

    /** 匿名语句的 Parse 报文体。 */
    byte[] parseBody(String sql, int[] oids) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream body = new DataOutputStream(bytes);
        body.write(("\0" + sql + "\0").getBytes(StandardCharsets.UTF_8));
        body.writeShort(oids.length);
        for (int oid : oids) {
            body.writeInt(oid);
        }
        return bytes.toByteArray();
    }

    /** @param format 全部参数的格式码：0 文本、1 二进制 */
    Reply extended(String sql, int[] oids, int format, byte[]... parameters) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream body = new DataOutputStream(bytes);
        send('P', parseBody(sql, oids));
        body.write(new byte[]{0, 0});
        body.writeShort(1);
        body.writeShort(format);
        body.writeShort(parameters.length);
        for (byte[] value : parameters) {
            body.writeInt(value.length);
            body.write(value);
        }
        body.writeShort(0);
        send('B', bytes.toByteArray());
        send('D', new byte[]{'P', 0});
        send('E', new byte[]{0, 0, 0, 0, 0});
        send('S', new byte[0]);
        return readUntilReady();
    }

    @Override
    public void close() throws Exception {
        socket.close();
    }
}
