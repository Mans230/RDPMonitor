@echo off
setlocal EnableExtensions DisableDelayedExpansion
cd /d "%~dp0" || (
  echo Extract the source checkout to a writable local folder and try again.
  pause
  exit /b 1
)
call windows\build.cmd
if errorlevel 1 (
  echo RDP Monitor could not be built. Close any running copy and check that this folder is writable.
  echo See windows\README.md for build requirements.
  pause
  exit /b 1
)
set "exe=%~dp0windows\bin\Release\2.1.0\RDPMonitor.exe"
if not exist "%exe%" goto :failed
start "" "%exe%" --suite "%~dp0."
if errorlevel 1 goto :failed
exit /b 0

:failed
echo Windows could not start RDP Monitor. Check the build output and Windows application permissions.
pause
exit /b 1
