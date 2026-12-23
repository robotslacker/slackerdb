package org.slackerdb.dbserver.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * PG 有、SlackerDB 没有对应概念的系统关系（触发器、发布订阅、外部服务器、锁…）。
 *
 * <p>客户端（DBeaver 等）打开对应面板时会直接查它们，缺表时整条查询报错；
 * 建成零行的表，客户端就显示"没有"。列与 PG 16 对齐，因为客户端会按名字取列。</p>
 *
 * <p>{@code SQLReplacer} 从这里取名字来改写引用，所以新增一张只需要在这里加一行。</p>
 */
public final class PgEmptyRelations {

    /** {@code pg_catalog} 下的关系：表名 → 列定义。 */
    public static final Map<String, String> PG_CATALOG = Map.ofEntries(
            Map.entry("pg_auth_members", "oid oid, roleid oid, member oid, grantor oid, admin_option bool,"
                    + " inherit_option bool, set_option bool"),
            Map.entry("pg_available_extensions", "name text, default_version text, installed_version text,"
                    + " comment text"),
            // DuckDB 自带同名视图，但缺列（IMPORT FOREIGN SCHEMA 会用到 collnamespace）
            Map.entry("pg_collation", "oid oid, collname text, collnamespace oid, collowner oid, collprovider text,"
                    + " collisdeterministic bool, collencoding integer, collcollate text, collctype text,"
                    + " colllocale text, collicurules text, collversion text"),
            Map.entry("pg_conversion", "oid oid, conname text, connamespace oid, conowner oid,"
                    + " conforencoding integer, contoencoding integer, conproc text, condefault bool"),
            Map.entry("pg_db_role_setting", "setdatabase oid, setrole oid, setconfig text[]"),
            Map.entry("pg_default_acl", "oid oid, defaclrole oid, defaclnamespace oid, defaclobjtype text,"
                    + " defaclacl text[]"),
            Map.entry("pg_event_trigger", "oid oid, evtname text, evtevent text, evtowner oid, evtfoid oid,"
                    + " evtenabled text, evttags text[]"),
            Map.entry("pg_foreign_data_wrapper", "oid oid, fdwname text, fdwowner oid, fdwhandler oid,"
                    + " fdwvalidator oid, fdwacl text[], fdwoptions text[]"),
            Map.entry("pg_foreign_server", "oid oid, srvname text, srvowner oid, srvfdw oid, srvtype text,"
                    + " srvversion text, srvacl text[], srvoptions text[]"),
            Map.entry("pg_foreign_table", "ftrelid oid, ftserver oid, ftoptions text[]"),
            Map.entry("pg_locks", "locktype text, database oid, relation oid, page integer, tuple smallint,"
                    + " virtualxid text, transactionid bigint, classid oid, objid oid, objsubid smallint,"
                    + " virtualtransaction text, pid integer, mode text, granted bool, fastpath bool,"
                    + " waitstart timestamptz"),
            Map.entry("pg_opclass", "oid oid, opcmethod oid, opcname text, opcnamespace oid, opcowner oid,"
                    + " opcfamily oid, opcintype oid, opcdefault bool, opckeytype oid"),
            Map.entry("pg_operator", "oid oid, oprname text, oprnamespace oid, oprowner oid, oprkind text,"
                    + " oprcanmerge bool, oprcanhash bool, oprleft oid, oprright oid, oprresult oid,"
                    + " oprcom oid, oprnegate oid, oprcode text, oprrest text, oprjoin text"),
            Map.entry("pg_opfamily", "oid oid, opfmethod oid, opfname text, opfnamespace oid, opfowner oid"),
            Map.entry("pg_policies", "schemaname text, tablename text, policyname text, permissive text,"
                    + " roles text[], cmd text, qual text, with_check text"),
            Map.entry("pg_publication", "oid oid, pubname text, pubowner oid, puballtables bool, pubinsert bool,"
                    + " pubupdate bool, pubdelete bool, pubtruncate bool, pubviaroot bool"),
            Map.entry("pg_publication_namespace", "oid oid, pnpubid oid, pnnspid oid"),
            Map.entry("pg_publication_rel", "oid oid, prpubid oid, prrelid oid, prqual text, prattrs smallint[]"),
            Map.entry("pg_publication_tables", "pubname text, schemaname text, tablename text, attnames text[],"
                    + " rowfilter text"),
            Map.entry("pg_rewrite", "oid oid, rulename text, ev_class oid, ev_type text, ev_enabled text,"
                    + " is_instead bool, ev_qual text, ev_action text"),
            Map.entry("pg_subscription", "oid oid, subdbid oid, subskiplsn text, subname text, subowner oid,"
                    + " subenabled bool, subbinary bool, substream text, subtwophasestate text,"
                    + " subdisableonerr bool, subpasswordrequired bool, subrunasowner bool, subconninfo text,"
                    + " subslotname text, subsynccommit text, subpublications text[], suborigin text"),
            Map.entry("pg_trigger", "oid oid, tgrelid oid, tgparentid oid, tgname text, tgfoid oid,"
                    + " tgtype smallint, tgenabled text, tgisinternal bool, tgconstrrelid oid, tgconstrindid oid,"
                    + " tgconstraint oid, tgdeferrable bool, tginitdeferred bool, tgnargs smallint,"
                    + " tgattr smallint[], tgargs blob, tgqual text, tgoldtable text, tgnewtable text"),
            Map.entry("pg_user_mappings", "umid oid, srvid oid, srvname text, umuser oid, usename text,"
                    + " umoptions text[]"));

    /** {@code information_schema} 下的关系：SlackerDB 没有授权体系。 */
    public static final Map<String, String> INFORMATION_SCHEMA = Map.of(
            "table_privileges", "grantor text, grantee text, table_catalog text, table_schema text,"
                    + " table_name text, privilege_type text, is_grantable text, with_hierarchy text",
            "routine_privileges", "grantor text, grantee text, specific_catalog text, specific_schema text,"
                    + " specific_name text, routine_catalog text, routine_schema text, routine_name text,"
                    + " privilege_type text, is_grantable text");

    private PgEmptyRelations() {
    }

    static List<String> ddl() {
        List<String> result = new ArrayList<>();
        for (Map<String, String> relations : List.of(PG_CATALOG, INFORMATION_SCHEMA)) {
            new TreeMap<>(relations).forEach((name, columns) ->
                    result.add("create or replace table duck_catalog." + name + " (" + columns + ")"));
        }
        return result;
    }
}
