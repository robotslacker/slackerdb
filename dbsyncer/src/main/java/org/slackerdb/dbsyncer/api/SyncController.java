package org.slackerdb.dbsyncer.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.javalin.Javalin;
import io.javalin.http.Context;
import org.slackerdb.dbsyncer.DbSyncerConfigException;
import org.slackerdb.dbsyncer.DbSyncerModule;
import org.slackerdb.dbsyncer.config.SyncConfigLoader;
import org.slackerdb.dbsyncer.engine.JobManager;
import org.slackerdb.dbsyncer.engine.JobRuntime;
import org.slackerdb.dbsyncer.engine.JobState;
import org.slf4j.Logger;

import java.util.List;
import java.util.Map;

/**
 * /dbsyncer/* REST 路由。内网使用，不做鉴权。
 */
public final class SyncController {

    private final DbSyncerModule module;
    private final Javalin app;
    private final Logger logger;
    private boolean registered;

    public SyncController(DbSyncerModule module, Javalin app, Logger logger) {
        this.module = module;
        this.app = app;
        this.logger = logger;
    }

    public void registerRoutes() {
        if (registered) {
            return;
        }
        registered = true;
        app.unsafe.routes.get("/dbsyncer/status", this::status);
        app.unsafe.routes.get("/dbsyncer/jobs", this::listJobs);
        app.unsafe.routes.get("/dbsyncer/jobs/{name}", this::getJob);
        app.unsafe.routes.post("/dbsyncer/jobs/{name}/start", this::startJob);
        app.unsafe.routes.post("/dbsyncer/jobs/{name}/stop", this::stopJob);
        app.unsafe.routes.post("/dbsyncer/jobs/{name}/restart", this::restartJob);
        app.unsafe.routes.post("/dbsyncer/jobs/{name}/resync", this::resync);
        app.unsafe.routes.post("/dbsyncer/jobs/{name}/checkpoint/reset", this::resetCheckpoint);
        app.unsafe.routes.post("/dbsyncer/validate", this::validate);
        app.unsafe.routes.post("/dbsyncer/reload", this::reload);
    }

    private void status(Context ctx) {
        ok(ctx, module.status());
    }

    private void listJobs(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        JSONArray jobs = new JSONArray();
        for (JobRuntime runtime : module.jobs()) {
            jobs.add(runtime.status());
        }
        JSONObject data = new JSONObject();
        data.put("jobs", jobs);
        ok(ctx, data);
    }

    private void getJob(Context ctx) {
        JobRuntime runtime = module.jobManager().job(ctx.pathParam("name"));
        if (runtime == null) {
            notFound(ctx, "job [" + ctx.pathParam("name") + "] not found");
            return;
        }
        ok(ctx, runtime.status());
    }

    private void startJob(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        JSONObject body = body(ctx);
        if (body == null) {
            return;
        }
        JobRuntime runtime = module.jobManager().job(ctx.pathParam("name"));
        if (runtime == null) {
            notFound(ctx, "job [" + ctx.pathParam("name") + "] not found");
            return;
        }
        if (runtime.orphaned()) {
            conflict(ctx, "job [" + runtime.name() + "] is orphaned; reload its definition first");
            return;
        }
        try {
            boolean wait = bool(body, "wait", true);
            long timeout = Math.max(1000, longValue(body, "timeoutMs", 10_000));
            JobState state = module.jobManager().start(runtime.name(), wait, timeout);
            JSONObject data = new JSONObject();
            data.put("job", runtime.name());
            data.put("state", state.name());
            data.put("phase", state == JobState.STREAMING ? "CDC" : state.name());
            data.put("lastError", runtime.lastError());
            if (state == JobState.STARTING || state == JobState.RETRYING || state == JobState.STOPPING) {
                ctx.status(202).json(envelope(0, "Accepted", data));
            } else {
                ok(ctx, data);
            }
        } catch (IllegalStateException e) {
            conflict(ctx, e.getMessage());
        } catch (Exception e) {
            internal(ctx, e);
        }
    }

    private void stopJob(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        JSONObject body = body(ctx);
        if (body == null) {
            return;
        }
        JobRuntime runtime = module.jobManager().job(ctx.pathParam("name"));
        if (runtime == null) {
            notFound(ctx, "job [" + ctx.pathParam("name") + "] not found");
            return;
        }
        try {
            boolean wait = bool(body, "wait", true);
            long timeout = Math.max(1000, longValue(body, "timeoutMs", 10_000));
            JobState state = module.jobManager().stop(runtime.name(), wait, timeout);
            JSONObject data = new JSONObject();
            data.put("job", runtime.name());
            data.put("state", state.name());
            if (state == JobState.STOPPING) {
                ctx.status(202).json(envelope(0, "Accepted", data));
            } else {
                ok(ctx, data);
            }
        } catch (Exception e) {
            internal(ctx, e);
        }
    }

    private void restartJob(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        JSONObject body = body(ctx);
        if (body == null) {
            return;
        }
        JobRuntime runtime = module.jobManager().job(ctx.pathParam("name"));
        if (runtime == null) {
            notFound(ctx, "job [" + ctx.pathParam("name") + "] not found");
            return;
        }
        try {
            boolean wait = bool(body, "wait", true);
            long timeout = Math.max(1000, longValue(body, "timeoutMs", 15_000));
            JobState state = module.jobManager().restart(runtime.name(), wait, timeout);
            JSONObject data = new JSONObject();
            data.put("job", runtime.name());
            data.put("state", state.name());
            ok(ctx, data);
        } catch (Exception e) {
            internal(ctx, e);
        }
    }

    private void resync(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        JSONObject body = body(ctx);
        if (body == null) {
            return;
        }
        JobRuntime runtime = module.jobManager().job(ctx.pathParam("name"));
        if (runtime == null) {
            notFound(ctx, "job [" + ctx.pathParam("name") + "] not found");
            return;
        }
        if (!runtime.name().equals(body.getString("confirm"))) {
            badRequest(ctx, "confirm must equal the job name [" + runtime.name() + "]");
            return;
        }
        try {
            module.jobManager().resync(runtime.name(), Math.max(5000, longValue(body, "timeoutMs", 15_000)));
            JSONObject data = new JSONObject();
            data.put("job", runtime.name());
            data.put("state", runtime.state().name());
            ctx.status(202).json(envelope(0, "Accepted", data));
        } catch (IllegalStateException e) {
            conflict(ctx, e.getMessage());
        } catch (Exception e) {
            internal(ctx, e);
        }
    }

    private void resetCheckpoint(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        JSONObject body = body(ctx);
        if (body == null) {
            return;
        }
        JobRuntime runtime = module.jobManager().job(ctx.pathParam("name"));
        if (runtime == null) {
            notFound(ctx, "job [" + ctx.pathParam("name") + "] not found");
            return;
        }
        if (!runtime.name().equals(body.getString("confirm"))) {
            badRequest(ctx, "confirm must equal the job name [" + runtime.name() + "]");
            return;
        }
        try {
            module.jobManager().resetCheckpoint(runtime.name());
            JSONObject data = new JSONObject();
            data.put("job", runtime.name());
            data.put("state", runtime.state().name());
            ok(ctx, data);
        } catch (IllegalStateException e) {
            conflict(ctx, e.getMessage());
        } catch (Exception e) {
            internal(ctx, e);
        }
    }

    private void validate(Context ctx) {
        JSONObject body = body(ctx);
        if (body == null) {
            return;
        }
        String content = body.getString("content");
        JSONObject data = new JSONObject();
        try {
            if (content != null) {
                SyncConfigLoader.loadText(content, "inline");
            } else {
                SyncConfigLoader.load(module.configPath());
            }
            data.put("valid", true);
            data.put("errors", new JSONArray());
            data.put("warnings", new JSONArray());
            ok(ctx, data);
        } catch (DbSyncerConfigException e) {
            JSONObject error = new JSONObject();
            error.put("path", e.path());
            error.put("message", e.getMessage());
            JSONArray errors = new JSONArray();
            errors.add(error);
            data.put("valid", false);
            data.put("errors", errors);
            data.put("warnings", new JSONArray());
            ok(ctx, data);
        }
    }

    private void reload(Context ctx) {
        if (controlUnavailable(ctx)) {
            return;
        }
        try {
            JobManager.ReloadResult result = module.reload();
            JSONObject data = new JSONObject();
            data.put("added", result.added());
            data.put("updated", result.updated());
            data.put("removed", result.removed());
            data.put("staleRunning", result.staleRunning());
            data.put("warnings", result.warnings());
            data.put("configHash", module.configHash());
            ok(ctx, data);
        } catch (DbSyncerConfigException e) {
            badRequest(ctx, e.getMessage());
        } catch (Exception e) {
            internal(ctx, e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private boolean controlUnavailable(Context ctx) {
        if (module.isStopping()) {
            ctx.status(503).json(envelope(-1, "dbsyncer is stopping", null));
            return true;
        }
        return false;
    }

    private JSONObject body(Context ctx) {
        String text = ctx.body();
        if (text == null || text.isBlank()) {
            return new JSONObject();
        }
        try {
            JSONObject object = JSONObject.parseObject(text);
            return object == null ? new JSONObject() : object;
        } catch (Exception e) {
            badRequest(ctx, "invalid JSON body: " + e.getMessage());
            return null;
        }
    }

    private static boolean bool(JSONObject body, String key, boolean fallback) {
        Boolean value = body.getBoolean(key);
        return value == null ? fallback : value;
    }

    private static long longValue(JSONObject body, String key, long fallback) {
        Long value = body.getLong(key);
        return value == null ? fallback : value;
    }

    private static int queryInt(Context ctx, String name, int fallback) {
        String value = ctx.queryParam(name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void ok(Context ctx, Object data) {
        ctx.json(envelope(0, "OK", data));
    }

    private static void notFound(Context ctx, String message) {
        ctx.status(404).json(envelope(404, message, null));
    }

    private static void conflict(Context ctx, String message) {
        ctx.status(409).json(envelope(409, message, null));
    }

    private static void badRequest(Context ctx, String message) {
        ctx.status(400).json(envelope(400, message, null));
    }

    private static void internal(Context ctx, Exception e) {
        ctx.status(500).json(envelope(-1, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                null));
    }

    private static JSONObject envelope(int retCode, String retMsg, Object data) {
        JSONObject object = new JSONObject();
        object.put("retCode", retCode);
        object.put("retMsg", retMsg);
        if (data != null) {
            object.put("data", data);
        }
        return object;
    }
}
