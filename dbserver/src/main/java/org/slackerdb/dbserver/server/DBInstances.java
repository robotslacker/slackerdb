package org.slackerdb.dbserver.server;

import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.common.utils.Utils;

import java.util.HashMap;
import java.util.Map;

public class DBInstances {
    public static final Map<String, DBInstance> dbInstanceMap = new HashMap<>();

    public static synchronized DBInstance createInstance(ServerConfiguration serverConfiguration) throws ServerException {
        // 实例名统一取 getInstanceName()：没有 --data 时是 memory，避免注册表里出现空名字。
        String instanceName = serverConfiguration.getInstanceName();

        // 检查实例名是否已经重复
        if (dbInstanceMap.containsKey(instanceName))
        {
            throw new ServerException(
                    "SLACKERDB-00009",
                    "[SERVER] " + Utils.getMessage("SLACKERDB-00009", instanceName));
        }
        // 检查端口是否会发生重复
        for (DBInstance dbInstance : dbInstanceMap.values())
        {
            // 0（启动时由系统分配）和 -1（不监听）不会撞
            if (serverConfiguration.getPort() > 0
                    && serverConfiguration.getPort() == dbInstance.serverConfiguration.getPort())
            {
                throw new ServerException(
                        "SLACKERDB-00010",
                        "[SERVER] " + Utils.getMessage("SLACKERDB-00010", dbInstance.instanceName));
            }
        }
        DBInstance dbInstance = new DBInstance(serverConfiguration);
        dbInstanceMap.put(instanceName, dbInstance);

        return dbInstance;
    }

    public static synchronized void destroyInstance(String instanceName) throws ServerException
    {
        if (!dbInstanceMap.containsKey(instanceName))
        {
            throw new ServerException(
                    "SLACKERDB-00012",
                    "[SERVER] " + Utils.getMessage("SLACKERDB-00012", instanceName));
        }
        if (!dbInstanceMap.get(instanceName).instanceState.equalsIgnoreCase("IDLE"))
        {
            throw new ServerException(
                    "SLACKERDB-00011",
                    "[SERVER] " + Utils.getMessage("SLACKERDB-00011"));
        }
        DBInstances.dbInstanceMap.remove(instanceName);
    }
}
