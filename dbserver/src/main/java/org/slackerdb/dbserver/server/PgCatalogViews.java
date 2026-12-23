package org.slackerdb.dbserver.server;

import org.slackerdb.dbserver.entity.PostgresTypeOids;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * fake catalog 里支撑 {@code DatabaseMetaData}（原生 pgjdbc）的那部分关系：
 * 表、列、索引、约束、注释、函数，以及客户端查询它们时要调的函数。
 *
 * <p>DuckDB 自带的 {@code pg_catalog} 有同名视图，但缺主键/唯一约束对应的索引、
 * {@code indkey}、{@code confrelid}/{@code confkey}/{@code conindid}，{@code conkey} 从 0 开始，
 * 列类型 oid 还会出现 PG 没有的值。客户端把这些关系互相 JOIN，任何一处对不上都会让结果
 * 少行（不报错）。这里的视图保证三件事：</p>
 * <ol>
 *   <li><b>oid 自洽</b>：约束及其隐含索引共用 {@code table_oid * 1000000 + constraint_index}
 *       （DuckDB 原生 {@code pg_constraint.oid} 的算法，原生 {@code pg_get_constraintdef} 靠它反查）。
 *       该值超过 32 位，因此这些列都是 BIGINT。</li>
 *   <li><b>列类型与 RowDescription 一致</b>：oid 由 {@link PostgresTypeOids} 生成，不另抄一份。</li>
 *   <li><b>typmod 用 PG 编码</b>，所以 {@code format_type} 必须一起接管（DuckDB 的版本按
 *       {@code precision * 1000 + scale} 解码）。</li>
 * </ol>
 *
 * <p>客户端写的 {@code pg_catalog.X} 由 {@code SQLReplacer} 改指到这里；新增对象时两边都要加。</p>
 */
final class PgCatalogViews {

    private PgCatalogViews() {
    }

    /** {@code pg_type} 的行：清理 DuckDB 原生行，补 PG 客户端要用、而 DuckDB 没有的类型。 */
    static List<String> typeRows() {
        StringBuilder arrays = new StringBuilder();
        for (Map.Entry<Integer, Integer> entry : new TreeMap<>(PostgresTypeOids.arrayOidsByElementOid()).entrySet()) {
            arrays.append(arrays.isEmpty() ? "" : ", ")
                    .append('(').append(entry.getKey()).append(", ").append(entry.getValue()).append(')');
        }
        return List.of(
                // DuckDB 自有类型（hugeint/struct/...）的 oid 是 NULL，PG 客户端无法引用，去掉。
                // typrelid/typbasetype/typelem 在 PG 里"没有"是 0 而不是 NULL：
                // getTypeInfo() 的条件是 typrelid = 0，留 NULL 会一行都查不到。
                """
                create or replace table duck_catalog.pg_type_raw as
                select * replace (
                    0::bigint as typrelid, 0::bigint as typelem, 0::bigint as typarray,
                    0::bigint as typbasetype, false as typnotnull, -1 as typtypmod, ',' as typdelim
                )
                from pg_catalog.pg_type
                where oid is not null
                """,
                // text(25)：服务端把 TEXT 声明成 25，客户端必须能按 oid 反查到类型名。
                // name/oid/json 同理；unknown(705) 用于宏的参数与返回值（DuckDB 宏没有类型），
                // record(2249) 用于表宏的返回值。
                // typnamespace 取实时值，不要写死。
                """
                insert into duck_catalog.pg_type_raw by name
                select t.*, case when t.oid in (705, 2249) then 'p' else 'b' end as typtype, 0 as typrelid, 0 as typelem, 0 as typarray, 0 as typbasetype,
                       false as typnotnull, -1 as typtypmod, ',' as typdelim,
                       (select min(typnamespace) from pg_catalog.pg_type) as typnamespace
                from (values (25, 'text', -1), (19, 'name', 64), (26, 'oid', 4),
                             (114, 'json', -1), (705, 'unknown', -2),
                             (2249, 'record', -1)) t(oid, typname, typlen)
                where t.oid not in (select oid from duck_catalog.pg_type_raw)
                """,
                """
                insert into duck_catalog.pg_type_raw by name
                select a.array_oid as oid, '_' || e.typname as typname, -1 as typlen, 'b' as typtype,
                       0 as typrelid, e.oid as typelem, 0 as typarray, 0 as typbasetype,
                       false as typnotnull, -1 as typtypmod, ',' as typdelim, e.typnamespace
                from (values %s) a(element_oid, array_oid)
                join duck_catalog.pg_type_raw e on e.oid = a.element_oid
                """.formatted(arrays),
                """
                update duck_catalog.pg_type_raw set typarray = a.oid
                from (select oid, typelem from duck_catalog.pg_type_raw where typelem <> 0) a
                where pg_type_raw.oid = a.typelem
                """);
    }

    /** 关系与函数；依赖 {@code pg_type} / {@code pg_namespace} 已建好。 */
    static List<String> relations() {
        return List.of(
                typeOidMacro(),

                // 主键/唯一约束在 PG 里有同名索引，DuckDB 不把它列进 pg_class。
                """
                create or replace view duck_catalog.pg_class as
                select * from pg_catalog.pg_class
                union all by name
                select table_oid * 1000000 + constraint_index as oid,
                       constraint_name as relname,
                       schema_oid as relnamespace,
                       0 as reltype, 0 as reloftype, 0 as relowner, 0 as relam, 0 as relfilenode,
                       0 as reltablespace, 0 as relpages, 0::float as reltuples, 0 as reltoastrelid,
                       false as relhasindex, false as relisshared, 'p' as relpersistence, 'i' as relkind,
                       len(constraint_column_indexes) as relnatts, 0 as relchecks,
                       false as relhasrules, false as relhastriggers, false as relhassubclass,
                       false as relrowsecurity, true as relispopulated, false as relispartition
                from duckdb_constraints()
                where constraint_type in ('PRIMARY KEY', 'UNIQUE')
                """,

                // indkey 是从 1 开始的列号；表达式索引的键在 PG 里记 0。
                """
                create or replace view duck_catalog.pg_index as
                with table_columns as (
                    select table_oid, map(list(column_name), list(column_index::integer)) as attnums
                    from duckdb_columns() group by table_oid
                ), keys as (
                    select i.index_oid as indexrelid, i.table_oid as indrelid, i.is_unique as indisunique,
                           false as indisprimary,
                           list_transform(cast(i.expressions as varchar[]), lambda e: coalesce(
                               c.attnums[replace(trim(e, '"'), '""', '"')], 0))::integer[] as indkey
                    from duckdb_indexes() i join table_columns c on c.table_oid = i.table_oid
                    union all
                    select table_oid * 1000000 + constraint_index, table_oid, true,
                           constraint_type = 'PRIMARY KEY',
                           list_transform(constraint_column_indexes, lambda x: x + 1)::integer[]
                    from duckdb_constraints()
                    where constraint_type in ('PRIMARY KEY', 'UNIQUE')
                )
                select indexrelid::bigint as indexrelid, indrelid::bigint as indrelid,
                       len(indkey)::integer as indnatts, len(indkey)::integer as indnkeyatts,
                       indisunique, false as indnullsnotdistinct, indisprimary, false as indisexclusion,
                       true as indimmediate, false as indisclustered, true as indisvalid,
                       false as indcheckxmin, true as indisready, true as indislive,
                       false as indisreplident, indkey,
                       list_transform(indkey, lambda x: 0)::bigint[] as indcollation,
                       list_transform(indkey, lambda x: 0)::bigint[] as indclass,
                       list_transform(indkey, lambda x: 0)::integer[] as indoption,
                       null::varchar as indexprs, null::varchar as indpred
                from keys
                """,

                // DuckDB 的数组/STRUCT/TINYINT 等列在原生 pg_attribute 里是 PG 没有的 oid，
                // JOIN pg_type 时整列消失；DECIMAL 的 typmod 也要换成 PG 编码
                // ((precision << 16) | scale) + 4，否则客户端会算出 (0, 9998) 这种精度。
                // VARCHAR 不带长度（DuckDB 不保存），typmod 为 -1。
                // 索引在 PG 里也有自己的列（attrelid = 索引 oid），psqlODBC 的 SQLPrimaryKeys 靠它取键的顺序。
                """
                create or replace view duck_catalog.pg_attribute as
                select a.* replace (
                    case when c.data_type is null then a.atttypid
                         else memory.duck_catalog.slackerdb_type_oid(c.data_type) end as atttypid,
                    case when c.data_type like 'DECIMAL(%)'
                         then ((c.numeric_precision::integer << 16) | c.numeric_scale::integer) + 4
                         else -1 end as atttypmod,
                    case when c.data_type like '%[]'
                              and memory.duck_catalog.slackerdb_type_oid(c.data_type) <> 1043
                         then 1 else 0 end as attndims,
                    case when g.is_generated = 'ALWAYS' then 's' else '' end as attgenerated
                )
                from pg_catalog.pg_attribute a
                left join duckdb_columns() c
                       on c.table_oid = a.attrelid and c.column_index = a.attnum
                left join information_schema.columns g
                       on g.table_catalog = c.database_name and g.table_schema = c.schema_name
                      and g.table_name = c.table_name and g.column_name = c.column_name
                union all by name
                select x.indexrelid as attrelid, coalesce(c.column_name, 'expr') as attname,
                       case when c.data_type is null then 25
                            else memory.duck_catalog.slackerdb_type_oid(c.data_type) end as atttypid,
                       -1 as attlen, x.position::integer as attnum, -1 as atttypmod, 0 as attndims,
                       false as attnotnull, false as atthasdef, '' as attidentity, '' as attgenerated,
                       false as attisdropped, true as attislocal, 0 as attinhcount
                from (select indexrelid, indrelid, unnest(indkey) as key,
                             generate_subscripts(indkey, 1) as position
                      from memory.duck_catalog.pg_index) x
                left join duckdb_columns() c on c.table_oid = x.indrelid and c.column_index = x.key
                """,

                // DuckDB 不允许跨 schema 的外键，被引用表按"同库同 schema + 表名"解析即可。
                // 外键动作只有 NO ACTION（'a'）。NOT NULL 不列出：PG 15 也不把它放进 pg_constraint。
                """
                create or replace view duck_catalog.pg_constraint as
                with c as (
                    select * from duckdb_constraints()
                    where constraint_type in ('PRIMARY KEY', 'UNIQUE', 'FOREIGN KEY', 'CHECK')
                ), table_columns as (
                    select table_oid, map(list(column_name), list(column_index::integer)) as attnums
                    from duckdb_columns() group by table_oid
                ), referenced_keys as (
                    select table_oid, list_sort(constraint_column_names) as key_columns,
                           min(table_oid * 1000000 + constraint_index) as index_oid
                    from c where constraint_type in ('PRIMARY KEY', 'UNIQUE') group by all
                )
                select c.table_oid * 1000000 + c.constraint_index as oid,
                       c.constraint_name as conname,
                       c.schema_oid as connamespace,
                       case c.constraint_type when 'PRIMARY KEY' then 'p' when 'UNIQUE' then 'u'
                                              when 'FOREIGN KEY' then 'f' else 'c' end as contype,
                       false as condeferrable, false as condeferred, true as convalidated,
                       c.table_oid as conrelid, 0 as contypid,
                       case when c.constraint_type in ('PRIMARY KEY', 'UNIQUE')
                            then c.table_oid * 1000000 + c.constraint_index
                            else coalesce(k.index_oid, 0) end as conindid,
                       0 as conparentid,
                       coalesce(t.table_oid, 0) as confrelid,
                       case when c.constraint_type = 'FOREIGN KEY' then 'a' else ' ' end as confupdtype,
                       case when c.constraint_type = 'FOREIGN KEY' then 'a' else ' ' end as confdeltype,
                       case when c.constraint_type = 'FOREIGN KEY' then 's' else ' ' end as confmatchtype,
                       true as conislocal, 0 as coninhcount, false as connoinherit,
                       list_transform(c.constraint_column_indexes, lambda x: x + 1)::integer[] as conkey,
                       case when t.table_oid is not null
                            then list_transform(c.referenced_column_names, lambda x: r.attnums[x])::integer[]
                       end as confkey,
                       null::bigint[] as conpfeqop, null::bigint[] as conppeqop,
                       null::bigint[] as conffeqop, null::bigint[] as conexclop,
                       c.expression as conbin
                from c
                left join duckdb_tables() t
                       on c.constraint_type = 'FOREIGN KEY' and t.database_oid = c.database_oid
                      and t.schema_oid = c.schema_oid and t.table_name = c.referenced_table
                left join table_columns r on r.table_oid = t.table_oid
                left join referenced_keys k
                       on k.table_oid = t.table_oid and k.key_columns = list_sort(c.referenced_column_names)
                """,

                // 原生视图把 classoid 填成库的 oid，并给每个没有注释的对象留一行 NULL。
                // classoid 用 PG 的固定值，与 SQLReplacer 对 'pg_class'::regclass 的改写一致。
                """
                create or replace view duck_catalog.pg_description as
                select objoid,
                       case when objoid in (select function_oid from duckdb_functions() where not internal) then 1255
                            when objoid in (select type_oid from duckdb_types() where not internal) then 1247
                            else 1259 end as classoid,
                       objsubid, description
                from pg_catalog.pg_description
                where description is not null
                """,

                // 隔离级别与 "SHOW transaction isolation level" 的回答一致；
                // max_index_keys 是 PG 的编译期默认值，pgjdbc 用它限定外键列数。
                // DuckDB 不记录参数的默认值，boot_val / reset_val 用当前值。
                """
                create or replace view duck_catalog.pg_settings as
                select *, null::varchar as unit, null::varchar as category, null::varchar as extra_desc,
                       'user' as context, 'default' as source, null::varchar as min_val,
                       null::varchar as max_val, null::varchar[] as enumvals,
                       setting as boot_val, setting as reset_val,
                       null::varchar as sourcefile, null::integer as sourceline, false as pending_restart
                from (
                    select * from pg_catalog.pg_settings
                    union all by name
                    select * from (values
                        ('max_index_keys', '32', 'integer'),
                        ('default_transaction_isolation', 'read committed', 'string')) s(name, setting, vartype))
                """,

                // 当前库里用户自己建的宏。DuckDB 宏没有参数/返回类型，声明成 unknown(705)，表宏返回 record(2249)。
                // 同名重载共用一个 function_oid，这里保留多行。
                """
                create or replace view duck_catalog.pg_proc as
                select f.function_oid::integer as oid, f.function_name as proname,
                       n.oid as pronamespace, 0 as proowner, 14 as prolang,
                       100::real as procost, 0::real as prorows, 0 as provariadic, null::text as prosupport,
                       'f' as prokind, false as prosecdef, false as proleakproof, false as proisstrict,
                       f.function_type = 'table_macro' as proretset,
                       'v' as provolatile, 'u' as proparallel,
                       len(f.parameters)::smallint as pronargs, 0::smallint as pronargdefaults,
                       case when f.function_type = 'table_macro' then 2249 else 705 end as prorettype,
                       array_to_string(list_transform(f.parameters, lambda x: '705'), ' ') as proargtypes,
                       null::bigint[] as proallargtypes, null::varchar[] as proargmodes,
                       f.parameters as proargnames, null::text as proargdefaults,
                       null::bigint[] as protrftypes, f.macro_definition as prosrc, null::text as probin,
                       null::text as prosqlbody, null::text as proconfig, null::text as proacl
                from duckdb_functions() f
                join duckdb_schemas() n
                  on n.database_name = f.database_name and n.schema_name = f.schema_name
                where f.database_name = current_database() and not f.internal
                  and f.function_type in ('macro', 'table_macro')
                """,

                // ---- 函数 ----

                // PG 的 information_schema._pg_expandarray 返回 (x, n) 行集；n 从 1 开始。
                """
                create or replace macro duck_catalog._pg_expandarray(a) as
                    unnest(list_transform(a, lambda x, i: {'x': x, 'n': i}))
                """,
                """
                create or replace macro duck_catalog.array_lower(a, dimension) as
                    case when dimension = 1 and len(a) > 0 then 1 end
                """,
                // adbin / indpred 在这里本来就是文本。psql、DBeaver 用三参形式。
                """
                create or replace macro duck_catalog.pg_get_expr
                    (node, relation) as cast(node as varchar),
                    (node, relation, pretty) as cast(node as varchar)
                """,
                // 指定列号时返回该列名（表达式索引返回表达式文本）；0 或不指定时返回整条定义。
                """
                create or replace macro duck_catalog.slackerdb_indexdef(index_id, position) as (
                    select case when position > 0
                        then (select coalesce('"' || replace(c.column_name, '"', '""') || '"',
                                     (select cast(i.expressions as varchar[])[position]
                                      from duckdb_indexes() i where i.index_oid = index_id))
                              from memory.duck_catalog.pg_index x
                              left join duckdb_columns() c
                                     on c.table_oid = x.indrelid and c.column_index = x.indkey[position]
                              where x.indexrelid = index_id)
                        else coalesce(
                             (select rtrim(i.sql, ';') from duckdb_indexes() i where i.index_oid = index_id),
                             (select 'CREATE UNIQUE INDEX "' || k.constraint_name || '" ON "' || k.schema_name
                                     || '"."' || k.table_name || '" USING art ("'
                                     || array_to_string(k.constraint_column_names, '", "') || '")'
                              from duckdb_constraints() k
                              where k.table_oid * 1000000 + k.constraint_index = index_id
                                and k.constraint_type in ('PRIMARY KEY', 'UNIQUE')))
                        end)
                """,
                """
                create or replace macro duck_catalog.pg_get_indexdef
                    (index_id) as memory.duck_catalog.slackerdb_indexdef(index_id, 0),
                    (index_id, position, pretty) as memory.duck_catalog.slackerdb_indexdef(index_id, position)
                """,
                formatTypeMacro(),
                viewBodyMacro(),
                """
                create or replace macro duck_catalog.slackerdb_viewdef(view_id) as (
                    select memory.duck_catalog.slackerdb_view_body(v.sql)
                    from duckdb_views() v where v.view_oid = try_cast(view_id as bigint))
                """,
                """
                create or replace macro duck_catalog.pg_get_viewdef
                    (view_id) as memory.duck_catalog.slackerdb_viewdef(view_id),
                    (view_id, pretty) as memory.duck_catalog.slackerdb_viewdef(view_id)
                """,
                """
                create or replace macro duck_catalog.pg_get_function_result(function_id) as (
                    select case when bool_or(p.proretset) then 'TABLE' else 'unknown' end
                    from memory.duck_catalog.pg_proc p where p.oid = function_id)
                """,
                """
                create or replace macro duck_catalog.pg_get_function_arguments(function_id) as (
                    select min(array_to_string(p.proargnames, ', '))
                    from memory.duck_catalog.pg_proc p where p.oid = function_id)
                """,
                """
                create or replace macro duck_catalog.pg_get_function_identity_arguments(function_id) as (
                    select min(array_to_string(p.proargnames, ', '))
                    from memory.duck_catalog.pg_proc p where p.oid = function_id)
                """,
                """
                create or replace macro duck_catalog.pg_get_functiondef(function_id) as (
                    select string_agg('CREATE MACRO "' || p.proname || '"('
                                      || array_to_string(p.proargnames, ', ') || ') AS '
                                      || case when p.proretset then 'TABLE ' else '' end || p.prosrc, chr(10))
                    from memory.duck_catalog.pg_proc p where p.oid = function_id)
                """,
                """
                create or replace macro duck_catalog.pg_get_keywords() as table
                    select keyword_name as word,
                           min(case keyword_category when 'reserved' then 'R' when 'unreserved' then 'U'
                                                     when 'column_name' then 'C' else 'T' end) as catcode,
                           min(keyword_category) as catdesc
                    from duckdb_keywords() group by keyword_name order by keyword_name
                """);
    }

    /**
     * {@code slackerdb_type_oid(<DuckDB 类型名>)}：与
     * {@link PostgresTypeOids#getTypeOidFromTypeName} 同一套规则（一维数组按元素查表，
     * 其余不认识的类型一律 varchar），由同一份映射表生成。
     */
    private static String typeOidMacro() {
        StringBuilder scalar = new StringBuilder("case t");
        for (Map.Entry<String, Integer> entry : new TreeMap<>(PostgresTypeOids.scalarOidsByTypeName()).entrySet()) {
            scalar.append(" when '").append(entry.getKey()).append("' then ").append(entry.getValue());
        }
        scalar.append(" end");

        StringBuilder array = new StringBuilder("case o");
        for (Map.Entry<Integer, Integer> entry : new TreeMap<>(PostgresTypeOids.arrayOidsByElementOid()).entrySet()) {
            array.append(" when ").append(entry.getKey()).append(" then ").append(entry.getValue());
        }
        array.append(" end");

        return """
                create or replace macro duck_catalog.slackerdb_type_oid(type_name) as (
                    select coalesce(case when is_array then (%s) else o end, 1043)
                    from (select is_array, (%s) as o
                          from (select is_array, case when b like 'DECIMAL%%' then 'DECIMAL' else b end as t
                                from (select type_name like '%%[]' as is_array,
                                             case when type_name like '%%[]'
                                                  then left(type_name, length(type_name) - 2)
                                                  else type_name end as b)))
                )
                """.formatted(array, scalar);
    }

    /**
     * PG 的 {@code pg_get_viewdef} 只返回查询体，DuckDB 给的是整条 {@code CREATE VIEW}。
     * 客户端会自己拼上 {@code CREATE OR REPLACE VIEW x AS}，不去掉前缀就拼出非法的 DDL。
     *
     * <p>视图带列名列表（{@code v(a, b)}）时，把列名挂到外层子查询上，否则列名会丢。</p>
     */
    private static String viewBodyMacro() {
        String identifier = "(?:\"(?:[^\"]|\"\")*\"|[^\\s.\"(]+)";
        String header = "^CREATE (?:OR REPLACE )?(?:TEMP |TEMPORARY )?VIEW (?:IF NOT EXISTS )?"
                + identifier + "(?:\\." + identifier + ")*";
        String columns = " ?(\\((?:\"(?:[^\"]|\"\")*\"|[^\")])*\\))";
        return """
                create or replace macro duck_catalog.slackerdb_view_body(ddl) as (
                    case when regexp_matches(ddl, '%1$s%2$s AS ', 's')
                         then 'SELECT * FROM (' || rtrim(regexp_replace(ddl, '%1$s%2$s AS ', '', 's'), ';')
                              || ') AS v' || regexp_extract(ddl, '%1$s%2$s AS ', 1, 's') || ';'
                         else regexp_replace(ddl, '%1$s AS ', '', 's') end)
                """.formatted(header, columns);
    }

    /**
     * {@code format_type}：按 PG 的 typmod 编码显示。小于 65536 的 numeric typmod 不可能是 PG 编码
     * （精度至少为 1），那是没有经过改写的原生 {@code pg_attribute}，按 DuckDB 编码解。
     */
    private static String formatTypeMacro() {
        return """
                create or replace macro duck_catalog.format_type(type_id, type_mod) as (
                    select (case e.typname
                                when 'bool' then 'boolean' when 'int2' then 'smallint'
                                when 'int4' then 'integer' when 'int8' then 'bigint'
                                when 'float4' then 'real' when 'float8' then 'double precision'
                                when 'varchar' then 'character varying'
                                when 'timestamp' then 'timestamp without time zone'
                                when 'timestamptz' then 'timestamp with time zone'
                                when 'time' then 'time without time zone'
                                when 'timetz' then 'time with time zone'
                                else e.typname end)
                           || case when e.typname <> 'numeric' or coalesce(type_mod, -1) <= 0 then ''
                                   when type_mod >= 65536
                                   then '(' || ((type_mod - 4) >> 16) || ',' || ((type_mod - 4) & 65535) || ')'
                                   else '(' || (type_mod // 1000) || ',' || (type_mod % 1000) || ')' end
                           || case when t.typelem <> 0 then '[]' else '' end
                    from memory.duck_catalog.pg_type_raw t
                    join memory.duck_catalog.pg_type_raw e
                      on e.oid = case when t.typelem <> 0 then t.typelem else t.oid end
                    where t.oid = type_id
                )
                """;
    }
}
