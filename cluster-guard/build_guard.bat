@echo off
setlocal enabledelayedexpansion
title Build ClusterGuard Plugin

cd /d "%~dp0"
set "GUARD_DIR=%~dp0"
if "%GUARD_DIR:~-1%"=="\" set "GUARD_DIR=%GUARD_DIR:~0,-1%"

echo ========================================================
echo [ClusterGuard] Compiling Fail-Safe Guard Plugin...
echo ========================================================

:: 1. Detect javac
set "JAVAC_BIN=javac"
where javac >nul 2>&1
if %ERRORLEVEL% neq 0 (
    if exist "%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk-21.0.13.9-hotspot\bin\javac.exe" (
        set "JAVAC_BIN=%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk-21.0.13.9-hotspot\bin\javac.exe"
    ) else if exist "C:\Program Files\JetBrains\PyCharm Community Edition 2024.3.2\jbr\bin\javac.exe" (
        set "JAVAC_BIN=C:\Program Files\JetBrains\PyCharm Community Edition 2024.3.2\jbr\bin\javac.exe"
    ) else (
        echo [ERROR] 'javac' not found on PATH or standard JDK directories.
        echo Please ensure JDK 17+ is installed.
        exit /b 1
    )
)

:: 2. Resolve Classpath: core binary, libraries, or bundled paper-api
set "CP="
if exist "%GUARD_DIR%\..\..\minecraft-server\bin\core.dat" (
    for %%A in ("%GUARD_DIR%\..\..\minecraft-server\bin\core.dat") do if %%~zA gtr 1000 set "CP=%GUARD_DIR%\..\..\minecraft-server\bin\core.dat"
)
if exist "%GUARD_DIR%\..\minecraft-server\bin\core.dat" (
    for %%A in ("%GUARD_DIR%\..\minecraft-server\bin\core.dat") do if %%~zA gtr 1000 set "CP=%GUARD_DIR%\..\minecraft-server\bin\core.dat"
)
if exist "%GUARD_DIR%\lib\paper-api-1.20.4.jar" (
    if "!CP!"=="" (set "CP=%GUARD_DIR%\lib\paper-api-1.20.4.jar") else (set "CP=!CP!;%GUARD_DIR%\lib\paper-api-1.20.4.jar")
)

echo [1/3] Using API classpath: !CP!

if "!CP!"=="" (
    where mvn >nul 2>&1
    if errorlevel 1 (
        echo [ERROR] Paper API was not found and Maven is unavailable.
        echo Install Maven or provide minecraft-server\bin\core.dat or lib\paper-api-1.20.4.jar.
        exit /b 1
    )

    echo [INFO] No local Paper API found. Building with the Maven dependency in pom.xml...
    call mvn -B -f "%GUARD_DIR%\pom.xml" clean package -DskipTests
    if errorlevel 1 (
        echo [ERROR] ClusterGuard Maven build failed.
        exit /b 1
    )

    set "PLUGINS_DEST=%GUARD_DIR%\..\minecraft-server\plugins"
    if not exist "!PLUGINS_DEST!" mkdir "!PLUGINS_DEST!"
    if not exist "%GUARD_DIR%\target\ClusterGuard.jar" (
        echo [ERROR] Maven did not produce ClusterGuard.jar.
        exit /b 1
    )
    copy /y "%GUARD_DIR%\target\ClusterGuard.jar" "!PLUGINS_DEST!\ClusterGuard.jar" >nul
    if errorlevel 1 (
        echo [ERROR] Failed to deploy ClusterGuard.jar.
        exit /b 1
    )
    echo [SUCCESS] ClusterGuard plugin built with Maven and deployed to !PLUGINS_DEST!\ClusterGuard.jar
    exit /b 0
)

:: 3. Prepare build output directory
if exist "%GUARD_DIR%\target-build" rd /s /q "%GUARD_DIR%\target-build"
mkdir "%GUARD_DIR%\target-build"

echo [2/3] Compiling ClusterGuard.java...
"%JAVAC_BIN%" --release 21 -encoding UTF-8 -cp "!CP!" -d "%GUARD_DIR%\target-build" "%GUARD_DIR%\src\main\java\com\cluster\guard\ClusterGuard.java"
if %ERRORLEVEL% neq 0 (
    echo [ERROR] Plugin compilation failed!
    rd /s /q "%GUARD_DIR%\target-build"
    exit /b %ERRORLEVEL%
)

copy /y "%GUARD_DIR%\src\main\resources\plugin.yml" "%GUARD_DIR%\target-build\plugin.yml" >nul

:: 4. Resolve destination
set "PLUGINS_DEST="
if exist "%GUARD_DIR%\..\..\minecraft-server\plugins" set "PLUGINS_DEST=%GUARD_DIR%\..\..\minecraft-server\plugins"
if exist "%GUARD_DIR%\..\minecraft-server\plugins" set "PLUGINS_DEST=%GUARD_DIR%\..\minecraft-server\plugins"
if "!PLUGINS_DEST!"=="" (
    if exist "%GUARD_DIR%\..\..\minecraft-server" (
        mkdir "%GUARD_DIR%\..\..\minecraft-server\plugins"
        set "PLUGINS_DEST=%GUARD_DIR%\..\..\minecraft-server\plugins"
    ) else if exist "%GUARD_DIR%\..\minecraft-server" (
        mkdir "%GUARD_DIR%\..\minecraft-server\plugins"
        set "PLUGINS_DEST=%GUARD_DIR%\..\minecraft-server\plugins"
    ) else (
        set "PLUGINS_DEST=%GUARD_DIR%"
    )
)

echo [3/3] Packaging and deploying ClusterGuard.jar...
set "PKG_PS1=%GUARD_DIR%\..\windows\package_jar.ps1"
if not exist "!PKG_PS1!" set "PKG_PS1=%GUARD_DIR%\..\package_jar.ps1"
powershell -NoProfile -ExecutionPolicy Bypass -File "!PKG_PS1!" -SourceDir "%GUARD_DIR%\target-build" -DestJar "!PLUGINS_DEST!\ClusterGuard.jar"
if errorlevel 1 (
    echo [ERROR] Failed to package ClusterGuard.jar.
    rd /s /q "%GUARD_DIR%\target-build"
    exit /b 1
)
if not exist "!PLUGINS_DEST!\ClusterGuard.jar" (
    echo [ERROR] ClusterGuard.jar was not produced.
    rd /s /q "%GUARD_DIR%\target-build"
    exit /b 1
)
rd /s /q "%GUARD_DIR%\target-build"

echo [SUCCESS] ClusterGuard plugin built and deployed to !PLUGINS_DEST!\ClusterGuard.jar
