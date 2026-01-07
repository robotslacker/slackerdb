package org.slackerdb.console;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import javafx.stage.Modality;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.control.cell.CheckBoxTableCell;
import javafx.scene.input.KeyCode;
import javafx.scene.control.Alert.AlertType;

import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.CompletionStage;

/**
 * JavaFX 控制台应用程序，实现 console.html 的核心功能
 */
public class ConsoleApplication extends Application {

    // 主布局组件
    private BorderPane root;
    private VBox leftSidebar;
    private VBox rightSidebar;
    private StackPane centerContent;
    private Button leftSidebarToggle;
    private Button rightSidebarToggle;
    private boolean leftSidebarCollapsed = false;
    private boolean rightSidebarCollapsed = false;

    // 状态指示器
    private Label statusIndicator;
    private Label statusText;
    private Label databaseName;

    // 内容面板映射
    private Map<String, Pane> contentPanels = new HashMap<>();
    private String currentPanel = "console";

    // UI 组件引用
    private TextArea consoleOutput;
    private TextField commandInput;
    private Button executeButton;

    // 数据服务管理
    private TableView<ServiceData> serviceTableView;
    private ObservableList<ServiceData> serviceDataList = FXCollections.observableArrayList();
    private CheckBox selectAllCheckbox;
    private Label serviceCountLabel;

    // 右侧边栏组件
    private Label panelStatusText;
    private Label panelDbName;
    private Label panelActiveSessions;
    private TextField backupPath;
    private TextArea logContent;

    // 模态对话框引用
    private Stage statusModal;
    private Stage backupModal;
    private Stage logModal;

    // WebSocket 连接
    private WebSocket webSocket;
    private HttpClient httpClient;
    private String sessionId;
    private String currentTaskId;
    private List<String> commandHistory = new ArrayList<>();
    private int historyIndex = -1;
    private String tempInput = "";
    private ScheduledExecutorService heartbeatExecutor;

    // 数据模型类
    public static class ServiceData {
        private final SimpleBooleanProperty selected;
        private final SimpleStringProperty name;
        private final SimpleStringProperty version;
        private final SimpleStringProperty category;
        private final SimpleStringProperty type;
        private final SimpleStringProperty description;
        private final SimpleStringProperty snapshotLimit;
        private final SimpleStringProperty parameters;

        public ServiceData(boolean selected, String name, String version, String category,
                           String type, String description, String snapshotLimit, String parameters) {
            this.selected = new SimpleBooleanProperty(selected);
            this.name = new SimpleStringProperty(name);
            this.version = new SimpleStringProperty(version);
            this.category = new SimpleStringProperty(category);
            this.type = new SimpleStringProperty(type);
            this.description = new SimpleStringProperty(description);
            this.snapshotLimit = new SimpleStringProperty(snapshotLimit);
            this.parameters = new SimpleStringProperty(parameters);
        }

        // Getters and setters
        public boolean isSelected() { return selected.get(); }
        public void setSelected(boolean selected) { this.selected.set(selected); }
        public SimpleBooleanProperty selectedProperty() { return selected; }

        public String getName() { return name.get(); }
        public void setName(String name) { this.name.set(name); }
        public SimpleStringProperty nameProperty() { return name; }

        public String getVersion() { return version.get(); }
        public void setVersion(String version) { this.version.set(version); }
        public SimpleStringProperty versionProperty() { return version; }

        public String getCategory() { return category.get(); }
        public void setCategory(String category) { this.category.set(category); }
        public SimpleStringProperty categoryProperty() { return category; }

        public String getType() { return type.get(); }
        public void setType(String type) { this.type.set(type); }
        public SimpleStringProperty typeProperty() { return type; }

        public String getDescription() { return description.get(); }
        public void setDescription(String description) { this.description.set(description); }
        public SimpleStringProperty descriptionProperty() { return description; }

        public String getSnapshotLimit() { return snapshotLimit.get(); }
        public void setSnapshotLimit(String snapshotLimit) { this.snapshotLimit.set(snapshotLimit); }
        public SimpleStringProperty snapshotLimitProperty() { return snapshotLimit; }

        public String getParameters() { return parameters.get(); }
        public void setParameters(String parameters) { this.parameters.set(parameters); }
        public SimpleStringProperty parametersProperty() { return parameters; }
    }

    @Override
    public void start(Stage primaryStage) {
        // 初始化主布局
        initializeUI();

        // 创建场景
        Scene scene = new Scene(root, 1400, 800);

        // 设置舞台
        primaryStage.setTitle("SlackerDB SQL Shell - JavaFX Console");
        primaryStage.setScene(scene);
        primaryStage.show();

        // 添加窗口大小变化监听器
        setupWindowResizeListeners(primaryStage);

        // 加载示例数据
        loadSampleData();

        // 更新状态面板
        updateStatusPanel();

        // 连接 WebSocket
        connectWebSocket();
    }

    /**
     * 设置窗口大小变化监听器
     */
    private void setupWindowResizeListeners(Stage stage) {
        javafx.beans.value.ChangeListener<Number> widthListener = (observable, oldValue, newValue) -> {
            adjustLayoutForWindowSize(stage.getWidth(), stage.getHeight());
        };

        javafx.beans.value.ChangeListener<Number> heightListener = (observable, oldValue, newValue) -> {
            adjustLayoutForWindowSize(stage.getWidth(), stage.getHeight());
        };

        stage.widthProperty().addListener(widthListener);
        stage.heightProperty().addListener(heightListener);

        // 初始调整
        adjustLayoutForWindowSize(stage.getWidth(), stage.getHeight());
    }

    /**
     * 根据窗口大小调整布局
     */
    private void adjustLayoutForWindowSize(double width, double height) {
        Platform.runLater(() -> {
            // 根据窗口宽度调整侧边栏宽度
            if (width < 1000) {
                // 小窗口：缩小侧边栏
                if (!leftSidebarCollapsed) {
                    leftSidebar.setPrefWidth(150);
                }
                if (rightSidebar != null && !rightSidebarCollapsed) {
                    rightSidebar.setPrefWidth(200);
                }

                // 调整字体大小
                adjustFontSizesForSmallScreen();
            } else if (width < 1200) {
                // 中等窗口：默认宽度
                if (!leftSidebarCollapsed) {
                    leftSidebar.setPrefWidth(180);
                }
                if (rightSidebar != null && !rightSidebarCollapsed) {
                    rightSidebar.setPrefWidth(220);
                }

                // 恢复默认字体大小
                adjustFontSizesForMediumScreen();
            } else {
                // 大窗口：增加侧边栏宽度
                if (!leftSidebarCollapsed) {
                    leftSidebar.setPrefWidth(220);
                }
                if (rightSidebar != null && !rightSidebarCollapsed) {
                    rightSidebar.setPrefWidth(280);
                }

                // 增加字体大小
                adjustFontSizesForLargeScreen();
            }

            // 调整内容区域高度
            adjustContentAreaHeight(height);

            // 调整表格列宽
            adjustTableColumnWidths(width);
        });
    }

    /**
     * 调整字体大小以适应小屏幕
     */
    private void adjustFontSizesForSmallScreen() {
        // 调整标题字体
        HBox header = (HBox) root.getTop();
        for (javafx.scene.Node node : header.getChildren()) {
            if (node instanceof Label) {
                Label label = (Label) node;
                if (label.getText().contains("SlackerDB")) {
                    label.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 16px; -fx-font-weight: bold;");
                }
            }
        }

        // 调整侧边栏按钮字体
        if (leftSidebar != null) {
            for (javafx.scene.Node node : leftSidebar.getChildren()) {
                if (node instanceof VBox) {
                    VBox buttonContainer = (VBox) node;
                    for (javafx.scene.Node btnNode : buttonContainer.getChildren()) {
                        if (btnNode instanceof Button) {
                            ((Button) btnNode).setStyle("-fx-background-color: #3d3d3d; -fx-text-fill: #cccccc; -fx-font-size: 12px; -fx-padding: 6px;");
                        }
                    }
                }
            }
        }
    }

    /**
     * 调整字体大小以适应中等屏幕
     */
    private void adjustFontSizesForMediumScreen() {
        // 恢复默认字体大小
        HBox header = (HBox) root.getTop();
        for (javafx.scene.Node node : header.getChildren()) {
            if (node instanceof Label) {
                Label label = (Label) node;
                if (label.getText().contains("SlackerDB")) {
                    label.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");
                }
            }
        }

        if (leftSidebar != null) {
            for (javafx.scene.Node node : leftSidebar.getChildren()) {
                if (node instanceof VBox) {
                    VBox buttonContainer = (VBox) node;
                    for (javafx.scene.Node btnNode : buttonContainer.getChildren()) {
                        if (btnNode instanceof Button) {
                            ((Button) btnNode).setStyle("-fx-background-color: #3d3d3d; -fx-text-fill: #cccccc; -fx-font-size: 14px; -fx-padding: 8px;");
                        }
                    }
                }
            }
        }
    }

    /**
     * 调整字体大小以适应大屏幕
     */
    private void adjustFontSizesForLargeScreen() {
        // 增加字体大小
        HBox header = (HBox) root.getTop();
        for (javafx.scene.Node node : header.getChildren()) {
            if (node instanceof Label) {
                Label label = (Label) node;
                if (label.getText().contains("SlackerDB")) {
                    label.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 20px; -fx-font-weight: bold;");
                }
            }
        }

        if (leftSidebar != null) {
            for (javafx.scene.Node node : leftSidebar.getChildren()) {
                if (node instanceof VBox) {
                    VBox buttonContainer = (VBox) node;
                    for (javafx.scene.Node btnNode : buttonContainer.getChildren()) {
                        if (btnNode instanceof Button) {
                            ((Button) btnNode).setStyle("-fx-background-color: #3d3d3d; -fx-text-fill: #cccccc; -fx-font-size: 15px; -fx-padding: 10px;");
                        }
                    }
                }
            }
        }
    }

    /**
     * 调整内容区域高度
     */
    private void adjustContentAreaHeight(double windowHeight) {
        if (consoleOutput != null) {
            // 根据窗口高度调整输出区域高度
            double newHeight = windowHeight * 0.6;
            consoleOutput.setPrefHeight(newHeight);
        }
    }

    /**
     * 调整表格列宽
     */
    private void adjustTableColumnWidths(double windowWidth) {
        if (serviceTableView != null && serviceTableView.getColumns().size() > 0) {
            double tableWidth = windowWidth * 0.7; // 表格占窗口宽度的70%

            // 调整每列宽度
            double[] columnRatios = {0.05, 0.15, 0.08, 0.1, 0.1, 0.2, 0.12, 0.2};
            for (int i = 0; i < serviceTableView.getColumns().size() && i < columnRatios.length; i++) {
                TableColumn column = serviceTableView.getColumns().get(i);
                column.setPrefWidth(tableWidth * columnRatios[i]);
            }
        }
    }

    /**
     * 初始化用户界面
     */
    private void initializeUI() {
        // 创建根布局
        root = new BorderPane();
        root.setStyle("-fx-background-color: #1e1e1e;");

        // 创建顶部标题栏
        root.setTop(createHeader());

        // 创建左侧导航栏
        leftSidebar = createLeftSidebar();
        root.setLeft(leftSidebar);

        // 创建中心内容区域
        centerContent = new StackPane();
        centerContent.setStyle("-fx-background-color: #252525;");
        root.setCenter(centerContent);

        // 创建右侧边栏
        rightSidebar = createRightSidebar();
        root.setRight(rightSidebar);

        // 创建底部状态栏
        root.setBottom(createFooter());

        // 初始化所有内容面板
        initializeContentPanels();

        // 显示默认面板（SQL 控制台）
        showContentPanel("console");
    }

    /**
     * 创建顶部标题栏
     */
    private HBox createHeader() {
        HBox header = new HBox();
        header.setStyle("-fx-background-color: #2d2d2d; -fx-padding: 10px;");
        header.setAlignment(Pos.CENTER_LEFT);
        header.setSpacing(15);

        // 标题
        Label title = new Label("SlackerDB SQL Shell");
        title.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");

        // 数据库名称
        databaseName = new Label("Database: Loading...");
        databaseName.setStyle("-fx-text-fill: #4fc3f7; -fx-font-size: 14px;");

        // 状态指示器和文本
        HBox statusBox = new HBox();
        statusBox.setAlignment(Pos.CENTER_RIGHT);
        statusBox.setSpacing(10);

        statusIndicator = new Label();
        statusIndicator.setMinSize(12, 12);
        statusIndicator.setMaxSize(12, 12);
        statusIndicator.setStyle("-fx-background-color: #ff6b6b; -fx-background-radius: 6px;");

        statusText = new Label("Disconnected");
        statusText.setStyle("-fx-text-fill: #ff6b6b; -fx-font-size: 14px;");

        // 帮助链接
        Hyperlink helpLink = new Hyperlink("Help");
        helpLink.setStyle("-fx-text-fill: #4fc3f7; -fx-font-size: 14px;");
        helpLink.setOnAction(e -> openHelp());

        // 使用 Pane 填充空间，使状态框靠右
        Pane spacer = new Pane();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        statusBox.getChildren().addAll(statusIndicator, statusText, helpLink);
        header.getChildren().addAll(title, databaseName, spacer, statusBox);

        return header;
    }

    /**
     * 创建左侧导航栏
     */
    private VBox createLeftSidebar() {
        VBox sidebar = new VBox();
        sidebar.setStyle("-fx-background-color: #2d2d2d; -fx-padding: 10px;");
        sidebar.setPrefWidth(200);
        sidebar.setSpacing(10);
        sidebar.setId("leftSidebar");

        // 侧边栏标题和折叠按钮
        HBox header = new HBox();
        header.setAlignment(Pos.CENTER_LEFT);
        header.setSpacing(10);

        Label sidebarTitle = new Label("Navigation");
        sidebarTitle.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 16px; -fx-font-weight: bold;");

        leftSidebarToggle = new Button("Collapse");
        leftSidebarToggle.setStyle("-fx-background-color: transparent; -fx-text-fill: #4fc3f7; -fx-font-size: 12px; -fx-padding: 2px 5px;");
        leftSidebarToggle.setOnAction(e -> toggleLeftSidebar());

        header.getChildren().addAll(sidebarTitle, leftSidebarToggle);

        // 导航按钮
        VBox buttonContainer = new VBox();
        buttonContainer.setSpacing(5);
        buttonContainer.setId("leftSidebarButtons");

        String[] buttons = {
                "Console", "Data Service", "MCP Tool",
                "MCP Resource", "MCP Service", "AI Chat"
        };

        for (String buttonText : buttons) {
            Button button = new Button(buttonText);
            button.setMaxWidth(Double.MAX_VALUE);
            button.setStyle("-fx-background-color: #3d3d3d; -fx-text-fill: #cccccc; -fx-font-size: 14px; -fx-padding: 8px;");
            button.setOnAction(e -> {
                // 更新按钮样式
                buttonContainer.getChildren().forEach(node -> {
                    if (node instanceof Button) {
                        ((Button) node).setStyle("-fx-background-color: #3d3d3d; -fx-text-fill: #cccccc; -fx-font-size: 14px; -fx-padding: 8px;");
                    }
                });
                button.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-padding: 8px;");
                switchLeftPanel(buttonText.toLowerCase().replace(" ", "-"));
            });

            // 设置第一个按钮为激活状态
            if (buttonText.equals("Console")) {
                button.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-padding: 8px;");
            }

            buttonContainer.getChildren().add(button);
        }

        sidebar.getChildren().addAll(header, buttonContainer);
        return sidebar;
    }

    /**
     * 创建右侧边栏
     */
    private VBox createRightSidebar() {
        VBox sidebar = new VBox();
        sidebar.setStyle("-fx-background-color: #2d2d2d; -fx-padding: 10px;");
        sidebar.setPrefWidth(250);
        sidebar.setSpacing(15);

        // 侧边栏标题
        Label sidebarTitle = new Label("Tools Panel");
        sidebarTitle.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 16px; -fx-font-weight: bold;");

        // 状态面板
        VBox statusPanel = new VBox();
        statusPanel.setSpacing(10);
        statusPanel.setStyle("-fx-background-color: #3d3d3d; -fx-padding: 10px; -fx-border-radius: 5px;");

        HBox statusHeader = new HBox();
        statusHeader.setAlignment(Pos.CENTER_LEFT);
        statusHeader.setSpacing(10);

        Label statusTitle = new Label("Server Status");
        statusTitle.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-font-weight: bold;");

        Button statusDetailsBtn = new Button("Details");
        statusDetailsBtn.setStyle("-fx-background-color: transparent; -fx-text-fill: #4fc3f7; -fx-font-size: 11px; -fx-padding: 2px 5px;");
        statusDetailsBtn.setOnAction(e -> openStatusModal());

        statusHeader.getChildren().addAll(statusTitle, statusDetailsBtn);

        panelStatusText = new Label("Unknown");
        panelStatusText.setStyle("-fx-text-fill: #ff6b6b; -fx-font-size: 13px;");

        panelDbName = new Label("Unknown");
        panelDbName.setStyle("-fx-text-fill: #4fc3f7; -fx-font-size: 13px;");

        panelActiveSessions = new Label("0");
        panelActiveSessions.setStyle("-fx-text-fill: #66bb6a; -fx-font-size: 13px;");

        statusPanel.getChildren().addAll(
                statusHeader,
                new Label("Connection:"), panelStatusText,
                new Label("Database:"), panelDbName,
                new Label("Active sessions:"), panelActiveSessions
        );

        // 备份面板
        VBox backupPanel = new VBox();
        backupPanel.setSpacing(10);
        backupPanel.setStyle("-fx-background-color: #3d3d3d; -fx-padding: 10px; -fx-border-radius: 5px;");

        Label backupTitle = new Label("Backup Database");
        backupTitle.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-font-weight: bold;");

        backupPath = new TextField();
        backupPath.setPromptText("/path/to/backup.db");
        backupPath.setStyle("-fx-background-color: #252525; -fx-text-fill: #ffffff; -fx-font-size: 12px;");

        Button backupBtn = new Button("Start Backup");
        backupBtn.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 12px;");
        backupBtn.setOnAction(e -> startBackup());

        backupPanel.getChildren().addAll(backupTitle, new Label("Backup path:"), backupPath, backupBtn);

        // 日志面板
        VBox logsPanel = new VBox();
        logsPanel.setSpacing(10);
        logsPanel.setStyle("-fx-background-color: #3d3d3d; -fx-padding: 10px; -fx-border-radius: 5px;");

        Label logsTitle = new Label("Server Logs");
        logsTitle.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-font-weight: bold;");

        logContent = new TextArea();
        logContent.setStyle("-fx-control-inner-background: #252525; -fx-text-fill: #cccccc; -fx-font-family: 'Consolas', monospace; -fx-font-size: 11px;");
        logContent.setEditable(false);
        logContent.setPrefHeight(150);
        logContent.setText("Loading logs...");

        Button refreshLogsBtn = new Button("Refresh Logs");
        refreshLogsBtn.setStyle("-fx-background-color: #666666; -fx-text-fill: #ffffff; -fx-font-size: 12px;");
        refreshLogsBtn.setOnAction(e -> refreshLogs());

        logsPanel.getChildren().addAll(logsTitle, logContent, refreshLogsBtn);

        sidebar.getChildren().addAll(sidebarTitle, statusPanel, backupPanel, logsPanel);
        return sidebar;
    }

    /**
     * 创建底部状态栏
     */
    private HBox createFooter() {
        HBox footer = new HBox();
        footer.setStyle("-fx-background-color: #2d2d2d; -fx-padding: 5px 10px;");
        footer.setAlignment(Pos.CENTER_LEFT);
        footer.setSpacing(20);

        // 连接状态
        Label connectionLabel = new Label("Connection:");
        connectionLabel.setStyle("-fx-text-fill: #aaaaaa; -fx-font-size: 12px;");

        Label connectionStatus = new Label("Not Connected");
        connectionStatus.setStyle("-fx-text-fill: #ff6b6b; -fx-font-size: 12px;");

        // 查询计数
        Label queryLabel = new Label("Queries:");
        queryLabel.setStyle("-fx-text-fill: #aaaaaa; -fx-font-size: 12px;");

        Label queryCount = new Label("0");
        queryCount.setStyle("-fx-text-fill: #4fc3f7; -fx-font-size: 12px;");

        // 使用 Pane 填充空间
        Pane spacer = new Pane();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        // 版本信息
        Label versionLabel = new Label("v1.0.0");
        versionLabel.setStyle("-fx-text-fill: #888888; -fx-font-size: 11px;");

        footer.getChildren().addAll(connectionLabel, connectionStatus, queryLabel, queryCount, spacer, versionLabel);
        return footer;
    }

    /**
     * 初始化所有内容面板
     */
    private void initializeContentPanels() {
        // SQL 控制台面板
        contentPanels.put("console", createConsolePanel());

        // 数据服务管理面板
        contentPanels.put("data-service", createDataServicePanel());

        // MCP 工具管理面板
        contentPanels.put("mcp-tool", createMCPToolPanel());

        // MCP 资源管理面板
        contentPanels.put("mcp-resource", createMCPResourcePanel());

        // MCP 服务管理面板
        contentPanels.put("mcp-service", createMCPServicePanel());

        // AI 聊天面板
        contentPanels.put("ai-chat", createAIChatPanel());
    }

    /**
     * 显示指定的内容面板
     */
    private void showContentPanel(String panelId) {
        if (contentPanels.containsKey(panelId)) {
            centerContent.getChildren().clear();
            centerContent.getChildren().add(contentPanels.get(panelId));
            currentPanel = panelId;

            // 面板切换时的特殊处理
            if (panelId.equals("data-service")) {
                // 刷新服务列表
                refreshServiceList();
            }
        }
    }

    /**
     * 切换左侧面板
     */
    private void switchLeftPanel(String panelId) {
        showContentPanel(panelId);
    }

    /**
     * 切换左侧边栏的折叠状态
     */
    private void toggleLeftSidebar() {
        leftSidebarCollapsed = !leftSidebarCollapsed;
        if (leftSidebarCollapsed) {
            leftSidebar.setPrefWidth(40);
            leftSidebarToggle.setText("Expand");
            // 隐藏按钮文本，只显示图标
            ((VBox) leftSidebar.getChildren().get(1)).getChildren().forEach(node -> {
                if (node instanceof Button) {
                    ((Button) node).setText("");
                    ((Button) node).setPrefWidth(30);
                    ((Button) node).setPrefHeight(30);
                }
            });
        } else {
            leftSidebar.setPrefWidth(200);
            leftSidebarToggle.setText("Collapse");
            // 恢复按钮文本
            VBox buttonContainer = (VBox) leftSidebar.getChildren().get(1);
            String[] buttonTexts = {"Console", "Data Service", "MCP Tool", "MCP Resource", "MCP Service", "AI Chat"};
            for (int i = 0; i < buttonContainer.getChildren().size(); i++) {
                if (buttonContainer.getChildren().get(i) instanceof Button) {
                    Button button = (Button) buttonContainer.getChildren().get(i);
                    button.setText(buttonTexts[i]);
                    button.setPrefWidth(Double.MAX_VALUE);
                    button.setPrefHeight(Control.USE_COMPUTED_SIZE);
                }
            }
        }
    }

    /**
     * 连接 WebSocket 服务器
     */
    private void connectWebSocket() {
        try {
            httpClient = HttpClient.newHttpClient();
            String wsUrl = "ws://localhost:8080/sql/ws"; // 根据实际配置调整
            webSocket = httpClient.newWebSocketBuilder()
                    .buildAsync(URI.create(wsUrl), new WebSocketListener())
                    .join();

            // 更新连接状态
            Platform.runLater(() -> {
                statusIndicator.setStyle("-fx-background-color: #66bb6a; -fx-background-radius: 6px;");
                statusText.setText("Connected");
                statusText.setStyle("-fx-text-fill: #66bb6a;");
            });

            // 启动心跳
            startHeartbeat();

        } catch (Exception e) {
            Platform.runLater(() -> {
                statusIndicator.setStyle("-fx-background-color: #ff6b6b; -fx-background-radius: 6px;");
                statusText.setText("Connection Failed");
                statusText.setStyle("-fx-text-fill: #ff6b6b;");
                consoleOutput.appendText("Failed to connect to WebSocket: " + e.getMessage() + "\n");
            });
        }
    }

    /**
     * WebSocket 监听器
     */
    private class WebSocketListener implements WebSocket.Listener {
        @Override
        public void onOpen(WebSocket webSocket) {
            Platform.runLater(() -> {
                consoleOutput.appendText("Connected to server.\n");
            });
            WebSocket.Listener.super.onOpen(webSocket);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            Platform.runLater(() -> {
                handleWebSocketMessage(data.toString());
            });
            return WebSocket.Listener.super.onText(webSocket, data, last);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            Platform.runLater(() -> {
                consoleOutput.appendText("WebSocket error: " + error.getMessage() + "\n");
                statusIndicator.setStyle("-fx-background-color: #ff6b6b; -fx-background-radius: 6px;");
                statusText.setText("Error");
                statusText.setStyle("-fx-text-fill: #ff6b6b;");
            });
            WebSocket.Listener.super.onError(webSocket, error);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            Platform.runLater(() -> {
                consoleOutput.appendText("Disconnected from server.\n");
                statusIndicator.setStyle("-fx-background-color: #ff6b6b; -fx-background-radius: 6px;");
                statusText.setText("Disconnected");
                statusText.setStyle("-fx-text-fill: #ff6b6b;");
                // 尝试重新连接
                try {
                    Thread.sleep(3000);
                    connectWebSocket();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
        }
    }

    /**
     * 处理 WebSocket 消息
     */
    private void handleWebSocketMessage(String message) {
        // 简化处理，实际应解析 JSON
        if (message.equals("pong") || message.equals("\"pong\"")) {
            return; // 忽略心跳响应
        }

        consoleOutput.appendText("Server: " + message + "\n");

        // 这里可以添加更复杂的消息处理逻辑
        // 例如解析 JSON 并更新 UI
    }

    /**
     * 启动心跳定时器
     */
    private void startHeartbeat() {
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor();
        heartbeatExecutor.scheduleAtFixedRate(() -> {
            if (webSocket != null && !webSocket.isOutputClosed()) {
                webSocket.sendText("ping", true);
            }
        }, 0, 20, TimeUnit.SECONDS);
    }

    /**
     * 发送 SQL 命令到服务器
     */
    private void sendSQLCommand(String sql) {
        if (webSocket == null || webSocket.isOutputClosed()) {
            consoleOutput.appendText("WebSocket not connected.\n");
            return;
        }

        // 构建 JSON 消息
        String message = String.format("{\"type\":\"exec\",\"sql\":\"%s\"}", sql.replace("\"", "\\\""));
        webSocket.sendText(message, true);
        commandHistory.add(sql);
        historyIndex = commandHistory.size();
    }

    /**
     * 打开状态模态对话框
     */
    private void openStatusModal() {
        Stage modal = new Stage();
        modal.initModality(Modality.APPLICATION_MODAL);
        modal.setTitle("Server Status Details");

        VBox content = new VBox(10);
        content.setPadding(new Insets(20));
        content.setStyle("-fx-background-color: #2d2d2d;");

        Label title = new Label("Server Status");
        title.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");

        // 状态信息
        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);

        addStatusRow(grid, 0, "Connection:", panelStatusText.getText());
        addStatusRow(grid, 1, "Database:", panelDbName.getText());
        addStatusRow(grid, 2, "Active Sessions:", panelActiveSessions.getText());
        addStatusRow(grid, 3, "WebSocket:", webSocket != null && !webSocket.isOutputClosed() ? "Connected" : "Disconnected");

        Button closeButton = new Button("Close");
        closeButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff;");
        closeButton.setOnAction(e -> modal.close());

        content.getChildren().addAll(title, grid, closeButton);

        Scene scene = new Scene(content, 400, 300);
        modal.setScene(scene);
        modal.show();
    }

    /**
     * 添加状态行到网格
     */
    private void addStatusRow(GridPane grid, int row, String label, String value) {
        Label labelControl = new Label(label);
        labelControl.setStyle("-fx-text-fill: #aaaaaa;");

        Label valueControl = new Label(value);
        valueControl.setStyle("-fx-text-fill: #ffffff;");

        grid.add(labelControl, 0, row);
        grid.add(valueControl, 1, row);
    }

    /**
     * 打开帮助
     */
    private void openHelp() {
        Alert alert = new Alert(AlertType.INFORMATION);
        alert.setTitle("Help");
        alert.setHeaderText("SlackerDB SQL Shell Help");
        alert.setContentText("This is the JavaFX console application that replicates the functionality of the web console.\n\n" +
                "Features:\n" +
                "1. SQL Console - Execute SQL commands\n" +
                "2. Data Service Management - Manage data services\n" +
                "3. MCP Tool Management - Manage MCP tools\n" +
                "4. MCP Resource Management - Manage MCP resources\n" +
                "5. MCP Service Management - Manage MCP services\n" +
                "6. AI Chat - Chat with AI assistant");
        alert.showAndWait();
    }

    /**
     * 加载示例数据
     */
    private void loadSampleData() {
        // 加载示例数据服务
        serviceDataList.add(new ServiceData(false, "Customer Service", "1.0.0", "Business", "REST",
                "Customer management service", "5m", "[{\"name\":\"userId\",\"type\":\"string\"}]"));
        serviceDataList.add(new ServiceData(false, "Order Service", "1.2.0", "Business", "REST",
                "Order processing service", "1h", "[{\"name\":\"orderId\",\"type\":\"int\"}]"));
        serviceDataList.add(new ServiceData(false, "Product Service", "2.0.0", "Catalog", "GraphQL",
                "Product catalog service", "30m", "[{\"name\":\"category\",\"type\":\"string\"}]"));

        // 更新服务计数
        updateServiceCount();
    }

    /**
     * 更新服务计数
     */
    private void updateServiceCount() {
        if (serviceCountLabel != null) {
            serviceCountLabel.setText(serviceDataList.size() + " services");
        }
    }

    /**
     * 刷新服务列表
     */
    private void refreshServiceList() {
        // 这里应该从服务器加载服务列表
        // 暂时只是更新计数
        updateServiceCount();
    }

    /**
     * 全选/取消全选服务
     */
    private void selectAllServices(boolean selected) {
        for (ServiceData service : serviceDataList) {
            service.setSelected(selected);
        }
    }

    /**
     * 执行 SQL 命令
     */
    private void executeSQLCommand() {
        String command = commandInput.getText().trim();
        if (!command.isEmpty()) {
            consoleOutput.appendText("> " + command + "\n");
            consoleOutput.appendText("Executing...\n");
            sendSQLCommand(command);
            commandInput.clear();
        }
    }

    /**
     * 开始备份
     */
    private void startBackup() {
        String path = backupPath.getText().trim();
        if (path.isEmpty()) {
            showAlert("Error", "Please enter backup path", AlertType.ERROR);
            return;
        }

        showAlert("Backup Started", "Backup to " + path + " has been started.", AlertType.INFORMATION);
        // 这里应该调用备份 API
    }

    /**
     * 刷新日志
     */
    private void refreshLogs() {
        logContent.setText("Logs refreshed at " + new java.util.Date() + "\n" +
                "Sample log entry: Database connection established.\n" +
                "Sample log entry: Query executed successfully.\n" +
                "Sample log entry: User session started.");
    }

    /**
     * 更新状态面板
     */
    private void updateStatusPanel() {
        panelStatusText.setText("Connected");
        panelStatusText.setStyle("-fx-text-fill: #66bb6a;");
        panelDbName.setText("testdb");
        panelActiveSessions.setText("3");
    }

    /**
     * 显示警告对话框
     */
    private void showAlert(String title, String message, AlertType type) {
        Alert alert = new Alert(type);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }

    /**
     * 创建 SQL 控制台面板
     */
    private Pane createConsolePanel() {
        VBox panel = new VBox();
        panel.setStyle("-fx-background-color: #252525; -fx-padding: 15px;");
        panel.setSpacing(10);

        // 面板标题
        Label title = new Label("SQL Console");
        title.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");

        // 输出区域
        consoleOutput = new TextArea();
        consoleOutput.setStyle("-fx-control-inner-background: #1e1e1e; -fx-text-fill: #cccccc; -fx-font-family: 'Consolas', monospace; -fx-font-size: 13px;");
        consoleOutput.setEditable(false);
        consoleOutput.setPrefHeight(500);

        // 输入区域
        HBox inputContainer = new HBox();
        inputContainer.setSpacing(10);
        inputContainer.setAlignment(Pos.CENTER_LEFT);

        commandInput = new TextField();
        commandInput.setStyle("-fx-background-color: #1e1e1e; -fx-text-fill: #ffffff; -fx-font-family: 'Consolas', monospace; -fx-font-size: 14px;");
        commandInput.setPrefWidth(600);
        commandInput.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) {
                executeSQLCommand();
            }
        });

        executeButton = new Button("Execute");
        executeButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-padding: 8px 20px;");
        executeButton.setOnAction(e -> executeSQLCommand());

        Button clearButton = new Button("Clear");
        clearButton.setStyle("-fx-background-color: #666666; -fx-text-fill: #ffffff; -fx-font-size: 14px; -fx-padding: 8px 20px;");
        clearButton.setOnAction(e -> consoleOutput.clear());

        inputContainer.getChildren().addAll(commandInput, executeButton, clearButton);

        panel.getChildren().addAll(title, consoleOutput, inputContainer);
        return panel;
    }

    /**
     * 创建数据服务管理面板
     */
    private Pane createDataServicePanel() {
        VBox panel = new VBox();
        panel.setStyle("-fx-background-color: #252525; -fx-padding: 15px;");
        panel.setSpacing(15);

        // 面板标题和操作按钮
        HBox header = new HBox();
        header.setAlignment(Pos.CENTER_LEFT);
        header.setSpacing(15);

        Label title = new Label("Data Service Management");
        title.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");

        // 操作按钮
        HBox buttonContainer = new HBox();
        buttonContainer.setSpacing(10);

        Button loadButton = new Button("Load");
        loadButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 13px;");
        loadButton.setOnAction(e -> showAlert("Load", "Load service from file", AlertType.INFORMATION));

        Button saveButton = new Button("Save");
        saveButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 13px;");
        saveButton.setOnAction(e -> showAlert("Save", "Save service to file", AlertType.INFORMATION));

        Button downloadButton = new Button("Download");
        downloadButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 13px;");
        downloadButton.setOnAction(e -> showAlert("Download", "Download service definition", AlertType.INFORMATION));

        Button registerButton = new Button("Register");
        registerButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 13px;");
        registerButton.setOnAction(e -> showAlert("Register", "Register new service", AlertType.INFORMATION));

        Button unregisterButton = new Button("Unregister");
        unregisterButton.setStyle("-fx-background-color: #f44336; -fx-text-fill: #ffffff; -fx-font-size: 13px;");
        unregisterButton.setOnAction(e -> showAlert("Unregister", "Unregister selected service", AlertType.INFORMATION));

        buttonContainer.getChildren().addAll(loadButton, saveButton, downloadButton, registerButton, unregisterButton);

        // 全选复选框和计数
        HBox selectionContainer = new HBox();
        selectionContainer.setAlignment(Pos.CENTER_LEFT);
        selectionContainer.setSpacing(10);

        selectAllCheckbox = new CheckBox("Select All");
        selectAllCheckbox.setStyle("-fx-text-fill: #cccccc;");
        selectAllCheckbox.setOnAction(e -> selectAllServices(selectAllCheckbox.isSelected()));

        serviceCountLabel = new Label(serviceDataList.size() + " services");
        serviceCountLabel.setStyle("-fx-text-fill: #aaaaaa; -fx-font-size: 13px;");

        selectionContainer.getChildren().addAll(selectAllCheckbox, serviceCountLabel);

        // 表格
        serviceTableView = new TableView<>();
        serviceTableView.setItems(serviceDataList);
        serviceTableView.setStyle("-fx-background-color: #1e1e1e; -fx-text-fill: #cccccc;");
        serviceTableView.setPrefHeight(400);

        // 表格列
        TableColumn<ServiceData, Boolean> selectCol = new TableColumn<>("");
        selectCol.setCellValueFactory(cellData -> cellData.getValue().selectedProperty());
        selectCol.setCellFactory(CheckBoxTableCell.forTableColumn(selectCol));
        selectCol.setPrefWidth(40);

        TableColumn<ServiceData, String> nameCol = new TableColumn<>("Name");
        nameCol.setCellValueFactory(new PropertyValueFactory<>("name"));
        nameCol.setPrefWidth(150);

        TableColumn<ServiceData, String> versionCol = new TableColumn<>("Version");
        versionCol.setCellValueFactory(new PropertyValueFactory<>("version"));
        versionCol.setPrefWidth(80);

        TableColumn<ServiceData, String> categoryCol = new TableColumn<>("Category");
        categoryCol.setCellValueFactory(new PropertyValueFactory<>("category"));
        categoryCol.setPrefWidth(100);

        TableColumn<ServiceData, String> typeCol = new TableColumn<>("Type");
        typeCol.setCellValueFactory(new PropertyValueFactory<>("type"));
        typeCol.setPrefWidth(100);

        TableColumn<ServiceData, String> descriptionCol = new TableColumn<>("Description");
        descriptionCol.setCellValueFactory(new PropertyValueFactory<>("description"));
        descriptionCol.setPrefWidth(200);

        TableColumn<ServiceData, String> snapshotLimitCol = new TableColumn<>("Snapshot Limit");
        snapshotLimitCol.setCellValueFactory(new PropertyValueFactory<>("snapshotLimit"));
        snapshotLimitCol.setPrefWidth(100);

        TableColumn<ServiceData, String> parametersCol = new TableColumn<>("Parameters");
        parametersCol.setCellValueFactory(new PropertyValueFactory<>("parameters"));
        parametersCol.setPrefWidth(200);

        serviceTableView.getColumns().addAll(selectCol, nameCol, versionCol, categoryCol, typeCol,
                descriptionCol, snapshotLimitCol, parametersCol);

        header.getChildren().addAll(title, buttonContainer);
        panel.getChildren().addAll(header, selectionContainer, serviceTableView);
        return panel;
    }

    /**
     * 创建 MCP 工具管理面板
     */
    private Pane createMCPToolPanel() {
        return createPlaceholderPanel("MCP Tool Management", "Manage MCP tools for external integrations");
    }

    /**
     * 创建 MCP 资源管理面板
     */
    private Pane createMCPResourcePanel() {
        return createPlaceholderPanel("MCP Resource Management", "Manage MCP resources for data access");
    }

    /**
     * 创建 MCP 服务管理面板
     */
    private Pane createMCPServicePanel() {
        return createPlaceholderPanel("MCP Service Management", "Manage MCP services for API endpoints");
    }

    /**
     * 创建 AI 聊天面板
     */
    private Pane createAIChatPanel() {
        VBox panel = new VBox();
        panel.setStyle("-fx-background-color: #252525; -fx-padding: 15px;");
        panel.setSpacing(10);

        Label title = new Label("AI Chat");
        title.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");

        TextArea chatArea = new TextArea();
        chatArea.setStyle("-fx-control-inner-background: #1e1e1e; -fx-text-fill: #cccccc; -fx-font-family: 'Consolas', monospace; -fx-font-size: 13px;");
        chatArea.setEditable(false);
        chatArea.setPrefHeight(400);
        chatArea.setText("Welcome to AI Chat!\n\nThis feature allows you to chat with the AI assistant.\n\nTo start chatting, connect to the server.");

        HBox inputContainer = new HBox();
        inputContainer.setSpacing(10);
        inputContainer.setAlignment(Pos.CENTER_LEFT);

        TextField chatInput = new TextField();
        chatInput.setStyle("-fx-background-color: #1e1e1e; -fx-text-fill: #ffffff; -fx-font-family: 'Consolas', monospace; -fx-font-size: 14px;");
        chatInput.setPrefWidth(500);
        chatInput.setPromptText("Type your message here...");

        Button sendButton = new Button("Send");
        sendButton.setStyle("-fx-background-color: #4fc3f7; -fx-text-fill: #ffffff; -fx-font-size: 14px;");

        Button connectButton = new Button("Connect");
        connectButton.setStyle("-fx-background-color: #66bb6a; -fx-text-fill: #ffffff; -fx-font-size: 14px;");

        inputContainer.getChildren().addAll(chatInput, sendButton, connectButton);

        panel.getChildren().addAll(title, chatArea, inputContainer);
        return panel;
    }

    /**
     * 创建占位符面板
     */
    private Pane createPlaceholderPanel(String titleText, String message) {
        VBox panel = new VBox();
        panel.setStyle("-fx-background-color: #252525; -fx-padding: 15px;");
        panel.setAlignment(Pos.CENTER);

        Label title = new Label(titleText);
        title.setStyle("-fx-text-fill: #ffffff; -fx-font-size: 18px; -fx-font-weight: bold;");

        Label placeholder = new Label(message);
        placeholder.setStyle("-fx-text-fill: #aaaaaa; -fx-font-size: 14px;");

        panel.getChildren().addAll(title, placeholder);
        return panel;
    }

    /**
     * JavaFX 应用程序入口点
     */
    public static void main(String[] args) {
        launch(args);
    }
}
