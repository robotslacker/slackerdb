parser grammar PlSqlBlockParser;

options { tokenVocab = PlSqlBlockLexer; }

// ============================================================================
// PL/SQL 结构文法（IF/WHILE/LOOP/FOR/游标/异常等结构，SQL 部分已被遮罩）。
//
// 表达式在 P4 只做**结构识别**（AST 里保留原文 + 位置），真正的类型/运算语义
// 由 P5 的表达式编译器负责；因此这里的表达式规则是完整的分层文法，
// 但 AstBuilder 只记录 expr 的文本区间。
// ============================================================================

// ---------- 块结构 ----------
script           : block EOF ;
block            : declare_section? body ;
nested_block     : declare_section? body ;

declare_section  : DECLARE item* ;
item             : cursor_decl | variable_decl ;

variable_decl    : name_ref type_ref (NOT NULL)? ((ASSIGN | DEFAULT) expr)? SEMICOLON ;
type_ref         : IDENTIFIER+ (LPAREN NUMBER (COMMA NUMBER)? RPAREN)? ;
cursor_decl      : CURSOR IDENTIFIER (LPAREN parameter_list? RPAREN)? IS SQL_SEGMENT+ SEMICOLON ;
parameter_list   : parameter (COMMA parameter)* ;
parameter        : name_ref type_ref ;

body             : BEGIN statement* exception_section? END SEMICOLON? ;
// 标准写法是 EXCEPTION + WHEN 处理块；历史写法是 `EXCEPTION:` 后直接跟语句（等价于 WHEN OTHERS）
exception_section: EXCEPTION COLON? (handler+ | statement*) ;
handler          : WHEN exception_name (OR exception_name)* THEN statement* ;
exception_name   : OTHERS | IDENTIFIER ;

// ---------- 语句 ----------
statement
    : sql_stmt
    | select_into_stmt
    | assignment
    | if_stmt
    | loop_stmt
    | while_stmt
    | for_stmt
    | exit_stmt
    | continue_stmt
    | fetch_stmt
    | open_stmt
    | close_stmt
    | raise_stmt
    | return_stmt
    | commit_stmt
    | rollback_stmt
    | null_stmt
    | nested_block
    ;

sql_stmt         : SQL_SEGMENT+ SEMICOLON ;
select_into_stmt : SQL_SEGMENT+ INTO target_list SQL_SEGMENT* SEMICOLON ;
assignment       : name_ref ASSIGN expr SEMICOLON
                 | LET name_ref EQ expr SEMICOLON ;
if_stmt          : IF expr THEN statement* elsif_branch* else_branch? (END IF | ENDIF) SEMICOLON ;
elsif_branch     : (ELSIF | ELSEIF) expr THEN statement* ;
else_branch      : ELSE statement* ;
loop_stmt        : label_decl? LOOP statement* END LOOP IDENTIFIER? SEMICOLON ;
while_stmt       : label_decl? WHILE expr LOOP statement* END LOOP IDENTIFIER? SEMICOLON ;
for_stmt         : label_decl? FOR name_ref IN REVERSE? (expr (RANGE | TO) expr | list) LOOP statement* END LOOP IDENTIFIER? SEMICOLON ;
list             : LBRACKET expr_list? RBRACKET ;
label_decl       : LT LT IDENTIFIER GT GT ;
exit_stmt        : (EXIT | BREAK) IDENTIFIER? (WHEN expr)? SEMICOLON ;
continue_stmt    : CONTINUE IDENTIFIER? (WHEN expr)? SEMICOLON ;
fetch_stmt       : FETCH IDENTIFIER INTO target_list SEMICOLON ;
open_stmt        : OPEN IDENTIFIER (LPAREN expr_list? RPAREN)? SEMICOLON ;
close_stmt       : CLOSE IDENTIFIER SEMICOLON ;
raise_stmt       : RAISE IDENTIFIER? SEMICOLON ;
return_stmt      : RETURN SEMICOLON ;
commit_stmt      : COMMIT SEMICOLON ;
rollback_stmt    : ROLLBACK SEMICOLON ;
null_stmt        : (NULL | PASS) SEMICOLON ;

target_list      : name_ref (COMMA name_ref)* ;
name_ref         : IDENTIFIER | COLON_IDENTIFIER | QUOTED_IDENTIFIER ;

// ---------- 表达式（分层，无歧义） ----------
expr_list : expr (COMMA expr)* ;

expr      : or_expr ;

or_expr   : and_expr (OR and_expr)* ;
and_expr  : not_expr (op+=(AND | AND2) not_expr)* ;
not_expr  : NOT not_expr
          | comparison
          ;
comparison
          : additive comparison_tail? ;
comparison_tail
          : (EQ | EQ2 | NEQ | NEQ2 | LT | LTE | GT | GTE) additive
          | IS NOT? NULL
          | NOT? LIKE additive
          | NOT? IN LPAREN expr_list RPAREN
          | NOT? BETWEEN additive AND additive
          ;
additive  : multiplicative (op+=(PLUS | MINUS | CONCAT) multiplicative)* ;
multiplicative
          : unary (op+=(STAR | SLASH | PERCENT) unary)* ;
unary     : (PLUS | MINUS | NOT | EXCL) unary
          | power ;
power     : primary (POWER unary)? ;
primary   : LPAREN expr RPAREN
          | name_ref PERCENT (FOUND | NOTFOUND | ROWCOUNT | ISOPEN)
          | function_name LPAREN expr_list? RPAREN
          | CASE (WHEN expr THEN expr)+ (ELSE expr)? END
          | NUMBER
          | STRING
          | TRUE
          | FALSE
          | NULL
          | name_ref
          ;

/** 函数名可以是限定名（schema.func / catalog.schema.func）。 */
function_name : IDENTIFIER (DOT IDENTIFIER)* ;
