#!/usr/bin/env bash
set -euo pipefail

echo "========================================================"
echo "        MINECRAFT CLUSTER ORCHESTRATOR INSTALLER"
echo "========================================================"
echo ""

GITHUB_REPO="WwFour13/mc-cluster-orchestrator"
INSTALL_DIR="$HOME/minecraft-cluster"

# 1. Java 25 Check & Auto-Install
echo "[1/5] Verifying Java 25 runtime..."
get_java_major() {
    local java_command="${1:-java}"
    if [ "$java_command" = "java" ] && ! command -v java >/dev/null 2>&1; then
        printf '0'
        return
    fi
    local version
    version=$("$java_command" -version 2>&1 | awk -F '"' '/version/ {print $2; exit}' | awk -F '.' '{if ($1 == "1") print $2; else print $1}' || true)
    if [[ "$version" =~ ^[0-9]+$ ]]; then
        printf '%s' "$version"
    else
        printf '0'
    fi
}

find_java25_candidate() {
    local candidate ver
    if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
        ver=$(get_java_major "${JAVA_HOME}/bin/java")
        if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -ge 25 ]; then
            printf '%s\n' "${JAVA_HOME}/bin/java"
            return 0
        fi
    fi
    if command -v java >/dev/null 2>&1; then
        ver=$(get_java_major "java")
        if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -ge 25 ]; then
            command -v java
            return 0
        fi
    fi
    for candidate in /usr/lib/jvm/*25*/bin/java /usr/lib/jvm/*/bin/java; do
        [ -x "$candidate" ] || continue
        ver=$(get_java_major "$candidate")
        if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -ge 25 ]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

JAVA25_PATH="$(find_java25_candidate || true)"
if [ -n "$JAVA25_PATH" ]; then
    JAVA_VER=$(get_java_major "$JAVA25_PATH")
else
    JAVA_VER=$(get_java_major)
fi

if [ "$JAVA_VER" -lt 25 ] 2>/dev/null; then
    echo "  [!] Java 25+ is required for PaperMC 26.3. Installing a compatible runtime..."
    if command -v apt-get >/dev/null 2>&1; then
        . /etc/os-release
        CODENAME="${UBUNTU_CODENAME:-${VERSION_CODENAME:-}}"
        if [ -z "$CODENAME" ]; then
            echo "  [ERROR] Could not determine this distribution's Debian/Ubuntu codename."
            exit 1
        fi
        sudo apt-get update
        sudo apt-get install -y wget gpg
        sudo install -d -m 0755 /etc/apt/keyrings
        wget -qO- https://packages.adoptium.net/artifactory/api/gpg/key/public \
            | gpg --dearmor \
            | sudo tee /etc/apt/keyrings/adoptium.gpg >/dev/null
        printf 'deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb %s main\n' "$CODENAME" \
            | sudo tee /etc/apt/sources.list.d/adoptium.list >/dev/null
        sudo apt-get update
        sudo apt-get install -y temurin-25-jdk
    elif command -v dnf >/dev/null 2>&1; then
        sudo dnf install -y java-25-openjdk
    elif command -v pacman >/dev/null 2>&1; then
        sudo pacman -Sy --noconfirm jre25-openjdk
    elif command -v zypper >/dev/null 2>&1; then
        sudo zypper install -y java-25-openjdk
    else
        echo "  [ERROR] Supported package manager not found. Please install OpenJDK 25 LTS manually from:"
        echo "  https://adoptium.net/temurin/releases/?version=25"
        exit 1
    fi
    JAVA25_PATH="$(find_java25_candidate || true)"
    if [ -n "$JAVA25_PATH" ]; then
        JAVA_VER=$(get_java_major "$JAVA25_PATH")
    else
        JAVA_VER=0
    fi
    if ! [[ "$JAVA_VER" =~ ^[0-9]+$ ]] || [ "$JAVA_VER" -lt 25 ]; then
        echo "  [ERROR] Java 25 could not be located after installation."
        echo "  Install Temurin 25 and ensure it is available on PATH or under /usr/lib/jvm/."
        exit 1
    fi
    echo "  [OK] Verified Java $JAVA_VER at $JAVA25_PATH."
else
    echo "  [OK] Detected compatible Java $JAVA_VER."
fi

# 2. Prepare Directory
echo ""
echo "[2/5] Setting up installation directory at $INSTALL_DIR..."
mkdir -p "$INSTALL_DIR/bin"

fetch_text() {
    local url="$1"
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL "$url"
    elif command -v wget >/dev/null 2>&1; then
        wget -qO- "$url"
    else
        return 1
    fi
}

download_binary() {
    local url="$1"
    local dest="$2"
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL -o "$dest" "$url"
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "$dest" "$url"
    else
        echo "[ERROR] Neither curl nor wget is installed." >&2
        return 1
    fi
}

compute_sha256() {
    local file="$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$file" | awk '{print tolower($1)}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$file" | awk '{print tolower($1)}'
    else
        return 1
    fi
}

# 3. Fetch Runtime Assets from GitHub
echo ""
echo "[3/5] Downloading latest orchestrator binary..."
JAR_DOWNLOAD_URL="https://github.com/$GITHUB_REPO/releases/latest/download/MinecraftCluster.jar"
EXPECTED_SHA256=""
if RELEASE_JSON="$(fetch_text "https://api.github.com/repos/$GITHUB_REPO/releases/latest" 2>/dev/null || true)" && [ -n "$RELEASE_JSON" ]; then
    EXPECTED_SHA256="$(printf '%s' "$RELEASE_JSON" | tr '\n' ' ' | grep -oE '\{[^{}]*"name"[[:space:]]*:[[:space:]]*"MinecraftCluster\.jar"[^{}]*\}' | grep -oE '"digest"[[:space:]]*:[[:space:]]*"sha256:[0-9a-fA-F]{64}"' | head -n1 | sed -E 's/.*sha256:([0-9a-fA-F]{64})".*/\1/' | tr '[:upper:]' '[:lower:]' || true)"
fi
if [ -z "$EXPECTED_SHA256" ]; then
    if CHECKSUMS_BODY="$(fetch_text "https://github.com/$GITHUB_REPO/releases/latest/download/SHA256SUMS.txt" 2>/dev/null || true)" && [ -n "$CHECKSUMS_BODY" ]; then
        EXPECTED_SHA256="$(printf '%s\n' "$CHECKSUMS_BODY" | awk '/[[:space:]]\*?(.*\/)?MinecraftCluster\.jar$/ {print tolower($1); exit}' || true)"
    fi
fi

JAR_TMP="$INSTALL_DIR/.MinecraftCluster.jar.tmp"
download_binary "$JAR_DOWNLOAD_URL" "$JAR_TMP" || {
    rm -f "$JAR_TMP"
    echo "[ERROR] Failed to download MinecraftCluster.jar from GitHub Releases."
    exit 1
}
if [ -n "$EXPECTED_SHA256" ]; then
    if ACTUAL_SHA256="$(compute_sha256 "$JAR_TMP" 2>/dev/null)"; then
        if [ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]; then
            rm -f "$JAR_TMP"
            echo "[ERROR] SHA-256 verification failed for downloaded MinecraftCluster.jar (expected $EXPECTED_SHA256, got $ACTUAL_SHA256)."
            exit 1
        fi
        echo "  [OK] Verified SHA-256 checksum for MinecraftCluster.jar."
    fi
fi
mv -f "$JAR_TMP" "$INSTALL_DIR/MinecraftCluster.jar"

# Write native launcher wrapper matching templates/linux/MinecraftCluster
cat << 'EOF' > "$INSTALL_DIR/MinecraftCluster"
#!/usr/bin/env bash
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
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
    for candidate in /usr/lib/jvm/*25*/bin/java /usr/lib/jvm/*/bin/java; do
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
    if [ -f "MinecraftCluster.jar.update" ]; then
        mv -f "MinecraftCluster.jar.update" "MinecraftCluster.jar"
    fi

    if [ ! -f "MinecraftCluster.jar" ]; then
        echo "[ERROR] MinecraftCluster.jar not found in $SCRIPT_DIR"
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
EOF
chmod +x "$INSTALL_DIR/MinecraftCluster"

# 4. Provision verified third-party helpers (rclone & playit)
echo ""
echo "[4/5] Fetching verified rclone and playit binaries..."
JAVA_INSTALL_BIN="${JAVA25_PATH:-$(command -v java)}"
(cd "$INSTALL_DIR" && "$JAVA_INSTALL_BIN" -jar MinecraftCluster.jar install-tools)

# 5. Create Desktop Entry (.desktop)
echo ""
echo "[5/5] Creating Linux application launcher (.desktop)..."
DESKTOP_DIR="$HOME/.local/share/applications"
mkdir -p "$DESKTOP_DIR"

cat << EOF > "$DESKTOP_DIR/minecraft-cluster.desktop"
[Desktop Entry]
Type=Application
Name=Minecraft Cluster Server
Comment=Distributed Peer-to-Peer Minecraft Server Platform
Exec="$INSTALL_DIR/MinecraftCluster"
Icon=utilities-terminal
Terminal=false
Categories=Game;Network;
EOF

chmod +x "$DESKTOP_DIR/minecraft-cluster.desktop"

echo ""
echo "========================================================"
echo " [SUCCESS] Minecraft Cluster Orchestrator installed!"
echo " Location: $INSTALL_DIR"
echo " Search for 'Minecraft Cluster Server' in your App Menu."
echo "========================================================"
echo ""
echo "Launching Minecraft Cluster..."
cd "$INSTALL_DIR"
./MinecraftCluster
