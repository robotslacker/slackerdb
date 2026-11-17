package org.slackerdb.dbsyncer.target;

import org.slackerdb.dbsyncer.source.SourceTable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 源表 → 目标表的映射（列/Rename/常量/主键/冲突策略）。 */
public final class TableMapping {

    public final SourceTable source;
    public final TargetTable target;
    public final String jobName;

    public TableMapping(SourceTable source, TargetTable target, String jobName) {
        this.source = source;
        this.target = target;
        this.jobName = jobName;
    }

    public String sourceKey() {
        return (source.schema + "." + source.table).toLowerCase(Locale.ROOT);
    }

    /** 把源行映射为目标行（包含常量列；不含 metadata 列）。 */
    public Map<String, Object> mapRow(Map<String, Object> sourceRow, boolean includeMissing) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (TargetTable.TargetColumn column : target.columns) {
            if (column.sourceName == null) {
                result.put(column.name, column.constant);
                continue;
            }
            SourceTable.SourceColumn sourceColumn = source.column(column.sourceName);
            String key = sourceColumn == null ? column.sourceName : sourceColumn.name;
            if (sourceRow.containsKey(key)) {
                result.put(column.name, sourceRow.get(key));
            } else if (includeMissing) {
                result.put(column.name, null);
            }
        }
        return result;
    }

    /** 主键在目标表中的列名。 */
    public List<String> targetPrimaryKey() {
        return target.primaryKey;
    }

    /** 源行中可用于定位的主键值（用源列名）。 */
    public List<Object> sourcePrimaryKeyValues(Map<String, Object> row) {
        List<Object> values = new ArrayList<>();
        for (String pk : source.primaryKey) {
            values.add(row.get(pk));
        }
        return values;
    }

    public String display() {
        return source.qualifiedName() + " -> " + target.qualifiedName();
    }
}
