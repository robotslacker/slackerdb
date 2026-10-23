package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.definitions.DefinitionBackend;
import org.slackerdb.dbdesk.access.definitions.DefinitionBackends;
import org.slackerdb.dbdesk.access.definitions.DefinitionMigration;
import org.slackerdb.dbdesk.access.definitions.FileDefinitionBackend;

import java.util.ArrayList;
import java.util.List;

/**
 * 定义存储状态页（M5）：显示当前后端、两类位置的条数，并提供"本地 → 服务端"的一次性迁移。
 *
 * <p>为什么单开一页：迁移是低频、一次性的动作，塞进数据集/图表页会让日常操作多出
 * 一个容易误点的按钮。这里还顺便回答了"我现在到底在用哪个后端"这个排查问题。</p>
 */
@Route(value = "definitions", layout = MainLayout.class)
public class DefinitionsView extends VerticalLayout {

    private static final List<String> KINDS = List.of("datasets", "charts", "dashboards", "portals");

    private final Span backendName = new Span();
    private final Span status = new Span("就绪");
    private final Grid<Row> grid = new Grid<>(Row.class, false);
    private final Button migrate = new Button("把本地定义导入服务端");

    /** 一行统计。 */
    public static class Row {
        private final String kind;
        private final int active;
        private final int local;

        Row(String kind, int active, int local) {
            this.kind = kind;
            this.active = active;
            this.local = local;
        }

        public String getKind() {
            return kind;
        }

        public int getActive() {
            return active;
        }

        public int getLocal() {
            return local;
        }
    }

    public DefinitionsView() {
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("定义存储");
        title.getStyle().set("margin", "0");
        backendName.setId("definitions-backend");
        migrate.setId("definitions-migrate");
        migrate.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        migrate.addClickListener(event -> runMigration());
        status.setId("definitions-status");

        grid.setId("definitions-grid");
        grid.setWidthFull();
        grid.setHeight("260px");
        grid.addColumn(Row::getKind).setHeader("类型").setAutoWidth(true);
        grid.addColumn(Row::getActive).setHeader("当前后端条数").setAutoWidth(true);
        grid.addColumn(Row::getLocal).setHeader("本地文件条数").setAutoWidth(true);

        add(title,
                new HorizontalLayout(new Span("当前后端："), backendName),
                new H3("各类型条数"), grid,
                new HorizontalLayout(migrate, status),
                new Span("迁移是幂等的：已存在的定义会被跳过，可以反复执行。"));
        refresh();
    }

    private void refresh() {
        DefinitionBackend backend = DefinitionBackends.current();
        backendName.setText(backend.name() + (backend instanceof FileDefinitionBackend
                ? "（本机文件）" : "（服务端）"));
        FileDefinitionBackend local = FileDefinitionBackend.defaultBackend();
        List<Row> rows = new ArrayList<>();
        for (String kind : KINDS) {
            rows.add(new Row(kind, backend.list(kind).size(), local.list(kind).size()));
        }
        grid.setItems(rows);
        migrate.setEnabled(!(backend instanceof FileDefinitionBackend));
    }

    private void runMigration() {
        DefinitionBackend backend = DefinitionBackends.current();
        if (backend instanceof FileDefinitionBackend) {
            status.setText("当前是文件后端，没有可迁移的目标；请用 -Ddbdesk.definitions.backend=server");
            return;
        }
        try {
            DefinitionMigration.Summary summary = DefinitionMigration.fileToServer(
                    FileDefinitionBackend.defaultBackend(), backend);
            status.setText(String.format("迁移完成：新增 %d 条，跳过 %d 条，失败 %d 条%s",
                    summary.copied(), summary.skipped(), summary.failed().size(),
                    summary.failed().isEmpty() ? "" : "（" + String.join("；", summary.failed()) + "）"));
            refresh();
        } catch (Exception e) {
            status.setText("迁移失败：" + e.getMessage());
        }
    }

    /** 测试用。 */
    public String statusText() {
        return status.getText();
    }
}
