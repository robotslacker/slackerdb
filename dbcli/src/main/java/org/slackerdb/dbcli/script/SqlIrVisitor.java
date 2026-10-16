package org.slackerdb.dbcli.script;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.slackerdb.dbcli.antlr.SQLLexer;
import org.slackerdb.dbcli.antlr.SQLParser;
import org.slackerdb.dbcli.antlr.SQLParserBaseVisitor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * SQL 命名空间的 IR 构造器：把 ANTLR 语法树遍历成 {@code Map<String, Object>} 形状的 IR。
 *
 * <p>两点必须说清楚：</p>
 * <ul>
 *   <li>它**不是解释器**：不碰数据库、不求值、不维护作用域，只有 {@link #visitProg} 是入口，
 *       结果通过 4 个 getter 暴露（用"单槽"字段 + getter，而不是返回值层层上传）；</li>
 *   <li>每个 {@code visitXxx} 末尾都检查 {@code ctx.exception}：非 null 时置
 *       {@code errorCode}/{@code errorMsg}（多数方法是 -1，SSH/JOB/COMPARE 是 1：
 *       这两组错误的恢复语义不同，因此不强行统一）。</li>
 * </ul>
 *
 * <p><b>范围（决策 17）</b>：只实现裁剪后仍保留的命令 —— {@code EXIT QUIT USE(仅 SQL) SLEEP START
 * LOAD(MAP/JDBCDRIVER) HOST HELP SET SPOOL ECHO ASSERT WHENEVER COMPARE JOB SSH CONNECT DISCONNECT
 * SESSION} 与全部 SQL 语句。{@code _IF/_ENDIF/_LOOP/{@code {% %}}/_DATA/_MONITOR/_<PLUGIN>/
 * LOAD SCRIPT|PLUGIN/_USE API} 的语法已从 .g4 删除，因此这里没有对应 visit 方法。</p>
 *
 * <p><b>{@code _ASSERT} 按新语法实现</b>（决策 3/5/17）：两种外观
 * {@code _ASSERT {% 取值器 比较符 字面量 %}} 与裸形态 {@code _ASSERT 取值器 比较符 字面量}，
 * IR 只负责"取出文本"，语义交给 {@code assert} 包的固定形态求值器。
 * 花括号外观的 {@code expression} 保留 {@code {%} 之后、{@code %}} 之前的那两个空格
 * （先去掉花括号再取原文，空格是契约的一部分，测试逐字节断言）。</p>
 */
public class SqlIrVisitor extends SQLParserBaseVisitor<Object> {

    /** ECHO 块的结束标记 {@code \n *echo\s+off}。 */
    private static final Pattern ECHO_OFF = Pattern.compile("\\n *echo\\s+off", Pattern.CASE_INSENSITIVE);

    /** 词法符号表。 */
    private final TokenStream tokens;

    /** 默认解析空间（大写）；API 命名空间已按决策 17 放弃，此字段仅为保持既有 IR 形状而保留。 */
    private final String defaultNameSpace;

    /** 解析是否正常完成。 */
    private boolean isFinished = true;

    /** 返回去掉了注释信息的解析结果。 */
    private Map<String, Object> parsedObject = null;

    /** 如果成功，返回 0；如果失败，返回 -1（SSH/JOB/COMPARE 返回 1）。 */
    private int errorCode = 0;

    /** 如果成功，返回空；如果失败，返回解析的错误提示信息。 */
    private String errorMsg = null;

    /**
     * SFTP 数值参数（权限位 / uid / gid / 大小）解析失败时的可读消息。
     *
     * <p>这些位置在语法上是通用的 {@code SSH_EXPRESSION}（见 .g4 的说明），"是不是合法整数"
     * 只能在访问器里判定。判定失败时**不能**把异常扔出去：脚本里写错一个数字就会让进程
     * 吐出 Java 栈并以 255 退出（退出码 255 的语义是"实现缺陷"，不该由脚本笔误触发），
     * 因此这里改走访问器既有的错误通道（{@code errorCode}/{@code errorMsg}，SSH 组用 1），
     * 由引擎按普通脚本错误处理（stderr 一行 + 错误计数 + {@code _WHENEVER} 语义）。</p>
     */
    private String sshParameterError = null;

    public SqlIrVisitor(TokenStream tokens, String defaultNameSpace) {
        this.tokens = tokens;
        this.defaultNameSpace = defaultNameSpace == null ? null : defaultNameSpace.toUpperCase();
    }

    public boolean isFinished() {
        return this.isFinished;
    }

    public Map<String, Object> getParsedObject() {
        return this.parsedObject;
    }

    public int getErrorCode() {
        return this.errorCode;
    }

    public String getErrorMsg() {
        return this.errorMsg;
    }

    public String getDefaultNameSpace() {
        return this.defaultNameSpace;
    }

    // ------------------------------------------------------------------ 内部工具

    /** 子访问器的返回值三元组：{@code (parsedObject, errorCode, errorMsg)}。 */
    private record SubResult(Map<String, Object> parsedObject, int errorCode, String errorMsg) {
    }

    /** JOB 的 "(jobName, param)" 解析结果。 */
    private record JobParams(String jobName, Map<String, Object> param) {
    }

    private static Map<String, Object> object() {
        return new LinkedHashMap<>();
    }

    /** 通用收尾：先归零，再看 {@code ctx.exception}（非 null 时 -1）。 */
    private static SubResult tail(ParserRuleContext ctx, Map<String, Object> parsedObject) {
        int errorCode = 0;
        String errorMsg = null;
        if (ctx.exception != null) {
            errorCode = -1;
            errorMsg = ctx.exception.getMessage();
        }
        return new SubResult(parsedObject, errorCode, errorMsg);
    }

    /** 同样的收尾，但错误码用 1（SSH/JOB/COMPARE 这一组的约定）。 */
    private static SubResult tailOne(ParserRuleContext ctx, Map<String, Object> parsedObject) {
        int errorCode = 0;
        String errorMsg = null;
        if (ctx.exception != null) {
            errorCode = 1;
            errorMsg = ctx.exception.getMessage();
        }
        return new SubResult(parsedObject, errorCode, errorMsg);
    }

    /** 把三元组写回"单槽"字段。 */
    private Map<String, Object> apply(SubResult result) {
        this.parsedObject = result.parsedObject();
        this.errorCode = result.errorCode();
        this.errorMsg = result.errorMsg();
        return result.parsedObject();
    }

    /** 取节点的原文区间。 */
    private static Interval getSourceInterval(ParserRuleContext ctx) {
        return ctx.getSourceInterval();
    }

    /** 取区间内指定通道的 token 文本（默认通道之外的 token 会被跳过）。 */
    private String getText(Interval interval, int channel) {
        StringBuilder builder = new StringBuilder();
        for (int index = interval.a; index <= interval.b; index++) {
            Token token = this.tokens.get(index);
            if (token.getChannel() == channel) {
                builder.append(token.getText());
            }
        }
        return builder.toString();
    }

    /** 取区间内**全部通道**的 token 文本（含空白/换行/注释，因此能还原原文）。 */
    private String getSource(Interval interval) {
        StringBuilder builder = new StringBuilder();
        for (int index = interval.a; index <= interval.b; index++) {
            builder.append(this.tokens.get(index).getText());
        }
        return builder.toString();
    }

    /**
     * SQL 语句文本 = 起始关键字原文 + 该语句区间内 {@code SQLSTATEMENT_CHANNEL} 通道的全文
     * （空白与换行都在该通道上，因此内部换行被保留）。
     */
    private String statementText(ParserRuleContext ctx, String headText) {
        return headText + getText(getSourceInterval(ctx), SQLLexer.SQLSTATEMENT_CHANNEL);
    }

    /** 先剥双引号、再剥单引号（两端都剥，剥到不再是引号为止）。 */
    private static String unquote(String text) {
        return stripChars(stripChars(text, '"'), '\'');
    }

    /** 从两端去掉全部指定字符。 */
    private static String stripChars(String text, char target) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == target) {
            start++;
        }
        while (end > start && text.charAt(end - 1) == target) {
            end--;
        }
        return text.substring(start, end);
    }

    /** 两端是成对的同一引号时剥掉一层（单双引号都试）。 */
    private static String trimMatchingQuote(String text) {
        if (text.length() >= 2) {
            char first = text.charAt(0);
            char last = text.charAt(text.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return text.substring(1, text.length() - 1);
            }
        }
        return text;
    }

    /**
     * SFTP 动作里的整数参数：从 {@code SSH_EXPRESSION} 取文本并解析。
     *
     * <p>语法上这些位置是通用的 {@code SSH_EXPRESSION}（词法里它排在 {@code SSH_INT} 之前，
     * 所以 "750"、"0" 这类纯数字也是一个表达式），因此"是不是合法整数"只能在访问器里判定。
     * 非法值给一条可读错误（走 {@link #sshParameterError} 这条错误通道，不抛异常），
     * 调用方据此把 {@code errorCode} 置 1。</p>
     *
     * @param expression 数值参数节点
     * @param label      IR 里的字段名（错误文案用，例如 {@code "uid"}）
     * @param radix      进制：权限位按八进制书写（chmod/mkdir），uid/gid/大小按十进制
     * @return 解析出的整数；文本不是该进制下的合法整数时返回 null（并记下可读消息）
     */
    private Integer sftpNumber(TerminalNode expression, String label, int radix) {
        String text = expression.getText();
        try {
            return Integer.parseInt(text, radix);
        } catch (NumberFormatException invalidNumber) {
            // 只记消息、不抛异常：脚本笔误是"脚本级错误"，不是"实现缺陷"。
            // 多个参数都非法时保留**第一个**（从左往右读，先报最左边的那个笔误）
            if (this.sshParameterError == null) {
                this.sshParameterError =
                        "Invalid SFTP " + label + " [" + text + "]: expected an integer.";
            }
            return null;
        }
    }

    /**
     * SFTP 的权限位：按八进制校验（因此 "750" 合法、"8" 这种不是八进制数字的值会被拒），
     * 但返回**脚本原文**——IR 的 {@code fileMod}/{@code dirMod} 仍是"八进制字符串"这一既有契约，
     * 由分派器按 8 进制还原成 int。
     */
    private String sftpMode(TerminalNode expression, String label) {
        sftpNumber(expression, label, 8);
        return expression.getText();
    }

    /** 取值方式：选项 token 之后第一个非 "=" 的 token（末尾的右括号由调用方处理）。 */
    private String loadOptionValue(TerminalNode optionToken) {
        int start = optionToken.getSymbol().getTokenIndex();
        for (int index = start + 1; ; index++) {
            Token token = this.tokens.get(index);
            if (token.getType() == Token.EOF) {
                return null;
            }
            if (!"=".equals(token.getText())) {
                return token.getText();
            }
        }
    }

    /** JOB 的 {@code (jobName, param)}：第 0 个表达式是作业名，其余按 KEY VALUE 成对。 */
    private static JobParams jobParams(List<TerminalNode> expressions) {
        String jobName = null;
        String paramKey = null;
        Map<String, Object> param = object();
        int position = 0;
        for (TerminalNode expression : expressions) {
            if (position == 0) {
                jobName = expression.getText().strip();
            } else if (paramKey == null) {
                paramKey = expression.getText().strip();
            } else {
                param.put(paramKey, expression.getText().strip());
                paramKey = null;
            }
            position++;
        }
        return new JobParams(jobName, param);
    }

    // ---------------------------------------------------------------------- 入口

    /**
     * 访问语法树的程序节点。
     *
     * <p>只做 {@code visitChildren}，4 个结果通过 getter 暴露（{@link SqlAnalyzer} 负责读取）。</p>
     */
    @Override
    public Object visitProg(SQLParser.ProgContext ctx) {
        visitChildren(ctx);
        return null;
    }

    @Override
    public Object visitCommand(SQLParser.CommandContext ctx) {
        return visitChildren(ctx);
    }

    @Override
    public Object visitSql(SQLParser.SqlContext ctx) {
        return visitChildren(ctx);
    }

    // ----------------------------------------------------------------- 基础命令

    @Override
    public Object visitExit(SQLParser.ExitContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "EXIT");
        if (ctx.INT() != null) {
            parsedObject.put("exitValue", Integer.parseInt(ctx.INT().getText()));
        } else {
            parsedObject.put("exitValue", 0);
        }
        return apply(tail(ctx, parsedObject));
    }

    @Override
    public Object visitQuit(SQLParser.QuitContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "QUIT");
        if (ctx.INT() != null) {
            parsedObject.put("exitValue", Integer.parseInt(ctx.INT().getText()));
        } else {
            parsedObject.put("exitValue", 0);
        }
        return apply(tail(ctx, parsedObject));
    }

    @Override
    public Object visitUse(SQLParser.UseContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "USE");
        // 决策 17：_USE API 已从 .g4 删除，命名空间只剩 SQL 一个取值
        String nameSpace = ctx.USE_SQL() != null ? "SQL" : null;
        parsedObject.put("nameSpace", nameSpace);
        return apply(tail(ctx, parsedObject));
    }

    @Override
    public Object visitSleep(SQLParser.SleepContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "SLEEP");
        // 缺参数时只在存在才记录（不因为取缺失参数而抛异常）
        if (ctx.SLEEP_EXPRESSION() != null) {
            parsedObject.put("sleepTime", ctx.SLEEP_EXPRESSION().getText());
        }
        return apply(tail(ctx, parsedObject));
    }

    @Override
    public Object visitDisconnect(SQLParser.DisconnectContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "DISCONNECT");
        return apply(tail(ctx, parsedObject));
    }

    @Override
    public Object visitHelp(SQLParser.HelpContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "HELP");
        parsedObject.put("topic", "");
        if (ctx.HELP_COMMAND() != null) {
            parsedObject.put("topic", ctx.HELP_COMMAND().getText().strip().toUpperCase());
        }
        return apply(tail(ctx, parsedObject));
    }

    // -------------------------------------------------------------------- CONNECT

    @Override
    public Object visitConnect(SQLParser.ConnectContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "CONNECT");

        // 用户信息
        if (ctx.connectlocal() != null) {
            parsedObject.putAll(visitConnectlocal(ctx.connectlocal()).parsedObject());
        }
        if (ctx.connectjdbc() != null) {
            parsedObject.putAll(visitConnectjdbc(ctx.connectjdbc()).parsedObject());
        }
        return apply(tail(ctx, parsedObject));
    }

    @Override
    public SubResult visitConnectjdbc(SQLParser.ConnectjdbcContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.connectUserInfo() != null) {
            parsedObject.putAll(visitConnectUserInfo(ctx.connectUserInfo()).parsedObject());
        }
        if (ctx.connectDriver() != null) {
            parsedObject.putAll(visitConnectDriver(ctx.connectDriver()).parsedObject());
        }
        if (ctx.connectDriverSchema() != null) {
            parsedObject.putAll(visitConnectDriverSchema(ctx.connectDriverSchema()).parsedObject());
        }
        if (ctx.connectDriverType() != null) {
            parsedObject.putAll(visitConnectDriverType(ctx.connectDriverType()).parsedObject());
        }
        if (ctx.connectHost() != null) {
            parsedObject.putAll(visitConnectHost(ctx.connectHost()).parsedObject());
        }
        if (ctx.connectPort() != null) {
            parsedObject.putAll(visitConnectPort(ctx.connectPort()).parsedObject());
        }
        if (ctx.connectService() != null) {
            parsedObject.putAll(visitConnectService(ctx.connectService()).parsedObject());
        }
        if (ctx.connectParameters() != null) {
            parsedObject.putAll(visitConnectParameters(ctx.connectParameters()).parsedObject());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectlocal(SQLParser.ConnectlocalContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.connectlocalService() != null) {
            parsedObject.putAll(visitConnectlocalService(ctx.connectlocalService()).parsedObject());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectlocalService(SQLParser.ConnectlocalServiceContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.CONNECT_STRING() != null) {
            parsedObject.put("localService", ctx.CONNECT_STRING().getText());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectService(SQLParser.ConnectServiceContext ctx) {
        Map<String, Object> parsedObject = object();
        if (!ctx.CONNECT_STRING().isEmpty()) {
            if (ctx.CONNECT_STRING().size() == 2) {
                parsedObject.put("service", ctx.CONNECT_STRING(0).getText() + ":" + ctx.CONNECT_STRING(1).getText());
            } else {
                parsedObject.put("service", ctx.CONNECT_STRING(0).getText());
            }
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectUserInfo(SQLParser.ConnectUserInfoContext ctx) {
        Map<String, Object> parsedObject = object();
        // 用户名
        if (ctx.connectUser() != null) {
            parsedObject.putAll(visitConnectUser(ctx.connectUser()).parsedObject());
        }
        // password
        if (ctx.connectPassword() != null) {
            parsedObject.putAll(visitConnectPassword(ctx.connectPassword()).parsedObject());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectUser(SQLParser.ConnectUserContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.CONNECT_STRING() != null) {
            parsedObject.put("username", ctx.CONNECT_STRING().getText());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectPassword(SQLParser.ConnectPasswordContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.CONNECT_STRING() != null) {
            String password = ctx.CONNECT_STRING().getText().strip();
            if (password.startsWith("\"") && password.endsWith("\"")) {
                password = password.substring(1, password.length() - 1);
            } else if (password.startsWith("'") && password.endsWith("'")) {
                password = password.substring(1, password.length() - 1);
            }
            parsedObject.put("password", password);
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectDriver(SQLParser.ConnectDriverContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.JDBC() != null) {
            parsedObject.put("driver", "jdbc");
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectDriverSchema(SQLParser.ConnectDriverSchemaContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.CONNECT_STRING() != null) {
            parsedObject.put("driverSchema", ctx.CONNECT_STRING().getText());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectDriverType(SQLParser.ConnectDriverTypeContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.CONNECT_STRING() != null) {
            parsedObject.put("driverType", ctx.CONNECT_STRING().getText());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectHost(SQLParser.ConnectHostContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("host", ctx.getText());
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectPort(SQLParser.ConnectPortContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("port", ctx.getText());
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectParameters(SQLParser.ConnectParametersContext ctx) {
        Map<String, Object> parsedObject = object();
        if (!ctx.connectParameter().isEmpty()) {
            List<Map<String, Object>> parameters = new ArrayList<>();
            for (SQLParser.ConnectParameterContext parameter : ctx.connectParameter()) {
                SubResult result = visitConnectParameter(parameter);
                if (result.errorCode() != 0) {
                    return new SubResult(parsedObject, result.errorCode(), result.errorMsg());
                }
                parameters.add(result.parsedObject());
            }
            parsedObject.put("parameters", parameters);
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectParameter(SQLParser.ConnectParameterContext ctx) {
        Map<String, Object> parsedObject = object();
        if (ctx.connectParameterName() != null) {
            parsedObject.putAll(visitConnectParameterName(ctx.connectParameterName()).parsedObject());
        }
        if (ctx.connectParameterValue() != null) {
            parsedObject.putAll(visitConnectParameterValue(ctx.connectParameterValue()).parsedObject());
        }
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectParameterName(SQLParser.ConnectParameterNameContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("parameterName", ctx.getText());
        return tail(ctx, parsedObject);
    }

    @Override
    public SubResult visitConnectParameterValue(SQLParser.ConnectParameterValueContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("parameterValue", ctx.getText());
        return tail(ctx, parsedObject);
    }

    @Override
    public Object visitExpression(SQLParser.ExpressionContext ctx) {
        // expression 子访问器返回 (expression, errorCode, errorMsg)；这里没有调用方，
        // 保留同样的"错误检查"语义并返回原文（expression 只被 disconnect 用到，而它不递归子节点）。
        String expression = ctx.getText();
        if (ctx.exception != null) {
            this.errorCode = -1;
            this.errorMsg = ctx.exception.getMessage();
        }
        return expression;
    }

    // ------------------------------------------------------------------- SESSION

    @Override
    public Object visitSession(SQLParser.SessionContext ctx) {
        String action = "";
        if (ctx.SESSION_SAVE() != null) {
            action = "SAVE";
        } else if (ctx.SESSION_RELEASE() != null) {
            action = "RELEASE";
        } else if (ctx.SESSION_RESTORE() != null) {
            action = "RESTORE";
        } else if (ctx.SESSION_SAVEURL() != null) {
            action = "SAVEURL";
        } else if (ctx.SESSION_SHOW() != null) {
            action = "SHOW";
        }

        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "SESSION");
        parsedObject.put("action", action);
        if (ctx.SESSION_NAME() != null) {
            parsedObject.put("sessionName", ctx.SESSION_NAME().getText());
        } else {
            parsedObject.put("sessionName", null);
        }
        return apply(tail(ctx, parsedObject));
    }

    // ---------------------------------------------------------------------- LOAD

    @Override
    public Object visitLoad(SQLParser.LoadContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "LOAD");

        // LOAD PLUGIN / LOAD SCRIPT 已按决策 17 从 .g4 删除，这里只剩 MAP 与 JDBCDRIVER
        if (ctx.LOAD_MAP() != null) {
            parsedObject.put("option", "MAP");
            if (!ctx.LOAD_EXPRESSION().isEmpty()) {
                String mapFile = ctx.LOAD_EXPRESSION(0).getText().strip();
                parsedObject.put("mapFile", unquote(mapFile));
            }
        }
        if (ctx.LOAD_JDBCDRIVER() != null) {
            parsedObject.put("option", "JDBCDRIVER");
        }
        if (!ctx.LOAD_JDBCCLASS().isEmpty()) {
            parsedObject.put("driverClass", loadOptionValue(ctx.LOAD_JDBCCLASS(0)));
        }
        if (!ctx.LOAD_JDBCURL().isEmpty()) {
            String driverUrl = loadOptionValue(ctx.LOAD_JDBCURL(0));
            parsedObject.put("driverURL", driverUrl == null ? null : unquote(driverUrl));
        }
        if (!ctx.LOAD_JDBCFILE().isEmpty()) {
            String driverFile = loadOptionValue(ctx.LOAD_JDBCFILE(0));
            parsedObject.put("driverFile", driverFile == null ? null : unquote(driverFile));
        }
        if (!ctx.LOAD_JDBCNAME().isEmpty()) {
            parsedObject.put("driverName", loadOptionValue(ctx.LOAD_JDBCNAME(0)));
        }
        if (!ctx.LOAD_JDBCPROP().isEmpty()) {
            String driverProps = loadOptionValue(ctx.LOAD_JDBCPROP(0));
            parsedObject.put("driverProps", driverProps == null ? null : unquote(driverProps));
        }
        return apply(tail(ctx, parsedObject));
    }

    // -------------------------------------------------------------------- ASSERT

    @Override
    public Object visitAssert(SQLParser.AssertContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "ASSERT");

        // 外观一：{% ... %}（ASSERT_BRACED 把前导空白一起吃进 token，故先 strip 再剥花括号）
        // 外观二：裸固定形态（ASSERT_BODY，取值器 比较符 字面量）
        String expression = "";
        if (ctx.ASSERT_BRACED() != null) {
            String text = ctx.ASSERT_BRACED().getText().strip();
            if (text.startsWith("{%")) {
                text = text.substring(2);
            }
            if (text.endsWith("%}")) {
                text = text.substring(0, text.length() - 2);
            }
            // 剥掉花括号后**不再** strip，保留两端空格（契约的一部分）
            expression = text;
        } else if (!ctx.ASSERT_BODY().isEmpty()) {
            expression = ctx.ASSERT_BODY(0).getText().strip();
        }
        parsedObject.put("expression", expression);

        // 断言名（可选，逗号之后）
        if (ctx.ASSERT_COMMA() != null && !ctx.ASSERT_BODY().isEmpty()) {
            String assertName = ctx.ASSERT_BODY(ctx.ASSERT_BODY().size() - 1).getText().strip();
            if (assertName.startsWith("\"") && assertName.endsWith("\"")) {
                assertName = assertName.substring(1, assertName.length() - 1);
            }
            if (assertName.startsWith("'") && assertName.endsWith("'")) {
                assertName = assertName.substring(1, assertName.length() - 1);
            }
            parsedObject.put("assertName", assertName);
        } else {
            parsedObject.put("assertName", null);
        }
        return apply(tail(ctx, parsedObject));
    }

    // ---------------------------------------------------------------------- HOST

    @Override
    public Object visitHost(SQLParser.HostContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "HOST");

        if (ctx.HOST_EXPRESSION() != null) {
            String script = ctx.HOST_EXPRESSION().getText().strip();
            script = stripChars(script, '"');
            script = stripChars(script, '\'');
            script = stripChars(script, '\n');
            script = script.replace("\n", " & ");
            parsedObject.put("script", script);
        }
        return apply(tail(ctx, parsedObject));
    }

    // ------------------------------------------------------------------ WHENEVER

    @Override
    public Object visitWhenever(SQLParser.WheneverContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "WHENEVER");

        if (ctx.WHENEVER_CONTINUE() != null) {
            parsedObject.put("action", "continue");
        }
        if (ctx.WHENEVER_EXIT() != null) {
            parsedObject.put("action", "exit");
        }
        if (ctx.WHENEVER_ERROR() != null) {
            parsedObject.put("condition", "error");
        }
        if (ctx.WHENEVER_EXITCODE() != null) {
            parsedObject.put("exitCode", Integer.parseInt(ctx.WHENEVER_EXITCODE().getText()));
        } else {
            parsedObject.put("exitCode", 0);
        }
        return apply(tail(ctx, parsedObject));
    }

    // --------------------------------------------------------------------- SPOOL

    @Override
    public Object visitSpool(SQLParser.SpoolContext ctx) {
        String content = "";
        if (ctx.SPOOL_EXPRESSION() != null) {
            content = ctx.SPOOL_EXPRESSION().getText().strip();
            if (content.startsWith("'") && content.endsWith("'")) {
                content = content.substring(1, content.length() - 1);
            } else if (content.startsWith("\"") && content.endsWith("\"")) {
                content = content.substring(1, content.length() - 1);
            }
        }
        // 注意：SPOOL_OFF 与 SPOOL_EXPRESSION 等长且后者先声明，因此 `_spool off` 实际由
        // SPOOL_EXPRESSION 匹配（下面的 SPOOL_OFF 分支是死代码），这里保持同样的行为。
        if (ctx.SPOOL_OFF() != null) {
            content = "OFF";
        }
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "SPOOL");
        parsedObject.put("file", content);
        return apply(tail(ctx, parsedObject));
    }

    // ---------------------------------------------------------------------- ECHO

    @Override
    public Object visitEcho(SQLParser.EchoContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "ECHO");

        // 删除 BLOCK 末尾的 ECHO OFF（用 Pattern.split(..., -1) 保留尾部的空串，
        // 否则长度判定会错）
        String block = ctx.EchoBlock() == null ? null : ctx.EchoBlock().getText();
        String[] blocks = block == null ? new String[0] : ECHO_OFF.split(block, -1);
        if (blocks.length > 1) {
            parsedObject.put("block", blocks[0]);
        } else {
            this.isFinished = false;
        }

        // 需要输出的文件名：ECHO token 第一个空格之后的内容
        String echoText = ctx.ECHO().getText();
        String param = "";
        int spaceIndex = echoText.indexOf(' ');
        if (spaceIndex >= 0) {
            param = echoText.substring(spaceIndex + 1);
            int lineEnd = param.indexOf('\n');
            if (lineEnd >= 0) {
                param = param.substring(0, lineEnd);
            }
            int carriageReturn = param.indexOf('\r');
            if (carriageReturn >= 0) {
                param = param.substring(0, carriageReturn);
            }
        }
        parsedObject.put("param", param.strip());
        return apply(tail(ctx, parsedObject));
    }

    // ----------------------------------------------------------------------- SET

    @Override
    public Object visitSet(SQLParser.SetContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "SET");

        List<String> expressions = new ArrayList<>();
        for (TerminalNode expression : ctx.SET_EXPRESSION()) {
            expressions.add(expression.getText());
        }
        if (!expressions.isEmpty()) {
            parsedObject.put("optionName", expressions.get(0));
        }
        if (expressions.size() >= 2) {
            String optionValue = String.join(" ", expressions.subList(1, expressions.size()));
            if ((optionValue.startsWith("\"") && optionValue.endsWith("\""))
                    || (optionValue.startsWith("'") && optionValue.endsWith("'"))) {
                optionValue = optionValue.substring(1, optionValue.length() - 1);
            }
            parsedObject.put("optionValue", optionValue);
        }
        return apply(tail(ctx, parsedObject));
    }

    // --------------------------------------------------------------------- START

    @Override
    public Object visitStart(SQLParser.StartContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "START");

        // 第一个参数为脚本名称，随后的参数为运行参数
        List<String> argv = new ArrayList<>();
        List<TerminalNode> expressions = ctx.START_EXPRESSION();
        if (expressions.isEmpty()) {
            parsedObject.put("script", null);
        } else {
            parsedObject.put("script", expressions.get(0).getText());
            for (int index = 1; index < expressions.size(); index++) {
                argv.add(expressions.get(index).getText());
            }
        }
        parsedObject.put("argv", argv);
        return apply(tail(ctx, parsedObject));
    }

    // ------------------------------------------------------------------ SQL 语句

    @Override
    public Object visitSqlCreate(SQLParser.SqlCreateContext ctx) {
        String statement = statementText(ctx, ctx.SQL_CREATE().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "CREATE");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlDrop(SQLParser.SqlDropContext ctx) {
        String statement = statementText(ctx, ctx.SQL_DROP().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "DROP");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlInsert(SQLParser.SqlInsertContext ctx) {
        String statement = statementText(ctx, ctx.SQL_INSERT().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "INSERT");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlUpdate(SQLParser.SqlUpdateContext ctx) {
        String statement = statementText(ctx, ctx.SQL_UPDATE().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "UPDATE");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlDelete(SQLParser.SqlDeleteContext ctx) {
        String statement = statementText(ctx, ctx.SQL_DELETE().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "DELETE");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlSelect(SQLParser.SqlSelectContext ctx) {
        String statement = statementText(ctx, ctx.SQL_SELECT().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "SELECT");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlReplace(SQLParser.SqlReplaceContext ctx) {
        String statement = statementText(ctx, ctx.SQL_REPLACE().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "REPLACE");
        parsedObject.put("statement", statement);

        // REPLACE 与别的 SQL 语句不同：缺 SQL_END 时把 errorCode 也置 -1
        SubResult result = tail(ctx, parsedObject);
        int errorCode = result.errorCode();
        String errorMsg = result.errorMsg();
        if (ctx.exception != null) {
            this.isFinished = false;
        }
        if (ctx.SQL_END() == null || (!";".equals(ctx.SQL_END().getText()) && !"\n/".equals(ctx.SQL_END().getText()))) {
            errorCode = -1;
            this.isFinished = false;
        }
        return apply(new SubResult(parsedObject, errorCode, errorMsg));
    }

    /** 如果 SQL 没有结尾，要返回"没有结尾"的标志。 */
    private void markSqlFinished(TerminalNode sqlEnd) {
        if (sqlEnd == null || (!";".equals(sqlEnd.getText()) && !"\n/".equals(sqlEnd.getText()))) {
            this.isFinished = false;
        }
    }

    @Override
    public Object visitSqlCommit(SQLParser.SqlCommitContext ctx) {
        String statement = statementText(ctx, ctx.SQL_COMMIT().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "COMMIT");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlRollback(SQLParser.SqlRollbackContext ctx) {
        String statement = statementText(ctx, ctx.SQL_ROLLBACK().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "ROLLBACK");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        markSqlFinished(ctx.SQL_END());
        return apply(result);
    }

    @Override
    public Object visitSqlDeclare(SQLParser.SqlDeclareContext ctx) {
        String statement = null;
        Map<String, Object> parsedObject = object();
        if (ctx.SQL_DECLARE() != null) {
            statement = statementText(ctx, ctx.SQL_DECLARE().getText());
            parsedObject.put("name", "DECLARE");
            parsedObject.put("statement", statement);
        }
        if (ctx.SQL_BEGIN() != null) {
            statement = statementText(ctx, ctx.SQL_BEGIN().getText());
            parsedObject.put("name", "BEGIN");
            parsedObject.put("statement", statement);
        }
        SubResult result = tail(ctx, parsedObject);
        if (ctx.SQL_SLASH() == null || !"\n/".equals(ctx.SQL_SLASH().getText())) {
            this.isFinished = false;
        }
        return apply(result);
    }

    @Override
    public Object visitSqlCreateProcedure(SQLParser.SqlCreateProcedureContext ctx) {
        String statement = statementText(ctx, ctx.SQL_CREATE_PROCEDURE().getText());
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "PROCEDURE");
        parsedObject.put("statement", statement);
        SubResult result = tail(ctx, parsedObject);
        if (ctx.SQL_SLASH() == null || !"\n/".equals(ctx.SQL_SLASH().getText())) {
            this.isFinished = false;
        }
        return apply(result);
    }

    // ---------------------------------------------------------------------- JOB

    @Override
    public Object visitJob(SQLParser.JobContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "JOB");

        if (ctx.JOB_MANGER() != null) {
            if (ctx.JOB_ON() != null) {
                parsedObject.put("action", "startJobmanager");
            }
            if (ctx.JOB_OFF() != null) {
                parsedObject.put("action", "stopJobmanager");
            }
        } else if (ctx.JOB_SHOW() != null) {
            parsedObject.put("action", "show");
            parsedObject.put("jobName", ctx.JOB_EXPRESSION(0).getText().strip());
        } else if (ctx.JOB_WAIT() != null) {
            parsedObject.put("action", "wait");
            JobParams params = jobParams(ctx.JOB_EXPRESSION());
            parsedObject.put("jobName", params.jobName());
            parsedObject.put("param", params.param());
        } else if (ctx.JOB_SHUTDOWN() != null) {
            parsedObject.put("action", "shutdown");
            parsedObject.put("jobName", ctx.JOB_EXPRESSION(0).getText().strip());
        } else if (ctx.JOB_ABORT() != null) {
            parsedObject.put("action", "abort");
            parsedObject.put("jobName", ctx.JOB_EXPRESSION(0).getText().strip());
        } else if (ctx.JOB_START() != null) {
            parsedObject.put("action", "start");
            parsedObject.put("jobName", ctx.JOB_EXPRESSION(0).getText().strip());
        } else if (ctx.JOB_TIMER() != null) {
            parsedObject.put("action", "timer");
            parsedObject.put("timerPoint", ctx.JOB_EXPRESSION(0).getText().strip());
        } else if (ctx.JOB_DEREGISTER() != null) {
            parsedObject.put("action", "deregister");
        } else if (ctx.JOB_REGISTER() != null) {
            parsedObject.put("action", "register");
            parsedObject.put("jobName", ctx.JOB_EXPRESSION(0).getText().strip());
        } else if (ctx.JOB_SET() != null) {
            parsedObject.put("action", "set");
            JobParams params = jobParams(ctx.JOB_EXPRESSION());
            parsedObject.put("jobName", params.jobName());
            parsedObject.put("param", params.param());
        } else if (ctx.JOB_CREATE() != null) {
            parsedObject.put("action", "create");
            JobParams params = jobParams(ctx.JOB_EXPRESSION());
            parsedObject.put("jobName", params.jobName());
            parsedObject.put("param", params.param());
        }

        // 处理错误信息（这一组用错误码 1，并置 isFinished=false）
        SubResult result = tailOne(ctx, parsedObject);
        if (ctx.exception != null) {
            this.isFinished = false;
        }
        return apply(result);
    }

    // ---------------------------------------------------------------------- SSH

    @Override
    public Object visitSsh(SQLParser.SshContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "SSH");

        if (ctx.SSH_SAVE() != null) {
            parsedObject.put("action", "save");
            parsedObject.put("sessionName", ctx.SSH_EXPRESSION().isEmpty()
                    ? null : ctx.SSH_EXPRESSION(0).getText());
        } else if (ctx.SSH_RESTORE() != null) {
            parsedObject.put("action", "restore");
            parsedObject.put("sessionName", ctx.SSH_EXPRESSION().isEmpty()
                    ? null : ctx.SSH_EXPRESSION(0).getText());
        } else if (ctx.SSH_SET() != null) {
            parsedObject.put("action", "set");
            if (ctx.SSH_EXPRESSION().size() >= 2) {
                String option = trimMatchingQuote(ctx.SSH_EXPRESSION(0).getText());
                // 这里检查 value（而不是重复检查 option：那样两个分支等价，是死逻辑）
                String value = trimMatchingQuote(ctx.SSH_EXPRESSION(1).getText());
                parsedObject.put("option", option);
                parsedObject.put("value", value);
            }
        } else if (ctx.SSH_DISCONNECT() != null) {
            parsedObject.put("action", "disconnect");
        } else if (ctx.SSH_EXECUTE() != null) {
            parsedObject.put("action", "execute");
            parsedObject.put("command", "");
            List<String> commands = new ArrayList<>();
            for (TerminalNode expression : ctx.SSH_EXPRESSION()) {
                commands.add(expression.getText());
            }
            String command = String.join(" ", commands).strip();
            if ((command.startsWith("\"") && !command.endsWith("\""))
                    || (command.startsWith("'") && !command.endsWith("'"))) {
                // 括号不闭合
                this.isFinished = false;
                return apply(new SubResult(parsedObject, 1, "Missing <EOF> un-closed qutote string."));
            }
            if (command.startsWith("\"") && command.endsWith("\"")) {
                command = command.substring(1, command.length() - 1);
            }
            if (command.startsWith("'") && command.endsWith("'")) {
                command = command.substring(1, command.length() - 1);
            }
            boolean pairQuote = true;
            for (char quoteChar : new char[] {'"', '\''}) {
                for (int index = 0; index < command.length(); index++) {
                    if (command.charAt(index) == quoteChar) {
                        pairQuote = !pairQuote;
                    }
                }
                if (!pairQuote) {
                    // 引号配对失败
                    this.isFinished = false;
                    return apply(new SubResult(parsedObject, 1, "Missing <EOF> un-closed qutote string."));
                }
            }
            parsedObject.put("command", command);
        } else if (ctx.SSH_CONNECT() != null) {
            parsedObject.put("action", "connect");
            String sshHost = ctx.SSH_EXPRESSION(0).getText();
            sshHost = trimMatchingQuote(sshHost);
            parsedObject.put("host", sshHost);
            if (ctx.SSH_USER() != null) {
                parsedObject.put("user", ctx.SSH_EXPRESSION(1).getText());
            }
            if (ctx.SSH_PASSWORD() != null) {
                parsedObject.put("password", ctx.SSH_EXPRESSION(2).getText());
            }
            if (ctx.SSH_KEYFILE() != null) {
                String keyFileName = ctx.SSH_EXPRESSION(2).getText();
                if (keyFileName.startsWith("\"") && keyFileName.endsWith("\"")) {
                    keyFileName = keyFileName.substring(1, keyFileName.length() - 1);
                }
                parsedObject.put("keyFile", keyFileName);
            }
            // PORT 是**可选**子句：没写时 IR 里干脆没有 port 键，由分派器用
            // SshConnectOptions.DEFAULT_PORT（22）兜底 —— 这样既有脚本的 IR 契约一字不变。
            // 端口取"口令/私钥之后的那一个表达式"：纯数字时它就是一个 SSH_EXPRESSION（见 .g4 里的说明），
            // 非数字（例如 PORT abc）在这里收敛成"访问器异常"，由引擎按错误语句处理。
            if (ctx.SSH_PORT() != null) {
                parsedObject.put("port", Integer.parseInt(ctx.SSH_EXPRESSION(
                        ctx.SSH_PASSWORD() != null || ctx.SSH_KEYFILE() != null ? 3 : 2).getText()));
            }
        } else if (ctx.SFTP_CHMOD() != null) {
            parsedObject.put("action", "sftp_chmod");
            parsedObject.put("fileName", ctx.SSH_EXPRESSION(0).getText());
            // 权限位在 IR 里仍是"八进制原文"（分派器按 8 进制解析，契约不变），这里只校验它是不是合法整数
            parsedObject.put("fileMod", sftpMode(ctx.SSH_EXPRESSION(1), "file mode"));
        } else if (ctx.SFTP_GETCWD() != null) {
            parsedObject.put("action", "sftp_cwd");
        } else if (ctx.SFTP_CHDIR() != null) {
            parsedObject.put("action", "sftp_chdir");
            parsedObject.put("dir", ctx.SSH_EXPRESSION(0).getText());
        } else if (ctx.SFTP_MKDIR() != null) {
            parsedObject.put("action", "sftp_mkdir");
            parsedObject.put("dir", ctx.SSH_EXPRESSION(0).getText());
            parsedObject.put("dirMod", sftpMode(ctx.SSH_EXPRESSION(1), "directory mode"));
        } else if (ctx.SFTP_CHOWN() != null) {
            parsedObject.put("action", "sftp_chown");
            parsedObject.put("fileName", ctx.SSH_EXPRESSION(0).getText());
            // 取不出来的数值**不进 IR**（errorCode 已经非 0，引擎不会执行这条语句）
            Integer uid = sftpNumber(ctx.SSH_EXPRESSION(1), "uid", 10);
            if (uid != null) {
                parsedObject.put("uid", uid);
            }
            Integer gid = sftpNumber(ctx.SSH_EXPRESSION(2), "gid", 10);
            if (gid != null) {
                parsedObject.put("gid", gid);
            }
        } else if (ctx.SFTP_GET() != null) {
            parsedObject.put("action", "sftp_get");
            parsedObject.put("remoteFile", ctx.SSH_EXPRESSION(0).getText());
            parsedObject.put("localFile", ctx.SSH_EXPRESSION(1).getText());
        } else if (ctx.SFTP_PUT() != null) {
            parsedObject.put("action", "sftp_put");
            parsedObject.put("localFile", ctx.SSH_EXPRESSION(0).getText());
            parsedObject.put("remoteFile", ctx.SSH_EXPRESSION(1).getText());
        } else if (ctx.SFTP_REMOVE() != null) {
            parsedObject.put("action", "sftp_remove");
            parsedObject.put("file", ctx.SSH_EXPRESSION(0).getText());
        } else if (ctx.SFTP_RENAME() != null) {
            parsedObject.put("action", "sftp_rename");
            parsedObject.put("oldFile", ctx.SSH_EXPRESSION(0).getText());
            parsedObject.put("newFile", ctx.SSH_EXPRESSION(1).getText());
        } else if (ctx.SFTP_LISTDIR() != null) {
            parsedObject.put("action", "sftp_listdir");
            parsedObject.put("dir", ctx.SSH_EXPRESSION(0).getText());
        } else if (ctx.SFTP_TRUNCATE() != null) {
            parsedObject.put("action", "sftp_truncate");
            parsedObject.put("file", ctx.SSH_EXPRESSION(0).getText());
            Integer fileSize = sftpNumber(ctx.SSH_EXPRESSION(1), "file size", 10);
            if (fileSize != null) {
                parsedObject.put("fileSize", fileSize);
            }
        }

        // 处理错误信息（这一组用错误码 1，并置 isFinished=false）
        SubResult result = tailOne(ctx, parsedObject);
        if (ctx.exception != null) {
            this.isFinished = false;
        }
        if (this.sshParameterError != null) {
            // SFTP 数值参数非法：走访问器既有的错误通道给可读错误（见 sshParameterError 的注释）。
            // 注意**不动 isFinished**：语句本身是完整的（`_ssh …` 不需要终结符），
            // 若把它标成"没写完"，引擎会继续累积后面的行、最后报"脚本末尾语句未结束"，
            // 那就把一个笔误变成了另一件更难解释的事。
            result = new SubResult(parsedObject, 1, this.sshParameterError);
        }
        return apply(result);
    }

    // ------------------------------------------------------------------ COMPARE

    @Override
    public Object visitCompare(SQLParser.CompareContext ctx) {
        Map<String, Object> parsedObject = object();
        parsedObject.put("name", "COMPARE");

        // 重置比较选项
        if (ctx.COMPARE_RESET() != null) {
            parsedObject.put("action", "reset");
        }

        // 比较选项
        Map<String, Object> compareOptions = object();
        if (!ctx.COMPARE_CASE().isEmpty()) {
            compareOptions.put("case", true);
        }
        if (!ctx.COMPARE_NOCASE().isEmpty()) {
            compareOptions.put("case", false);
        }
        if (!ctx.COMPARE_MASK().isEmpty()) {
            compareOptions.put("mask", true);
        }
        if (!ctx.COMPARE_NOMASK().isEmpty()) {
            compareOptions.put("mask", false);
        }
        if (!ctx.COMPARE_IGBLANK().isEmpty()) {
            compareOptions.put("igblank", true);
        }
        if (!ctx.COMPARE_NOIGBLANK().isEmpty()) {
            compareOptions.put("igblank", false);
        }
        if (!ctx.COMPARE_TRIM().isEmpty()) {
            compareOptions.put("trim", true);
        }
        if (!ctx.COMPARE_NOTRIM().isEmpty()) {
            compareOptions.put("trim", false);
        }
        List<String> output = new ArrayList<>();
        if (!ctx.COMPARE_CONSOLE().isEmpty()) {
            output.add("console");
        }
        if (!ctx.COMPARE_DIFFFILE().isEmpty()) {
            output.add("diffFile");
        }
        if (!ctx.COMPARE_HTMLFILE().isEmpty()) {
            output.add("htmlFile");
        }
        if (!output.isEmpty()) {
            compareOptions.put("output", output);
        }
        if (ctx.COMPARE_LCS() != null) {
            compareOptions.put("algorithm", "lcs");
        }
        if (ctx.COMPARE_MYERS() != null) {
            compareOptions.put("algorithm", "myers");
        }
        if (ctx.COMPARE_DIFFLIB() != null) {
            compareOptions.put("algorithm", "difflib");
        }
        if (ctx.COMPARE_ENCODING() != null) {
            if (ctx.COMPARE_WORK() != null) {
                compareOptions.put("workEncoding", ctx.COMPARE_EXPRESSION(0).getText());
            }
            if (ctx.COMPARE_REFERENCE() != null) {
                compareOptions.put("refEncoding", ctx.COMPARE_EXPRESSION(0).getText());
            }
        }
        parsedObject.put("compareOptions", compareOptions);

        // maskline 命令
        if (ctx.COMPARE_MASKLINE() != null) {
            parsedObject.put("action", "mask");
            if (!ctx.COMPARE_EXPRESSION().isEmpty()) {
                parsedObject.put("source", ctx.COMPARE_EXPRESSION(0).getText());
                if (ctx.COMPARE_EXPRESSION().size() > 1) {
                    parsedObject.put("target", ctx.COMPARE_EXPRESSION(1).getText());
                }
            }
        }
        if (ctx.COMPARE_NOMASKLINE() != null) {
            parsedObject.put("action", "nomask");
            if (!ctx.COMPARE_EXPRESSION().isEmpty()) {
                parsedObject.put("source", ctx.COMPARE_EXPRESSION(0).getText());
            }
        }

        // skipline 命令
        if (ctx.COMPARE_SKIPLINE() != null) {
            parsedObject.put("action", "skip");
            if (!ctx.COMPARE_EXPRESSION().isEmpty()) {
                parsedObject.put("source", unquote(ctx.COMPARE_EXPRESSION(0).getText().strip()));
            }
        }
        if (ctx.COMPARE_NOSKIPLINE() != null) {
            parsedObject.put("action", "noskip");
            if (!ctx.COMPARE_EXPRESSION().isEmpty()) {
                parsedObject.put("source", unquote(ctx.COMPARE_EXPRESSION(0).getText().strip()));
            }
        }

        // SET
        if (ctx.COMPARE_SET() != null) {
            parsedObject.put("action", "set");
        }

        // 非特殊设置选项，即默认的 Compare 命令
        if (ctx.COMPARE_SET() == null
                && ctx.COMPARE_SKIPLINE() == null
                && ctx.COMPARE_NOSKIPLINE() == null
                && ctx.COMPARE_MASKLINE() == null
                && ctx.COMPARE_NOMASKLINE() == null
                && ctx.COMPARE_RESET() == null
                && !ctx.COMPARE_EXPRESSION().isEmpty()) {
            parsedObject.put("action", "compare");
            parsedObject.put("targetFile", ctx.COMPARE_EXPRESSION(0).getText());
            if (ctx.COMPARE_EXPRESSION().size() > 1) {
                parsedObject.put("referenceFile", ctx.COMPARE_EXPRESSION(1).getText());
            }
        }

        // 处理错误信息（这一组用错误码 1，并置 isFinished=false）
        SubResult result = tailOne(ctx, parsedObject);
        if (ctx.exception != null) {
            this.isFinished = false;
        }
        return apply(result);
    }
}
