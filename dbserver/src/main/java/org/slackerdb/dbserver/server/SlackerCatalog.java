package org.slackerdb.dbserver.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 伪造一份"够第三方客户端用"的 PostgreSQL 系统目录（{@code duck_catalog} schema）。
 *
 * <p><b>为什么需要</b>：DBeaver / pgjdbc / psql 这类客户端会直接查 PG 的系统目录
 * （{@code pg_type}、{@code pg_namespace}、{@code pg_roles}…）。DuckDB 自带的
 * {@code pg_catalog} 覆盖不全、形状也与 PG 不一致，客户端会报错或显示异常。
 * 于是启动时建一个 {@code duck_catalog} schema 放这些"补丁关系"，
 * 再由 {@code SQLReplacer} 把客户端 SQL 里的 {@code pg_catalog.X} 改写成
 * {@code <catalog>.duck_catalog.X}（替换表见 SQLReplacer）。</p>
 *
 * <p><b>两条硬规则</b>（改这个文件最容易踩的两件事）：</p>
 * <ol>
 *   <li>整套对象都要建在 {@code use memory} 之下 —— 它们属于 memory 这个 catalog，
 *       客户端连到别的库时靠 SQLReplacer 的改写指过来。</li>
 *   <li>{@code oid} 必须自洽：客户端用
 *       {@code pg_type JOIN pg_namespace ON typnamespace = n.oid} 反查类型名，
 *       拿不到名字就在 {@code PgResultSet.initSqlType()} 的 {@code castNonNull} 上直接抛异常
 *       （整列连 {@code getColumnTypeName()} 都不可用）。所以 {@code pg_namespace} 的 oid
 *       取自 {@code pg_type.typnamespace}，且必须等 {@code pg_type} 建好之后再建
 *       —— 这就是下面把 DDL 分成 base / type 两批的原因，不要合并回一个列表。</li>
 * </ol>
 *
 * <p><b>这里的关系是"够用"的近似，不追求与 PG 全等</b>：{@code pg_proc} 只含用户宏、
 * {@code pg_database} 的 collate/encoding 是常量。每个对象上面都注明了它补的是哪个缺口。</p>
 */
public final class SlackerCatalog {

    /**
     * 返回 {@code bigint} 的 PG 统计函数（名字里的 {@code pg_stat_get_} 之后那一段）。
     *
     * <p>DuckDB 没有任何运行期统计，但客户端展示"扫描次数 / 增删改行数 / 元组数 / 读写块数 /
     * VACUUM、ANALYZE 次数"时会直接调这些函数。名字取自 PG 的 {@code pg_stat_all_tables}、
     * {@code pg_stat_all_indexes}、{@code pg_statio_all_tables} 三张视图所用到的函数，
     * 覆盖客户端统计面板的实际取数面。</p>
     */
    public static final List<String> PG_STAT_COUNTER_FUNCTIONS = List.of(
            "numscans",            // seq_scan / idx_scan
            "tuples_returned",     // seq_tup_read / idx_tup_read
            "tuples_fetched",      // idx_tup_fetch
            "tuples_inserted",     // n_tup_ins
            "tuples_updated",      // n_tup_upd
            "tuples_deleted",      // n_tup_del
            "tuples_hot_updated",  // n_tup_hot_upd
            "live_tuples",         // n_live_tup
            "dead_tuples",         // n_dead_tup
            "mod_since_analyze",   // n_mod_since_analyze
            "ins_since_vacuum",    // n_ins_since_vacuum
            "blocks_fetched",      // heap_blks_read / idx_blks_read
            "blocks_hit",          // heap_blks_hit / idx_blks_hit
            "vacuum_count",
            "autovacuum_count",
            "analyze_count",
            "autoanalyze_count");

    /** 返回 {@code timestamptz} 的 PG 统计函数（"最后一次 VACUUM / ANALYZE 是什么时候"）。 */
    public static final List<String> PG_STAT_TIME_FUNCTIONS = List.of(
            "last_vacuum_time",
            "last_autovacuum_time",
            "last_analyze_time",
            "last_autoanalyze_time");

    private SlackerCatalog() {
    }

    /**
     * 建好整套 fake catalog。任何一条 DDL 失败都会带上出错的语句抛出
     * （否则上层只会看到 "Attach failed" 这种无从下手的报错）。
     */
    public static void createFakeCatalog(DBInstance dbInstance, Connection conn) throws SQLException {
        // 不依赖 pg_type 的部分
        List<String> baseDdl = new ArrayList<>();
        // 依赖 pg_type 的部分：顺序敏感，必须在 pg_type 建好之后执行
        List<String> typeDdl = new ArrayList<>();

        // ------------------------------------------------------------------
        // 0. 环境
        // ------------------------------------------------------------------
        baseDdl.add("use memory");
        baseDdl.add("create schema if not exists duck_catalog");

        // ------------------------------------------------------------------
        // 1. 角色 / 库 / 描述
        // ------------------------------------------------------------------

        // DuckDB 没有 pg_roles（实测 pg_catalog.pg_roles 不存在），而 DBeaver 启动就会查它。
        // 只有一行，与 pg_get_userbyid 的返回值一致，oid 对应 pg_class.relowner 恒为 0：
        // 客户端按 relowner JOIN 角色取表权限，没有这一行就永远是空结果。
        baseDdl.add("""
                create or replace table duck_catalog.pg_roles
                (
                    rolname        varchar,
                    rolsuper       bool,
                    rolinherit     bool,
                    rolcreaterole  bool,
                    rolcreatedb    bool,
                    rolcanlogin    bool,
                    rolreplication bool,
                    rolconnlimit   int4,
                    rolpassword    text,
                    rolvaliduntil  timestamptz,
                    rolbypassrls   bool,
                    rolconfig      varchar,
                    "oid"          oid
                )
                """);
        baseDdl.add("insert into duck_catalog.pg_roles by name select 'system' as rolname, true as rolsuper,"
                + " true as rolinherit, true as rolcreaterole, true as rolcreatedb, true as rolcanlogin,"
                + " false as rolreplication, -1 as rolconnlimit, false as rolbypassrls, 0 as oid");

        // 客户端的"共享描述"查询会碰这张表，DuckDB 没有对应关系：建空结构即可。
        baseDdl.add("""
                create or replace table duck_catalog.pg_shdescription
                (
                    objoid      oid,
                    classoid    oid,
                    description text
                )
                """);

        // pg_database 的真实目录 DuckDB 有，但它暴露的库名是内部的 'memory'，
        // 这里换成配置里的 data 名，让客户端显示的库名与连接串一致。
        // 实例库已挂载时它自己就在列表里，再列出 memory 会让同名库出现两次；
        // 只有实例库还没挂载（加密库等密钥）时才用 memory 顶替。内部的系统库不对外列出。
        // 其余列（collate/encoding/connlimit…）是给客户端看的常量。
        baseDdl.add("""
                create or replace view duck_catalog.pg_database
                as
                select oid,
                       oid as datlastsysoid,
                       case when datname = 'memory' then '%1$s' else datname end as datname,
                       0 as dattablespace,
                       null as datacl,
                       false as datistemplate,
                       true as datallowconn,
                       'en_US.utf8' as datcollate,
                       'en_US.utf8' as datctype,
                       -1 as datconnlimit,
                       6 as encoding
                from   pg_catalog.pg_database
                where  datname not in ('system', 'temp', '%2$s')
                and    (datname <> 'memory' or not exists (
                            select 1 from duckdb_databases()
                            where lower(database_name) = '%1$s' and database_name <> 'memory'))
                """.formatted(dbInstance.instanceName.toLowerCase(), DBInstance.SYSTEM_CATALOG));

        // ------------------------------------------------------------------
        // 2. 函数 / 扩展 / 继承
        // ------------------------------------------------------------------

        baseDdl.add("""
                create or replace table duck_catalog.pg_extension
                (
                 oid               int,
                 extname           text,
                 extowner          int,
                 extnamespace      int,
                 extrelocatable    bool,
                 extversion        text,
                 extconfig         oid[],
                 extcondition      text[]
                )
                """);

        baseDdl.add("""
                create or replace table duck_catalog.pg_inherits
                (
                 inhrelid   int,
                 inhparent  int,
                 inhseqno   int
                )
                """);

        // pg_aggregate：客户端枚举聚合函数时按 PG 的写法
        //   pg_proc p JOIN pg_aggregate a ON a.aggfnoid = p.oid
        // 取聚合标记；DuckDB 没有这张关系，整条查询直接报
        //   Catalog Error: Table with name pg_aggregate does not exist
        // 本地 pg_proc 只有用户建的宏（见 PgCatalogViews），没有聚合函数，所以这里只建**空表**：
        // 客户端会得到"没有聚合函数"的空结果，而不是一条报错。
        baseDdl.add("""
                create or replace table duck_catalog.pg_aggregate
                (
                 aggfnoid        oid,
                 aggkind         char,
                 aggnumdirectargs smallint,
                 aggtransfn      text,
                 aggfinalfn      text,
                 aggcombinefn    text,
                 aggserialfn     text,
                 aggdeserialfn   text,
                 aggmtransfn     text,
                 aggminvtransfn  text,
                 aggmfinalfn     text,
                 aggfinalextra   bool,
                 aggmfinalextra  bool,
                 aggfinalmodify  char,
                 aggmfinalmodify char,
                 aggsortop       oid,
                 aggtranstype    oid,
                 aggtransspace   integer,
                 aggmtranstype   oid,
                 aggmtransspace  integer,
                 agginitval      text,
                 aggminitval     text
                )
                """);

        // pg_stat_activity：同样只建**空表**（列与 PG 16 对齐）。
        //
        // 为什么不做成实时的：DuckDB 的后端连接看不到 Java 侧的 PG 会话表，要做实时只能
        // 在每条查询的改写阶段现造 SQL，或者维护一张随登录/退出增删的表 —— 前者把改写器
        // 变成兼容性运行时，后者要在连接生命周期里做写事务（失败模式、并发、事务归属都很难
        // 交代）。这两样都不划算：会话的观测与终止已经有明确的权威入口 ——
        //   * GET  /status                  （sessions 列表：pid/库/用户/应用名/正在执行的 SQL）
        //   * POST /sessions/{sessionId}/kill
        //   * SQL  KILL <sessionId>
        // 所以 PG 侧的这张关系保持零行：客户端面板显示"没有会话"，而不是整条查询失败。
        baseDdl.add("""
                create or replace table duck_catalog.pg_stat_activity
                (
                 datid            oid,
                 datname          text,
                 pid              integer,
                 leader_pid       integer,
                 usesysid         oid,
                 usename          text,
                 application_name text,
                 client_addr      text,
                 client_hostname  text,
                 client_port      integer,
                 backend_start    timestamptz,
                 xact_start       timestamptz,
                 query_start      timestamptz,
                 state_change     timestamptz,
                 wait_event_type  text,
                 wait_event       text,
                 state            text,
                 backend_xid      bigint,
                 backend_xmin     bigint,
                 query_id         bigint,
                 query            text,
                 backend_type     text
                )
                """);

        baseDdl.addAll(PgEmptyRelations.ddl());

        // pg_proc.prolang 恒为 14（PG 里 sql 语言的固定 oid），客户端会按它反查语言。
        baseDdl.add("""
                create or replace table duck_catalog.pg_language as
                select 14::oid as oid, 'sql' as lanname, 0::oid as lanowner, false as lanispl,
                       true as lanpltrusted, 0::oid as lanplcallfoid, 0::oid as laninline,
                       0::oid as lanvalidator, null::text[] as lanacl
                """);
        baseDdl.add("create or replace view duck_catalog.pg_authid as select * from memory.duck_catalog.pg_roles");

        // ------------------------------------------------------------------
        // 3. 客户端会调、DuckDB 没有的函数
        // ------------------------------------------------------------------

        // 关系/表大小：DuckDB 没有 pg_relation_size，用 duckdb_tables 的估算值顶替。
        // 参数既可能是 OID（driver / postgres_fdw 翻译后的形式），也可能是**表名**
        // （客户端直接写 pg_relation_size('t')）：两种都支持，名字可以带 schema 前缀。
        baseDdl.add("""
                create or replace macro duck_catalog.pg_total_relation_size(a) as
                (
                    select estimated_size
                    from   duckdb_tables
                    where  database_name = getvariable('current_database')
                    and    (table_oid = try_cast(a as bigint)
                            or (schema_name || '.' || table_name) = try_cast(a as varchar)
                            or table_name = try_cast(a as varchar))
                )
                """);
        baseDdl.add("""
                create or replace macro duck_catalog.pg_relation_size(a) as
                (
                    select estimated_size
                    from   duckdb_tables
                    where  database_name = getvariable('current_database')
                    and    (table_oid = try_cast(a as bigint)
                            or (schema_name || '.' || table_name) = try_cast(a as varchar)
                            or table_name = try_cast(a as varchar))
                )
                """);
        baseDdl.add("create or replace macro duck_catalog.pg_get_userbyid(a) as (select 'system')");
        baseDdl.add("create or replace macro duck_catalog.pg_encoding_to_char(a) as (select 'UTF8')");
        baseDdl.add("create or replace macro duck_catalog.pg_tablespace_location(a) as (select '')");
        // 库大小：参数可以是 oid 或库名。未挂载成文件的库（内存库）为 0。
        baseDdl.add("""
                create or replace macro duck_catalog.pg_database_size(a) as
                (
                    select max(s.block_size * s.total_blocks)::bigint
                    from   pragma_database_size() s
                    join   duckdb_databases() d on d.database_name = s.database_name
                    where  d.database_oid = try_cast(a as bigint)
                    or     d.database_name = try_cast(a as varchar)
                )
                """);
        // 触发器和规则都不存在，但客户端的查询里写了这些函数，缺了会整条报错。
        baseDdl.add("create or replace macro duck_catalog.pg_get_triggerdef"
                + " (a) as cast(null as varchar), (a, pretty) as cast(null as varchar)");
        baseDdl.add("create or replace macro duck_catalog.pg_get_ruledef"
                + " (a) as cast(null as varchar), (a, pretty) as cast(null as varchar)");
        // 权限列（relacl/nspacl/proacl…）恒为 NULL，展开后没有行。
        // PG 里它既能写在 FROM 里，也能写在 SELECT 列表里取字段，两种各要一个宏。
        baseDdl.add("create or replace macro duck_catalog.acldefault(kind, owner) as cast(null as varchar[])");
        baseDdl.add("""
                create or replace macro duck_catalog.aclexplode(acl) as table
                    select 0::bigint as grantor, 0::bigint as grantee,
                           ''::varchar as privilege_type, false as is_grantable
                    where false
                """);
        baseDdl.add("""
                create or replace macro duck_catalog.aclexplode(acl) as
                    cast(null as struct(grantor bigint, grantee bigint, privilege_type varchar, is_grantable boolean))
                """);
        baseDdl.add("create or replace macro duck_catalog.nameconcatoid(name, id) as (name || '_' || id)");
        baseDdl.add("""
                create or replace macro duck_catalog.quote_ident(name) as (
                    case when regexp_full_match(name, '[a-z_][a-z0-9_$]*')
                              and name not in (select keyword_name from duckdb_keywords()
                                               where keyword_category <> 'unreserved')
                         then name
                         else '"' || replace(name, '"', '""') || '"' end)
                """);
        // pg_table_size：psql 的 `\dt+`/`\di+` 用它算 Size 列。
        // DuckDB 没有等价函数，复用 pg_relation_size 的估算语义即可（客户端只是显示大小）。
        baseDdl.add("""
                create or replace macro duck_catalog.pg_table_size(a) as
                (
                    select estimated_size
                    from   duckdb_tables
                    where  database_name = getvariable('current_database')
                    and    (table_oid = try_cast(a as bigint)
                            or (schema_name || '.' || table_name) = try_cast(a as varchar)
                            or table_name = try_cast(a as varchar))
                )
                """);

        // 运行期统计函数：DuckDB 既没有 pg_stat_* 视图，也没有 pg_stat_get_* 函数
        // （pg_catalog 下一个都没有）。客户端展示表/索引的统计面板时直接调
        //   pg_catalog.pg_stat_get_numscans(i.indexrelid)
        // 旧行为是整条元数据查询报
        //   Catalog Error: Scalar Function with name pg_stat_get_numscans does not exist
        // 面板直接空白 —— 缺的不是一列数据，而是整条查询。
        //
        // 这里为常用的一组建"空壳宏"，值一律为 NULL（= 未知）。**不要返回 0**：
        // 在 PG 里 0 表示"确实一次都没有发生过"，会被客户端和人读成"这个索引从未被使用"，
        // 据此删索引就是被编出来的数字误导了；NULL 才是"SlackerDB 没有这项统计"的诚实表示
        // （客户端要显示 0 可以自己 coalesce，那是它的选择）。
        //
        // 返回类型必须与 PG 一致（bigint / timestamptz），否则客户端按列类型解码会出错；
        // SQLReplacer 按命名空间前缀改写，所以以后补一个名字只需加进上面两个列表。
        for (String statistic : PG_STAT_COUNTER_FUNCTIONS) {
            baseDdl.add("create or replace macro duck_catalog.pg_stat_get_" + statistic
                    + "(a) as (select cast(null as bigint))");
        }
        for (String statistic : PG_STAT_TIME_FUNCTIONS) {
            baseDdl.add("create or replace macro duck_catalog.pg_stat_get_" + statistic
                    + "(a) as (select cast(null as timestamptz))");
        }

        // ------------------------------------------------------------------
        // 4. 类型目录（pg_type 是 view，底层是 pg_type_raw）
        // ------------------------------------------------------------------

        typeDdl.addAll(PgCatalogViews.typeRows());

        // pg_type 必须做成 view：原生 pg_type.typnamespace 指向内存库 main（实测 20736），
        // 而用户表在当前实例库的 main（实测 22996）。把 typnamespace 统一改到当前库 main，
        // 既让 DuckDB postgres 扩展的 catalog JOIN 成立，也让客户端
        // pg_type JOIN pg_namespace 的 qualified 查询成立，同时 pg_namespace 里不需要
        // 伪造 pg_catalog 行（DatabaseMetaData.getSchemas() 不会多出用户没建过的 schema）。
        typeDdl.add("""
                create or replace view duck_catalog.pg_type
                as
                select * replace (
                    (select oid from duckdb_schemas()
                     where database_name = current_database()
                     and   schema_name = 'main') as typnamespace
                )
                from duck_catalog.pg_type_raw
                """);

        // pg_namespace：当前实例库的真实 schema。
        // 必须用 duckdb_schemas() 表函数：不带括号的 duckdb_schemas 是绑定在 memory 上的
        // 视图，从实例库查询时看不到 sdb.main。
        typeDdl.add("""
                create or replace view duck_catalog.pg_namespace
                as
                select oid,
                       schema_name as nspname,
                       0 as nspowner,
                       null::varchar[] as nspacl
                from   duckdb_schemas()
                where  database_name = current_database()
                and    schema_name not in ('duck_catalog', 'SCHEMA_NAME_UPPER_FOR_EXT',
                                           'pg_catalog', 'information_schema')
                """);

        // ------------------------------------------------------------------
        // 5. 表/列/索引/约束/注释/函数：pgjdbc 的 DatabaseMetaData 依赖的关系
        // ------------------------------------------------------------------
        typeDdl.addAll(PgCatalogViews.relations());

        apply(conn, baseDdl);
        apply(conn, typeDdl);
        conn.commit();

        dbInstance.logger.debug("[SERVER][CATALOG    ] fake catalog ready: {} DDL statements",
                baseDdl.size() + typeDdl.size());
    }

    /** 顺序执行一批 DDL；失败时把出错的语句带进异常，便于定位（分两批调用以保证依赖顺序）。 */
    private static void apply(Connection conn, List<String> ddlList) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            for (String sql : ddlList) {
                try {
                    stmt.execute(sql);
                } catch (SQLException e) {
                    throw new SQLException("Fake catalog DDL failed: "
                            + sql.trim().replaceAll("\\s+", " "), e);
                }
            }
        }
    }
}
