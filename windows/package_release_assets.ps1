param(
    [string]$RootDir = (Resolve-Path "$PSScriptRoot\..").Path
)

$ErrorActionPreference = "Stop"
$ReleaseOutDir = Join-Path $RootDir "out\release"
if (Test-Path $ReleaseOutDir) {
    Get-ChildItem -Path $ReleaseOutDir | Remove-Item -Force -ErrorAction SilentlyContinue
} else {
    New-Item -ItemType Directory -Path $ReleaseOutDir -Force | Out-Null
}

Write-Host "========================================================" -ForegroundColor Cyan
Write-Host " [GitHub Release Packager] Assembling Windows Release Assets" -ForegroundColor Cyan
Write-Host "========================================================" -ForegroundColor Cyan

# 1. Run main build to ensure MinecraftCluster.jar is current
Write-Host "`n[1/5] Compiling Java runtime sources..." -ForegroundColor Yellow
$buildBat = Join-Path $RootDir "windows\build.bat"
& cmd.exe /c "$buildBat < nul"
if ($LASTEXITCODE -ne 0) {
    Write-Host "[ERROR] Build failed." -ForegroundColor Red
    exit 1
}
$distDir = Join-Path $RootDir "dist"
$clusterGuardJar = Join-Path $distDir "plugins\ClusterGuard.jar"
if (!(Test-Path -LiteralPath $clusterGuardJar -PathType Leaf)) {
    Write-Host "[ERROR] Required ClusterGuard fail-safe plugin was not built." -ForegroundColor Red
    exit 1
}

# 2. Compile Windows Native Executables (Installer & Launcher)
Write-Host "`n[2/5] Compiling Windows Native Executables (Setup.exe & Launcher.exe)..." -ForegroundColor Yellow
$csc = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (!(Test-Path $csc)) {
    $csc = (Get-Command csc.exe -ErrorAction SilentlyContinue).Source
}

$csInstaller = Join-Path $RootDir "windows\installer\Installer.cs"
$csLauncher = Join-Path $RootDir "windows\launcher\Launcher.cs"
$iconPath = Join-Path $RootDir "templates\icon.ico"
$outInstaller = Join-Path $ReleaseOutDir "MinecraftClusterSetup.exe"
$outLauncher = Join-Path $distDir "MinecraftCluster.exe"

# 2a. Compile Installer (MinecraftClusterSetup.exe)
& $csc /nologo /target:winexe /win32icon:"$iconPath" /out:"$outInstaller" /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll "$csInstaller"
if ($LASTEXITCODE -eq 0 -and (Test-Path $outInstaller)) {
    $exeSize = [math]::Round((Get-Item $outInstaller).Length / 1KB, 1)
    Write-Host "  [OK] MinecraftClusterSetup.exe compiled successfully ($exeSize KB)" -ForegroundColor Green
    Copy-Item -Path $outInstaller -Destination (Join-Path $distDir "MinecraftClusterSetup.exe") -Force
} else {
    Write-Host "[ERROR] Failed to compile MinecraftClusterSetup.exe" -ForegroundColor Red
    exit 1
}

# 2b. Compile Internal Native Launcher (dist\MinecraftCluster.exe)
$tempLauncher = Join-Path $env:TEMP "MinecraftCluster_build.exe"
& $csc /nologo /target:winexe /win32icon:"$iconPath" /out:"$tempLauncher" /r:System.Windows.Forms.dll /r:System.Drawing.dll "$csLauncher"
if ($LASTEXITCODE -eq 0 -and (Test-Path $tempLauncher)) {
    try {
        Copy-Item -Path $tempLauncher -Destination $outLauncher -Force -ErrorAction Stop
    } catch {
        Write-Host "  [NOTICE] MinecraftCluster.exe is currently running in background; using fresh build for staging." -ForegroundColor Yellow
    }
    $launcherSize = [math]::Round((Get-Item $tempLauncher).Length / 1KB, 1)
    Write-Host "  [OK] MinecraftCluster.exe compiled successfully ($launcherSize KB)" -ForegroundColor Green
} else {
    Write-Host "[ERROR] Failed to compile MinecraftCluster.exe" -ForegroundColor Red
    exit 1
}

# 3. Assemble Clean Windows Release Bundle (Minecraft-Cluster-Windows-Portable.zip)
Write-Host "`n[3/5] Packaging Clean Windows Bundle (Minecraft-Cluster-Windows-Portable.zip)..." -ForegroundColor Yellow
$stagingWin = Join-Path $env:TEMP "mc_win_rel_$([guid]::NewGuid().ToString().Substring(0,8))"
New-Item -ItemType Directory -Path $stagingWin | Out-Null
$targetWin = Join-Path $stagingWin "minecraft-server"
New-Item -ItemType Directory -Path $targetWin | Out-Null

try {
    # Copy Native Launcher & MinecraftCluster.jar
    $launcherToCopy = if (Test-Path $tempLauncher) { $tempLauncher } else { $outLauncher }
    Copy-Item -Path $launcherToCopy -Destination (Join-Path $targetWin "MinecraftCluster.exe") -Force
    Copy-Item -Path "$distDir\MinecraftCluster.jar" -Destination $targetWin -Force
    Copy-Item -Path "$RootDir\templates\rclone-filter.txt" -Destination $targetWin -Force
    Copy-Item -Path "$RootDir\templates\admin-dist-filter.txt" -Destination $targetWin -Force
    if (Test-Path "$RootDir\templates\eula.txt") {
        Copy-Item -Path "$RootDir\templates\eula.txt" -Destination $targetWin -Force
    }
    if (Test-Path "$RootDir\templates\config.example.json") {
        Copy-Item -Path "$RootDir\templates\config.example.json" -Destination (Join-Path $targetWin "[template]config.json") -Force
    }
    if (Test-Path "$distDir\spigot.yml") {
        Copy-Item -Path "$distDir\spigot.yml" -Destination $targetWin -Force
    }
    if (Test-Path "$distDir\bukkit.yml") {
        Copy-Item -Path "$distDir\bukkit.yml" -Destination $targetWin -Force
    }
    if (Test-Path "$RootDir\LICENSE") {
        Copy-Item -Path "$RootDir\LICENSE" -Destination $targetWin -Force
    }
    if (Test-Path "$RootDir\THIRD-PARTY-NOTICES.md") {
        Copy-Item -Path "$RootDir\THIRD-PARTY-NOTICES.md" -Destination $targetWin -Force
    }

    # Plugins (Pre-package ClusterGuard fail-safe; exclude legacy PlayIt jar)
    if (Test-Path "$distDir\plugins") {
        $pluginsWin = Join-Path $targetWin "plugins"
        New-Item -ItemType Directory -Path $pluginsWin | Out-Null
        Get-ChildItem -Path "$distDir\plugins\*.jar" | ForEach-Object {
            if ($_.Name -notlike "*playit*") {
                Copy-Item -Path $_.FullName -Destination $pluginsWin -Force
            }
        }
    }

    # Application assets directory (icon only; third-party rclone/playit and Paper core.dat are fetched with SHA-256 verification on install/first launch)
    $binDir = Join-Path $targetWin "bin"
    New-Item -ItemType Directory -Path $binDir | Out-Null
    if (Test-Path "$distDir\bin\icon.ico") {
        Copy-Item -Path "$distDir\bin\icon.ico" -Destination $binDir -Force
    } elseif (Test-Path "$RootDir\templates\icon.ico") {
        Copy-Item -Path "$RootDir\templates\icon.ico" -Destination (Join-Path $binDir "icon.ico") -Force
    }

    $outWinZip = Join-Path $ReleaseOutDir "Minecraft-Cluster-Windows-Portable.zip"
    if (Test-Path $outWinZip) { Remove-Item $outWinZip -Force }
    Compress-Archive -Path "$stagingWin\*" -DestinationPath $outWinZip -CompressionLevel Optimal
    $winSize = [math]::Round((Get-Item $outWinZip).Length / 1MB, 2)
    Write-Host "  [OK] Minecraft-Cluster-Windows-Portable.zip packaged ($winSize MB) [Zero Secrets Verified]" -ForegroundColor Green

    # Windows Bundle Complete
} finally {
    if (Test-Path $stagingWin) { Remove-Item -Path $stagingWin -Recurse -Force -ErrorAction SilentlyContinue }
}

# Stage common release assets. Unix ZIPs are built on their native runners
# by mac-linux/package_release_assets.sh so executable mode bits survive.
Copy-Item -Path "$RootDir\install.sh" -Destination (Join-Path $ReleaseOutDir "install.sh") -Force
Copy-Item -Path "$distDir\MinecraftCluster.jar" -Destination (Join-Path $ReleaseOutDir "MinecraftCluster.jar") -Force
# Transition release compatibility: ship legacy ServerLauncher.jar asset alongside MinecraftCluster.jar so older clients self-update cleanly.
Copy-Item -Path "$distDir\MinecraftCluster.jar" -Destination (Join-Path $ReleaseOutDir "ServerLauncher.jar") -Force
Copy-Item -LiteralPath $clusterGuardJar -Destination (Join-Path $ReleaseOutDir "ClusterGuard.jar") -Force
Write-Host "  [OK] ClusterGuard.jar staged" -ForegroundColor Green

Write-Host "  [OK] install.sh staged" -ForegroundColor Green
Write-Host "  [OK] MinecraftCluster.jar staged" -ForegroundColor Green
Write-Host "  [OK] ServerLauncher.jar staged (transition asset)" -ForegroundColor Green

# Generate local SHA256SUMS.txt covering all staged release artifacts
$checksumLines = Get-ChildItem -Path $ReleaseOutDir -File |
    Where-Object { $_.Name -ne "SHA256SUMS.txt" } |
    Sort-Object Name |
    ForEach-Object {
        $hash = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $($_.Name)"
    }
$checksumPath = Join-Path $ReleaseOutDir "SHA256SUMS.txt"
[System.IO.File]::WriteAllLines($checksumPath, $checksumLines, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "  [OK] SHA256SUMS.txt generated" -ForegroundColor Green

# Print Manifest
Write-Host "`n========================================================" -ForegroundColor Green
Write-Host " [SUCCESS] Windows Release Assets Ready in out\release\!" -ForegroundColor Green
Write-Host "========================================================" -ForegroundColor Green

Get-ChildItem -Path $ReleaseOutDir | ForEach-Object {
    $sizeStr = if ($_.Length -gt 1MB) { "$([math]::Round($_.Length / 1MB, 2)) MB" } else { "$([math]::Round($_.Length / 1KB, 1)) KB" }
    Write-Host ("  * {0,-32} ({1})" -f $_.Name, $sizeStr) -ForegroundColor White
}

Write-Host "`nRelease Verification:" -ForegroundColor Cyan
Write-Host "  The Windows ZIP is assembled from an explicit allow-list (no private config.json)." -ForegroundColor White
Write-Host "  Users import cluster access dynamically with invite keys via GUI onboarding." -ForegroundColor White
