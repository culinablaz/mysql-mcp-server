@echo off
rem Starts safer-sql-mcp with the Java runtime that ships in this bundle.
setlocal
set "BUNDLE_HOME=%~dp0.."
"%BUNDLE_HOME%\runtime\bin\java.exe" -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -jar "%BUNDLE_HOME%\lib\safer-sql-mcp.jar" %*
exit /b %ERRORLEVEL%
