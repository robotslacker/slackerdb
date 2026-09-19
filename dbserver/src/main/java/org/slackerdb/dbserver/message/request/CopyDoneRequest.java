package org.slackerdb.dbserver.message.request;

import io.netty.channel.ChannelHandlerContext;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.duckdb.DuckDBAppender;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbserver.message.PostgresRequest;
import org.slackerdb.dbserver.message.PostgresMessage;
import org.slackerdb.dbserver.message.response.CommandComplete;
import org.slackerdb.dbserver.message.response.ErrorResponse;
import org.slackerdb.dbserver.message.response.ReadyForQuery;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.server.DBSession;
import org.slackerdb.dbserver.sql.PostgresSQLUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

public class CopyDoneRequest extends PostgresRequest {
    // 列类型编码：在进入逐行/逐单元格循环之前，把列类型名称解析成整数编码，
    // 避免在内层循环中对每个单元格重复做多次字符串比较。
    private static final int TYPE_UNSUPPORTED = 0;
    private static final int TYPE_SMALLINT    = 1;
    private static final int TYPE_INTEGER     = 2;
    private static final int TYPE_BIGINT      = 3;
    private static final int TYPE_VARCHAR     = 4;
    private static final int TYPE_FLOAT       = 5;
    private static final int TYPE_DOUBLE      = 6;
    private static final int TYPE_DECIMAL     = 7;
    private static final int TYPE_TIMESTAMP   = 8;
    private static final int TYPE_BOOLEAN     = 9;

    /** 把列类型名称解析为类型编码，未支持的类型返回 {@link #TYPE_UNSUPPORTED}。 */
    private static int columnTypeCode(String columnType)
    {
        if ("SMALLINT".equals(columnType)) {
            return TYPE_SMALLINT;
        }
        if ("INTEGER".equals(columnType)) {
            return TYPE_INTEGER;
        }
        if ("BIGINT".equals(columnType)) {
            return TYPE_BIGINT;
        }
        if ("VARCHAR".equals(columnType)) {
            return TYPE_VARCHAR;
        }
        if ("FLOAT".equals(columnType)) {
            return TYPE_FLOAT;
        }
        if ("DOUBLE".equals(columnType)) {
            return TYPE_DOUBLE;
        }
        if (columnType != null && columnType.startsWith("DECIMAL")) {
            return TYPE_DECIMAL;
        }
        if ("TIMESTAMP".equals(columnType)) {
            return TYPE_TIMESTAMP;
        }
        if ("BOOLEAN".equals(columnType)) {
            return TYPE_BOOLEAN;
        }
        return TYPE_UNSUPPORTED;
    }

    public CopyDoneRequest(DBInstance pDbInstance) {
        super(pDbInstance);
    }

    /**
     * 发送错误响应以及ReadyForQuery。
     * BINARY分支中各类型的数据长度校验失败、以及列类型不支持时，收尾动作完全相同，统一由此方法处理。
     */
    private void sendErrorAndReady(ChannelHandlerContext ctx, Object request, ByteArrayOutputStream out, String message)
            throws IOException
    {
        ErrorResponse errorResponse = new ErrorResponse(this.dbInstance);
        errorResponse.setErrorResponse("SLACKER-0099", message);
        errorResponse.process(ctx, request, out);
        PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, this.dbInstance.logger);

        ReadyForQuery readyForQuery = new ReadyForQuery(this.dbInstance);
        readyForQuery.process(ctx, request, out);
        PostgresMessage.writeAndFlush(ctx, ReadyForQuery.class.getSimpleName(), out, this.dbInstance.logger);
    }

    /**
     * 构造BINARY格式下的数据校验失败信息。
     *
     * @param columnName    被校验的数据所对应的表列名
     * @param columnType    该表列的类型
     * @param actualBytes   实际字节数
     * @param expectedBytes 期望字节数描述(例如 "4 bytes" 或 "1 byte")
     */
    private static String binaryMismatchMessage(String columnName, String columnType,
                                                int actualBytes, String expectedBytes)
    {
        return "Binary Copy data type mismatch: Column [" + columnName
                + "], column type is " + columnType
                + ", but data length is " + actualBytes + " bytes (expected " + expectedBytes + ").";
    }

    //  CopyDone (F & B)
    //    Byte1('c')
    //      Identifies the message as a COPY-complete indicator.
    //    Int32(4)
    //      Length of message contents in bytes, including self.
    @Override
    public void decode(byte[] data) {
        super.decode(data);
    }

    @Override
    public void process(ChannelHandlerContext ctx, Object request) throws IOException {
        // 记录会话的开始时间，以及业务类型
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingFunction = this.getClass().getSimpleName();
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingTime = LocalDateTime.now();

        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // 会话信息在本次COPY收尾过程中不会变化，提升到循环之外，
        // 避免在内层循环里为每个单元格反复查找会话。
        DBSession session = this.dbInstance.getSession(getCurrentSessionId(ctx));

        long nCopiedRows = 0;
        if (session.copyLastRemained.size() != 0) {
            try {
                if (session.copyTableFormat.equalsIgnoreCase("CSV")) {
                    String sourceStr = session.copyLastRemained.toString();
                    session.copyLastRemained.reset();
                    // 解析CSV内容
                    Iterable<CSVRecord> parsedRecords = CSVFormat.DEFAULT.parse(new StringReader(sourceStr));
                    DuckDBAppender duckDBAppender = session.copyTableAppender;
                    List<Integer> copyTableDbColumnMapPos = session.copyTableDbColumnMapPos;
                    // COPY数据中每行的字段数量应该和COPY语句中指定的列数量保持一致
                    int expectedColumnCount = session.copyColumnCount;
                    // 每一列的列类型只解析一次，逐单元格循环里不再查询会话、不再做字符串比较
                    List<String> copyTableDbColumnType = session.copyTableDbColumnType;
                    int[] columnTypeCodes = new int[copyTableDbColumnMapPos.size()];
                    String[] columnTypeNames = new String[copyTableDbColumnMapPos.size()];
                    for (int i = 0; i < copyTableDbColumnMapPos.size(); i++) {
                        int nPos = copyTableDbColumnMapPos.get(i);
                        if (nPos != -1) {
                            // 循环变量 i 是"该列在表中的位置"，所以类型/名称按 i 取值；
                            // 取值时用 nPos 去 COPY 的数据里找对应的那一列(见下面的 csvRecord.get(nPos))。
                            String columnType = copyTableDbColumnType.get(i);
                            columnTypeNames[i] = columnType;
                            columnTypeCodes[i] = columnTypeCode(columnType);
                        }
                    }

                    for (CSVRecord csvRecord : parsedRecords) {
                        if (csvRecord.size() != expectedColumnCount) {
                            // CSV字节数量不对等
                            ErrorResponse errorResponse = new ErrorResponse(this.dbInstance);
                            errorResponse.setErrorResponse("SLACKER-0099",
                                    "CSV Format error (column size not match." +
                                            " [" + csvRecord.size() + "] vs [" + expectedColumnCount + "])." +
                                            " [" + csvRecord + "].");
                            errorResponse.process(ctx, request, out);

                            // 发送并刷新返回消息
                            PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, this.dbInstance.logger);

                            // 发送ReadyForQuery
                            ReadyForQuery readyForQuery = new ReadyForQuery(this.dbInstance);
                            readyForQuery.process(ctx, request, out);

                            // 发送并刷新返回消息
                            PostgresMessage.writeAndFlush(ctx, ReadyForQuery.class.getSimpleName(), out, this.dbInstance.logger);

                            return;
                        }
                        duckDBAppender.beginRow();
                        for (int i = 0; i < copyTableDbColumnMapPos.size(); i++) {
                            int nPos = copyTableDbColumnMapPos.get(i);
                            if (nPos == -1) {
                                duckDBAppender.appendDefault();
                            } else {
                                // 数据类型(已预先解析为编码)
                                int columnTypeCode = columnTypeCodes[i];
                                if (columnTypeCode == TYPE_SMALLINT) {
                                    duckDBAppender.append(Short.parseShort(csvRecord.get(nPos)));
                                }
                                else if (columnTypeCode == TYPE_INTEGER) {
                                    duckDBAppender.append(Integer.parseInt(csvRecord.get(nPos)));
                                }
                                else if (columnTypeCode == TYPE_BIGINT) {
                                    duckDBAppender.append(Long.parseLong(csvRecord.get(nPos)));
                                }
                                else if (columnTypeCode == TYPE_VARCHAR)
                                {
                                    duckDBAppender.append(csvRecord.get(nPos));
                                }
                                else if (columnTypeCode == TYPE_FLOAT)
                                {
                                    duckDBAppender.append(Float.parseFloat(csvRecord.get(nPos)));
                                }
                                else if (columnTypeCode == TYPE_DOUBLE)
                                {
                                    duckDBAppender.append(Double.parseDouble(csvRecord.get(nPos)));
                                }
                                else if (columnTypeCode == TYPE_DECIMAL)
                                {
                                    duckDBAppender.append(new BigDecimal(csvRecord.get(nPos)));
                                }
                                else if (columnTypeCode == TYPE_TIMESTAMP)
                                {
                                    duckDBAppender.append(
                                            LocalDateTime.parse(
                                                    csvRecord.get(nPos),
                                                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                                    );
                                }
                                else if (columnTypeCode == TYPE_BOOLEAN)
                                {
                                    duckDBAppender.append(Boolean.parseBoolean(csvRecord.get(nPos)));
                                }
                                else
                                {
                                    ErrorResponse errorResponse = new ErrorResponse(this.dbInstance);
                                    errorResponse.setErrorResponse("SLACKER-0099",
                                            "Binary Format error (column type not support) . " + columnTypeNames[i]);
                                    errorResponse.process(ctx, request, out);

                                    // 发送并刷新返回消息
                                    PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, this.dbInstance.logger);

                                    // 发送ReadyForQuery
                                    ReadyForQuery readyForQuery = new ReadyForQuery(this.dbInstance);
                                    readyForQuery.process(ctx, request, out);

                                    // 发送并刷新返回消息
                                    PostgresMessage.writeAndFlush(ctx, ReadyForQuery.class.getSimpleName(), out, this.dbInstance.logger);

                                    return;
                                }
                            }
                        }
                        duckDBAppender.endRow();
                        nCopiedRows++;
                    }
                } // CSV
                else if (session.copyTableFormat.equalsIgnoreCase("BINARY")) {
                    List<Object[]> data = PostgresSQLUtil.convertPGByteToRow(session.copyLastRemained.toByteArray());
                    session.copyLastRemained.reset();
                    DuckDBAppender duckDBAppender = session.copyTableAppender;
                    List<Integer> copyTableDbColumnMapPos = session.copyTableDbColumnMapPos;
                    // 列类型/名称同样提前取出，逐单元格循环里不再查询会话
                    List<String> copyTableDbColumnType = session.copyTableDbColumnType;
                    List<String> copyTableDbColumnName = session.copyTableDbColumnName;
                    for (Object[] row : data) {
                        duckDBAppender.beginRow();
                        for (int i=0; i<copyTableDbColumnMapPos.size(); i++) {
                            int nPos = copyTableDbColumnMapPos.get(i);
                            if (nPos == -1) {
                                duckDBAppender.appendDefault();
                            } else
                            {
                                // 数据内容
                                Object cell = row[nPos];

                                // 列名/类型都按"表列位置"取值。注意: nPos 是该数据在 COPY 数据流(即 row)中的下标，
                                // 也就是"来源列序号"；i 才是表列位置。
                                String columnType = copyTableDbColumnType.get(i);
                                String columnName = copyTableDbColumnName.get(i);
                                int columnTypeCode = columnTypeCode(columnType);
                                if (cell == null)
                                {
                                    duckDBAppender.appendNull();
                                }
                                else if (columnTypeCode == TYPE_SMALLINT) {
                                    // SMALLINT 期望 2 字节数据
                                    if (((byte[]) cell).length != 2) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "2 bytes"));
                                        return;
                                    }
                                    duckDBAppender.append(Utils.bytesToInt16((byte[]) cell));
                                }
                                else if (columnTypeCode == TYPE_INTEGER) {
                                    // INTEGER 期望 4 字节数据
                                    if (((byte[]) cell).length != 4) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "4 bytes"));
                                        return;
                                    }
                                    duckDBAppender.append(Utils.bytesToInt32((byte[]) cell));
                                }
                                else if (columnTypeCode == TYPE_BIGINT) {
                                    // BIGINT 期望 8 字节数据
                                    if (((byte[]) cell).length != 8) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "8 bytes"));
                                        return;
                                    }
                                    duckDBAppender.append(BigInteger.valueOf(Utils.bytesToInt64((byte[]) cell)).longValue());
                                }
                                else if (columnTypeCode == TYPE_VARCHAR)
                                {
                                    // UTF-8是BINARY COPY唯一支持的字符集，不支持其他的
                                    duckDBAppender.append(new String((byte[])cell, StandardCharsets.UTF_8));
                                }
                                else if (columnTypeCode == TYPE_FLOAT)
                                {
                                    // FLOAT 期望 4 字节数据
                                    if (((byte[]) cell).length != 4) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "4 bytes"));
                                        return;
                                    }
                                    duckDBAppender.append(Utils.byteToFloat((byte [])cell));
                                }
                                else if (columnTypeCode == TYPE_DOUBLE)
                                {
                                    // DOUBLE 期望 8 字节数据
                                    if (((byte[]) cell).length != 8) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "8 bytes"));
                                        return;
                                    }
                                    duckDBAppender.append(Utils.byteToDouble((byte [])cell));
                                }
                                else if (columnTypeCode == TYPE_DECIMAL)
                                {
                                    duckDBAppender.append(
                                            PostgresSQLUtil.convertPGByteToBigDecimal((byte[]) cell));
                                }
                                else if (columnTypeCode == TYPE_TIMESTAMP)
                                {
                                    // TIMESTAMP 期望 8 字节数据
                                    if (((byte[]) cell).length != 8) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "8 bytes"));
                                        return;
                                    }
                                    long epochMilli = Utils.bytesToInt64((byte[]) cell) / 1000;
                                    duckDBAppender.append(Instant.ofEpochMilli(epochMilli).atZone(ZoneId.of("UTC")).toLocalDateTime());
                                }
                                else if (columnTypeCode == TYPE_BOOLEAN)
                                {
                                    // BOOLEAN 期望 1 字节数据
                                    if (((byte[]) cell).length != 1) {
                                        sendErrorAndReady(ctx, request, out,
                                                binaryMismatchMessage(columnName, columnType,
                                                        ((byte[]) cell).length, "1 byte"));
                                        return;
                                    }
                                    duckDBAppender.append(((byte[]) cell)[0] == 0x01);
                                }
                                else
                                {
                                    sendErrorAndReady(ctx, request, out,
                                            "Binary Format error (column type not support) . " + columnType);
                                    return;
                                }
                            }
                        }
                        duckDBAppender.endRow();
                        nCopiedRows++;
                    }
                } // BINARY
            }
            catch (SQLException | RuntimeException ex)
            {
                // SQL异常: 用错误码作为返回码。
                // RuntimeException: 例如BINARY数据流不完整时 convertPGByteToRow 抛出的
                // IllegalArgumentException(缺少固定头/行数据被截断/缺少行尾结束标志)，
                // 以及CSV解析异常。这类异常必须在这里消化掉并回应客户端，
                // 否则会一路逃逸到Netty，客户端永远收不到响应(表现为copyIn永久挂起，且该会话不可再用)。
                String errorCode = (ex instanceof SQLException sqlEx)
                        ? String.valueOf(sqlEx.getErrorCode()) : "SLACKER-0099";
                // 生成一个错误消息
                ErrorResponse errorResponse = new ErrorResponse(this.dbInstance);
                errorResponse.setErrorResponse(errorCode, ex.getMessage());
                errorResponse.process(ctx, request, out);

                // 发送并刷新返回消息
                PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, this.dbInstance.logger);
            }
        }

        // 无论本次COPY是否携带数据，都需要关闭Appender并回应CommandComplete。
        // 否则客户端(如PG JDBC驱动)拿不到CommandComplete，无法确认COPY结束。
        // 提交消息
        try {
            if (session.copyTableAppender != null) {
                session.copyTableAppender.close();
                session.copyTableAppender = null;
                session.copyLastRemained.reset();
            }
        }
        catch (SQLException se) {
            ErrorResponse errorResponse = new ErrorResponse(this.dbInstance);
            errorResponse.setErrorResponse(String.valueOf(se.getErrorCode()), se.getMessage());
            errorResponse.process(ctx, request, out);
            PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, this.dbInstance.logger);
        }

        // 发送CommandComplete
        CommandComplete commandComplete = new CommandComplete(this.dbInstance);
        commandComplete.setCommandResult("COPY " + nCopiedRows);
        commandComplete.process(ctx, request, out);
        PostgresMessage.writeAndFlush(ctx, CommandComplete.class.getSimpleName(), out, this.dbInstance.logger);

        // 发送ReadyForQuery
        ReadyForQuery readyForQuery = new ReadyForQuery(this.dbInstance);
        readyForQuery.process(ctx, request, out);
        PostgresMessage.writeAndFlush(ctx, ReadyForQuery.class.getSimpleName(), out, this.dbInstance.logger);

        // 发送并刷新返回消息
        PostgresMessage.writeAndFlush(ctx, ReadyForQuery.class.getSimpleName(), out, this.dbInstance.logger);

        // 取消会话的开始时间，以及业务类型
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingFunction = "";
        this.dbInstance.getSession(getCurrentSessionId(ctx)).executingTime = null;
        out.close();
    }
}
