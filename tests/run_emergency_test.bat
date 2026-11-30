@echo off
setlocal
cd /d "%~dp0.."

echo ========================================================
echo [MC Cluster Test] Compiling Emergency Lifecycle Test...
echo ========================================================

if not exist "tests\bin" mkdir "tests\bin"

javac --release 21 -encoding UTF-8 -cp "minecraft-server\ServerLauncher.jar;src" -d "tests\bin" src\*.java tests\backblaze\TestEmergencyOperations.java
if %ERRORLEVEL% neq 0 (
    echo [ERROR] Compilation failed.
    if /i not "%~1"=="--no-pause" if /i not "%~2"=="--no-pause" pause
    exit /b %ERRORLEVEL%
)

echo [OK] Compiled successfully. Executing Cloud Probe...
echo.

if /i "%~1"=="--no-pause" (
    java -cp "tests\bin;minecraft-server\ServerLauncher.jar" TestEmergencyOperations %2 %3 %4 %5
) else (
    java -cp "tests\bin;minecraft-server\ServerLauncher.jar" TestEmergencyOperations %*
)

if /i not "%~1"=="--no-pause" if /i not "%~2"=="--no-pause" pause
