@echo off
title Package Windows GitHub Release Assets
cd /d "%~dp0.."

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0package_release_assets.ps1"
echo.
pause
