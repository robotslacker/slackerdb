package org.slackerdb.dbcli.compare;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code _COMPARE} 的选项集合。
 *
 * <h2>选项与 IR 键的对应（名实相符）</h2>
 * <pre>
 *   caseSensitive       = IR["case"]   // IR case=false（默认）⇒ 忽略大小写
 *   ignoreHeadTailBlank = IR["trim"]   // IR trim=true ⇒ 剥离首尾空白后比较；false（NOTRIM）⇒ 不剥离
 *   mask                = IR["mask"]   // IR mask=true ⇒ 把**参考行当正则**去匹配工作行
 * </pre>
 * 本类用"正向命名"表达最终语义（{@code caseSensitive} / {@code ignoreHeadTailBlank} / {@code mask}），
 * {@link #applyIr} 按键直接赋值、**不做取反**：脚本里写 {@code SET TRIM} 就是"剥离首尾空白后比较"，
 * 与字段名同义，调用方不必再记"哪个是反的"。早期那套"脚本开关与字段语义相反"的取反已废弃
 * （决策 20：判定标准是语义正确 + 可解释，而不是与外部实现逐字节一致）。
 *
 * <h2>默认值</h2>
 * <ul>
 *   <li>{@code caseSensitive=false}：默认忽略大小写</li>
 *   <li>{@code ignoreHeadTailBlank=true}：默认剥离首尾空白后比较</li>
 *   <li>{@code mask=false}、{@code ignoreBlank=false}、{@code output=[console]}、{@code algorithm=auto}</li>
 * </ul>
 *
 * <h2>字符集（决策 19）</h2>
 * **dbcli 只支持 UTF-8**：不支持 GBK 等非 UTF-8 字符集。{@code _COMPARE SET WORK|REFERENCE
 * ENCODING <x>} 仍然能被解析（IR 里有 {@code workEncoding}/{@code refEncoding} 键），但请求非 UTF-8 时
 * 会被记录下来（{@link #unsupportedEncodingRequested()}），由调用方给出明确错误，
 * 而不是"悄悄按 UTF-8 读成乱码还报成功"。
 */
public final class CompareOptions {

    /** 输出目标名。 */
    public static final String OUTPUT_CONSOLE = "console";
    public static final String OUTPUT_DIFF_FILE = "diffFile";
    public static final String OUTPUT_HTML_FILE = "htmlFile";

    /** 算法名。 */
    public static final String ALGORITHM_AUTO = "auto";
    public static final String ALGORITHM_LCS = "lcs";
    public static final String ALGORITHM_MYERS = "myers";
    public static final String ALGORITHM_DIFFLIB = "difflib";

    private boolean caseSensitive;
    private boolean mask;
    private boolean ignoreBlank;
    private boolean ignoreHeadTailBlank = true;
    private List<String> output = new ArrayList<>(List.of(OUTPUT_CONSOLE));
    /** 默认 auto，由 {@code LineDiffer.parseAlgorithm} 解析为 MYERS。 */
    private String algorithm = ALGORITHM_AUTO;
    private String unsupportedEncodingRequested;

    public boolean caseSensitive() {
        return caseSensitive;
    }

    public void setCaseSensitive(boolean value) {
        this.caseSensitive = value;
    }

    public boolean mask() {
        return mask;
    }

    public void setMask(boolean value) {
        this.mask = value;
    }

    public boolean ignoreBlank() {
        return ignoreBlank;
    }

    public void setIgnoreBlank(boolean value) {
        this.ignoreBlank = value;
    }

    /**
     * 是否"剥离首尾空白后比较"：{@code SET TRIM} ⇒ true、{@code SET NOTRIM} ⇒ false，默认 true
     * （即默认剥离）。开关名与字段名同义，见类注释。
     */
    public boolean ignoreHeadTailBlank() {
        return ignoreHeadTailBlank;
    }

    public void setIgnoreHeadTailBlank(boolean value) {
        this.ignoreHeadTailBlank = value;
    }

    public List<String> output() {
        return output;
    }

    public void setOutput(List<String> values) {
        this.output = new ArrayList<>(values);
    }

    public String algorithm() {
        return algorithm;
    }

    public void setAlgorithm(String value) {
        this.algorithm = value.toLowerCase(Locale.ROOT);
    }

    /** 请求过但不受支持的非 UTF-8 编码（null 表示没请求过）。 */
    public String unsupportedEncodingRequested() {
        return unsupportedEncodingRequested;
    }

    /** {@code _COMPARE RESET}：回到默认值。 */
    public void reset() {
        this.caseSensitive = false;
        this.mask = false;
        this.ignoreBlank = false;
        this.ignoreHeadTailBlank = true;
        this.output = new ArrayList<>(List.of(OUTPUT_CONSOLE));
        this.algorithm = ALGORITHM_AUTO;
        this.unsupportedEncodingRequested = null;
    }

    /** 按 IR 的键逐个套用（{@code _COMPARE SET ...} 的产出）；键名与字段语义一致，**不做取反**。 */
    public void applyIr(Map<String, Object> ir) {
        Object value;
        if ((value = ir.get("case")) != null) {
            // IR case=true ⇒ 大小写敏感
            this.caseSensitive = Boolean.parseBoolean(String.valueOf(value));
        }
        if ((value = ir.get("mask")) != null) {
            this.mask = Boolean.parseBoolean(String.valueOf(value));
        }
        if ((value = ir.get("igblank")) != null) {
            this.ignoreBlank = Boolean.parseBoolean(String.valueOf(value));
        }
        if ((value = ir.get("trim")) != null) {
            // IR trim=true ⇒ 剥离首尾空白后比较（SET TRIM）；false ⇒ 不剥离（SET NOTRIM）
            this.ignoreHeadTailBlank = Boolean.parseBoolean(String.valueOf(value));
        }
        if ((value = ir.get("algorithm")) != null) {
            setAlgorithm(String.valueOf(value));
        }
        if ((value = ir.get("workEncoding")) != null) {
            recordEncoding(String.valueOf(value));
        }
        if ((value = ir.get("refEncoding")) != null) {
            recordEncoding(String.valueOf(value));
        }
        if ((value = ir.get("output")) != null) {
            List<String> values = new ArrayList<>();
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    values.add(String.valueOf(item));
                }
            } else {
                values.add(String.valueOf(value));
            }
            setOutput(values);
        }
    }

    /** 只接受 UTF-8（大小写与 {@code UTF8} 简写都算），其余记为"不支持的请求"。 */
    private void recordEncoding(String encoding) {
        String normalized = encoding.strip().toUpperCase(Locale.ROOT).replace("-", "");
        if (!"UTF8".equals(normalized)) {
            this.unsupportedEncodingRequested = encoding;
        }
    }

    /** 深拷贝一份（{@code _COMPARE} 每次执行都基于当时的选项快照）。 */
    public CompareOptions copy() {
        CompareOptions copy = new CompareOptions();
        copy.caseSensitive = this.caseSensitive;
        copy.mask = this.mask;
        copy.ignoreBlank = this.ignoreBlank;
        copy.ignoreHeadTailBlank = this.ignoreHeadTailBlank;
        copy.output = new ArrayList<>(this.output);
        copy.algorithm = this.algorithm;
        copy.unsupportedEncodingRequested = this.unsupportedEncodingRequested;
        return copy;
    }
}
