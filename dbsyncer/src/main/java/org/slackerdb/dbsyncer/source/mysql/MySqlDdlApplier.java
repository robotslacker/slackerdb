package org.slackerdb.dbsyncer.source.mysql;

import org.slackerdb.dbsyncer.source.SourceTable;
import org.slackerdb.dbsyncer.engine.TxPosition;
import org.slackerdb.dbsyncer.target.DuckDbWriter;
import org.slackerdb.dbsyncer.target.TableMapping;
import org.slackerdb.dbsyncer.target.TargetTable;
import org.slackerdb.dbsyncer.target.TypeMapper;
import org.slf4j.Logger;

import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * MySQL DDL → 目标 DuckDB 的直接应用器。
 *
 */
public final class MySqlDdlApplier {

    @FunctionalInterface
    public interface MappingFactory {
        TableMapping create(String schema, String table) throws Exception;
    }

    private final List<TableMapping> mappingList;
    private final Map<String, TableMapping> mappings;
    private final DuckDbWriter writer;
    private final MappingFactory mappingFactory;
    private final Logger logger;

    public MySqlDdlApplier(List<TableMapping> mappingList, Map<String, TableMapping> mappings,
                            DuckDbWriter writer, MappingFactory mappingFactory, Logger logger) {
        this.mappingList = mappingList;
        this.mappings = mappings;
        this.writer = writer;
        this.mappingFactory = mappingFactory;
        this.logger = logger;
    }

    /** DDL 与检查点在同一 DuckDB 事务内提交，避免 DDL 已生效但位点未推进。 */
    public void applyAtomically(String defaultDatabase, String sql, String jobName, TxPosition position)
            throws Exception {
        writer.applyDdlTransaction(jobName, position, () -> apply(defaultDatabase, sql));
    }

    public void apply(String defaultDatabase, String sql) throws Exception {
        String statement = trim(sql);
        String lower = statement.toLowerCase(Locale.ROOT);
        if (lower.startsWith("create index ") || lower.startsWith("create unique index ")
                || lower.startsWith("drop index ") || lower.startsWith("create view ")
                || lower.startsWith("drop view ") || lower.startsWith("create database ")
                || lower.startsWith("drop database ") || lower.startsWith("create trigger ")
                || lower.startsWith("drop trigger ") || lower.startsWith("create function ")
                || lower.startsWith("drop function ") || lower.startsWith("create procedure ")
                || lower.startsWith("drop procedure ") || lower.startsWith("create event ")
                || lower.startsWith("drop event ")) {
            logger.info("[DBSYNCER] ignoring non-table DDL: {}", statement);
            return;
        }
        if (lower.startsWith("create table ")) {
            applyCreate(defaultDatabase, statement.substring("create table ".length()).trim());
            return;
        }
        if (lower.startsWith("rename table ")) {
            applyRename(defaultDatabase, statement.substring("rename table ".length()).trim());
            return;
        }
        if (lower.startsWith("truncate ")) {
            String tableToken = statement.substring("truncate ".length()).trim();
            if (tableToken.toLowerCase(Locale.ROOT).startsWith("table ")) {
                tableToken = tableToken.substring("table ".length()).trim();
            }
            TableMapping mapping = mapping(defaultDatabase, firstToken(tableToken));
            if (mapping != null) {
                writer.truncateTable(mapping);
                logger.info("[DBSYNCER][{}] applied TRUNCATE to {}", mapping.jobName(), mapping.target().table);
            }
            return;
        }
        if (lower.startsWith("drop table ")) {
            String rest = statement.substring("drop table ".length()).trim();
            if (rest.toLowerCase(Locale.ROOT).startsWith("if exists ")) {
                rest = rest.substring("if exists ".length()).trim();
            }
            for (String tableToken : splitClauses(rest)) {
                TableMapping mapping = mapping(defaultDatabase, tableToken.trim());
                if (mapping != null) {
                    writer.dropTable(mapping);
                    unregister(mapping);
                    logger.info("[DBSYNCER][{}] applied DROP TABLE {}", mapping.jobName(),
                            mapping.target().table);
                }
            }
            return;
        }
        if (lower.startsWith("alter table ")) {
            applyAlter(defaultDatabase, statement.substring("alter table ".length()).trim());
            return;
        }
        throw new UnsupportedOperationException("DDL cannot be translated to DuckDB: " + statement);
    }

    private void applyCreate(String defaultDatabase, String rest) throws Exception {
        String body = rest.trim();
        if (body.toLowerCase(Locale.ROOT).startsWith("if not exists ")) {
            body = body.substring("if not exists ".length()).trim();
        }
        String tableToken = firstToken(body);
        int paren = tableToken.indexOf('(');
        if (paren >= 0) {
            tableToken = tableToken.substring(0, paren);
        }
        String[] parts = tableParts(tableToken);
        String schema = parts[0] == null ? defaultDatabase : parts[0];
        TableMapping existing = mapping(defaultDatabase, tableToken);
        if (existing != null) {
            logger.info("[DBSYNCER][{}] CREATE TABLE ignored, already mapped: {}.{}",
                    existing.jobName(), schema, parts[1]);
            return;
        }
        TableMapping mapping = mappingFactory.create(schema, parts[1]);
        if (mapping == null) {
            logger.info("[DBSYNCER] CREATE TABLE ignored, table does not match include rules: {}.{}",
                    schema, parts[1]);
            return;
        }
        writer.prepare(List.of(mapping));
        register(mapping);
        logger.info("[DBSYNCER][{}] applied CREATE TABLE {} -> {}",
                mapping.jobName(), mapping.source().qualifiedName(), mapping.target().qualifiedName());
    }

    private void applyRename(String defaultDatabase, String rest) throws Exception {
        for (String pair : splitClauses(rest)) {
            String body = pair.trim();
            int to = body.toLowerCase(Locale.ROOT).indexOf(" to ");
            if (to < 0) {
                throw new UnsupportedOperationException("unsupported RENAME TABLE: " + body);
            }
            String oldToken = body.substring(0, to).trim();
            String newToken = body.substring(to + 4).trim();
            TableMapping oldMapping = mapping(defaultDatabase, oldToken);
            if (oldMapping == null) {
                logger.debug("RENAME TABLE ignored for unmapped table {}", oldToken);
                continue;
            }
            String[] parts = tableParts(newToken);
            String newSchema = parts[0] == null ? defaultDatabase : parts[0];
            TableMapping newMapping = mappingFactory.create(newSchema, parts[1]);
            if (newMapping == null) {
                unregister(oldMapping);
                logger.info("[DBSYNCER][{}] table renamed out of include rules, mapping removed: {} -> {}",
                        oldMapping.jobName(), oldMapping.source().qualifiedName(), newSchema + "." + parts[1]);
                continue;
            }
            if (!oldMapping.target().table.equalsIgnoreCase(newMapping.target().table)) {
                writer.renameTable(oldMapping, newMapping.target());
            }
            replace(oldMapping, newMapping);
            logger.info("[DBSYNCER][{}] applied RENAME TABLE {} -> {} (target {})",
                    newMapping.jobName(), oldMapping.source().qualifiedName(), newMapping.source().qualifiedName(),
                    newMapping.target().qualifiedName());
        }
    }

    private void register(TableMapping mapping) {
        mappings.put(mapping.sourceKey(), mapping);
        if (!mappingList.contains(mapping)) {
            mappingList.add(mapping);
        }
    }

    private void unregister(TableMapping mapping) {
        mappings.remove(mapping.sourceKey());
        mappingList.remove(mapping);
    }

    private void replace(TableMapping oldMapping, TableMapping newMapping) {
        unregister(oldMapping);
        register(newMapping);
    }

    private void applyAlter(String defaultDatabase, String rest) throws Exception {
        String tableToken = firstToken(rest);
        String clauses = rest.substring(tableToken.length()).trim();
        TableMapping mapping = mapping(defaultDatabase, tableToken);
        if (mapping == null) {
            logger.debug("DDL ignored for unmapped table {}: {}", tableToken, clauses);
            return;
        }
        String lowerClauses = clauses.toLowerCase(Locale.ROOT);
        if ((lowerClauses.startsWith("rename to ") || lowerClauses.startsWith("rename "))
                && !lowerClauses.startsWith("rename column ")
                && !lowerClauses.startsWith("rename index ")
                && !lowerClauses.startsWith("rename key ")) {
            applyAlterRename(defaultDatabase, mapping, clauses);
            return;
        }
        for (String clause : splitClauses(clauses)) {
            applyClause(mapping, clause.trim());
        }
    }

    private void applyAlterRename(String defaultDatabase, TableMapping oldMapping, String clauses)
            throws Exception {
        String token = clauses.substring(clauses.toLowerCase(Locale.ROOT).indexOf("rename") + 6).trim();
        if (token.toLowerCase(Locale.ROOT).startsWith("to ")) {
            token = token.substring(3).trim();
        }
        String[] parts = tableParts(firstToken(token));
        String newSchema = parts[0] == null ? defaultDatabase : parts[0];
        TableMapping newMapping = mappingFactory.create(newSchema, parts[1]);
        if (newMapping == null) {
            unregister(oldMapping);
            logger.info("[DBSYNCER][{}] table renamed out of include rules, mapping removed: {} -> {}",
                    oldMapping.jobName(), oldMapping.source().qualifiedName(), newSchema + "." + parts[1]);
            return;
        }
        if (!oldMapping.target().table.equalsIgnoreCase(newMapping.target().table)) {
            writer.renameTable(oldMapping, newMapping.target());
        }
        replace(oldMapping, newMapping);
        logger.info("[DBSYNCER][{}] applied ALTER TABLE RENAME {} -> {}", newMapping.jobName(),
                oldMapping.source().qualifiedName(), newMapping.source().qualifiedName());
    }

    private void applyClause(TableMapping mapping, String clause) throws Exception {
        String lower = clause.toLowerCase(Locale.ROOT);
        if (lower.startsWith("add ")) {
            String body = clause.substring(4).trim();
            if (body.toLowerCase(Locale.ROOT).startsWith("column ")) {
                body = body.substring("column ".length()).trim();
            }
            if (body.toLowerCase(Locale.ROOT).startsWith("if not exists ")) {
                body = body.substring("if not exists ".length()).trim();
            }
            String lowerBody = body.toLowerCase(Locale.ROOT);
            if (lowerBody.startsWith("index") || lowerBody.startsWith("key")
                    || lowerBody.startsWith("unique") || lowerBody.startsWith("primary")
                    || lowerBody.startsWith("constraint") || lowerBody.startsWith("foreign")
                    || lowerBody.startsWith("fulltext") || lowerBody.startsWith("spatial")) {
                logger.info("[DBSYNCER][{}] ignoring index/constraint DDL: {}", mapping.jobName(), clause);
                return;
            }
            String name = firstToken(body);
            String type = body.substring(name.length()).trim();
            String columnName = unquote(name);
            type = cleanType(type);
            if (mapping.target().target(columnName) != null) {
                alterType(mapping, columnName, type);
                return;
            }
            SourceTable.SourceColumn sourceColumn = sourceColumn(columnName, type);
            mapping.source().columns.add(sourceColumn);
            TargetTable.TargetColumn targetColumn = new TargetTable.TargetColumn(
                    columnName, TypeMapper.map("mysql", sourceColumn), columnName, null);
            mapping.target().add(targetColumn);
            writer.addColumn(mapping, targetColumn);
            return;
        }
        if (lower.startsWith("drop ")) {
            String body = clause.substring(5).trim();
            String lowerBody = body.toLowerCase(Locale.ROOT);
            if (lowerBody.startsWith("index") || lowerBody.startsWith("key")
                    || lowerBody.startsWith("primary") || lowerBody.startsWith("foreign")
                    || lowerBody.startsWith("constraint") || lowerBody.startsWith("check")) {
                logger.info("[DBSYNCER][{}] ignoring index/constraint drop: {}", mapping.jobName(), clause);
                return;
            }
            if (lowerBody.startsWith("column ")) {
                body = body.substring("column ".length()).trim();
            }
            if (body.toLowerCase(Locale.ROOT).startsWith("if exists ")) {
                body = body.substring("if exists ".length()).trim();
            }
            String column = unquote(firstToken(body));
            mapping.source().columns.removeIf(c -> c.name.equalsIgnoreCase(column));
            mapping.target().remove(column);
            writer.dropColumn(mapping, column);
            return;
        }
        if (lower.startsWith("modify ")) {
            String body = clause.substring("modify ".length()).trim();
            if (body.toLowerCase(Locale.ROOT).startsWith("column ")) {
                body = body.substring("column ".length()).trim();
            }
            String name = unquote(firstToken(body));
            String type = cleanType(body.substring(firstToken(body).length()).trim());
            alterType(mapping, name, type);
            return;
        }
        if (lower.startsWith("change ")) {
            String body = clause.substring("change ".length()).trim();
            if (body.toLowerCase(Locale.ROOT).startsWith("column ")) {
                body = body.substring("column ".length()).trim();
            }
            String oldToken = firstToken(body);
            String remainder = body.substring(oldToken.length()).trim();
            String newToken = firstToken(remainder);
            String type = cleanType(remainder.substring(newToken.length()).trim());
            String oldName = unquote(oldToken);
            String newName = unquote(newToken);
            if (!oldName.equalsIgnoreCase(newName)) {
                writer.renameColumn(mapping, oldName, newName);
                mapping.target().rename(oldName, newName);
                renameSource(mapping, oldName, newName);
            }
            alterType(mapping, newName, type);
            return;
        }
        if (lower.startsWith("alter column ")) {
            logger.info("[DBSYNCER][{}] ignoring column default/nullability DDL: {}", mapping.jobName(), clause);
            return;
        }
        if (lower.startsWith("rename column ")) {
            String body = clause.substring("rename column ".length()).trim();
            int to = body.toLowerCase(Locale.ROOT).indexOf(" to ");
            if (to < 0) {
                throw new UnsupportedOperationException("unsupported RENAME COLUMN: " + clause);
            }
            String oldName = unquote(body.substring(0, to).trim());
            String newName = unquote(body.substring(to + 4).trim());
            writer.renameColumn(mapping, oldName, newName);
            mapping.target().rename(oldName, newName);
            renameSource(mapping, oldName, newName);
            return;
        }
        String lowerClause = lower;
        if (lowerClause.startsWith("engine") || lowerClause.startsWith("default charset")
                || lowerClause.startsWith("character set") || lowerClause.startsWith("collate")
                || lowerClause.startsWith("comment") || lowerClause.startsWith("auto_increment")
                || lowerClause.startsWith("row_format") || lowerClause.startsWith("tablespace")
                || lowerClause.startsWith("convert to ") || lowerClause.startsWith("force")
                || lowerClause.startsWith("algorithm") || lowerClause.startsWith("lock")
                || lowerClause.startsWith("add partition") || lowerClause.startsWith("drop partition")
                || lowerClause.startsWith("enable keys") || lowerClause.startsWith("disable keys")
                || lowerClause.startsWith("rename index")) {
            logger.info("[DBSYNCER][{}] ignoring table option: {}", mapping.jobName(), clause);
            return;
        }
        throw new UnsupportedOperationException("unsupported ALTER TABLE clause: " + clause);
    }

    private void alterType(TableMapping mapping, String column, String type) throws Exception {
        TargetTable.TargetColumn targetColumn = mapping.target().target(column);
        if (targetColumn == null) {
            throw new UnsupportedOperationException("column [" + column + "] does not exist in target");
        }
        SourceTable.SourceColumn sourceColumn = mapping.source().column(column);
        if (sourceColumn == null) {
            throw new UnsupportedOperationException("column [" + column + "] does not exist in source metadata");
        }
        SourceTable.SourceColumn updated = sourceColumn(column, type);
        replaceSource(mapping, updated);
        String duckType = TypeMapper.map("mysql", updated);
        boolean primaryKey = mapping.target().primaryKey.stream()
                .anyMatch(pk -> pk.equalsIgnoreCase(targetColumn.name()));
        writer.alterColumnType(mapping, targetColumn.name(), duckType);
        mapping.target().remove(targetColumn.name());
        mapping.target().add(new TargetTable.TargetColumn(targetColumn.name(), duckType,
                targetColumn.sourceName(), targetColumn.constant()));
        if (primaryKey) {
            mapping.target().primaryKey.add(targetColumn.name());
        }
    }

    private void replaceSource(TableMapping mapping, SourceTable.SourceColumn updated) {
        for (int i = 0; i < mapping.source().columns.size(); i++) {
            if (mapping.source().columns.get(i).name.equalsIgnoreCase(updated.name)) {
                mapping.source().columns.set(i, updated);
                return;
            }
        }
        mapping.source().columns.add(updated);
    }

    private void renameSource(TableMapping mapping, String oldName, String newName) {
        for (int i = 0; i < mapping.source().columns.size(); i++) {
            SourceTable.SourceColumn column = mapping.source().columns.get(i);
            if (column.name.equalsIgnoreCase(oldName)) {
                SourceTable.SourceColumn renamed = new SourceTable.SourceColumn(newName, column.typeName,
                        column.jdbcType, column.size, column.decimalDigits);
                renamed.generated = column.generated;
                renamed.typeDefinition = column.typeDefinition;
                renamed.characterSet = column.characterSet;
                renamed.pgTypeOid = column.pgTypeOid;
                mapping.source().columns.set(i, renamed);
                return;
            }
        }
    }

    private TableMapping mapping(String defaultDatabase, String tableToken) {
        String[] parts = tableParts(tableToken);
        String schema = parts[0] == null ? defaultDatabase : parts[0];
        if (schema == null) {
            return null;
        }
        return mappings.get((schema + "." + parts[1]).toLowerCase(Locale.ROOT));
    }

    private static SourceTable.SourceColumn sourceColumn(String name, String typeDefinition) {
        String base = typeDefinition;
        int paren = base.indexOf('(');
        if (paren > 0) {
            base = base.substring(0, paren);
        }
        base = base.trim().toLowerCase(Locale.ROOT);
        int size = 0;
        int scale = 0;
        if (paren > 0) {
            int close = typeDefinition.indexOf(')', paren);
            String inside = close > paren ? typeDefinition.substring(paren + 1, close) : "";
            String[] pieces = inside.split(",");
            try {
                size = Integer.parseInt(pieces[0].trim());
            } catch (NumberFormatException ignored) {
            }
            if (pieces.length > 1) {
                try {
                    scale = Integer.parseInt(pieces[1].trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        SourceTable.SourceColumn column = new SourceTable.SourceColumn(name, base, Types.OTHER, size, scale);
        column.typeDefinition = typeDefinition;
        return column;
    }

    private static String cleanType(String type) {
        String value = type.trim();
        value = cut(value, " not null");
        value = cut(value, " null");
        value = cut(value, " default ");
        value = cut(value, " auto_increment");
        value = cut(value, " comment ");
        value = cut(value, " primary key");
        value = cut(value, " unique");
        value = cut(value, " first");
        value = cut(value, " after ");
        value = cut(value, " collate ");
        value = cut(value, " character set ");
        return value.trim();
    }

    private static String cut(String value, String marker) {
        int index = value.toLowerCase(Locale.ROOT).indexOf(marker);
        return index < 0 ? value : value.substring(0, index);
    }

    private static List<String> splitClauses(String text) {
        List<String> result = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                result.add(text.substring(start, i));
                start = i + 1;
            }
        }
        result.add(text.substring(start));
        return result;
    }

    private static String[] tableParts(String token) {
        String value = token.trim();
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '`' || c == '"') {
                quote = c;
            } else if (c == '.') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        if (parts.size() >= 2) {
            return new String[]{parts.get(parts.size() - 2), parts.get(parts.size() - 1)};
        }
        return new String[]{null, parts.get(0)};
    }

    private static String firstToken(String text) {
        String value = text.trim();
        char quote = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '`' || c == '"') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                return value.substring(0, i);
            }
        }
        return value;
    }

    private static String unquote(String value) {
        String result = value.trim();
        if (result.length() >= 2
                && ((result.startsWith("`") && result.endsWith("`"))
                || (result.startsWith("\"") && result.endsWith("\"")))) {
            result = result.substring(1, result.length() - 1);
        }
        return result.replace("``", "`").replace("\"\"", "\"");
    }

    private static String trim(String sql) {
        String value = stripComments(sql).trim();
        while (value.endsWith(";")) {
            value = value.substring(0, value.length() - 1).trim();
        }
        return value;
    }

    /**
     * 去掉 {@code /* ... *}{@code /} 注释（引号内的内容原样保留）。
     *
     * <p>MySQL 8 会在 binlog 里给服务端生成的 DDL 追加 {@code /* generated by server *}{@code /}，
     * 不去掉会污染最后一个标识符，导致 DROP TABLE 被当成"未映射的表"静默跳过。</p>
     */
    private static String stripComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                out.append(c);
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                out.append(c);
                continue;
            }
            if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) {
                    break;
                }
                out.append(' ');
                i = end + 1;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }
}
