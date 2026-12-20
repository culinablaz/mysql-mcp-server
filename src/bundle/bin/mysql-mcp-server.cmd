@echo off
rem Starts mysql-mcp-server with the Java runtime that ships in this bundle.
setlocal
set "BUNDLE_HOME=%~dp0.."
"%BUNDLE_HOME%\runtime\bin\java.exe" -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -jar "%BUNDLE_HOME%\lib\mysql-mcp-server.jar" %*
exit /b %ERRORLEVEL%
