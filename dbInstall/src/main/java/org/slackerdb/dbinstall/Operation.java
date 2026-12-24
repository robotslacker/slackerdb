package org.slackerdb.dbinstall;

import java.util.Arrays;

/** 响应文件 {@code operation} 的取值：一个响应文件只做一件事。 */
public enum Operation {
    INSTALL("install"),
    ADD_NODES("addNodes"),
    REMOVE_NODES("removeNodes"),
    CREATE_DATABASE("createDatabase"),
    DROP_DATABASE("dropDatabase"),
    ALTER_DATABASE("alterDatabase");

    private final String value;

    Operation(String value) {
        this.value = value;
    }

    /** 响应文件中的写法。 */
    public String value() {
        return value;
    }

    public static Operation of(String value) {
        return Arrays.stream(values()).filter(o -> o.value.equals(value)).findFirst().orElse(INSTALL);
    }

    /** 本次会创建 {@code database.*} 描述的数据库：createDatabase，或 install 时选了一并创建。 */
    public static boolean createsDatabase(java.util.function.Function<String, String> v) {
        Operation op = of(v.apply(Keys.OPERATION));
        return op == CREATE_DATABASE || (op == INSTALL && "true".equalsIgnoreCase(v.apply(Keys.DB_CREATE)));
    }

    /** 会复制程序文件、写安装标记（其余操作只在已有安装上改配置）。 */
    public boolean installsProgram() {
        return this == INSTALL || this == ADD_NODES;
    }

    /** 基于已有部署的操作：需要当前的响应文件。 */
    public boolean isManagement() {
        return this != INSTALL;
    }

    public boolean isDatabase() {
        return this == CREATE_DATABASE || this == DROP_DATABASE || this == ALTER_DATABASE;
    }
}
