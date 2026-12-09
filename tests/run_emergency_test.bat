@echo off
setlocal
cd /d "%~dp0.."

echo ========================================================
echo [MC Cluster Test] Compiling Emergency Lifecycle Test...
echo ========================================================

if not exist "tests\bin" mkdir "tests\bin"

dir /b /s "src\*.java" > "tests\bin\sources.txt"
javac --release 21 -encoding UTF-8 -cp "minecraft-server\ServerLauncher.jar;src" -d "tests\bin" @"tests\bin\sources.txt" tests\backblaze\TestEmergencyOperations.java
set "COMPILE_ERR=%ERRORLEVEL%"
if exist "tests\bin\sources.txt" del "tests\bin\sources.txt"
if %COMPILE_ERR% neq 0 (
    echo [ERROR] Compilation failed.
    if /i not "%~1"=="--no-pause" if /i not "%~2"=="--no-pause" pause
    exit /b %COMPILE_ERR%
)

echo [OK] Compiled successfully. Executing Cloud Probe...
echo.

if /i "%~1"=="--no-pause" (
    java -cp "tests\bin;minecraft-server\ServerLauncher.jar" TestEmergencyOperations %2 %3 %4 %5
) else (
    java -cp "tests\bin;minecraft-server\ServerLauncher.jar" TestEmergencyOperations %*
)

if /i not "%~1"=="--no-pause" if /i not "%~2"=="--no-pause" pause
