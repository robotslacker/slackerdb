package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.server.streams.DownloadHandler;
import org.slackerdb.dbdesk.access.sql.JdbcSqlExecutor;
import org.slackerdb.dbdesk.access.sql.ResultExporter;
import org.slackerdb.dbdesk.access.sql.StatementResult;
import org.slackerdb.dbdesk.jsbridge.SqlEditor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 一个查询面板 = 编辑器 + 执行/取消 + 结果网格。工作台的"标签页"就是若干这个面板。
 *
 * <p><b>线程模型</b>（写错就会死锁或界面不刷新，所以写清楚）：</p>
 * <ul>
 *   <li>执行放到 {@link CompletableFuture} 的线程池里，**不占 UI 锁**；</li>
 *   <li>结果回填统一走 {@code ui.access(...)} —— Vaadin 只允许持锁线程改组件树；</li>
 *   <li>取消从 UI 线程直接调 {@code executor.cancel()}，它只碰 volatile 的 Statement。</li>
 * </ul>
 *
 * <p><b>显示策略</b>：多语句只渲染**最后一条有结果集的语句**（前面的结果在状态行里报条数）。
 * 这是 M1 的取舍 —— 结果集分页签属于 P1 后续，不在这里堆。</p>
 */
public class QueryPanel extends VerticalLayout {

    private static final int MAX_ROWS = 1_000;

    private final SqlEditor editor;
    private final Button run = new Button("执行");
    private final Button cancel = new Button("取消");
    private final Button exportCsv = new Button("导出 CSV");
    private final Button exportJson = new Button("导出 JSON");
    private final Span status = new Span("就绪");
    private final Span exportStatus = new Span("导出：未执行");
    private final HorizontalLayout exportLinks = new HorizontalLayout();
    private final Grid<List<Object>> grid = new Grid<>();

    private final String jdbcUrl;
    private final String idSuffix;
    private transient JdbcSqlExecutor executor;
    /** 最近一次渲染到网格的查询语句；导出拿它重跑并流式写盘（界面上的行是截断/限量的）。 */
    private String lastQuerySql;

    public QueryPanel(String jdbcUrl, String initialSql) {
        this(jdbcUrl, initialSql, "");
    }

    /**
     * @param idSuffix 多标签时给 DOM id 加后缀（第一个标签用空串，保证既有选择器稳定）
     */
    public QueryPanel(String jdbcUrl, String initialSql, String idSuffix) {
        this.jdbcUrl = jdbcUrl;
        this.idSuffix = idSuffix;
        setSizeFull();
        setPadding(false);
        setSpacing(true);

        editor = new SqlEditor(initialSql);
        editor.setId("sql-editor" + idSuffix);
        editor.setWidthFull();
        editor.setHeight("200px");
        editor.addRunListener(event -> execute());

        run.setId("run-button" + idSuffix);
        run.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        run.addClickListener(event -> execute());

        cancel.setId("cancel-button" + idSuffix);
        cancel.setEnabled(false);
        cancel.addClickListener(event -> cancelExecution());

        status.setId("query-status" + idSuffix);

        exportCsv.setId("export-csv-button" + idSuffix);
        exportCsv.setEnabled(false);
        exportCsv.addClickListener(event -> export(ResultExporter.Format.CSV));

        exportJson.setId("export-json-button" + idSuffix);
        exportJson.setEnabled(false);
        exportJson.addClickListener(event -> export(ResultExporter.Format.JSON));

        exportStatus.setId("export-status" + idSuffix);
        exportLinks.setId("export-links" + idSuffix);
        exportLinks.setSpacing(true);

        grid.setId("result-grid" + idSuffix);
        grid.setSizeFull();
        grid.addThemeVariants(GridVariant.LUMO_COMPACT);
        grid.setColumnReorderingAllowed(false);

        add(editor, new HorizontalLayout(run, cancel, exportCsv, exportJson, status), grid,
                new HorizontalLayout(exportStatus, exportLinks));
        setFlexGrow(1, grid);
    }

    private void execute() {
        String script = editor.getValue();
        if (script == null || script.isBlank()) {
            status.setText("没有可执行的语句");
            return;
        }
        run.setEnabled(false);
        cancel.setEnabled(true);
        status.setText("执行中…");

        UI ui = getUI().orElse(null);
        CompletableFuture
                .supplyAsync(() -> executor().execute(script, MAX_ROWS))
                .whenComplete((results, error) -> {
                    if (ui == null) {
                        return;
                    }
                    ui.access(() -> render(results, error));
                });
    }

    private void render(List<StatementResult> results, Throwable error) {
        run.setEnabled(true);
        cancel.setEnabled(false);

        if (error != null) {
            status.setText("执行失败：" + error.getMessage());
            return;
        }
        if (results == null || results.isEmpty()) {
            status.setText("没有可执行的语句");
            return;
        }

        StatementResult last = results.get(results.size() - 1);
        StatementResult rendered = results.stream()
                .filter(StatementResult::query)
                .reduce((first, second) -> second)
                .orElse(last);

        if (last.failed()) {
            status.setText(String.format("%d 条语句，第 %d 条失败：%s（%d ms）",
                    results.size(), results.size(), last.error(), last.elapsedMillis()));
        } else {
            status.setText(String.format("%d 条语句 · 最后一条 %s · %d 行 · %d ms%s",
                    results.size(),
                    last.query() ? "查询" : "更新 " + last.updateCount() + " 行",
                    last.rowCount(),
                    last.elapsedMillis(),
                    last.truncated() ? " · 有单元格被截断(>1MB)" : ""));
        }

        renderGrid(rendered);
    }

    private void renderGrid(StatementResult result) {
        grid.removeAllColumns();
        exportLinks.removeAll();
        if (!result.query() || result.columns().isEmpty()) {
            lastQuerySql = null;
            exportCsv.setEnabled(false);
            exportJson.setEnabled(false);
            exportStatus.setText("导出：当前没有查询结果");
            grid.setItems(List.of());
            return;
        }
        lastQuerySql = result.sql();
        exportCsv.setEnabled(true);
        exportJson.setEnabled(true);
        exportStatus.setText("导出：可导出全部行（不含界面截断）");
        for (int i = 0; i < result.columns().size(); i++) {
            int index = i;
            String type = i < result.columnTypes().size() ? result.columnTypes().get(i) : null;
            Grid.Column<List<Object>> column = grid.addColumn(row -> row.get(index));
            column.setHeader(result.columns().get(i));
            column.setAutoWidth(true);
            if (type != null) {
                column.setTooltipGenerator(row -> type);
            }
        }
        grid.setItems(result.rows());
    }

    /**
     * 导出**全部行**：重跑最后一条查询并流式写盘（界面上的表格是截断且限量的，不能拿来导出）。
     * 跑在后台线程，完成后给出下载链接（链接由用户点，避免被浏览器拦弹窗/下载）。
     */
    private void export(ResultExporter.Format format) {
        if (lastQuerySql == null) {
            exportStatus.setText("导出：先执行一条查询");
            return;
        }
        String sql = lastQuerySql;
        exportCsv.setEnabled(false);
        exportJson.setEnabled(false);
        exportStatus.setText("导出中…（全部行）");

        UI ui = getUI().orElse(null);
        CompletableFuture
                .supplyAsync(() -> {
                    try {
                        Path target = Files.createTempFile("dbdesk-export-", "." + format.extension());
                        return ResultExporter.export(jdbcUrl, sql, format, target);
                    } catch (Exception e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                })
                .whenComplete((result, error) -> {
                    if (ui == null) {
                        return;
                    }
                    ui.access(() -> {
                        exportCsv.setEnabled(true);
                        exportJson.setEnabled(true);
                        if (error != null) {
                            exportStatus.setText("导出失败：" + rootMessage(error));
                            return;
                        }
                        exportStatus.setText(String.format("已导出 %,d 行（%,d 字节 / %d ms）",
                                result.rows(), result.bytes(), result.elapsedMillis()));
                        Anchor download = new Anchor(DownloadHandler.forFile(result.file().toFile()),
                                "下载 " + result.file().getFileName());
                        download.setId("export-download" + idSuffix);
                        exportLinks.removeAll();
                        exportLinks.add(download);
                    });
                });
    }

    private static String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }

    private void cancelExecution() {
        boolean cancelled = executor != null && executor.cancel();
        status.setText(cancelled ? "已发出取消…" : "没有正在执行的语句");
    }

    private JdbcSqlExecutor executor() {
        if (executor == null) {
            executor = new JdbcSqlExecutor(jdbcUrl);
        }
        return executor;
    }

    /** 测试用：当前状态文案。 */
    public String statusText() {
        return status.getText();
    }

    @Override
    protected void onDetach(com.vaadin.flow.component.DetachEvent detachEvent) {
        super.onDetach(detachEvent);
        if (executor != null) {
            executor.close();
            executor = null;
        }
    }
}
