#!/usr/bin/env bash
cd "$(dirname "$0")"

# Apply pending update
if [ -f "MinecraftCluster.jar.update" ]; then
    mv -f "MinecraftCluster.jar.update" "MinecraftCluster.jar"
fi

if [ ! -f "MinecraftCluster.jar" ]; then
    echo "[ERROR] MinecraftCluster.jar not found!"
    exit 1
fi

java -jar MinecraftCluster.jar "$@"
EXIT_CODE=$?

if [ "$EXIT_CODE" -eq 100 ] || [ -f "MinecraftCluster.jar.update" ]; then
    if [ -f "MinecraftCluster.jar.update" ]; then
        mv -f "MinecraftCluster.jar.update" "MinecraftCluster.jar"
    fi
    exec "$0" "$@"
fi
