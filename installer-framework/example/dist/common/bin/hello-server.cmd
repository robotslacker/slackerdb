@echo off
rem Hello Server: the fictional program installed by the installer-framework example.
rem Reads the config file (key=value) and appends the greeting to <data_dir>\hello.log every <interval> seconds.
rem Usage: hello-server.cmd <hello.conf>
setlocal EnableExtensions
if "%~1"=="" (echo usage: hello-server.cmd ^<hello.conf^> 1>&2 & exit /b 2)
set "interval=60"
for /f "usebackq tokens=1,* delims==" %%A in ("%~1") do (
    if /i "%%A"=="greeting" set "greeting=%%B"
    if /i "%%A"=="interval" set "interval=%%B"
    if /i "%%A"=="data_dir" set "data_dir=%%B"
)
if not exist "%data_dir%" mkdir "%data_dir%"
:loop
>>"%data_dir%\hello.log" echo %date% %time% %greeting%
timeout /t %interval% /nobreak >nul
goto loop
