$repoRoot = (Resolve-Path "$PSScriptRoot\..").Path
Set-Location $repoRoot

Write-Host "[Emergency Unlock] Attempting cloud and local unlock..." -ForegroundColor Cyan
if (Test-Path "$repoRoot\dist\MinecraftCluster.jar") {
    & java -jar "$repoRoot\dist\MinecraftCluster.jar" unlock
} elseif (Test-Path "$env:LOCALAPPDATA\MinecraftCluster\MinecraftCluster.jar") {
    & java -jar "$env:LOCALAPPDATA\MinecraftCluster\MinecraftCluster.jar" unlock
} elseif (Test-Path "$repoRoot\MinecraftCluster.jar") {
    & java -jar "$repoRoot\MinecraftCluster.jar" unlock
} elseif (Test-Path "$repoRoot\minecraft-server\MinecraftCluster.jar") {
    & java -jar "$repoRoot\minecraft-server\MinecraftCluster.jar" unlock
} elseif (Test-Path "$repoRoot\minecraft-server\ServerLauncher.jar") {
    & java -jar "$repoRoot\minecraft-server\ServerLauncher.jar" unlock
} else {
    Write-Host "[WARN] MinecraftCluster.jar not found in dist\ or %LOCALAPPDATA%\MinecraftCluster\." -ForegroundColor Yellow
}

