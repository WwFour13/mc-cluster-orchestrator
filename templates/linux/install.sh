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
JAVA_VER=$(get_java_major)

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
    JAVA_VER=$(get_java_major)
    JAVA25_PATH=""
    if [ "$JAVA_VER" -lt 25 ]; then
        for candidate in /usr/lib/jvm/*25*/bin/java; do
            [ -x "$candidate" ] || continue
            candidate_version=$(get_java_major "$candidate")
            if [[ "$candidate_version" =~ ^[0-9]+$ ]] && [ "$candidate_version" -ge 25 ]; then
                JAVA_VER="$candidate_version"
                JAVA25_PATH="$candidate"
                break
            fi
        done
    fi
    if ! [[ "$JAVA_VER" =~ ^[0-9]+$ ]] || [ "$JAVA_VER" -lt 25 ]; then
        echo "  [ERROR] Java 25 could not be located after installation."
        echo "  Install Temurin 25 and ensure it is available on PATH or under /usr/lib/jvm/."
        exit 1
    fi
    if [ -n "$JAVA25_PATH" ]; then
        echo "  [OK] Verified Java $JAVA_VER at $JAVA25_PATH."
    else
        echo "  [OK] Verified Java $JAVA_VER is active."
    fi
else
    echo "  [OK] Detected compatible Java $JAVA_VER."
fi

# 2. Prepare Directory
echo ""
echo "[2/5] Setting up installation directory at $INSTALL_DIR..."
mkdir -p "$INSTALL_DIR/bin"

# 3. Fetch Runtime Assets from GitHub
echo ""
echo "[3/5] Downloading latest orchestrator binary..."
curl -fsSL -o "$INSTALL_DIR/ServerLauncher.jar" "https://github.com/$GITHUB_REPO/releases/latest/download/ServerLauncher.jar" 2>/dev/null || \
curl -fsSL -o "$INSTALL_DIR/ServerLauncher.jar" "https://raw.githubusercontent.com/$GITHUB_REPO/master/minecraft-server/ServerLauncher.jar"

# Write native launcher wrapper matching templates/linux/MinecraftCluster
cat << 'EOF' > "$INSTALL_DIR/MinecraftCluster"
#!/usr/bin/env bash
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

if [ -f "ServerLauncher.jar.update" ]; then
    mv -f "ServerLauncher.jar.update" "ServerLauncher.jar"
fi

if [ ! -f "ServerLauncher.jar" ]; then
    echo "[ERROR] ServerLauncher.jar not found in $SCRIPT_DIR"
    exit 1
fi

if [ "$#" -gt 0 ]; then
    exec java -jar ServerLauncher.jar "$@"
fi

if command -v javaw >/dev/null 2>&1; then
    nohup javaw -jar ServerLauncher.jar >/dev/null 2>&1 &
else
    nohup java -jar ServerLauncher.jar >/dev/null 2>&1 &
fi
exit 0
EOF
chmod +x "$INSTALL_DIR/MinecraftCluster"

# 4. Provision verified third-party helpers (rclone & playit)
echo ""
echo "[4/5] Fetching verified rclone and playit binaries..."
(cd "$INSTALL_DIR" && java -jar ServerLauncher.jar install-tools)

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
