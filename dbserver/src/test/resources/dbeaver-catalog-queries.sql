-- DBeaver 26.3.1 的 PostgreSQL 插件浏览对象时发出的系统表查询，按原文收录（只拼好了可选片段）。
-- 由 DBeaverCatalogQueryTest 执行。DBeaver: https://github.com/dbeaver/dbeaver ，Apache License 2.0。
-- 格式："-- 名称 | 参数 | 参数"，参数依次绑定到 ?：oid:<对象> / int:<数字> / database / schema / 字符串。
-- {oid:<对象>} 是 DBeaver 直接拼进 SQL 文本的 oid。

-- databases
SELECT db.oid,db.* FROM pg_catalog.pg_database db WHERE 1 = 1 AND datallowconn AND NOT datistemplate ORDER BY db.datname;

-- database | database
SELECT db.oid,db.* FROM pg_catalog.pg_database db WHERE datname=?;

-- template databases
SELECT db.datname FROM pg_catalog.pg_database db WHERE datistemplate;

-- database size
SELECT db.datname,pg_database_size(db.oid) FROM pg_catalog.pg_database db;

-- database description | database
select description from pg_shdescription join pg_database on objoid = pg_database.oid where datname = ?;

-- session
SELECT current_schema(),session_user;

-- schemas
SELECT n.oid,n.*,d.description FROM pg_catalog.pg_namespace n
LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=n.oid AND d.objsubid=0 AND d.classoid='pg_namespace'::regclass
 ORDER BY nspname;

-- schema id | schema
SELECT s.oid as schema_id
from pg_catalog.pg_namespace s
WHERE s.nspname =?;

-- temp schema
SELECT n.oid,n.* FROM pg_catalog.pg_namespace n WHERE n.oid=pg_catalog.pg_my_temp_schema();

-- tables | oid:schema
SELECT c.oid,c.*,d.description,pg_catalog.pg_get_expr(c.relpartbound, c.oid) as partition_expr,  pg_catalog.pg_get_partkeydef(c.oid) as partition_key
FROM pg_catalog.pg_class c
LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=c.oid AND d.objsubid=0 AND d.classoid='pg_class'::regclass
WHERE c.relnamespace=? AND c.relkind not in ('i','I','c');

-- columns | oid:emp
SELECT c.relname,a.*,pg_catalog.pg_get_expr(ad.adbin, ad.adrelid, true) as def_value,dsc.description
FROM pg_catalog.pg_attribute a
INNER JOIN pg_catalog.pg_class c ON (a.attrelid=c.oid)
LEFT OUTER JOIN pg_catalog.pg_attrdef ad ON (a.attrelid=ad.adrelid AND a.attnum = ad.adnum)
LEFT OUTER JOIN pg_catalog.pg_description dsc ON (c.oid=dsc.objoid AND a.attnum = dsc.objsubid)
WHERE NOT a.attisdropped AND c.relkind not in ('i','I','c') AND c.oid=?
ORDER BY a.attnum;

-- columns with identity | oid:schema
SELECT c.relname,a.*,pg_catalog.pg_get_expr(ad.adbin, ad.adrelid, true) as def_value,dsc.description,dep.objid
FROM pg_catalog.pg_attribute a
INNER JOIN pg_catalog.pg_class c ON (a.attrelid=c.oid)
LEFT OUTER JOIN pg_catalog.pg_attrdef ad ON (a.attrelid=ad.adrelid AND a.attnum = ad.adnum)
LEFT OUTER JOIN pg_catalog.pg_description dsc ON (c.oid=dsc.objoid AND a.attnum = dsc.objsubid)
LEFT OUTER JOIN pg_depend dep on dep.refobjid = a.attrelid AND dep.deptype = 'i' and dep.refobjsubid = a.attnum and dep.classid = dep.refclassid
WHERE NOT a.attisdropped AND c.relkind not in ('i','I','c') AND c.relnamespace=?
ORDER BY a.attnum;

-- type columns | oid:emp
SELECT c.relname,row_number() OVER (ORDER BY a.attnum) as attnum,a.*,pg_catalog.pg_get_expr(ad.adbin, ad.adrelid, true) as def_value,dsc.description
FROM pg_catalog.pg_attribute a
INNER JOIN pg_catalog.pg_class c ON (a.attrelid=c.oid)
LEFT OUTER JOIN pg_catalog.pg_attrdef ad ON (a.attrelid=ad.adrelid AND a.attnum = ad.adnum)
LEFT OUTER JOIN pg_catalog.pg_description dsc ON (c.oid=dsc.objoid AND a.attnum = dsc.objsubid)
WHERE a.attnum > 0 AND NOT a.attisdropped AND c.oid=?
ORDER BY a.attnum;

-- constraints | oid:emp
SELECT c.oid,c.*,t.relname as tabrelname,rt.relnamespace as refnamespace,d.description, case when c.contype='c' then "substring"(pg_get_constraintdef(c.oid), 7) else null end consrc_copy
FROM pg_catalog.pg_constraint c
INNER JOIN pg_catalog.pg_class t ON t.oid=c.conrelid
LEFT OUTER JOIN pg_catalog.pg_class rt ON rt.oid=c.confrelid
LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=c.oid AND d.objsubid=0 AND d.classoid='pg_constraint'::regclass
WHERE c.conrelid=?
ORDER BY c.oid;

-- schema constraints | oid:schema
SELECT c.oid,c.*,t.relname as tabrelname,rt.relnamespace as refnamespace,d.description, case when c.contype='c' then "substring"(pg_get_constraintdef(c.oid), 7) else null end consrc_copy
FROM pg_catalog.pg_constraint c
INNER JOIN pg_catalog.pg_class t ON t.oid=c.conrelid
LEFT OUTER JOIN pg_catalog.pg_class rt ON rt.oid=c.confrelid
LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=c.oid AND d.objsubid=0 AND d.classoid='pg_constraint'::regclass
WHERE t.relnamespace=?
ORDER BY c.oid;

-- constraint DDL | oid:emp_pk
SELECT pg_catalog.pg_get_constraintdef(?);

-- references | oid:dept
SELECT DISTINCT connamespace FROM pg_catalog.pg_constraint WHERE confrelid=?;

-- indexes | oid:emp
SELECT i.*,i.indkey as keys,c.relname,c.relnamespace,c.relam,c.reltablespace,tc.relname as tabrelname,dsc.description,pg_catalog.pg_get_expr(i.indpred, i.indrelid) as pred_expr,pg_catalog.pg_get_expr(i.indexprs, i.indrelid, true) as expr,pg_catalog.pg_relation_size(i.indexrelid) as index_rel_size,pg_catalog.pg_stat_get_numscans(i.indexrelid) as index_num_scans FROM pg_catalog.pg_index i
INNER JOIN pg_catalog.pg_class c ON c.oid=i.indexrelid
INNER JOIN pg_catalog.pg_class tc ON tc.oid=i.indrelid
LEFT OUTER JOIN pg_catalog.pg_description dsc ON i.indexrelid=dsc.objoid
WHERE i.indrelid=? ORDER BY tabrelname, c.relname;

-- schema indexes | oid:schema
SELECT i.*,i.indkey as keys,c.relname,c.relnamespace,c.relam,c.reltablespace,tc.relname as tabrelname,dsc.description,pg_catalog.pg_get_expr(i.indpred, i.indrelid) as pred_expr,pg_catalog.pg_get_expr(i.indexprs, i.indrelid, true) as expr,pg_catalog.pg_relation_size(i.indexrelid) as index_rel_size,pg_catalog.pg_stat_get_numscans(i.indexrelid) as index_num_scans FROM pg_catalog.pg_index i
INNER JOIN pg_catalog.pg_class c ON c.oid=i.indexrelid
INNER JOIN pg_catalog.pg_class tc ON tc.oid=i.indrelid
LEFT OUTER JOIN pg_catalog.pg_description dsc ON i.indexrelid=dsc.objoid
WHERE c.relnamespace=? ORDER BY tabrelname, c.relname;

-- index column | oid:emp_u2 | int:2
select pg_catalog.pg_get_indexdef(?, ?, true);

-- index DDL | oid:emp_u2
SELECT pg_catalog.pg_get_indexdef(?);

-- procedures | oid:schema
SELECT p.oid as poid,p.*,pg_catalog.pg_get_expr(p.proargdefaults, 0) as arg_defaults,d.description
FROM pg_catalog.pg_proc p
LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=p.oid and d.classoid='pg_proc'::regclass AND d.objsubid = 0
WHERE p.pronamespace=?
ORDER BY p.proname;

-- procedure DDL
SELECT pg_get_functiondef({oid:myadd});

-- procedure source | oid:myadd
SELECT prosrc FROM pg_proc where oid = ?;

-- aggregates | oid:schema
SELECT p.oid AS proc_oid,p.proname AS proc_name,a.*
FROM pg_catalog.pg_aggregate a,pg_catalog.pg_proc p
WHERE p.oid=a.aggfnoid AND p.pronamespace=?
ORDER BY p.proname;

-- view DDL
SELECT pg_get_viewdef({oid:v_emp}, true);

-- data types | oid:schema
SELECT t.oid,t.*,c.relkind,format_type(nullif(t.typbasetype, 0), t.typtypmod) as base_type_name, d.description
FROM pg_catalog.pg_type t
LEFT OUTER JOIN pg_catalog.pg_type et ON et.oid=t.typelem
LEFT OUTER JOIN pg_catalog.pg_class c ON c.oid=t.typrelid
LEFT OUTER JOIN pg_catalog.pg_description d ON t.oid=d.objoid
WHERE t.typname IS NOT NULL
AND (c.relkind IS NULL OR c.relkind = 'c') AND (et.typcategory IS NULL OR et.typcategory <> 'C')
AND t.typnamespace=?;

-- enum values of all types
SELECT * FROM pg_catalog.pg_enum;

-- object by name | oid:schema | emp | oid:schema | emp
SELECT oid,relkind,reltype FROM pg_catalog.pg_class WHERE relnamespace=? AND relname=?
UNION ALL
SELECT oid,'c',oid FROM pg_catalog.pg_type WHERE typnamespace=? AND typname=?;

-- table size | oid:emp
select pg_catalog.pg_total_relation_size(c.oid) as total_rel_size,pg_catalog.pg_relation_size(c.oid) as rel_size from pg_catalog.pg_class c where c.oid=?;

-- table sizes | oid:schema
select c.oid,CASE WHEN c.relkind = 'p' THEN (WITH RECURSIVE part_tree AS (SELECT c.oid AS relid UNION ALL SELECT i.inhrelid FROM pg_catalog.pg_inherits i JOIN part_tree pt ON i.inhparent = pt.relid) SELECT COALESCE(SUM(pg_catalog.pg_total_relation_size(part_tree.relid)), 0) FROM part_tree) ELSE pg_catalog.pg_total_relation_size(c.oid) END as total_rel_size,pg_catalog.pg_relation_size(c.oid) as rel_size FROM pg_class c WHERE c.relnamespace=?;

-- table description | emp | schema
select description from pg_catalog.pg_description
join pg_catalog.pg_class on pg_description.objoid = pg_class.oid
join pg_catalog.pg_namespace on pg_class.relnamespace = pg_namespace.oid
where pg_class.relname = ? and pg_namespace.nspname=?;

-- super tables | oid:emp
SELECT i.*,c.relnamespace FROM pg_catalog.pg_inherits i,pg_catalog.pg_class c WHERE i.inhrelid=? AND c.oid=i.inhparent ORDER BY i.inhseqno;

-- partitions | oid:emp
SELECT i.*,c.relnamespace,c.relname FROM pg_catalog.pg_inherits i,pg_catalog.pg_class c WHERE i.inhparent=? AND c.oid=i.inhrelid;

-- schema inheritance | oid:schema
SELECT i.inhrelid relid, pc.relnamespace parent_ns, pc.oid parent_oid, i.inhseqno
FROM pg_catalog.pg_inherits i, pg_class rc, pg_class pc
WHERE rc.oid=i.inhrelid AND rc.relnamespace=? AND pc.oid=i.inhparent;

-- partition range | emp | oid:schema
select pg_get_expr(c.relpartbound, c.oid, true) as partition_range from "pg_catalog".pg_class c where relname = ? and relnamespace = ?;

-- foreign table | oid:emp
SELECT * FROM pg_catalog.pg_foreign_table WHERE ftrelid=?;

-- policies | schema | emp
select * from pg_catalog.pg_policies where schemaname=? and tablename=?;

-- rules
SELECT r.oid,r.*, pg_get_ruledef(r.oid) AS definition
FROM pg_rewrite r
WHERE r.ev_class={oid:emp} AND r.rulename <> '_RETURN'::name;

-- triggers | oid:emp
SELECT x.oid,x.*,p.pronamespace as func_schema_id,d.description
FROM pg_catalog.pg_trigger x
LEFT OUTER JOIN pg_catalog.pg_proc p ON p.oid=x.tgfoid
LEFT OUTER JOIN pg_catalog.pg_description d ON d.objoid=x.oid AND d.objsubid=0
WHERE x.tgrelid = ?;

-- trigger DDL | int:1
SELECT pg_catalog.pg_get_triggerdef(?);

-- trigger state | int:1
SELECT tgenabled FROM pg_catalog.pg_trigger WHERE oid=?;

-- dependencies | oid:emp
SELECT DISTINCT dep.deptype, dep.classid, dep.objid, dep.relkind, attr.attname,
    pg_get_expr(ad.adbin, ad.adrelid) adefval,
    CASE WHEN dep.relkind IS NOT NULL THEN dep.relkind::text || COALESCE(dep.objsubid::text, '')::text
        WHEN dep.tgoid IS NOT NULL THEN 'T'::text
        WHEN dep.typoid IS NOT NULL THEN 'y'::text
        WHEN ns.oid IS NOT NULL THEN 'n'::text
        WHEN dep.proid IS NOT NULL THEN 'p'::text
        WHEN la.oid IS NOT NULL THEN 'l'::text
        WHEN rw.oid IS NOT NULL THEN 'R'::text
        WHEN co.oid IS NOT NULL THEN 'C'::text || contype::text
        WHEN ad.oid IS NOT NULL THEN 'A'::text
        ELSE ''
    END AS type,
    COALESCE(coc.relname, clrw.relname, dep.tgtable) AS ownertable,
    CASE WHEN dep.relname IS NOT NULL AND dep.colname IS NOT NULL THEN dep.relname || '.' || dep.colname
    ELSE COALESCE(dep.relname, co.conname, dep.proname, dep.tgname, dep.typname, la.lanname, rw.rulename, ns.nspname)
    END AS refname,
    COALESCE(dep.relschema, nso.nspname, dep.procschema, dep.typeschema, nsrw.nspname, dep.tgschema) AS nspname
FROM (
    SELECT dep.deptype, dep.classid, dep.objid, dep.refobjid, dep.objsubid,
        cl.relkind, cl.relname, att.attname AS colname, nsc.nspname AS relschema,
        pr.oid AS proid, pr.proname, nsp.nspname AS procschema,
        tg.oid AS tgoid, tg.tgname, tgr.relname AS tgtable, tgrn.nspname AS tgschema,
        ty.oid AS typoid, ty.typname, nst.nspname AS typeschema
    FROM pg_depend dep
    LEFT JOIN pg_class cl ON dep.objid=cl.oid
    LEFT JOIN pg_attribute att ON dep.objid=att.attrelid AND dep.objsubid=att.attnum
    LEFT JOIN pg_namespace nsc ON cl.relnamespace=nsc.oid
    LEFT JOIN pg_proc pr ON dep.objid=pr.oid
    LEFT JOIN pg_namespace nsp ON pr.pronamespace=nsp.oid
    LEFT JOIN pg_trigger tg ON dep.objid=tg.oid
    LEFT JOIN pg_class tgr ON tg.tgrelid=tgr.oid
    LEFT JOIN pg_namespace tgrn ON tgr.relnamespace=tgrn.oid
    LEFT JOIN pg_type ty ON dep.objid=ty.oid
    LEFT JOIN pg_namespace nst ON ty.typnamespace=nst.oid
    WHERE dep.refobjid=?
    OFFSET 0
) dep
LEFT JOIN pg_constraint co ON dep.objid=co.oid
LEFT JOIN pg_class coc ON co.conrelid=coc.oid
LEFT JOIN pg_namespace nso ON co.connamespace=nso.oid
LEFT JOIN pg_rewrite rw ON dep.objid=rw.oid
LEFT JOIN pg_class clrw ON clrw.oid=rw.ev_class
LEFT JOIN pg_namespace nsrw ON clrw.relnamespace=nsrw.oid
LEFT JOIN pg_language la ON dep.objid=la.oid
LEFT JOIN pg_namespace ns ON dep.objid=ns.oid
LEFT JOIN pg_attrdef ad ON ad.oid=dep.objid
LEFT JOIN pg_attribute attr ON attr.attrelid=ad.adrelid and attr.attnum=ad.adnum
ORDER BY type;

-- dependents | oid:emp
SELECT DISTINCT dep.deptype, dep.classid, dep.refobjid, dep.relkind, attr.attname,
    pg_get_expr(ad.adbin, ad.adrelid) adefval,
    CASE WHEN dep.relkind IS NOT NULL THEN dep.relkind::text || COALESCE(dep.objsubid::text, '')::text
        WHEN dep.tgoid IS NOT NULL THEN 'T'::text
        WHEN dep.typoid IS NOT NULL THEN 'y'::text
        WHEN ns.oid IS NOT NULL THEN 'n'::text
        WHEN dep.proid IS NOT NULL THEN 'p'::text
        WHEN la.oid IS NOT NULL THEN 'l'::text
        WHEN rw.oid IS NOT NULL THEN 'R'::text
        WHEN co.oid IS NOT NULL THEN 'C'::text || contype::text
        WHEN ad.oid IS NOT NULL THEN 'A'::text
        ELSE ''
    END AS type,
    COALESCE(coc.relname, clrw.relname, dep.tgtable) AS ownertable,
    CASE WHEN dep.relname IS NOT NULL AND dep.colname IS NOT NULL THEN dep.relname || '.' || dep.colname
    ELSE COALESCE(dep.relname, co.conname, dep.proname, dep.tgname, dep.typname, la.lanname, rw.rulename, ns.nspname)
    END AS refname,
    COALESCE(dep.relschema, nso.nspname, dep.procschema, dep.typeschema, nsrw.nspname, dep.tgschema) AS nspname
FROM (
    SELECT dep.deptype, dep.classid, dep.objid, dep.refobjid, dep.objsubid,
        cl.relkind, cl.relname, att.attname AS colname, nsc.nspname AS relschema,
        pr.oid AS proid, pr.proname, nsp.nspname AS procschema,
        tg.oid AS tgoid, tg.tgname, tgr.relname AS tgtable, tgrn.nspname AS tgschema,
        ty.oid AS typoid, ty.typname, nst.nspname AS typeschema
    FROM pg_depend dep
    LEFT JOIN pg_class cl ON dep.refobjid=cl.oid
    LEFT JOIN pg_attribute att ON dep.refobjid=att.attrelid AND dep.objsubid=att.attnum
    LEFT JOIN pg_namespace nsc ON cl.relnamespace=nsc.oid
    LEFT JOIN pg_proc pr ON dep.refobjid=pr.oid
    LEFT JOIN pg_namespace nsp ON pr.pronamespace=nsp.oid
    LEFT JOIN pg_trigger tg ON dep.refobjid=tg.oid
    LEFT JOIN pg_class tgr ON tg.tgrelid=tgr.oid
    LEFT JOIN pg_namespace tgrn ON tgr.relnamespace=tgrn.oid
    LEFT JOIN pg_type ty ON dep.refobjid=ty.oid
    LEFT JOIN pg_namespace nst ON ty.typnamespace=nst.oid
    WHERE dep.objid=?
    OFFSET 0
) dep
LEFT JOIN pg_constraint co ON dep.refobjid=co.oid
LEFT JOIN pg_class coc ON co.conrelid=coc.oid
LEFT JOIN pg_namespace nso ON co.connamespace=nso.oid
LEFT JOIN pg_rewrite rw ON dep.refobjid=rw.oid
LEFT JOIN pg_class clrw ON clrw.oid=rw.ev_class
LEFT JOIN pg_namespace nsrw ON clrw.relnamespace=nsrw.oid
LEFT JOIN pg_language la ON dep.refobjid=la.oid
LEFT JOIN pg_namespace ns ON dep.refobjid=ns.oid
LEFT JOIN pg_attrdef ad ON ad.oid=dep.refobjid
LEFT JOIN pg_attribute attr ON attr.attrelid=ad.adrelid and attr.attnum=ad.adnum
ORDER BY type;

-- sequence | schema | sq1
SELECT * from pg_catalog.pg_sequences WHERE schemaname=? AND sequencename=?;

-- roles
SELECT a.oid,a.*,pd.description FROM pg_catalog.pg_roles a
left join pg_catalog.pg_shdescription pd on a.oid = pd.objoid
ORDER BY a.rolname;

-- role members | int:0
SELECT * FROM pg_catalog.pg_auth_members WHERE roleid=?;

-- role settings | int:0
select s.setconfig, pd.datname from pg_catalog.pg_db_role_setting s
left join pg_catalog.pg_database pd on s.setdatabase = pd.oid
where s.setrole = ?;

-- role table grants | system | database | system
SELECT
    pg_catalog.pg_get_userbyid(acl.grantor) AS grantor,
    CAST(? AS text) AS grantee,
    current_database() AS table_catalog,
    n.nspname AS table_schema,
    c.relname AS table_name,
    acl.privilege_type,
    (acl.is_grantable OR pg_catalog.pg_has_role(acl.grantee, c.relowner, 'USAGE')) AS is_grantable,
    (acl.privilege_type = 'SELECT') AS with_hierarchy
FROM pg_catalog.pg_class c
JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
CROSS JOIN LATERAL pg_catalog.aclexplode(
    coalesce(c.relacl, pg_catalog.acldefault('r', c.relowner))) AS acl
WHERE current_database() = ?
  AND c.relkind IN ('r', 'v', 'f', 'p')
  AND (acl.grantee = 0 OR pg_catalog.pg_has_role(acl.grantee, 'USAGE')
       OR pg_catalog.pg_has_role(acl.grantor, 'USAGE') OR acl.privilege_type = 'MAINTAIN')
  AND acl.grantee = (SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = ?);

-- role routine grants | system | database | system
SELECT
    pg_catalog.pg_get_userbyid(acl.grantor) AS grantor,
    CAST(? AS text) AS grantee,
    current_database() AS specific_catalog,
    n.nspname AS specific_schema,
    pg_catalog.nameconcatoid(p.proname, p.oid) AS specific_name,
    acl.privilege_type,
    (acl.is_grantable OR pg_catalog.pg_has_role(acl.grantee, p.proowner, 'USAGE')) AS is_grantable
FROM pg_catalog.pg_proc p
JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
CROSS JOIN LATERAL pg_catalog.aclexplode(
    coalesce(p.proacl, pg_catalog.acldefault('f', p.proowner))) AS acl
WHERE current_database() = ?
  AND (acl.grantee = 0 OR pg_catalog.pg_has_role(acl.grantee, 'USAGE')
       OR pg_catalog.pg_has_role(acl.grantor, 'USAGE'))
  AND acl.grantee = (SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = ?);

-- role table grants (information_schema) | database | system
SELECT * FROM information_schema.table_privileges WHERE table_catalog=? AND grantee=?;

-- role routine grants (information_schema) | database | system
SELECT * FROM information_schema.routine_privileges WHERE specific_catalog=? AND grantee=?;

-- schema acl
SELECT n.oid, n.nspacl FROM pg_catalog.pg_namespace n WHERE n.nspacl IS NOT NULL;

-- role object grants | system
SELECT * FROM (
	SELECT DISTINCT relnamespace,
	relacl,
	relname,
	relkind,
(aclexplode(relacl)).grantee as granteeI
FROM
	pg_class
WHERE
	relacl IS NOT NULL
	AND relnamespace IN (
SELECT oid
FROM pg_namespace
WHERE nspname NOT LIKE 'pg_%' AND nspname != 'information_schema')
UNION ALL
SELECT DISTINCT
	n.oid AS relnamespace,
	nspacl AS relacl,
	n.nspname AS relname,
	cast('C' as "char") AS relkind,
(aclexplode(nspacl)).grantee as granteeI
FROM
	pg_catalog.pg_namespace n
WHERE
	n.nspacl IS NOT NULL
	) AS tr
WHERE pg_get_userbyid(tr.granteeI) = ? AND tr.relkind IN('S', 'm', 'C');

-- role default grants | system
SELECT DISTINCT g.* FROM (
SELECT *,
(aclexplode(defaclacl)).grantee as grantee
FROM pg_default_acl a WHERE a.defaclnamespace <> 0) as g
where pg_get_userbyid(g.grantee) = ?;

-- default acl | oid:schema
SELECT * FROM pg_default_acl WHERE defaclnamespace = ?;

-- tablespaces
SELECT t.oid,t.*,pg_tablespace_location(t.oid) loc
FROM pg_catalog.pg_tablespace t
ORDER BY t.oid;

-- access methods
SELECT am.oid,am.* FROM pg_catalog.pg_am am
ORDER BY am.oid;

-- operator classes
SELECT oc.oid,oc.* FROM pg_catalog.pg_opclass oc
ORDER BY oc.oid;

-- operator families
SELECT of.oid,of.* FROM pg_catalog.pg_opfamily of
ORDER BY of.oid;

-- languages
SELECT l.oid,l.* FROM pg_catalog.pg_language l
ORDER BY l.oid;

-- collations
SELECT c.oid,c.* FROM pg_catalog.pg_collation c
ORDER BY c.oid;

-- encodings
SELECT c.contoencoding as encid,pg_catalog.pg_encoding_to_char(c.contoencoding) as encname
FROM pg_catalog.pg_conversion c
GROUP BY c.contoencoding
ORDER BY 2;

-- foreign data wrappers
SELECT l.oid,l.*,p.pronamespace as handler_schema_id
FROM pg_catalog.pg_foreign_data_wrapper l
LEFT OUTER JOIN pg_catalog.pg_proc p ON p.oid=l.fdwhandler
ORDER BY l.fdwname;

-- foreign servers
SELECT l.oid,l.* FROM pg_catalog.pg_foreign_server l
ORDER BY l.srvname;

-- available extensions
SELECT name,default_version,installed_version,comment FROM pg_catalog.pg_available_extensions ORDER BY name;

-- user mappings
select distinct
fs.srvname,
case when rolname is null then 'public' else rolname end rolname,
srvoptions,
umoptions
from pg_user_mappings um
join pg_foreign_server fs on um.srvid = fs.OID
left join pg_authid pa on um.umuser = pa.OID
where fs.OID = 1
ORDER BY srvname;

-- extensions
SELECT
 e.oid,
 cfg.tbls,
  n.nspname as schema_name,
 e.*
FROM
 pg_catalog.pg_extension e
 join pg_namespace n on n.oid =e.extnamespace
 left join  (
         select
            ARRAY_AGG(ns.nspname || '.' ||  cls.relname) tbls, oid_ext
          from
            (
            select
                unnest(e1.extconfig) oid , e1.oid oid_ext
            from
                pg_catalog.pg_extension e1 ) c
                join    pg_class cls on cls.oid = c.oid
                join pg_namespace ns on ns.oid = cls.relnamespace
            group by oid_ext
         ) cfg on cfg.oid_ext = e.oid
ORDER BY e.oid;

-- schema extensions | oid:schema
SELECT
 e.oid,
 cfg.tbls,
 e.*
FROM
 pg_catalog.pg_extension e
 join pg_namespace n on n.oid =e.extnamespace
 left join  (
         select
            ARRAY_AGG(ns.nspname || '.' ||  cls.relname) tbls, oid_ext
          from
            (
            select
                unnest(e1.extconfig) oid , e1.oid oid_ext
            from
                pg_catalog.pg_extension e1 ) c
                join    pg_class cls on cls.oid = c.oid
                join pg_namespace ns on ns.oid = cls.relnamespace
            group by oid_ext
         ) cfg on cfg.oid_ext = e.oid
WHERE e.extnamespace=?
ORDER BY e.oid;

-- publications
SELECT p.*, pg_catalog.obj_description(p.oid, 'pg_publication') AS description FROM pg_catalog.pg_publication p ORDER BY p.pubname;

-- publication names
SELECT pubname FROM pg_catalog.pg_publication ORDER BY pubname;

-- publication tables | p
SELECT c.oid, c.relnamespace FROM pg_catalog.pg_publication_tables pt JOIN pg_catalog.pg_namespace n ON n.nspname=pt.schemaname JOIN pg_catalog.pg_class c ON c.relnamespace=n.oid AND c.relname=pt.tablename WHERE pt.pubname=? ORDER BY pt.schemaname, pt.tablename;

-- subscriptions | int:1
SELECT s.oid, s.subname, s.subowner, s.subenabled, s.subbinary, s.substream, s.subslotname, s.subsynccommit, s.subpublications, s.subsynccommit, pg_catalog.shobj_description(s.oid, 'pg_subscription') AS description FROM pg_catalog.pg_subscription s WHERE s.subdbid=? ORDER BY s.subname;

-- event triggers
SELECT pet.*, d.description FROM pg_catalog.pg_event_trigger pet
LEFT OUTER JOIN pg_catalog.pg_description d ON pet."oid" = d.objoid;

-- event trigger state | int:1
SELECT evtenabled FROM pg_catalog.pg_event_trigger WHERE oid=?;

-- settings
select * from pg_catalog.pg_settings;

-- setting | max_index_keys
select * from pg_catalog.pg_settings where name=?;

-- search path
SELECT reset_val FROM pg_settings WHERE name = 'search_path';

-- sessions
SELECT sa.* FROM pg_catalog.pg_stat_activity sa;

-- session locks | int:1
select  coalesce(db.datname,'') as datname,  coalesce(lock.locktype,'') as locktype,  coalesce(lock.relation::regclass::varchar,'') as relation,  coalesce(lock.mode,'') as mode,  coalesce(lock.transactionid::varchar,'') as tid,  lock.page as page,  lock.tuple as tuple,  lock.pid as pid,  lock.granted from pg_catalog.pg_locks lock    left join pg_catalog.pg_database db      on db.oid = lock.database  where    lock.pid = ?;

-- locks
with locks as ( select  pid,locktype, mode,granted,transactionid tid,relation,page,tuple from pg_locks ), conflict as ( select *  from (values ('AccessShareLock','AccessExclusiveLock',1), ('RowShareLock','ExclusiveLock',1), ('RowShareLock','AccessExclusiveLock',2),        ('RowExclusiveLock','ShareLock', 1), ('RowExclusiveLock','ShareRowExclusiveLock',2),  ('RowExclusiveLock','ExclusiveLock',3), ('RowExclusiveLock','AccessExclusiveLock',4), ('ShareUpdateExclusiveLock','ShareUpdateExclusiveLock',1), ('ShareUpdateExclusiveLock','ShareLock',2),  ('ShareUpdateExclusiveLock','ShareRowExclusiveLock',3), ('ShareUpdateExclusiveLock','ExclusiveLock', 4), ('ShareUpdateExclusiveLock','AccessExclusiveLock',5), ('ShareLock','RowExclusiveLock',1),  ('ShareLock','ShareUpdateExclusiveLock',2),  ('ShareLock','ShareRowExclusiveLock',3),  ('ShareLock','ExclusiveLock',4),	   ('ShareLock','AccessExclusiveLock',5), ('ShareRowExclusiveLock','RowExclusiveLock', 1),  ('ShareRowExclusiveLock','ShareUpdateExclusiveLock',    2),  ('ShareRowExclusiveLock','ShareLock',    3),  ('ShareRowExclusiveLock','ShareRowExclusiveLock',4),  ('ShareRowExclusiveLock','ExclusiveLock',5),  ('ShareRowExclusiveLock','AccessExclusiveLock', 6), ('ExclusiveLock','RowShareLock',1), ('ExclusiveLock','RowExclusiveLock',2), ('ExclusiveLock','ShareUpdateExclusiveLock',3),  ('ExclusiveLock','ShareLock',4),  ('ExclusiveLock','ShareRowExclusiveLock',5),   ('ExclusiveLock','ExclusiveLock',6),   ('ExclusiveLock','AccessExclusiveLock',7), ('AccessExclusiveLock','AccessShareLock',1), ('AccessExclusiveLock','RowShareLock',2), ('AccessExclusiveLock','RowExclusiveLock',3), ('AccessExclusiveLock','ShareUpdateExclusiveLock',4),   ('AccessExclusiveLock','ShareLock',5), ('AccessExclusiveLock','ShareRowExclusiveLock',6), ('AccessExclusiveLock','ExclusiveLock',7),  ('AccessExclusiveLock','AccessExclusiveLock',8) ) as t (mode1,mode2,prt)     )	  ,real_locks as (select 	  la.pid as blocked_pid, blocked_activity.usename  AS blocked_user, la.blocked     AS blocking_pid, blocking_activity.usename AS blocking_user, blocked_activity.query    AS blocked_statement, blocking_activity.query   AS statement_in from  ( 	select 				 l.*, c.mode2, c.prt, l2.pid blocked, row_number() over(partition by l.pid order by c.prt) rid from   locks l join conflict c on l.mode = c.mode1 join locks l2 on l2.locktype = l.locktype and l2.mode = c.mode2 and l2.granted and l.pid != l2.pid and  coalesce(l.tid::text,'*') ||':'|| coalesce(l.relation::text,'*') ||':'|| coalesce(l.page::text,'*') ||':'|| coalesce(l.tuple::text,'*') = coalesce(l2.tid::text,'*') ||':'|| coalesce(l2.relation::text,'*') ||':'|| coalesce(l2.page::text,'*') ||':'|| coalesce(l2.tuple::text,'*') where not l.granted ) la join pg_catalog.pg_stat_activity blocked_activity  ON blocked_activity.pid = la.pid join pg_catalog.pg_stat_activity blocking_activity  ON blocking_activity.pid = la.blocked where la.rid = 1) , root_quest as (    select blocking_pid as blocking_pid from real_locks  except  select blocked_pid from real_locks )  select blocked_pid,        blocked_user,       blocking_pid,      blocking_user,     blocked_statement,    statement_in  from  real_locks union select real_locks.blocking_pid,  real_locks.blocking_user,  null::integer,  null::text,  real_locks.statement_in,  null::text  from real_locks,  root_quest  where real_locks.blocking_pid = root_quest.blocking_pid;
