package org.slackerdb.installer.framework.response;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** 执行选项。 */
public class OptionsSpec {

    @Min(value = 1, message = "至少为 1")
    @Max(value = 64, message = "不能超过 64")
    @Doc("同时操作的节点数")
    private Integer parallelism = 4;

    public Integer getParallelism() {
        return parallelism;
    }

    public void setParallelism(Integer parallelism) {
        this.parallelism = parallelism;
    }
}
