@echo off
setlocal
set "PYTHON_EXE="
for /f "delims=" %%P in ('where.exe python.exe 2^>nul') do (
    echo %%P | findstr /i "WindowsApps" >nul || if not defined PYTHON_EXE set "PYTHON_EXE=%%P"
)
if defined PYTHON_EXE (
    "%PYTHON_EXE%" "%~dp0pair_phone.py" %*
) else (
    py.exe -3 "%~dp0pair_phone.py" %*
)
set "RESULT=%errorlevel%"
if not "%RESULT%"=="0" pause
exit /b %RESULT%
