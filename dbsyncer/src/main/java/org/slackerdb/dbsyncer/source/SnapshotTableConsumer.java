package org.slackerdb.dbsyncer.source;

import org.slackerdb.dbsyncer.target.TableMapping;

import java.util.List;
import java.util.Map;

/** resync 时在同一源事务内逐表读取快照的回调。 */
public interface SnapshotTableConsumer {

    void begin(TableMapping mapping) throws Exception;

    void rows(TableMappingRef table, List<Map<String, Object>> rows, long totalRows) throws Exception;

    void end(TableMapping mapping, long totalRows) throws Exception;
}
