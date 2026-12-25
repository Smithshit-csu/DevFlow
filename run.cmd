@echo off
REM ==========================================================
REM  CliCoding launcher for Windows (cmd.exe / PowerShell)
REM
REM  Why this script is needed:
REM  cmd.exe defaults to code page 936 (GBK), but "mvn exec:java"
REM  runs inside the Maven JVM whose output is UTF-8 encoded.
REM  The mismatch produces mojibake for Chinese text.
REM  This script switches the console to UTF-8 (65001) first.
REM
REM  Note: this file is kept ASCII-only on purpose. cmd.exe parses
REM  batch files using the OEM code page, so non-ASCII comments
REM  would be garbled or could break parsing.
REM ==========================================================
setlocal

REM Remember the current code page so we can restore it on exit
for /f "tokens=2 delims=:" %%a in ('chcp') do set "OLD_CP=%%a"
set "OLD_CP=%OLD_CP: =%"

chcp 65001 >nul 2>&1

cd /d "%~dp0"

REM Prefer the packaged fat jar (mvn package) over mvn exec:java:
REM starting the jar skips the Maven JVM and compiles nothing.
if exist "target\clicoding.jar" (
    java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar target\clicoding.jar %*
) else (
    call mvn -q -DskipTests package
    if not errorlevel 1 java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar target\clicoding.jar %*
)
set "EXIT_CODE=%ERRORLEVEL%"

REM Restore the original code page
if defined OLD_CP chcp %OLD_CP% >nul 2>&1

exit /b %EXIT_CODE%
