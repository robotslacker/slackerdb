package org.slackerdb.dbcli.repl;

import java.io.IOException;

/**
 * 交互式控制台的**取行抽象**：控制台只认"给个提示符、还我一行"，不认终端。
 *
 * <h2>为什么把它抽出来</h2>
 * <p>M1 的验收要求控制台"必须能在无 TTY 的环境里单测"（CI / surefire 里
 * {@code System.console()} 是 null，也不该真的去等键盘）。把取行抽成接口之后：</p>
 * <ul>
 *   <li>生产实现是 {@link JLineLineSource}（行编辑、历史、多行续行提示都由 JLine 提供）；</li>
 *   <li>测试实现给一串"预置输入行"，于是"同一脚本用 {@code --execute} 跑"与
 *       "逐行粘进控制台跑"可以直接比较 stdout 与 {@code --logfile} 内容（§7.2 第 4 条）。</li>
 * </ul>
 *
 * <h2>提示符不是数据通道</h2>
 * <p>提示符由取行实现写到它自己的显示面（JLine 终端），<b>不经过</b>
 * {@code engine.ScriptOutput}——stdout 上的字节仍然只有脚本数据（§3.7）。</p>
 */
public interface LineSource extends AutoCloseable {

    /**
     * 读一行。
     *
     * @param prompt 提示符（主提示符与续行提示符由控制台决定）
     * @return 行内容（不含行尾）；<b>输入结束（EOF / Ctrl-D）返回 null</b>
     * @throws InputInterruptedException 输入被中断（Ctrl-C）：控制台会丢掉当前没写完的缓冲
     * @throws IOException               读取失败（终端不可用）：控制台会退出
     */
    String readLine(String prompt) throws IOException, InputInterruptedException;

    @Override
    void close() throws IOException;
}
