package org.slackerdb.dbsyncer.engine;

import org.slackerdb.dbsyncer.config.ConfigFingerprint;
import org.slackerdb.dbsyncer.config.SyncConfig;
import org.slackerdb.dbsyncer.state.SyncStateStore;
import org.slackerdb.dbsyncer.target.DuckDbTarget;
import org.slackerdb.dbsyncer.target.DuckDbWriter;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 作业注册表与启停编排。 */
public final class JobManager {

    private SyncConfig config;
    private final DuckDbTarget target;
    private final SyncStateStore stateStore;
    private final DuckDbWriter writer;
    private final Logger logger;
    private final int maxJobs;
    private final Map<String, JobRuntime> runtimes = new LinkedHashMap<>();

    public JobManager(SyncConfig config, DuckDbTarget target, SyncStateStore stateStore,
                      DuckDbWriter writer, Logger logger, int maxJobs) {
        this.config = config;
        this.target = target;
        this.stateStore = stateStore;
        this.writer = writer;
        this.logger = logger;
        this.maxJobs = maxJobs;
        rebuild(config);
    }

    private void rebuild(SyncConfig config) {
        runtimes.clear();
        for (SyncConfig.JobConfig job : config.jobs) {
            runtimes.put(job.name, new JobRuntime(config, job, ConfigFingerprint.of(config, job),
                    target, stateStore, writer, logger));
        }
    }

    public SyncConfig config() {
        return config;
    }

    public List<JobRuntime> jobs() {
        return new ArrayList<>(runtimes.values());
    }

    public JobRuntime job(String name) {
        return runtimes.get(name);
    }

    public JobRuntime require(String name) {
        JobRuntime runtime = runtimes.get(name);
        if (runtime == null) {
            throw new IllegalArgumentException("job [" + name + "] not found");
        }
        return runtime;
    }

    public JobState start(String name, boolean wait, long timeoutMs) {
        JobRuntime runtime = require(name);
        if (runtime.orphaned()) {
            throw new IllegalStateException("job [" + name + "] is orphaned; reload its definition first");
        }
        if (runtime.state() == JobState.STOPPING) {
            throw new IllegalStateException("job [" + name + "] is STOPPING");
        }
        if (!runtime.state().isRunning() && runningCount() >= maxJobs) {
            throw new IllegalStateException("too many running jobs (maxJobs=" + maxJobs + ")");
        }
        return runtime.start(wait, timeoutMs);
    }

    public JobState stop(String name, boolean wait, long timeoutMs) {
        return require(name).stop(wait, timeoutMs);
    }

    public JobState restart(String name, boolean wait, long timeoutMs) {
        JobRuntime runtime = require(name);
        runtime.stop(true, Math.max(5000, timeoutMs));
        return runtime.start(wait, timeoutMs);
    }

    public void resync(String name, long timeoutMs) {
        require(name).resync(timeoutMs);
    }

    public void resetCheckpoint(String name) {
        require(name).resetCheckpoint();
    }

    public void startAutoStart() {
        for (JobRuntime runtime : runtimes.values()) {
            if (runtime.job().autoStart && !runtime.orphaned()) {
                try {
                    runtime.start(false, 0);
                } catch (Exception e) {
                    logger.error("[DBSYNCER][{}] autoStart failed: {}", runtime.name(), e.getMessage(), e);
                }
            }
        }
    }

    public void stopAll(long timeoutMs) {
        for (JobRuntime runtime : runtimes.values()) {
            try {
                runtime.stop(true, timeoutMs);
            } catch (Exception e) {
                logger.warn("[DBSYNCER][{}] stop failed: {}", runtime.name(), e.getMessage());
            }
        }
    }

    private long runningCount() {
        return runtimes.values().stream().filter(runtime -> runtime.state().isRunning()).count();
    }

    /**
     * 热加载：运行中的作业继续旧定义并记录提示；停止的作业直接换新定义；
     * 被删除但仍在运行的作业标记 orphaned。
     */
    public ReloadResult reload(SyncConfig newConfig) {
        Map<String, JobRuntime> next = new LinkedHashMap<>();
        List<String> added = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> staleRunning = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (SyncConfig.JobConfig job : newConfig.jobs) {
            String hash = ConfigFingerprint.of(newConfig, job);
            JobRuntime existing = runtimes.get(job.name);
            if (existing == null) {
                next.put(job.name, new JobRuntime(newConfig, job, hash, target, stateStore, writer, logger));
                added.add(job.name);
                continue;
            }
            if (existing.configHash().equals(hash)) {
                next.put(job.name, existing);
                continue;
            }
            if (existing.state().isRunning()) {
                next.put(job.name, existing);
                staleRunning.add(job.name);
                warnings.add("job [" + job.name + "] is running; reload skipped, definition unchanged");
            } else {
                existing.replaceDefinition(newConfig, job, hash);
                next.put(job.name, existing);
                updated.add(job.name);
            }
        }

        for (Map.Entry<String, JobRuntime> entry : runtimes.entrySet()) {
            if (next.containsKey(entry.getKey())) {
                continue;
            }
            JobRuntime old = entry.getValue();
            if (old.state().isRunning()) {
                old.markOrphaned();
                next.put(entry.getKey(), old);
                warnings.add("job [" + entry.getKey() + "] was removed; it keeps running until stopped");
            } else {
                removed.add(entry.getKey());
            }
        }

        this.config = newConfig;
        runtimes.clear();
        runtimes.putAll(next);
        return new ReloadResult(added, updated, removed, staleRunning, warnings);
    }

    public record ReloadResult(List<String> added, List<String> updated, List<String> removed,
                               List<String> staleRunning, List<String> warnings) {
    }


}
