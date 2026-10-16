@echo off
setlocal

REM dbcli launcher (Windows)
REM
REM IMPORTANT: keep this file pure ASCII.
REM cmd.exe reads a .bat using the OEM code page (936 on a Chinese Windows), so UTF-8 Chinese
REM comments here get mangled and can corrupt command parsing. The .sh sibling may use Chinese.
REM (dbserver.bat / dbproxy.bat in this repo follow the same rule: 0 non-ASCII bytes.)
REM
REM Layout:
REM   distribution: <dist>\bin\dbcli.bat  -> root <dist>\    jar in jlib\
REM   source tree:  dbcli\bin\dbcli.bat   -> root dbcli\     jar in target\
REM So the script first moves to the "package root", then looks for the jar in jlib\ then target\.
REM
REM There is no configuration file: dbcli is a pure command line tool and does not need one.
REM Charset/timeout/output options are command line flags and _SET.
REM
REM This launcher only forwards every argument to dbcli (same UX as dbserver.bat).
REM The background form is a dbcli subcommand, so no pid/taskkill logic is needed here:
REM
REM   bin\dbcli.bat start  --execute soak.sql --daemon true --pidfile pid\dbcli.pid
REM   bin\dbcli.bat status --pidfile pid\dbcli.pid
REM   bin\dbcli.bat stop   --pidfile pid\dbcli.pid

cd /D %~dp0
cd ..

REM Pick java: SLACKERDB_JAVA_HOME -> JAVA_HOME -> java on PATH
if not "%SLACKERDB_JAVA_HOME%"=="" (
    set "_DBCLI_JAVA=%SLACKERDB_JAVA_HOME%\bin\java"
) else if not "%JAVA_HOME%"=="" (
    set "_DBCLI_JAVA=%JAVA_HOME%\bin\java"
) else (
    set "_DBCLI_JAVA=java"
)

REM Never hard-code the version in the jar name (lesson from dbserver.bat:19): use a glob.
set "JAR_FILE="
for %%f in (jlib\slackerdb-dbcli-*.jar) do set "JAR_FILE=%%f"
if not defined JAR_FILE (
    for %%f in (target\slackerdb-dbcli-*-standalone.jar) do set "JAR_FILE=%%f"
)
if not defined JAR_FILE (
    echo [dbcli] jar not found. Expected jlib\slackerdb-dbcli-*.jar or target\slackerdb-dbcli-*-standalone.jar 1>&2
    exit /b 1
)

"%_DBCLI_JAVA%" %DBCLI_JAVA_OPTS% -jar "%JAR_FILE%" %*
exit /b %ERRORLEVEL%
