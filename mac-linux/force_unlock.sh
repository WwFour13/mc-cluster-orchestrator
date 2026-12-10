#!/usr/bin/env bash
cd "$(dirname "$0")/.."

echo "[Emergency Unlock] Attempting cloud and local unlock..."
if [ -f "dist/MinecraftCluster.jar" ]; then
    java -jar "dist/MinecraftCluster.jar" unlock
elif [ -f "$HOME/minecraft-cluster/MinecraftCluster.jar" ]; then
    java -jar "$HOME/minecraft-cluster/MinecraftCluster.jar" unlock
elif [ -f "MinecraftCluster.jar" ]; then
    java -jar "MinecraftCluster.jar" unlock
elif [ -f "minecraft-server/MinecraftCluster.jar" ]; then
    java -jar "minecraft-server/MinecraftCluster.jar" unlock
elif [ -f "minecraft-server/ServerLauncher.jar" ]; then
    java -jar "minecraft-server/ServerLauncher.jar" unlock
else
    echo "[WARN] MinecraftCluster.jar not found in dist/ or $HOME/minecraft-cluster/."
    exit 1
fi

