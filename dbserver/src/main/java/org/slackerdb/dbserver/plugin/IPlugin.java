package org.slackerdb.dbserver.plugin;

import org.pf4j.ExtensionPoint;

public interface IPlugin extends ExtensionPoint {
    void load();
    void start();
    void stop();
}
