package org.slackerdb.dbsyncer.source;

import org.slackerdb.dbsyncer.engine.ChangeBatch;

@FunctionalInterface
public interface BatchConsumer {
    void accept(ChangeBatch batch) throws Exception;
}
