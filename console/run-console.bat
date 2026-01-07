@echo off
REM 运行 SlackerDB JavaFX 控制台应用程序
REM 需要 Java 17 或更高版本

set JAVA_HOME=C:\Program Files\Java\jdk-17
set PATH=%JAVA_HOME%\bin;%PATH%

echo Building project...
cd /d %~dp0
call mvn clean compile -DskipTests

echo.
echo Running ConsoleApplication...
echo.

REM 设置 JavaFX 模块路径
set MODULE_PATH=target\classes;%USERPROFILE%\.m2\repository\org\openjfx\javafx-controls\17.0.6\javafx-controls-17.0.6-win.jar;%USERPROFILE%\.m2\repository\org\openjfx\javafx-fxml\17.0.6\javafx-fxml-17.0.6-win.jar;%USERPROFILE%\.m2\repository\org\openjfx\javafx-web\17.0.6\javafx-web-17.0.6-win.jar;%USERPROFILE%\.m2\repository\org\openjfx\javafx-graphics\17.0.6\javafx-graphics-17.0.6-win.jar;%USERPROFILE%\.m2\repository\org\openjfx\javafx-base\17.0.6\javafx-base-17.0.6-win.jar;%USERPROFILE%\.m2\repository\org\openjfx\javafx-media\17.0.6\javafx-media-17.0.6-win.jar

REM 运行应用程序
java --module-path "%MODULE_PATH%" --add-modules javafx.controls,javafx.fxml,javafx.web,javafx.media -cp "target\classes;target\test-classes;%USERPROFILE%\.m2\repository\com\alibaba\fastjson2\fastjson2\2.0.47\fastjson2-2.0.47.jar;%USERPROFILE%\.m2\repository\org\slf4j\slf4j-api\2.0.16\slf4j-api-2.0.16.jar" org.slackerdb.dbserver.ConsoleApplication

pause