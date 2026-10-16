parser grammar BaseParser;

options {
    tokenVocab = BaseLexer;
    caseInsensitive = false;
}

prog: baseCommand EOF;

baseCommand:
      assert
      | load
      | host
      | start
      | whenever
      | set
      | use
      | exit
      | quit
      | sleep
      | spool
      | echo
      | ssh
      | job
      | compare
      | help
      ;

// Exit
exit    : EXIT INT? SEMICOLON? CRLF?;

// quit
quit    : QUIT INT? SEMICOLON? CRLF?;

// use（只有 SQL 命名空间：API 命名空间已按决策放弃，相关语法已从 .g4 删除）
use     : USE USE_SQL (USE_SEMICOLON)? CRLF?;

// sleep
sleep   : SLEEP SLEEP_EXPRESSION SLEEP_SEMICOLON? CRLF?;

start   : START (START_EXPRESSION)+ SEMICOLON? CRLF?;

// 加载映射文件 / JDBC 驱动（LOAD PLUGIN、LOAD SCRIPT 已按决策放弃，语法已删除）
load    :
        LOAD
        (
          (LOAD_MAP LOAD_EXPRESSION) |
          (LOAD_JDBCDRIVER
            (
              (LOAD_JDBCCLASS LOAD_EQUAL LOAD_EXPRESSION) |
              (LOAD_JDBCFILE LOAD_EQUAL LOAD_EXPRESSION) |
              (LOAD_JDBCNAME LOAD_EQUAL LOAD_EXPRESSION) |
              (LOAD_JDBCPROP LOAD_EQUAL LOAD_EXPRESSION) |
              (LOAD_JDBCURL LOAD_EQUAL LOAD_EXPRESSION)
            )*
          )
        ) LOAD_SEMICOLON? LOAD_CRLF?;

// ASSERT 断言：两种外观
//   一：_ASSERT {% 取值器 比较符 字面量 %} [, 断言名]
//   二：_ASSERT 取值器 比较符 字面量 [, 断言名]
// 这里只做"取出文本"，具体语义由 dbcli 的固定形态求值器负责（见 docs/dbcli-design.md §3.4.2）
assert  : ASSERT (ASSERT_BRACED | ASSERT_BODY)
          (ASSERT_COMMA ASSERT_BODY)? (ASSERT_SEMICOLON)? CRLF?;

// 执行主机操作系统命令
host    : HOST HOST_EXPRESSION (SEMICOLON)? CRLF?;

// 错误处理操作
whenever:   WHENEVER WHENEVER_ERROR (WHENEVER_CONTINUE|(WHENEVER_EXIT WHENEVER_EXITCODE)) WHENEVER_SEMICOLON? CRLF?;

//
spool   : SPOOL
        (SPOOL_OFF | SPOOL_EXPRESSION)
        (SPOOL_SEMICOLON)? SPOOL_CRLF?;

// 回显指定的文件
echo
        :   ECHO
            EchoBlock
            (CRLF | EOF)?
        ;

// SET 语句
set     : SET (SET_EXPRESSION)* (SET_SEMICOLON)? CRLF?;

// SSH 远程连接
ssh     :
           SSH
           (
            // 带 PORT 的形态放在前面：ANTLR 的备选按书写顺序决胜，而 "PASSWORD <值> PORT <n>"
            // 与 "PASSWORD <值>" 共享前缀，先写长的那个才能吃下 PORT 子句（见 §3.8）
            (SSH_CONNECT SSH_EXPRESSION SSH_WITH SSH_USER SSH_EXPRESSION
             SSH_PASSWORD SSH_EXPRESSION SSH_PORT SSH_EXPRESSION) |
            (SSH_CONNECT SSH_EXPRESSION SSH_WITH SSH_USER SSH_EXPRESSION
             SSH_KEYFILE SSH_EXPRESSION SSH_PORT SSH_EXPRESSION) |
            (SSH_CONNECT SSH_EXPRESSION SSH_WITH SSH_USER SSH_EXPRESSION
             (SSH_PASSWORD SSH_EXPRESSION)?) |
            (SSH_CONNECT SSH_EXPRESSION SSH_WITH SSH_USER SSH_EXPRESSION SSH_KEYFILE SSH_EXPRESSION) |
            (SSH_SET SSH_EXPRESSION SSH_EQUAL SSH_EXPRESSION) |
            (SSH_EXECUTE (SSH_EXPRESSION)+) |
            (SSH_DISCONNECT) |
            (SSH_SAVE SSH_EXPRESSION) |
            (SSH_RESTORE SSH_EXPRESSION) |
              (
              SFTP (
                     // 数值参数（chmod/mkdir 的权限位、chown 的 uid/gid、truncate 的大小）也写成
                     // SSH_EXPRESSION：词法上 SSH_EXPRESSION 排在 SSH_INT 之前，纯数字（"750"）就是
                     // 一个 SSH_EXPRESSION，写 INT 会让解析器走错误恢复（凭空补一个 INT 且**不挂进语法树**），
                     // 访问器再取 ctx.INT(0) 就会 NPE。是不是合法整数由访问器判定，非法值给可读错误。
                     (SFTP_CHMOD SSH_EXPRESSION SSH_EXPRESSION) |
                     (SFTP_GETCWD) |
                     (SFTP_CHDIR SSH_EXPRESSION) |
                     (SFTP_CHOWN SSH_EXPRESSION SSH_EXPRESSION SSH_EXPRESSION) |
                     (SFTP_MKDIR SSH_EXPRESSION SSH_EXPRESSION) |
                     (SFTP_GET SSH_EXPRESSION SSH_EXPRESSION) |
                     (SFTP_PUT SSH_EXPRESSION SSH_EXPRESSION) |
                     (SFTP_REMOVE SSH_EXPRESSION) |
                     (SFTP_RENAME SSH_EXPRESSION SSH_EXPRESSION) |
                     (SFTP_LISTDIR SSH_EXPRESSION) |
                     (SFTP_TRUNCATE SSH_EXPRESSION SSH_EXPRESSION)
                   )
              )
           )
           (SSH_SEMICOLON)? CRLF?;

// JOB 并发作业控制
job      :
           JOB
           (
             (JOB_MANGER (JOB_ON | JOB_OFF)) |
             (JOB_WAIT JOB_EXPRESSION (JOB_EXPRESSION JOB_EQUAL JOB_EXPRESSION)?) |
             (JOB_SHOW JOB_EXPRESSION) |
             (JOB_ABORT JOB_EXPRESSION) |
             (JOB_SHUTDOWN JOB_EXPRESSION) |
             (JOB_TIMER JOB_EXPRESSION) |
             (JOB_START JOB_EXPRESSION) |
             (JOB_DEREGISTER JOB_WORKER) |
             (JOB_REGISTER JOB_WORKER JOB_TO JOB_EXPRESSION) |
             (JOB_SET JOB_EXPRESSION (JOB_EXPRESSION JOB_EQUAL JOB_EXPRESSION)+) |
             (JOB_CREATE JOB_EXPRESSION (JOB_EXPRESSION JOB_EQUAL JOB_EXPRESSION)*)
           )
           (JOB_SEMICOLON)? CRLF?;

// 文本比对
compare   :
           COMPARE
           (
              (COMPARE_EXPRESSION COMPARE_EXPRESSION
                (COMPARE_MASK|COMPARE_NOMASK|COMPARE_CASE|COMPARE_NOCASE|COMPARE_IGBLANK|COMPARE_NOIGBLANK|COMPARE_TRIM|COMPARE_NOTRIM)*)
              | ((COMPARE_SKIPLINE|COMPARE_NOSKIPLINE) COMPARE_EXPRESSION)
              | (COMPARE_MASKLINE COMPARE_EXPRESSION COMPARE_EQUAL COMPARE_EXPRESSION)
              | (COMPARE_NOMASKLINE COMPARE_EXPRESSION)
              | COMPARE_RESET
              | (COMPARE_SET (COMPARE_MASK|COMPARE_NOMASK|COMPARE_CASE|COMPARE_NOCASE|COMPARE_IGBLANK|COMPARE_NOIGBLANK|COMPARE_TRIM|COMPARE_NOTRIM)*
                )
              | (COMPARE_SET COMPARE_OUTPUT (COMPARE_CONSOLE | COMPARE_DIFFFILE | COMPARE_HTMLFILE)+)
              | (COMPARE_SET COMPARE_ALGORITHM (COMPARE_LCS | COMPARE_MYERS | COMPARE_DIFFLIB | COMPARE_AUTO))
              | (COMPARE_SET (COMPARE_WORK|COMPARE_REFERENCE) COMPARE_ENCODING COMPARE_EXPRESSION)
           )
           (COMPARE_SEMICOLON)? CRLF?;

// 帮助信息
help       :
           HELP (HELP_COMMAND)? (HELP_SEMICOLON)? CRLF?;
