@echo off
setlocal EnableExtensions DisableDelayedExpansion
set "fx=%SystemRoot%\Microsoft.NET\Framework64\v4.0.30319"
rem All .NET Framework 4.x releases use the same tools directory.
set "release=0"
for /f "tokens=1,3" %%V in ('%SystemRoot%\System32\reg.exe query "HKLM\SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full" /v Release /reg:32 2^>nul') do if "%%V"=="Release" set /a "release=%%W"
if %release% LSS 528040 goto missingFramework
if not exist "%fx%\WPF\PresentationFramework.dll" goto missingFramework
if not exist "%fx%\MSBuild.exe" goto missingFramework

rem The in-box build tools can use the installed 4.8 framework without a developer pack.
set "target=RDPMonitor.csproj"
if "%~1"=="" goto build
if /I not "%~1"=="test" goto usage
if not "%~3"=="" goto usage
set "target=Tests\DesktopTests.csproj"
set "testargs="
if /I "%~2"=="--screenshots" set "testargs=--screenshots"
if /I "%~2"=="--benchmark" set "testargs=--benchmark"
if not "%~2"=="" if not defined testargs goto usage
if "%testargs%"=="--benchmark" goto build
python.exe -I -B -c "import sys; sys.exit(sys.version_info.major != 3)" >nul 2>&1
if not "%errorlevel%"=="0" goto missingPython

:build
"%fx%\MSBuild.exe" "%~dp0%target%" /nologo /verbosity:minimal /p:Configuration=Release /p:_TargetFrameworkDirectories=%fx%\ /p:_FullFrameworkReferenceAssemblyPaths=%fx%\
if not "%errorlevel%"=="0" exit /b 1
if /I "%~1"=="test" "%~dp0Tests\bin\Release\DesktopTests.exe" %testargs%
if not "%errorlevel%"=="0" exit /b 1
exit /b 0

:usage
echo Usage: build.cmd [test [--screenshots or --benchmark]]
exit /b 2

:missingPython
echo Desktop checks require Python 3 on PATH. Use build.cmd without test to build just the app.
exit /b 1

:missingFramework
echo Building RDP Monitor requires 64-bit Windows with a desktop and .NET Framework 4.8 or later.
echo Make sure the full .NET Framework runtime includes WPF and MSBuild.
exit /b 1
