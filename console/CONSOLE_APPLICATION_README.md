# SlackerDB JavaFX 控制台应用程序

基于 `console.html` 和 `console.js` 实现的完整功能的 JavaFX 桌面应用程序。

## 功能特性

1. **SQL 控制台**：
   - WebSocket 连接到 `/sql/ws`
   - 执行 SQL 命令并显示结果
   - 命令历史记录（上下箭头）
   - 结果显示在文本区域

2. **侧边栏导航**：
   - 左侧导航：Console、Data Service、MCP Tool、MCP Resource、MCP Service、AI Chat
   - 右侧工具面板：Status、Backup、Log Viewer

3. **数据服务管理**：
   - 服务列表表格显示
   - 加载/保存/注册按钮

4. **MCP 工具管理**：
   - MCP 工具表格显示
   - 示例工具数据

5. **MCP 资源管理**：
   - 资源列表显示
   - 示例资源 URI

6. **MCP 服务管理**：
   - 服务信息显示
   - 刷新按钮

7. **AI 聊天功能**：
   - 聊天界面
   - 消息输入和发送

8. **状态监控**：
   - 连接状态指示器
   - 数据库名称显示
   - 工具面板对话框

## 运行要求

- Java 17 或更高版本
- JavaFX 17 或更高版本
- Maven 3.6+

## 运行方式

### 方法 1：使用 Maven 运行

```bash
cd dbserver
mvn compile exec:java -DskipTests
```

### 方法 2：使用批处理脚本（Windows）

```bash
cd dbserver
run-console.bat
```

### 方法 3：手动运行

1. 编译项目：
   ```bash
   mvn clean compile -DskipTests
   ```

2. 设置 JavaFX 模块路径并运行：
   ```bash
   java --module-path "path/to/javafx-sdk/lib" --add-modules javafx.controls,javafx.fxml,javafx.web -cp "target/classes;target/dependency/*" org.slackerdb.dbserver.ConsoleApplication
   ```

## 项目结构

- `ConsoleApplication.java` - 主 JavaFX 应用程序类
- `pom.xml` - 包含 JavaFX 依赖的 Maven 配置
- `run-console.bat` - Windows 启动脚本

## 实现说明

1. **界面布局**：使用 JavaFX BorderPane 布局，模仿 console.html 的布局
2. **WebSocket 连接**：使用 Java 11+ 的 HttpClient WebSocket API
3. **消息处理**：使用 FastJSON2 进行 JSON 解析
4. **表格显示**：使用 JavaFX TableView 显示数据
5. **面板切换**：通过 StackPane 动态切换内容面板

## 待完善功能

1. 完整的 WebSocket 消息处理（结果集表格显示）
2. 实际的数据服务 API 调用
3. MCP 工具/资源/服务的实际管理功能
4. AI 聊天的实际 WebSocket 连接
5. 日志查看器的实际日志获取
6. 数据库备份的实际功能

## 与 console.html 的对比

| 功能 | console.html (Web) | ConsoleApplication (JavaFX) |
|------|-------------------|----------------------------|
| SQL 控制台 | 完整实现 | 基本实现（连接、执行、显示） |
| 数据服务管理 | 完整实现 | 表格显示（示例数据） |
| MCP 工具管理 | 完整实现 | 表格显示（示例数据） |
| MCP 资源管理 | 完整实现 | 列表显示（示例数据） |
| MCP 服务管理 | 完整实现 | 简单界面 |
| AI 聊天 | 完整实现 | 基本界面 |
| 状态监控 | 完整实现 | 状态指示器和对话框 |

## 注意事项

- 应用程序默认连接到 `ws://localhost:8080/sql/ws`，需要运行 SlackerDB 服务器
- 目前使用示例数据演示界面，实际功能需要后端 API 支持
- JavaFX 模块需要正确配置模块路径