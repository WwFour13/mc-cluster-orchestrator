#!/usr/bin/env bash
cd "$(dirname "$0")"

SERVER_DIR="$(pwd)"
APP_DIR="$HOME/Desktop/Minecraft Cluster Server.app"

echo "========================================================"
echo " Installing Minecraft Cluster Server Mac App..."
echo "========================================================"

mkdir -p "$APP_DIR/Contents/MacOS"
mkdir -p "$APP_DIR/Contents/Resources"

cat << 'EOF' > "$APP_DIR/Contents/Info.plist"
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleExecutable</key>
    <string>run.sh</string>
    <key>CFBundleName</key>
    <string>Minecraft Cluster Server</string>
    <key>CFBundleIdentifier</key>
    <string>com.minecraft.cluster</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleVersion</key>
    <string>2.2.0</string>
</dict>
</plist>
EOF

cat << 'EOF' > "$APP_DIR/Contents/MacOS/run.sh"
#!/usr/bin/env bash
APP_CONTENTS="$(cd "$(dirname "$0")/.." && pwd)"
SERVER_DIR="$(cat "$APP_CONTENTS/Resources/server_dir.txt" 2>/dev/null || true)"
if [ -z "$SERVER_DIR" ]; then
    exit 1
fi

# Check Java 21+ (Java 25+ preferred for hosting PaperMC 26.3) across JAVA_HOME, PATH, Homebrew, and macOS JVMs
get_java_major() {
    local bin="$1"
    "$bin" -version 2>&1 | awk -F '"' '/version/ {print $2; exit}' | awk -F '.' '{if ($1 == "1") print $2; else print $1}'
}

JAVA_VER=0
check_candidate() {
    local candidate="$1"
    [ -n "$candidate" ] && [ -x "$candidate" ] || return 0
    local ver
    ver=$(get_java_major "$candidate")
    if [[ "$ver" =~ ^[0-9]+$ ]] && [ "$ver" -gt "$JAVA_VER" ]; then
        JAVA_VER="$ver"
    fi
}

if [ -n "${JAVA_HOME:-}" ]; then
    check_candidate "${JAVA_HOME}/bin/java"
fi
if command -v java >/dev/null 2>&1; then
    check_candidate "$(command -v java)"
fi
for candidate in \
    /Library/Java/JavaVirtualMachines/*25*/Contents/Home/bin/java \
    /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java \
    /opt/homebrew/opt/openjdk*/bin/java \
    /usr/local/opt/openjdk*/bin/java; do
    check_candidate "$candidate"
done

if ! [[ "$JAVA_VER" =~ ^[0-9]+$ ]] || [ "$JAVA_VER" -lt 21 ]; then
    CHOICE=$(osascript -e 'display dialog "Java 25 (or Java 21+ for launcher UI) was not detected. Hosting PaperMC 26.3 requires Java 25 LTS or newer.\nWould you like to open the official Eclipse Adoptium Java 25 download page?" buttons {"Cancel", "Download Java 25"} default button 2 with title "Java 25 Required"')
    if [[ "$CHOICE" == *"Download"* ]]; then
        open "https://adoptium.net/temurin/releases/?version=25"
    fi
    exit 1
fi

osascript - "$SERVER_DIR" << 'APPLESCRIPT'
on run argv
    set serverDir to item 1 of argv
    tell application "Terminal"
        do script "cd " & quoted form of serverDir & " && ./LAUNCH_ORCHESTRATOR.command"
    end tell
end run
APPLESCRIPT
EOF
printf '%s' "$SERVER_DIR" > "$APP_DIR/Contents/Resources/server_dir.txt"

chmod +x "$APP_DIR/Contents/MacOS/run.sh"
chmod +x "$SERVER_DIR/LAUNCH_ORCHESTRATOR.command"

echo ""
echo "========================================================"
echo " [SUCCESS] Minecraft Cluster Server.app created on your Desktop!"
echo "========================================================"
echo ""
echo " 1. Desktop: Double-click 'Minecraft Cluster Server' on your Desktop."
echo " 2. Dock:    Drag 'Minecraft Cluster Server.app' into your Mac Dock to pin it!"
echo " 3. Search:  Press Cmd+Space and type 'Minecraft Cluster' to launch anytime."
echo ""
