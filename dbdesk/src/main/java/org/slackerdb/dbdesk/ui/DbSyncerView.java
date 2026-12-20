package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.dbsyncer.DbSyncerClient;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 数据同步（dbsyncer）：作业列表、详情与运行历史，启动 / 停止 / resync，校验与热加载配置。
 *
 * <p>集群下先说明同步在哪个节点上运行：主节点上显示作业；成员上没有 dbsyncer，只显示主节点是谁；
 * 选主期间显示同步暂停。每次刷新都重新查 {@code /cluster}，因为本节点随时可能换角色。</p>
 *
 * <p>所有操作都是"调接口 → 重新拉列表"，不做本地乐观更新。</p>
 */
@Route(value = "dbsyncer", layout = MainLayout.class)
public class DbSyncerView extends VerticalLayout {

    private static final int POLL_MS = 5_000;
    private static final int RUN_LIMIT = 20;

    private final Button refresh = new Button(I18n.t("common.refresh"));
    private final Checkbox autoRefresh = new Checkbox(I18n.t("dbsyncer.autoRefresh"), true);
    private final Button validate = new Button(I18n.t("dbsyncer.validate"));
    private final Button reload = new Button(I18n.t("dbsyncer.reload"));
    private final Span node = new Span();
    private final Span capability = new Span();
    private final Span message = new Span();
    private final Grid<DbSyncerClient.Job> grid = new Grid<>();
    private final VerticalLayout detail = new VerticalLayout();
    private final Span detailTitle = new Span();
    private final Div detailFields = new Div();
    private final Grid<DbSyncerClient.TableRow> tables = new Grid<>();
    private final Grid<DbSyncerClient.Run> runs = new Grid<>();

    private transient DbSyncerClient client;
    private String selectedJob;
    private boolean ready;
    private boolean loading;
    /** 刷新进行中又要求刷新（例如点选了另一个作业）：这次完成后再刷一次。 */
    private boolean refreshAgain;
    private boolean busy;
    private boolean detached;
    private boolean pollRegistered;
    /** 最近一次刷新得到的作业，行内按钮按作业名在这里找当前状态。 */
    private List<DbSyncerClient.Job> jobs = List.of();

    /** 一次刷新拿到的全部内容。 */
    private record Snapshot(DbSyncerClient.ClusterRole cluster, DbSyncerClient.Status status,
                            List<DbSyncerClient.Job> jobs, List<DbSyncerClient.Run> runs) {
    }

    public DbSyncerView() {
        setId("dbsyncer-view");
        setPadding(true);
        setSpacing(true);
        I18n.setTitle("nav.dbsyncer");

        H2 title = new H2(I18n.t("dbsyncer.title"));
        if (!ConnectionManager.current().hasInstanceManagement()) {
            Span guard = new Span(I18n.t("dbsyncer.guard"));
            guard.setId("dbsyncer-guard");
            add(title, guard);
            return;
        }
        ready = true;

        refresh.setId("dbsyncer-refresh");
        refresh.addClickListener(event -> refresh());
        autoRefresh.setId("dbsyncer-auto-refresh");
        autoRefresh.addValueChangeListener(event -> {
            getUI().ifPresent(ui -> ui.setPollInterval(event.getValue() ? POLL_MS : -1));
            if (event.getValue()) {
                refresh();
            }
        });
        validate.setId("dbsyncer-validate");
        validate.addClickListener(event -> validateConfig());
        reload.setId("dbsyncer-reload");
        reload.addClickListener(event -> confirmReload());

        node.setId("dbsyncer-node");
        node.getStyle().set("font-weight", "600");
        capability.setId("dbsyncer-capability");
        capability.getStyle().set("color", "var(--lumo-secondary-text-color)");
        message.setId("dbsyncer-message");

        configureGrid();
        configureDetail();

        add(title,
                new HorizontalLayout(refresh, autoRefresh, validate, reload),
                node,
                capability,
                message,
                grid,
                detail);
        setFlexGrow(1, grid);
        showCapability(false);
    }

    // ------------------------------------------------------------------ 布局

    private void configureGrid() {
        grid.setId("dbsyncer-grid");
        grid.setWidthFull();
        grid.setHeight("320px");
        grid.addColumn(DbSyncerClient.Job::name).setHeader(I18n.t("dbsyncer.column.name")).setAutoWidth(true);
        // 不用自动宽度：它只按首次显示的内容算，dbserver 重启后作业都是"已停止"，之后的"增量同步中"会被截断
        grid.addComponentColumn(job -> stateBadge(job.state()))
                .setHeader(I18n.t("dbsyncer.column.state")).setWidth("7em").setFlexGrow(0);
        grid.addColumn(DbSyncerClient.Job::mode).setHeader(I18n.t("dbsyncer.column.mode")).setAutoWidth(true);
        grid.addColumn(job -> job.sourceName() + (job.sourceType().isBlank() ? "" : " (" + job.sourceType() + ")"))
                .setHeader(I18n.t("dbsyncer.column.source")).setAutoWidth(true);
        grid.addColumn(job -> lagSecondsText(job.lagSeconds()))
                .setHeader(I18n.t("dbsyncer.column.lagSeconds")).setAutoWidth(true);
        grid.addColumn(job -> job.lagBytes() == null ? "—" : String.valueOf(job.lagBytes()))
                .setHeader(I18n.t("dbsyncer.column.lagBytes")).setAutoWidth(true);
        grid.addColumn(job -> job.eventsRead() + " / " + job.eventsApplied())
                .setHeader(I18n.t("dbsyncer.column.events")).setAutoWidth(true);
        grid.addColumn(job -> shorten(job.checkpointText(), 48))
                .setHeader(I18n.t("dbsyncer.column.checkpoint")).setWidth("200px").setFlexGrow(0);
        // 错误全文在详情和悬停提示里；这一列只给基础宽度、有空余再放宽，让 1440 宽的屏幕不用横向滚动就能看到操作列
        grid.addComponentColumn(this::errorCell).setHeader(I18n.t("dbsyncer.column.lastError"))
                .setWidth("120px").setFlexGrow(1);
        grid.addComponentColumn(this::actions).setHeader(I18n.t("dbsyncer.column.actions"))
                .setWidth("220px").setFlexGrow(0);
        grid.getElement().addEventListener(ACTION_EVENT, event -> onAction(
                        text(event.getEventData().get("event.detail.job")),
                        text(event.getEventData().get("event.detail.action"))))
                .addEventData("event.detail.job")
                .addEventData("event.detail.action");
        grid.addSelectionListener(event -> {
            // 刷新后重新选中是程序触发的，只有用户点选才换作业并拉它的运行历史
            if (!event.isFromClient()) {
                return;
            }
            selectedJob = event.getFirstSelectedItem().map(DbSyncerClient.Job::name).orElse(null);
            refresh();
        });
    }

    private void configureDetail() {
        detail.setId("dbsyncer-detail");
        detail.setPadding(false);
        detail.setVisible(false);
        detailTitle.getStyle().set("font-weight", "600");
        detailFields.setId("dbsyncer-detail-fields");
        detailFields.getStyle().set("display", "grid")
                .set("grid-template-columns", "max-content 1fr")
                .set("gap", "2px 16px")
                .set("font-size", "var(--lumo-font-size-s)");

        tables.setId("dbsyncer-tables");
        tables.setWidthFull();
        tables.setAllRowsVisible(true);
        tables.addColumn(DbSyncerClient.TableRow::source).setHeader(I18n.t("dbsyncer.table.source")).setAutoWidth(true);
        tables.addColumn(DbSyncerClient.TableRow::target).setHeader(I18n.t("dbsyncer.table.target")).setAutoWidth(true);
        tables.addColumn(row -> row.snapshotDone() ? I18n.t("dbsyncer.table.snapshotDone", row.snapshotRows())
                        : I18n.t("dbsyncer.table.snapshotPending"))
                .setHeader(I18n.t("dbsyncer.table.snapshot")).setAutoWidth(true);
        tables.addColumn(DbSyncerClient.TableRow::lastOp).setHeader(I18n.t("dbsyncer.table.lastOp")).setAutoWidth(true);

        runs.setId("dbsyncer-runs");
        runs.setWidthFull();
        runs.setAllRowsVisible(true);
        runs.addColumn(DbSyncerClient.Run::startedAt).setHeader(I18n.t("dbsyncer.run.startedAt")).setAutoWidth(true);
        runs.addColumn(DbSyncerClient.Run::endedAt).setHeader(I18n.t("dbsyncer.run.endedAt")).setAutoWidth(true);
        runs.addComponentColumn(run -> stateBadge(run.state()))
                .setHeader(I18n.t("dbsyncer.column.state")).setAutoWidth(true);
        runs.addColumn(run -> run.rowsRead() + " / " + run.rowsApplied())
                .setHeader(I18n.t("dbsyncer.run.rows")).setAutoWidth(true);
        runs.addColumn(run -> shorten(run.error(), 120)).setHeader(I18n.t("dbsyncer.column.lastError"))
                .setFlexGrow(1);

        detail.add(detailTitle, detailFields,
                new H3(I18n.t("dbsyncer.detail.tables")), tables,
                new H3(I18n.t("dbsyncer.detail.runs")), runs);
    }

    /**
     * 行内按钮不挂服务端点击监听：每次刷新 {@code grid.setItems} 都会重建这些按钮，浏览器里还显示着的旧按钮
     * 在服务端已经不存在，点它的事件会被丢掉（点选一行后马上点"停止"、或恰好赶上每 5 秒的刷新时就会这样）。
     * 改为由按钮在浏览器里发出一个带作业名的事件，冒泡到表格上，由表格的监听器按作业名处理。
     */
    private static final String ACTION_EVENT = "dbsyncer-action";

    private static Button actionButton(String text, DbSyncerClient.Job job, String action) {
        Button button = new Button(text);
        button.setId("dbsyncer-" + action + "-" + job.name());
        button.getElement().setAttribute("data-job", job.name());
        button.getElement().setAttribute("data-action", action);
        button.getElement().setAttribute("onclick", "this.dispatchEvent(new CustomEvent('" + ACTION_EVENT
                + "', {bubbles: true, composed: true,"
                + " detail: {job: this.dataset.job, action: this.dataset.action}}))");
        return button;
    }

    private static String text(tools.jackson.databind.JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }

    private void onAction(String jobName, String action) {
        if (busy || jobName == null) {
            return;
        }
        DbSyncerClient.Job job = jobs.stream().filter(item -> item.name().equals(jobName)).findFirst().orElse(null);
        if (job == null) {
            return;
        }
        switch (action == null ? "" : action) {
            case "start" -> start(job, false);
            case "stop" -> stop(job);
            case "resync" -> confirmResync(job);
            default -> { }
        }
    }

    private HorizontalLayout actions(DbSyncerClient.Job job) {
        Button start = actionButton(I18n.t("dbsyncer.start"), job, "start");
        start.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
        start.setEnabled(!job.running() && !job.orphaned() && !busy);

        Button stop = actionButton(I18n.t("dbsyncer.stop"), job, "stop");
        stop.addThemeVariants(ButtonVariant.LUMO_SMALL);
        stop.setEnabled(job.running() && !"STOPPING".equals(job.state()) && !busy);

        Button resync = actionButton(I18n.t("dbsyncer.resync"), job, "resync");
        resync.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR);
        resync.setEnabled(!job.running() && !job.orphaned() && !busy);

        HorizontalLayout layout = new HorizontalLayout(start, stop, resync);
        layout.setSpacing(true);
        layout.setPadding(false);
        return layout;
    }

    private Span errorCell(DbSyncerClient.Job job) {
        String text = !job.lastError().isBlank() ? job.lastError() : job.lastFailedDdl();
        Span span = new Span(shorten(text, 80));
        span.setTitle(text);
        span.getStyle().set("color", "var(--lumo-error-text-color)");
        return span;
    }

    private static Span stateBadge(String state) {
        Span badge = new Span(stateText(state));
        badge.getStyle().set("font-weight", "600");
        badge.getStyle().set("color", switch (state == null ? "" : state) {
            case "STREAMING", "SNAPSHOT", "RUNNING", "COMPLETED" -> "var(--lumo-success-text-color)";
            case "STARTING", "STOPPING", "PAUSED" -> "#f9a825";
            case "STOPPED" -> "var(--lumo-secondary-text-color)";
            default -> "var(--lumo-error-text-color)";
        });
        return badge;
    }

    private static String stateText(String state) {
        return switch (state == null ? "" : state) {
            case "STOPPED" -> I18n.t("dbsyncer.state.stopped");
            case "STARTING" -> I18n.t("dbsyncer.state.starting");
            case "SNAPSHOT" -> I18n.t("dbsyncer.state.snapshot");
            case "STREAMING" -> I18n.t("dbsyncer.state.streaming");
            case "STOPPING" -> I18n.t("dbsyncer.state.stopping");
            case "PAUSED" -> I18n.t("dbsyncer.state.paused");
            case "FAILED" -> I18n.t("dbsyncer.state.failed");
            case "COMPLETED" -> I18n.t("dbsyncer.state.completed");
            // 运行历史里的一次运行：结束前是 RUNNING，结束时记作业的最终状态
            case "RUNNING" -> I18n.t("dbsyncer.state.running");
            default -> state == null || state.isBlank() ? "—" : state;
        };
    }

    private static String lagSecondsText(Long seconds) {
        if (seconds == null) {
            return "—";
        }
        return seconds < 60 ? I18n.t("dbsyncer.lag.seconds", seconds)
                : I18n.t("dbsyncer.lag.minutes", seconds / 60, seconds % 60);
    }

    private static String shorten(String text, int max) {
        if (text == null) {
            return "";
        }
        String single = text.replace('\n', ' ');
        return single.length() <= max ? single : single.substring(0, max - 1) + "…";
    }

    // ------------------------------------------------------------------ 刷新

    private void refresh() {
        if (!ready) {
            return;
        }
        if (loading || busy) {
            refreshAgain = true;
            return;
        }
        refreshAgain = false;
        loading = true;
        updateControls();
        DbSyncerClient api = client();
        String job = selectedJob;
        CompletableFuture.supplyAsync(() -> {
            try {
                DbSyncerClient.ClusterRole cluster = api.cluster();
                DbSyncerClient.Status status = api.status();
                List<DbSyncerClient.Job> jobs = status.enabled() ? api.jobs() : List.of();
                List<DbSyncerClient.Run> history = status.enabled() && job != null
                        && jobs.stream().anyMatch(item -> item.name().equals(job))
                        ? api.runs(job, RUN_LIMIT) : List.of();
                return new Snapshot(cluster, status, jobs, history);
            } catch (DbSyncerClient.DbSyncerException e) {
                throw new CompletionException(e);
            }
        }).whenComplete((snapshot, error) -> {
            UI ui = getUI().orElse(null);
            if (ui == null || detached) {
                return;
            }
            ui.access(() -> {
                loading = false;
                if (error != null) {
                    node.setText("");
                    capability.setText("");
                    setMessage(I18n.t("dbsyncer.error.loadFailed", I18n.message(unwrap(error))), true);
                } else {
                    apply(snapshot);
                }
                updateControls();
                if (refreshAgain) {
                    refresh();
                }
            });
        });
    }

    private void apply(Snapshot snapshot) {
        node.setText(nodeText(snapshot.cluster()));
        DbSyncerClient.Status status = snapshot.status();
        if (!status.enabled()) {
            capability.setText(I18n.t("dbsyncer.capability.disabled", status.reason()));
            showCapability(false);
            return;
        }
        capability.setText(I18n.t("dbsyncer.capability.enabled", status.jobCount(), status.runningJobs(),
                status.configPath()));
        showCapability(true);
        jobs = snapshot.jobs();
        grid.setItems(jobs);
        DbSyncerClient.Job selected = snapshot.jobs().stream()
                .filter(job -> job.name().equals(selectedJob)).findFirst().orElse(null);
        if (selected == null) {
            selectedJob = null;
            detail.setVisible(false);
            return;
        }
        grid.select(selected);
        showDetail(selected, snapshot.runs());
    }

    private static String nodeText(DbSyncerClient.ClusterRole cluster) {
        if (!cluster.cluster()) {
            return I18n.t("dbsyncer.node.single");
        }
        if (cluster.primary()) {
            return I18n.t("dbsyncer.node.primary", cluster.node(), cluster.term());
        }
        if (cluster.electing()) {
            return I18n.t("dbsyncer.node.electing", cluster.node());
        }
        return I18n.t("dbsyncer.node.member", cluster.node(), cluster.primaryNode(), cluster.primaryAddress());
    }

    private void showCapability(boolean enabled) {
        grid.setVisible(enabled);
        validate.setVisible(enabled);
        reload.setVisible(enabled);
        if (!enabled) {
            detail.setVisible(false);
        }
    }

    private void showDetail(DbSyncerClient.Job job, List<DbSyncerClient.Run> history) {
        detail.setVisible(true);
        detailTitle.setText(I18n.t("dbsyncer.detail.title", job.name()));
        detailFields.removeAll();
        field("description", "dbsyncer.detail.description", job.description());
        field("target", "dbsyncer.detail.target", job.targetCatalog() + "." + job.targetSchema());
        field("startedAt", "dbsyncer.detail.startedAt", job.startedAt());
        field("stoppedAt", "dbsyncer.detail.stoppedAt", job.stoppedAt());
        field("uptime", "dbsyncer.detail.uptime", String.valueOf(job.uptimeSeconds()));
        field("checkpoint", "dbsyncer.detail.checkpoint", job.checkpointValue());
        boolean mysql = "mysql".equalsIgnoreCase(job.sourceType());
        if (mysql) {
            // GTID 只有 MySQL 有；PostgreSQL 的位点就是 LSN
            field("gtidSet", "dbsyncer.detail.gtidSet", job.gtidSet());
        }
        field("changes", "dbsyncer.detail.changes", I18n.t("dbsyncer.detail.changesValue", job.inserts(), job.updates(), job.deletes(),
                job.batches()));
        field("lastCommitAt", "dbsyncer.detail.lastCommitAt", job.lastCommitAt());
        if (mysql) {
            // 失败的 DDL 语句来自 binlog；PostgreSQL 的流里没有 DDL，结构变化的原因在最近错误里
            field("lastFailedDdl", "dbsyncer.detail.lastFailedDdl", job.lastFailedDdl());
        }
        field("lastError", "dbsyncer.detail.lastError", job.lastError());
        tables.setItems(job.tables());
        runs.setItems(history);
    }

    private void field(String id, String labelKey, String value) {
        Span label = new Span(I18n.t(labelKey));
        label.getStyle().set("color", "var(--lumo-secondary-text-color)");
        Span text = new Span(value == null || value.isBlank() ? "—" : value);
        text.setId("dbsyncer-detail-" + id);
        text.getStyle().set("white-space", "pre-wrap").set("word-break", "break-all");
        detailFields.add(label, text);
    }

    private void updateControls() {
        refresh.setEnabled(!loading && !busy);
        validate.setEnabled(!busy);
        reload.setEnabled(!busy);
    }

    private void setMessage(String text, boolean error) {
        message.setText(text);
        message.getStyle().set("color", error
                ? "var(--lumo-error-text-color)"
                : "var(--lumo-success-text-color)");
    }

    // ------------------------------------------------------------------ 操作

    private void start(DbSyncerClient.Job job, boolean resync) {
        DbSyncerClient api = client();
        run(() -> api.start(job.name(), resync),
                state -> I18n.t(resync ? "dbsyncer.resynced" : "dbsyncer.started", job.name(), stateText(state)));
    }

    private void stop(DbSyncerClient.Job job) {
        DbSyncerClient api = client();
        run(() -> api.stop(job.name()), state -> I18n.t("dbsyncer.stopped", job.name(), stateText(state)));
    }

    private void confirmResync(DbSyncerClient.Job job) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setId("dbsyncer-resync-dialog");
        dialog.setHeader(I18n.t("dbsyncer.confirm.resync.title", job.name()));
        // 快照对源库的影响因源库而异：MySQL 短暂持有 FTWRL，PostgreSQL 多建一个临时复制槽、等进行中的事务结束
        String sourceNote = switch (job.sourceType().toLowerCase(java.util.Locale.ROOT)) {
            case "mysql" -> I18n.t("dbsyncer.confirm.resync.mysql");
            case "postgres" -> I18n.t("dbsyncer.confirm.resync.postgres");
            default -> "";
        };
        dialog.setText(I18n.t("dbsyncer.confirm.resync.body") + (sourceNote.isEmpty() ? "" : " " + sourceNote));
        dialog.setCancelable(true);
        dialog.setCancelText(I18n.t("common.cancel"));
        dialog.setConfirmButton(confirmButton(dialog, I18n.t("dbsyncer.resync"), true, () -> start(job, true)));
        dialog.open();
    }

    private void confirmReload() {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setId("dbsyncer-reload-dialog");
        dialog.setHeader(I18n.t("dbsyncer.confirm.reload.title"));
        dialog.setText(I18n.t("dbsyncer.confirm.reload.body"));
        dialog.setCancelable(true);
        dialog.setCancelText(I18n.t("common.cancel"));
        dialog.setConfirmButton(confirmButton(dialog, I18n.t("dbsyncer.reload"), false, () -> {
            DbSyncerClient api = client();
            run(api::reload, result -> I18n.t("dbsyncer.reloaded",
                    list(result.added()), list(result.updated()), list(result.removed()),
                    list(result.staleRunning()), list(result.warnings())));
        }));
        dialog.open();
    }

    /**
     * 确认对话框的确认按钮。默认按钮的文字会换行：正文较长时对话框把它挤成两行（"重新/同步"），
     * 而对话框的宽度设置在 Aura 主题下不起作用；自建按钮并禁止换行。
     */
    private static Button confirmButton(ConfirmDialog dialog, String text, boolean danger, Runnable action) {
        Button button = new Button(text, event -> {
            dialog.close();
            action.run();
        });
        button.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        if (danger) {
            button.addThemeVariants(ButtonVariant.LUMO_ERROR);
        }
        button.getStyle().set("white-space", "nowrap");
        return button;
    }

    private void validateConfig() {
        DbSyncerClient api = client();
        run(api::validate, result -> result.valid()
                ? I18n.t("dbsyncer.validated")
                : I18n.t("dbsyncer.invalid", String.join("; ", result.errors())));
    }

    private static String list(List<String> values) {
        return values.isEmpty() ? "—" : String.join(", ", values);
    }

    /** 后台执行一个操作，完成后显示结果并刷新列表。 */
    private <T> void run(Callable<T> action, java.util.function.Function<T, String> success) {
        if (busy) {
            return;
        }
        busy = true;
        updateControls();
        grid.getDataProvider().refreshAll();
        setMessage(I18n.t("dbsyncer.working"), false);
        CompletableFuture.supplyAsync(() -> {
            try {
                return action.call();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }).whenComplete((result, error) -> {
            UI ui = getUI().orElse(null);
            if (ui == null || detached) {
                return;
            }
            ui.access(() -> {
                busy = false;
                if (error != null) {
                    setMessage(I18n.t("dbsyncer.error.actionFailed", I18n.message(unwrap(error))), true);
                } else {
                    String text = success.apply(result);
                    boolean invalid = result instanceof DbSyncerClient.Validation validation && !validation.valid();
                    setMessage(text, invalid);
                }
                updateControls();
                refresh();
            });
        });
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private DbSyncerClient client() {
        if (client == null) {
            client = new DbSyncerClient(ConnectionManager.current().managementUrl());
        }
        return client;
    }

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onAttach(com.vaadin.flow.component.AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        if (!ready) {
            return;
        }
        detached = false;
        getUI().ifPresent(ui -> {
            if (autoRefresh.getValue()) {
                ui.setPollInterval(POLL_MS);
            }
            if (!pollRegistered) {
                ui.addPollListener(event -> {
                    if (autoRefresh.getValue() && !busy && !loading) {
                        refresh();
                    }
                });
                pollRegistered = true;
            }
        });
        refresh();
    }

    @Override
    protected void onDetach(com.vaadin.flow.component.DetachEvent detachEvent) {
        detached = true;
        getUI().ifPresent(ui -> ui.setPollInterval(-1));
        if (client != null) {
            client.close();
            client = null;
        }
        super.onDetach(detachEvent);
    }

    /** 测试/排错：当前选中的作业。 */
    public String selectedJob() {
        return Objects.requireNonNullElse(selectedJob, "");
    }
}
