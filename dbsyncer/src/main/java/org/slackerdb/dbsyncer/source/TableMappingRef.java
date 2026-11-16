package org.slackerdb.dbsyncer.source;

/** 避免 source 包反向依赖 target 包：快照回调只暴露源表标识。 */
public final class TableMappingRef {

    public final String sourceSchema;
    public final String sourceTable;

    public TableMappingRef(String sourceSchema, String sourceTable) {
        this.sourceSchema = sourceSchema;
        this.sourceTable = sourceTable;
    }
}
