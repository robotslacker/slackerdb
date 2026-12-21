package org.slackerdb.dbserver.openapi;

import org.slackerdb.common.openapi.ApiDoc;

/** dbsyncer（/dbsyncer）的接口说明。能力关闭时只有 /dbsyncer/status，其余路由不出现。 */
final class SyncApiDocs {

    static final String TAG = "dbsyncer";

    private SyncApiDocs() {
    }

    private static final String ENVELOPE = """
            Responses use `{retCode, retMsg, data}`: `retCode` 0 on success; on errors it equals the HTTP \
            status (400, 404, 409, 503), except 500 and \"dbsyncer is stopping\" (503), which use -1.""";

    private static final String JOB = """
            {"name":"orders","description":null,"state":"STREAMING","phase":"CDC","mode":"snapshot_and_cdc",
             "appendOnly":false,"configHash":"9f2c","orphaned":false,
             "startedAt":"2026-12-21T09:00:00Z","stoppedAt":null,"uptimeSeconds":3600,
             "lastError":null,"lastFailedDdl":null,
             "source":{"name":"pg_main","type":"postgres"},
             "target":{"name":"local","catalog":"memory","schema":"main"},
             "checkpoint":{"type":"pg_lsn","value":"0/16B3748"},
             "lag":{"bytes":0,"seconds":1,"updatedAt":"2026-12-21T10:00:00Z"},
             "metrics":{"eventsRead":1200,"eventsApplied":1200,"inserts":1000,"updates":150,"deletes":50,
                        "batches":40,"lastCommitAt":"2026-12-21T10:00:00Z"},
             "tables":[{"source":"public.orders","target":"main.orders","snapshotDone":true,"snapshotRows":50000,"lastOp":"INSERT"}]}""";

    static void describe(ApiDoc doc) {
        String jobName = "Job name from the dbsyncer configuration.";
        doc.get("/dbsyncer/status", TAG, "dbsyncer summary")
                .description("When the capability is off, `data.enabled` is false and `data.reason` says why "
                        + "(cluster member, read-only instance, or `plugin-dbsyncer.config` not set); the other "
                        + "/dbsyncer routes then do not exist. " + ENVELOPE)
                .json(200, "Summary.", """
                        {"retCode":0,"retMsg":"OK","data":{"enabled":true,"contractVersion":1,
                         "configPath":"conf/dbsyncer.yaml","configHash":"9f2c","autoStart":true,"started":true,
                         "jobCount":2,"runningJobs":1}}""");
        doc.get("/dbsyncer/jobs", TAG, "Status of every job")
                .description("`state`: STOPPED, STARTING, SNAPSHOT, STREAMING, STOPPING, PAUSED, FAILED or "
                        + "COMPLETED. Computing the lag connects to the sources, so status requests are "
                        + "serialized; one that waits more than 5 seconds answers 503. " + ENVELOPE)
                .json(200, "Jobs.", "{\"retCode\":0,\"retMsg\":\"OK\",\"data\":{\"jobs\":[" + JOB + "]}}")
                .json(503, "Stopping, or another status request is running.", """
                        {"retCode":503,"retMsg":"another job status request is in progress; retry later"}""");
        doc.get("/dbsyncer/jobs/{name}", TAG, "Status of one job")
                .pathParam("name", jobName)
                .json(200, "Job status.", "{\"retCode\":0,\"retMsg\":\"OK\",\"data\":" + JOB + "}")
                .json(404, "Unknown job.", "{\"retCode\":404,\"retMsg\":\"job [orders] not found\"}")
                .json(503, "Another status request is running.", null);
        doc.get("/dbsyncer/jobs/{name}/runs", TAG, "Recent runs of a job")
                .description("Newest first.")
                .pathParam("name", jobName)
                .query("limit", "integer", false, "Number of runs (default 20, 1-200).")
                .json(200, "Runs.", """
                        {"retCode":0,"retMsg":"OK","data":{"job":"orders","runs":[{"runId":"r-1",
                         "startedAt":"2026-12-21T09:00:00Z","endedAt":null,"state":"STREAMING","error":null,
                         "rowsRead":1200,"rowsApplied":1200}]}}""")
                .json(400, "Bad limit.", null)
                .json(404, "Unknown job.", null);
        doc.post("/dbsyncer/jobs/{name}/start", TAG, "Start a job")
                .description("Asynchronous: answers 202 and the job moves on in the background. " + ENVELOPE)
                .pathParam("name", jobName)
                .optionalJsonBody("""
                        {"type":"object","properties":{"resync":{"type":"boolean","default":false,
                         "description":"Discard the checkpoint and copy the tables again."}}}""", "{\"resync\":false}")
                .json(202, "Accepted.", """
                        {"retCode":0,"retMsg":"Accepted","data":{"job":"orders","state":"STARTING","phase":"STARTING","lastError":null}}""")
                .json(404, "Unknown job.", null)
                .json(409, "Orphaned, stopping, or too many running jobs.", null)
                .json(503, "dbsyncer is stopping.", null);
        doc.post("/dbsyncer/jobs/{name}/stop", TAG, "Stop a job")
                .description("Answers 200 once stopped, or 202 while the job is still stopping (`wait=false` "
                        + "or the timeout passed). " + ENVELOPE)
                .pathParam("name", jobName)
                .optionalJsonBody("""
                        {"type":"object","properties":{
                          "wait":{"type":"boolean","default":true},
                          "timeoutMs":{"type":"integer","default":10000,"minimum":1000}}}""", "{\"wait\":true,\"timeoutMs\":10000}")
                .json(200, "Stopped.", "{\"retCode\":0,\"retMsg\":\"OK\",\"data\":{\"job\":\"orders\",\"state\":\"STOPPED\"}}")
                .json(202, "Still stopping.", null)
                .json(404, "Unknown job.", null);
        doc.post("/dbsyncer/validate", TAG, "Validate a configuration")
                .description("Validates `content` (YAML text) or, without it, the configured file.")
                .optionalJsonBody("""
                        {"type":"object","properties":{"content":{"type":"string","description":"dbsyncer YAML."}}}""",
                        "{\"content\":\"jobs: []\"}")
                .json(200, "Valid.", "{\"retCode\":0,\"retMsg\":\"OK\",\"data\":{\"valid\":true,\"errors\":[],\"warnings\":[]}}")
                .json(400, "Invalid configuration or JSON.", """
                        {"retCode":400,"retMsg":"invalid configuration","data":{"valid":false,
                         "errors":[{"path":"jobs[0].source","message":"unknown source"}],"warnings":[]}}""");
        doc.post("/dbsyncer/reload", TAG, "Reload the configuration file")
                .description("Re-reads the file and applies the differences to the jobs. " + ENVELOPE)
                .json(200, "Changes applied.", """
                        {"retCode":0,"retMsg":"OK","data":{"added":["customers"],"updated":[],"removed":[],
                         "staleRunning":[],"warnings":[],"configHash":"a71e"}}""")
                .json(400, "Configuration error.", null)
                .json(503, "dbsyncer is stopping.", null);
    }
}
