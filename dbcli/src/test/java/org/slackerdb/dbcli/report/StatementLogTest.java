package org.slackerdb.dbcli.report;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code --logfile} 的格式契约测试：列数/列序固定、单行化转义、截断、耗时列可关。
 *
 * <p>格式一旦被下游（排查、回归对照、脚本）依赖就不能随便改，因此这里逐字节断言。</p>
 */
class StatementLogTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("列定义：表头 + seq/type/text/status/errorCode/elapsedMs，制表符分隔、LF 行尾")
    void columnsAreFixed() {
        StringWriter buffer = new StringWriter();
        StatementLog log = StatementLog.toWriter(buffer, true);

        log.record("SELECT", "select 1", StatementLog.OK, 0, 3L);

        assertEquals("#dbcli-log-v1\tseq\ttype\ttext\tstatus\terrorCode\telapsedMs\n"
                + "1\tSELECT\tselect 1\tOK\t0\t3\n", buffer.toString());
        assertEquals(1, log.sequence());
    }

    @Test
    @DisplayName("序号自增；失败记录带 errorCode")
    void sequenceAndErrorCode() {
        StringWriter buffer = new StringWriter();
        StatementLog log = StatementLog.toWriter(buffer, false);

        log.record("ASSERT", "_assert 1 = 2", StatementLog.ERROR, 1, -1L);
        log.record("ASSERT", "_assert 1 = 1", StatementLog.OK, 0, -1L);

        List<String> lines = List.of(buffer.toString().split("\n", -1));
        assertEquals("1\tASSERT\t_assert 1 = 2\tERROR\t1\t-", lines.get(1));
        assertEquals("2\tASSERT\t_assert 1 = 1\tOK\t0\t-", lines.get(2));
    }

    @Test
    @DisplayName("单行化：换行/制表符/反斜杠被转义，一条语句永远只占一行")
    void textIsEscapedToOneLine() {
        StringWriter buffer = new StringWriter();
        StatementLog log = StatementLog.toWriter(buffer, false);

        log.record("CREATE", "create table t (\n  id int\n)", StatementLog.OK, 0, -1L);

        String record = List.of(buffer.toString().split("\n", -1)).get(1);
        assertEquals("1\tCREATE\tcreate table t (\\n  id int\\n)\tOK\t0\t-", record);
        assertEquals(6, record.split("\t", -1).length, "列数必须是 6（转义之后不留裸制表符）");
    }

    @Test
    @DisplayName("截断：超过 200 字符的命令文本截断并补 '...'")
    void longTextIsTruncated() {
        StringWriter buffer = new StringWriter();
        StatementLog log = StatementLog.toWriter(buffer, false);
        String longStatement = "select " + "x".repeat(500);

        log.record("SELECT", longStatement, StatementLog.OK, 0, -1L);

        String record = List.of(buffer.toString().split("\n", -1)).get(1);
        String text = record.split("\t", -1)[2];
        assertEquals(StatementLog.MAX_TEXT_CHARS + 3, text.length());
        assertTrue(text.endsWith("..."), text);
    }

    @Test
    @DisplayName("耗时列：timing 打开且给了耗时 → 数字；关闭 → 固定 '-'（两种跑法可逐字节比对）")
    void timingColumnIsOptional() {
        StringWriter withTiming = new StringWriter();
        StatementLog timing = StatementLog.toWriter(withTiming, true);
        timing.record("SELECT", "select 1", StatementLog.OK, 0, 12L);
        assertTrue(withTiming.toString().endsWith("\t12\n"), withTiming.toString());

        StringWriter withoutTiming = new StringWriter();
        StatementLog noTiming = StatementLog.toWriter(withoutTiming, false);
        noTiming.record("SELECT", "select 1", StatementLog.OK, 0, 12L);
        assertTrue(withoutTiming.toString().endsWith("\t-\n"), withoutTiming.toString());
        assertFalse(noTiming.isTiming());
        assertTrue(timing.isTiming());
    }

    @Test
    @DisplayName("disabled 日志：不产生任何字节，也不报错")
    void disabledLogWritesNothing() {
        StatementLog log = StatementLog.disabled();

        log.record("SELECT", "select 1", StatementLog.OK, 0, 1L);
        log.close();

        assertFalse(log.isEnabled());
        assertEquals(0, log.sequence());
    }

    @Test
    @DisplayName("写文件：UTF-8、截断重建、目录不存在时报可读 IOException")
    void openFile() throws Exception {
        Path file = tempDir.resolve("run.log");
        Files.writeString(file, "old content that must disappear\n");

        try (StatementLog log = StatementLog.open(file, true)) {
            log.record("SELECT", "select 1", StatementLog.OK, 0, 0L);
        }

        String content = Files.readString(file);
        assertTrue(content.startsWith(StatementLog.HEADER + "\n"), content);
        assertTrue(content.endsWith("1\tSELECT\tselect 1\tOK\t0\t0\n"), content);
        assertFalse(content.contains("old content"));

        IOException failure = assertThrows(IOException.class,
                () -> StatementLog.open(tempDir.resolve("no-such-dir/run.log"), true));
        assertTrue(failure.getMessage().contains("does not exist"), failure.getMessage());
    }
}
