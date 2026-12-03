@echo off
setlocal
cd /d "%~dp0"
powershell.exe -NoProfile -File "%~dp0deploy\start-local.ps1" %*
exit /b %ERRORLEVEL%
