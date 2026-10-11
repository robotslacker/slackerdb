package org.slackerdb.dbserver.sql;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slackerdb.dbserver.server.DBInstance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SQLReplacer {
    public static final List<QueryReplacerItem> SQLReplaceItems = Collections.synchronizedList(new ArrayList<>());

    // SQL 改写结果缓存的最大条目数
    static final long REPLACED_SQL_CACHE_MAX_ENTRIES = 10_000;

    // 定义一个队列，对于相同的SQL不重复进行替换，来提高处理效率
    //
    // 这里必须用线程安全的实现：replaceSQL 会被多个 Netty worker 线程并发调用。
    // 改造前用的是 common 里的 LRUCache（未加同步、且 accessOrder=true 的 LinkedHashMap——
    // 每次 get 都会改写共享链表，"读"同时也是"写"），并发下会：
    //   1) 淘汰失效、突破容量上限：实测 8 线程下容量 1000 的缓存涨到 4768 条（无界增长）；
    //   2) 每次查表 36ns vs Caffeine 6ns（共享链表带来的 cache line 争用）。
    // 换成 Caffeine：线程安全、有界，且不会像 synchronizedMap 那样给每次命中加一把锁。
    private static final Cache<String, String> replacedSqlCache = Caffeine.newBuilder()
            .maximumSize(REPLACED_SQL_CACHE_MAX_ENTRIES)
            .build();

    // 预编译的正则Pattern缓存，避免在每次SQL替换时重复创建Pattern
    private static final ConcurrentHashMap<String, Pattern> compiledRegexPatternCache = new ConcurrentHashMap<>();

    // 预编译的字面量替换Pattern缓存，避免在每次SQL替换时重复创建Pattern
    private static final ConcurrentHashMap<String, Pattern> compiledSamplePatternCache = new ConcurrentHashMap<>();

    // 规则编译后的不可变快照。replaceSQL 只读它，因此迭代期间不会被 load() 修改。
    private static volatile List<ReplacerRule> compiledRules = List.of();

    // "set search_path = ..." 需要去掉中间的空格和双引号，DuckDB 不支持
    /**
     * {@code 'schema.table'::pg_catalog.regclass} → 真正的 oid 查询（B4）。
     *
     * <p>{@code postgres_fdw} 的 {@code ANALYZE} 会发（见 {@code deparse.c} 的
     * {@code deparseAnalyzeSizeSql} / {@code deparseAnalyzeInfoSql}）：</p>
     *
     * [source,sql]
     * ----
     * SELECT pg_catalog.pg_relation_size('main.t'::pg_catalog.regclass) / 8192
     * SELECT reltuples, relkind FROM pg_catalog.pg_class WHERE oid = 'main.t'::pg_catalog.regclass
     * ----
     *
     * <p>DuckDB 没有 {@code regclass} 类型（旧行为直接报 {@code Type with name regclass does not exist}）。
     * 这里把它翻译成**真正的 oid 查询**而不是删掉转换留下裸名字：后面的 {@code pg_relation_size} 与
     * {@code pg_class} 都是按 oid 取值的，翻译后整套现有机制直接可用。</p>
     *
     * <p>之所以不走 {@code SQLReplaceItems}：规则表里的 {@code REGEX} 规则要求<b>整条语句</b>匹配
     * （见 {@code ReplacerRule}），而这里需要的是"语句片段 + 捕获组"的替换。</p>
     */
    private static final Pattern REGCLASS_CAST_PATTERN = Pattern.compile(
            "'([^']*)'\\s*::\\s*pg_catalog\\s*\\.\\s*regclass", Pattern.CASE_INSENSITIVE);

    private static final String REGCLASS_CAST_REPLACEMENT =
            "(select coalesce("
                    + "(select table_oid from duckdb_tables "
                    + "where database_name = getvariable('current_database') "
                    + "and (schema_name || '.' || table_name = '$1' or table_name = '$1')), "
                    + "(select view_oid from duckdb_views "
                    + "where database_name = getvariable('current_database') "
                    + "and (schema_name || '.' || view_name = '$1' or view_name = '$1'))))";

    /** 把语句里出现的 {@code 'x'::pg_catalog.regclass} 片段替换成 oid 子查询（没有则原样返回）。 */
    private static String rewriteRegclassCast(String sql) {
        Matcher matcher = REGCLASS_CAST_PATTERN.matcher(sql);
        if (!matcher.find()) {
            return sql;
        }
        return matcher.replaceAll(REGCLASS_CAST_REPLACEMENT);
    }

    private static final Pattern SEARCH_PATH_STRIP_PATTERN = Pattern.compile("[ \"']");

    // 获取预编译的正则Pattern，相同规则只编译一次
    static Pattern compileRegexPattern(String find) {
        return compiledRegexPatternCache.computeIfAbsent(find,
                k -> Pattern.compile(k, Pattern.DOTALL | Pattern.CASE_INSENSITIVE));
    }

    // 获取预编译的字面量替换Pattern，相同规则只编译一次
    static Pattern compileSamplePattern(String find) {
        return compiledSamplePatternCache.computeIfAbsent(find,
                k -> Pattern.compile("(?i)" + Pattern.quote(k)));
    }

    // 加载替换规则，部分SQL在PG的通讯协议下需要进行替换，以保证PG协议的正常
    // 注意：本方法必须幂等——重复调用不得让规则表翻倍（原实现只 add、从不 clear）。
    //       synchronized 保护 SQLReplaceItems 的 clear+重建，以及 compiledRules 快照的发布。
    public static synchronized void load(DBInstance dbInstance)
    {
        SQLReplaceItems.clear();

        // fake catalog（duck_catalog）所在的 catalog 名。
        //
        // 唯一来源是 DBInstance.catalogName（见其字段说明）。历史上这里自己按
        // data_dir / data 推导，而 StartupRequest 那边写死 "memory"，两者会在 data 为空时
        // 分叉：这里得到空串，于是 pg_catalog.pg_type 被改写成非法的 ".duck_catalog.pg_type"，
        // 任何触发 INTERVAL/类型元数据查询的客户端都直接报
        // "Parser Error: syntax error at or near \".\""。
        String   catalogName = dbInstance.catalogName;
        if (catalogName == null || catalogName.isBlank()) {
            // 兜底：后端连接串固定是 jdbc:duckdb:memory:db<UUID>，DuckDB 的默认 catalog 就叫 memory
            catalogName = "memory";
        }
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "ESCAPE '\\\\'","ESCAPE '\\'",
                        false, true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "format_type(nullif(t.typbasetype, 0), t.typtypmod)","t.typname",
                        false, true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_roles",catalogName + ".duck_catalog.pg_roles",
                        true, true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_shdescription", catalogName + ".duck_catalog.pg_shdescription",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_namespace", catalogName + ".duck_catalog.pg_namespace",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_proc", catalogName + ".duck_catalog.pg_proc",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_type", catalogName + ".duck_catalog.pg_type",
                        false, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "array_upper", "array_length",
                        false, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "typinput='pg_catalog.array_in'", "false",
                        false, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_database", catalogName + ".duck_catalog.pg_database",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_extension", catalogName + ".duck_catalog.pg_extension",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_total_relation_size", catalogName + ".duck_catalog.pg_total_relation_size",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_relation_size", catalogName + ".duck_catalog.pg_relation_size",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_extension", catalogName + ".duck_catalog.pg_extension",
                        true, true)
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.pg_inherits", catalogName + ".duck_catalog.pg_inherits",
                        true, true)
        );

        // 以下的这几个set， Duck都不支持，但是第三方IDE工具总是查询，所以指向空语句
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+application_name.*",
                        "",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+session\\s+character.*",
                        "",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+extra_float_digits.*",
                        "",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+DateStyle.*",
                        "",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+IntervalStyle.*",
                        "",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+client_min_messages.*",
                        "",true,false
                )
        );
        // duckdb不支持事务级别
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "START\\s+TRANSACTION.*",
                        "",true,false
                )
        );
        // duckdb的客户端字符集无法设置
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+client_encoding.*",
                        "",true,false
                )
        );
        // PG的search_path需要特殊处理
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "set\\s+search_path\\s*=\\s*(.*)",
                        "set search_path = $1",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "::regclass", "", false,true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "::regproc", "", false,true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "SHOW search_path",
                        "SELECT current_setting('search_path') as search_path", false,
                        true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "show transaction isolation level",
                        "select 'read committed' as transaction_isolation",
                        false,true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "show transaction_isolation",
                        "select 'read committed' as transaction_isolation",
                        false,true
                )
        );

        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "SHOW datestyle", "SELECT 'ISO, MDY' as DateStyle",
                        false,true
                )
        );
        // SHOW timezone：DuckDB 里 TimeZone 是真实参数（`SET timezone` 会透传给 DuckDB），
        // 但 `SHOW timezone` 这种写法 DuckDB 不认（当表名 → 42P01）。
        // 改写成读真实参数，保证与 SET 的结果一致 —— 这里**不能**用固定答案，否则就是撒谎。
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "SHOW timezone", "SELECT current_setting('TimeZone') as \"TimeZone\"",
                        false,true
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        ".*pg_catalog.pg_get_keywords.*", "",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "(.*)pg_catalog.pg_get_partkeydef\\(c\\.oid\\)(.*)", "$1null$2",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "(.*)pg_catalog.pg_get_expr\\(.*?\\)(.*)","$1null$2",true,false
                )
        );
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        ".*pg_catalog.pg_event_trigger.*", "",true,false
                )
        );

        // SQLAlchemy（psycopg2 / psycopg / asyncpg 任一驱动）在建立连接的第一条语句就会执行
        // "select pg_catalog.version()"，并用 ^(?:PostgreSQL|EnterpriseDB) (\d+)\.?(\d+)? 解析结果；
        // 解析不出来直接抛 AssertionError("Could not determine version from string")。
        // DuckDB 没有 pg_catalog.version()，原样发过去是 "Referenced column pg_catalog was not found"，
        // 结果是 SQLAlchemy 根本连不上（engine.connect() 就失败）。
        //
        // 只改写带 pg_catalog. 前缀的写法：裸 version() 仍返回 DuckDB 自己的版本串，
        // 免得改变 pgjdbc / DBeaver 依据 getDatabaseProductVersion() 做的 haveMinimumServerVersion() 判定。
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "pg_catalog.version()",
                        "'PostgreSQL " + DBInstance.PG_COMPAT_VERSION + " (SlackerDB)'",
                        false, true
                )
        );

        // 同一个连接阶段还会执行 "show standard_conforming_strings"（SQLAlchemy 用它决定
        // 反斜杠转义策略），DuckDB 没有这个配置项，会报 "Table with name
        // standard_conforming_strings does not exist"。
        // 取值必须与 StartupRequest 下发的 ParameterStatus 一致（都是 on）。
        SQLReplaceItems.add(
                new QueryReplacerItem(
                        "show standard_conforming_strings",
                        "select 'on' as standard_conforming_strings",
                        false, true
                )
        );

        // 编译成不可变快照：规则级的常量工作只在这里做一次
        List<ReplacerRule> compiled = new ArrayList<>(SQLReplaceItems.size());
        for (QueryReplacerItem item : SQLReplaceItems) {
            compiled.add(ReplacerRule.compile(item));
        }
        compiledRules = List.copyOf(compiled);

        // 规则变了，之前缓存的改写结果可能已经失效（例如 catalogName 变化）。
        // 放在快照发布之后：极小的窗口内可能丢掉一个新写入的缓存项，但绝不会留下旧规则的结果。
        replacedSqlCache.invalidateAll();
    }

    // ---- 以下两个方法仅供同包测试使用，用于验证缓存容量约束 ----

    static long replacedSqlCacheEstimatedSize() {
        replacedSqlCache.cleanUp();
        return replacedSqlCache.estimatedSize();
    }

    static void replacedSqlCacheInvalidateAll() {
        replacedSqlCache.invalidateAll();
        replacedSqlCache.cleanUp();
    }

    // 按照分号分割SQL，并依次执行
    public static List<String> splitSQLWithSemicolon(String sql) {
        List<String> result = new ArrayList<>();
        StringBuilder currentSegment = new StringBuilder();
        boolean inSingleQuote = false;

        // 移除SQL中的注释
        sql = SqlCommentStripper.stripComments(sql);

        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);

            // 处理单引号字符串
            if (c == '\'' && (i == 0 || sql.charAt(i - 1) != '\\')) {
                inSingleQuote = !inSingleQuote;
            }

            // 只有在 **不在引号内部** 时，才把 `;` 作为分隔符
            if (c == ';' && !inSingleQuote) {
                result.add(currentSegment.toString().trim());
                currentSegment.setLength(0); // 清空当前片段
            } else {
                currentSegment.append(c);
            }
        }

        // 添加最后一个 SQL 片段
        if (!currentSegment.isEmpty()) {
            result.add(currentSegment.toString().trim());
        }
        return result;
    }

    // 对SQL进行替换，有些SQL无法通过PG的协议，所以需要进行特殊处理
    public static String replaceSQL(DBInstance pDbInstance, String sql) {
        // 如果有缓存的SQL记录，则直接读取缓存的内容
        String replacedSQL = replacedSqlCache.getIfPresent(sql);
        if (replacedSQL != null)
        {
            if (!sql.equals(replacedSQL))
            {
                pDbInstance.logger.trace("[SERVER][SQL Rewrote]: [{}] -> [{}]", sql, replacedSQL);
            }
            return replacedSQL;
        }

        // 读取一次不可变快照：迭代期间即使发生 load() 也不会被修改
        List<ReplacerRule> rules = compiledRules;

        // 按照分号分割，但不要处理带有转义字符的内容
        // 注意：splitSQLWithSemicolon 内部已经剥离过注释，这里不再逐条重复剥离
        List<String> sqlItems = splitSQLWithSemicolon(sql.trim());
        for (int i=0; i<sqlItems.size(); i++) {
            String oldSql = sqlItems.get(i);
            if (oldSql.isEmpty())
            {
                // 空语句，不再执行
                continue;
            }
            String newSql = applyRules(rules, rewriteRegclassCast(oldSql));
            // PG的查询路径需要特殊处理，以去掉中间的空格和双引号。DUCK不支持空格和双引号
            if (newSql.startsWith("set search_path ="))
            {
                newSql = "set search_path = '" +
                        newSql.replace("set search_path =", "")
                        .replaceAll(SEARCH_PATH_STRIP_PATTERN.pattern(), "") + "'";
            }
            if (!oldSql.equals(newSql))
            {
                // SQL已经发生了变化
                sqlItems.set(i, newSql);
            }
        }

        // 过滤以 -- 开头的字符串
        replacedSQL = String.join("\n", sqlItems);
        replacedSqlCache.put(sql, replacedSQL);
        if (!sql.equals(replacedSQL))
        {
            pDbInstance.logger.trace("[SERVER][SQL Rewrote]: [{}] -> [{}]", sql, replacedSQL);
        }
        return replacedSQL;
    }

    /**
     * 依次应用全部改写规则。
     *
     * <p>与改造前相比只做了一件事：<b>不改变任何规则语义</b>，只是把"必然不可能命中"的规则跳过。
     * 规则按顺序作用于同一份字符串（前一条规则的输出是后一条规则的输入），这一点没有变；
     * 用于预筛的小写副本在字符串被改写后会失效重建，因此顺序语义仍然精确保持。</p>
     */
    private static String applyRules(List<ReplacerRule> rules, String input) {
        String current = input;
        // 惰性生成的小写副本；current 被改写后置空以便重建
        String lowered = null;
        for (ReplacerRule rule : rules) {
            switch (rule.kind()) {
                case SAMPLE -> {
                    if (lowered == null) {
                        lowered = current.toLowerCase(Locale.ROOT);
                    }
                    // 廉价预筛：字面量没出现就直接跳过，省掉一次全串大小写不敏感正则扫描。
                    // 实测 21 条此类规则里平均只有 1 条真正命中。
                    if (!lowered.contains(rule.lowerFind())) {
                        continue;
                    }
                    current = rule.pattern().matcher(current).replaceAll(rule.replace());
                    lowered = null;
                }
                case REGEX -> {
                    Matcher matcher = rule.pattern().matcher(current);
                    if (matcher.matches()) {
                        current = matcher.replaceAll(rule.replace());
                        lowered = null;
                    }
                }
                case LITERAL -> {
                    if (rule.find().equalsIgnoreCase(current)) {
                        current = rule.replace();
                        lowered = null;
                    }
                }
            }
        }
        return current;
    }
}