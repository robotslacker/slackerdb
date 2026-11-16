package org.slackerdb.dbsyncer.source;

import java.util.List;
import java.util.Map;

@FunctionalInterface
public interface SnapshotConsumer {
    void accept(TableMappingRef mapping, List<Map<String, Object>> rows, long totalRows) throws Exception;
}
