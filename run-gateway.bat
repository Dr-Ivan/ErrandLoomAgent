@echo off
setlocal EnableExtensions DisableDelayedExpansion
powershell.exe -NoLogo -NoProfile -File "%~dp0Run-ErrandLoom.ps1"
exit /b %ERRORLEVEL%
