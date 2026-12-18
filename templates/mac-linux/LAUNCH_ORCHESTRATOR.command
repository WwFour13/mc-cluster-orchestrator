#!/usr/bin/env bash
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

get_java_major() {
    local bin="$1"
    "$bin" -version 2>&1 | awk -F '"' '/version/ {print $2; exit}' | awk -F '.' '{if ($1 == "1") print $2; else print $1}'
}

find_java() {
    local min_ver="$1"
    local candidate ver
    if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
        ver=$(get_java_major "${JAVA_HOME}/bin/java")
        if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -ge "$min_ver" ]; then
            echo "${JAVA_HOME}/bin/java"
            return 0
        fi
    fi
    if command -v java >/dev/null 2>&1; then
        ver=$(get_java_major "java")
        if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -ge "$min_ver" ]; then
            echo "java"
            return 0
        fi
    fi
    for candidate in \
        /Library/Java/JavaVirtualMachines/*25*/Contents/Home/bin/java \
        /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java \
        /opt/homebrew/opt/openjdk*/bin/java \
        /usr/local/opt/openjdk*/bin/java; do
        [ -x "$candidate" ] || continue
        ver=$(get_java_major "$candidate")
        if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -ge "$min_ver" ]; then
            echo "$candidate"
            return 0
        fi
    done
    return 1
}

JAVA_BIN="$(find_java 25 || find_java 21 || echo "java")"

while true; do
    # Apply pending update
    if [ -f "MinecraftCluster.jar.update" ]; then
        mv -f "MinecraftCluster.jar.update" "MinecraftCluster.jar"
    fi

    if [ ! -f "MinecraftCluster.jar" ]; then
        echo "[ERROR] MinecraftCluster.jar not found in $SCRIPT_DIR!"
        exit 1
    fi

    "$JAVA_BIN" -Dcluster.wrapper=true -jar MinecraftCluster.jar "$@"
    EXIT_CODE=$?

    if [ "$EXIT_CODE" -eq 100 ] || [ -f "MinecraftCluster.jar.update" ]; then
        sleep 1
        JAVA_BIN="$(find_java 25 || find_java 21 || echo "$JAVA_BIN")"
        continue
    fi

    exit "$EXIT_CODE"
done
