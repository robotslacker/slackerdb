package org.slackerdb.dbcli.repl;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link JLineLineSource} 的"无 TTY"测试：用 JLine 自己的 dumb 终端（数据来自内存流）
 * 走一遍真实的 {@code LineReader}，证明取行链路本身可用，而不是只有测试替身在跑。
 *
 * <p>生产路径（{@code TerminalBuilder.system(true)}）需要真终端，CI 里不该去要；
 * 这里喂的是同一套 JLine 读取实现，因此覆盖了"读到 EOF 返回 null"与"逐行返回"这两条契约。</p>
 */
class JLineLineSourceTest {

    @Test
    @DisplayName("逐行读取：按顺序返回每一行，输入耗尽后返回 null（EOF）")
    void readsLinesFromADumbTerminal() throws Exception {
        byte[] input = "select 1;\n_exit\n".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream terminalOutput = new ByteArrayOutputStream();
        Terminal terminal = TerminalBuilder.builder()
                .streams(new ByteArrayInputStream(input), terminalOutput)
                .dumb(true)
                .build();
        try (JLineLineSource source = new JLineLineSource(terminal)) {
            assertEquals("select 1;", source.readLine("dbcli> "));
            assertEquals("_exit", source.readLine("   > "));
            assertNull(source.readLine("dbcli> "), "输入耗尽后必须返回 null（EOF）");
        }
    }

    @Test
    @DisplayName("空输入：第一次读取就是 EOF（控制台因此立刻收尾）")
    void emptyInputIsEof() throws Exception {
        Terminal terminal = TerminalBuilder.builder()
                .streams(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())
                .dumb(true)
                .build();
        try (JLineLineSource source = new JLineLineSource(terminal)) {
            assertNull(source.readLine("dbcli> "));
        }
    }
}
