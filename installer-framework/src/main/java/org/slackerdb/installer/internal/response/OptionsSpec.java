package org.slackerdb.installer.internal.response;


/** 执行选项。 */
public class OptionsSpec {

    private Integer parallelism = 4;

    public Integer getParallelism() {
        return parallelism;
    }

    public void setParallelism(Integer parallelism) {
        this.parallelism = parallelism;
    }
}
