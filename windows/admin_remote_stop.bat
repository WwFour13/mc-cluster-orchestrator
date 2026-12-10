@echo off
title Admin - Remote Stop Server
cd /d "%~dp0.."

echo ========================================================
echo  MC Cluster - Admin Remote Server Stop
echo ========================================================
echo.
echo This command signals the currently active host to save
echo all progress, warn players, and gracefully shut down.
echo.
set /p REASON="Enter shutdown reason (or press Enter for 'Admin maintenance'): "
if "%REASON%"=="" set REASON=Admin maintenance

echo.
if exist "dist\MinecraftCluster.jar" (
    java -jar "dist\MinecraftCluster.jar" remote-stop "%REASON%"
) else if exist "%LOCALAPPDATA%\MinecraftCluster\MinecraftCluster.jar" (
    java -jar "%LOCALAPPDATA%\MinecraftCluster\MinecraftCluster.jar" remote-stop "%REASON%"
) else if exist "MinecraftCluster.jar" (
    java -jar "MinecraftCluster.jar" remote-stop "%REASON%"
) else if exist "minecraft-server\MinecraftCluster.jar" (
    java -jar "minecraft-server\MinecraftCluster.jar" remote-stop "%REASON%"
) else if exist "minecraft-server\ServerLauncher.jar" (
    java -jar "minecraft-server\ServerLauncher.jar" remote-stop "%REASON%"
) else (
    echo [ERROR] MinecraftCluster.jar not found! Run windows\build.bat first.
)

echo.
pause

