lexer grammar PlSqlBlockLexer;

options { caseInsensitive = true; }

// ============================================================================
// PL/SQL 结构词法器（只识别结构关键字与占位符）。
//
// 设计要点：**只描述结构**。内嵌 SQL 由 PlSqlSourcePreparer 遮罩成
// SQL_SEGMENT 占位符后再喂给本词法器，因此这里永远不需要理解 SQL 语法
// （CASE..END、$$、字符串里的分号、任意 SQL 关键字都不会干扰结构解析）。
// ============================================================================

// 遮罩占位符：`_SQL_<id>` 后跟任意个下划线（用于把占位符补齐到原文本长度，
// 从而让行号/列号与原文保持一致）。必须放在 IDENTIFIER 之前。
SQL_SEGMENT : '_SQL_' [0-9]+ '_'* ;

// ---------- 结构关键字 ----------
DECLARE   : 'DECLARE' ;
BEGIN     : 'BEGIN' ;
END       : 'END' ;
IF        : 'IF' ;
THEN      : 'THEN' ;
ELSIF     : 'ELSIF' ;
ELSEIF    : 'ELSEIF' ;
ENDIF     : 'ENDIF' ;
ELSE      : 'ELSE' ;
LOOP      : 'LOOP' ;
WHILE     : 'WHILE' ;
FOR       : 'FOR' ;
IN        : 'IN' ;
REVERSE   : 'REVERSE' ;
TO        : 'TO' ;
EXIT      : 'EXIT' ;
BREAK     : 'BREAK' ;
CONTINUE  : 'CONTINUE' ;
WHEN      : 'WHEN' ;
FETCH     : 'FETCH' ;
INTO      : 'INTO' ;
OPEN      : 'OPEN' ;
CLOSE     : 'CLOSE' ;
CURSOR    : 'CURSOR' ;
IS        : 'IS' ;
RAISE     : 'RAISE' ;
RETURN    : 'RETURN' ;
COMMIT    : 'COMMIT' ;
ROLLBACK  : 'ROLLBACK' ;
EXCEPTION : 'EXCEPTION' ;
OTHERS    : 'OTHERS' ;
NULL      : 'NULL' ;
PASS      : 'PASS' ;
LET       : 'LET' ;
CONSTANT  : 'CONSTANT' ;
DEFAULT   : 'DEFAULT' ;
NOT       : 'NOT' ;
AND       : 'AND' ;
AND2      : '&&' ;
OR        : 'OR' ;
LIKE      : 'LIKE' ;
BETWEEN   : 'BETWEEN' ;
CASE      : 'CASE' ;
FOUND     : 'FOUND' ;
NOTFOUND  : 'NOTFOUND' ;
ROWCOUNT  : 'ROWCOUNT' ;
ISOPEN    : 'ISOPEN' ;
TRUE      : 'TRUE' ;
FALSE     : 'FALSE' ;

// ---------- 运算符与标点 ----------
ASSIGN    : ':=' ;
RANGE     : '..' ;
CONCAT    : '||' ;
POWER     : '**' ;
EQ        : '=' ;
EQ2       : '==' ;
NEQ       : '!=' ;
NEQ2      : '<>' ;
LTE       : '<=' ;
GTE       : '>=' ;
LT        : '<' ;
GT        : '>' ;
PLUS      : '+' ;
MINUS     : '-' ;
STAR      : '*' ;
SLASH     : '/' ;
PERCENT   : '%' ;
EXCL      : '!' ;
LPAREN    : '(' ;
RPAREN    : ')' ;
LBRACKET  : '[' ;
RBRACKET  : ']' ;
COMMA     : ',' ;
SEMICOLON : ';' ;
DOT       : '.' ;
COLON     : ':' ;

// ---------- 字面量与标识符 ----------
// 小数点后必须跟数字：否则 `1..5` 会被贪婪匹配成 NUMBER("1.") + DOT，RANGE 永远匹配不上
NUMBER            : [0-9]+ ('.' [0-9]+)? ;
QUOTED_IDENTIFIER : '"' ('""' | ~["])* '"' ;
STRING            : '\'' ('\'\'' | ~['])* '\'' ;
COLON_IDENTIFIER  : ':' [A-Z_] [A-Z_0-9]* ;
IDENTIFIER        : [A-Z_] [A-Z_0-9$]* ;

WS      : [ \t\r\n\u000C]+ -> channel(HIDDEN) ;
COMMENT : ('--' ~[\r\n]* | '/*' .*? '*/') -> channel(HIDDEN) ;
