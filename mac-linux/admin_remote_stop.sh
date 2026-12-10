#!/usr/bin/env bash
cd "$(dirname "$0")/.."

echo "========================================================"
echo " MC Cluster - Admin Remote Server Stop"
echo "========================================================"
echo ""
echo "This command signals the currently active host to save"
echo "all progress, warn players, and gracefully shut down."
echo ""
read -r -p "Enter shutdown reason (default: Admin maintenance): " REASON
REASON=${REASON:-Admin maintenance}

echo ""
if [ -f "dist/MinecraftCluster.jar" ]; then
    java -jar "dist/MinecraftCluster.jar" remote-stop "$REASON"
elif [ -f "$HOME/minecraft-cluster/MinecraftCluster.jar" ]; then
    java -jar "$HOME/minecraft-cluster/MinecraftCluster.jar" remote-stop "$REASON"
elif [ -f "MinecraftCluster.jar" ]; then
    java -jar "MinecraftCluster.jar" remote-stop "$REASON"
elif [ -f "minecraft-server/MinecraftCluster.jar" ]; then
    java -jar "minecraft-server/MinecraftCluster.jar" remote-stop "$REASON"
elif [ -f "minecraft-server/ServerLauncher.jar" ]; then
    java -jar "minecraft-server/ServerLauncher.jar" remote-stop "$REASON"
else
    echo "[ERROR] MinecraftCluster.jar not found! Run mac-linux/build.sh first."
    exit 1
fi

