#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 ]]; then
    echo "Usage: $0 <macos|linux> [output-directory]" >&2
    exit 2
fi

platform="$1"
case "$platform" in
    macos)
        archive_name="Minecraft-Cluster-macOS.zip"
        required_launchers=("templates/mac-linux/LAUNCH_ORCHESTRATOR.command" "templates/mac-linux/Setup_Mac_App.command")
        ;;
    linux)
        archive_name="Minecraft-Cluster-Linux.zip"
        required_launchers=("install.sh" "templates/linux/MinecraftCluster")
        ;;
    *)
        echo "Unsupported platform '$platform'; expected macos or linux." >&2
        exit 2
        ;;
esac

root_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
server_dir="$root_dir/dist"
if [[ ! -d "$server_dir" && -d "$root_dir/minecraft-server" ]]; then
    server_dir="$root_dir/minecraft-server"
fi
output_dir="${2:-$root_dir/out/release}"

if [[ ! -f "$server_dir/MinecraftCluster.jar" ]]; then
    echo "Required build output not found: $server_dir/MinecraftCluster.jar" >&2
    exit 1
fi
if [[ ! -f "$server_dir/plugins/ClusterGuard.jar" ]]; then
    echo "Required build output not found: $server_dir/plugins/ClusterGuard.jar" >&2
    exit 1
fi

for launcher in "${required_launchers[@]}"; do
    if [[ ! -f "$root_dir/$launcher" ]]; then
        echo "Required launcher not found: $root_dir/$launcher" >&2
        exit 1
    fi
done

mkdir -p "$output_dir"
output_dir="$(cd "$output_dir" && pwd)"
stage_dir="$(mktemp -d)"
verify_dir="$(mktemp -d)"
trap 'rm -rf "$stage_dir" "$verify_dir"' EXIT

target_dir="$stage_dir/Minecraft-Cluster"
mkdir -p "$target_dir"
cp "$server_dir/MinecraftCluster.jar" "$target_dir/"

if [[ "$platform" == "macos" ]]; then
    cp "$root_dir/templates/mac-linux/LAUNCH_ORCHESTRATOR.command" "$target_dir/"
    cp "$root_dir/templates/mac-linux/Setup_Mac_App.command" "$target_dir/"
    chmod 755 "$target_dir/LAUNCH_ORCHESTRATOR.command" "$target_dir/Setup_Mac_App.command"
else
    cp "$root_dir/install.sh" "$target_dir/"
    cp "$root_dir/templates/linux/MinecraftCluster" "$target_dir/"
    chmod 755 "$target_dir/install.sh" "$target_dir/MinecraftCluster"
fi

cp "$root_dir/templates/rclone-filter.txt" "$root_dir/templates/admin-dist-filter.txt" "$target_dir/"
for file in \
    "$root_dir/templates/eula.txt" \
    "$root_dir/templates/config.example.json" \
    "$server_dir/spigot.yml" \
    "$server_dir/bukkit.yml" \
    "$root_dir/LICENSE" \
    "$root_dir/THIRD-PARTY-NOTICES.md"; do
    if [[ -f "$file" ]]; then
        destination_name="$(basename "$file")"
        if [[ "$destination_name" == "config.example.json" ]]; then
            destination_name="[template]config.json"
        fi
        cp "$file" "$target_dir/$destination_name"
    fi
done

shopt -s nullglob
plugin_files=("$server_dir/plugins/"*.jar)
if (( ${#plugin_files[@]} > 0 )); then
    mkdir -p "$target_dir/plugins"
    for plugin in "${plugin_files[@]}"; do
        if [[ "$(basename "$plugin")" != *playit* ]]; then
            cp "$plugin" "$target_dir/plugins/"
        fi
    done
fi

mkdir -p "$target_dir/bin"
if [[ -f "$server_dir/bin/icon.ico" ]]; then
    cp "$server_dir/bin/icon.ico" "$target_dir/bin/"
elif [[ -f "$root_dir/templates/icon.ico" ]]; then
    cp "$root_dir/templates/icon.ico" "$target_dir/bin/"
fi

archive_path="$output_dir/$archive_name"
rm -f "$archive_path"
(cd "$stage_dir" && zip -qr -X "$archive_path" Minecraft-Cluster)
unzip -q "$archive_path" -d "$verify_dir"

if [[ "$platform" == "macos" ]]; then
    test -x "$verify_dir/Minecraft-Cluster/LAUNCH_ORCHESTRATOR.command"
    test -x "$verify_dir/Minecraft-Cluster/Setup_Mac_App.command"
else
    test -x "$verify_dir/Minecraft-Cluster/install.sh"
    test -x "$verify_dir/Minecraft-Cluster/MinecraftCluster"
fi

if unzip -Z1 "$archive_path" | grep -Eq '(^|/)(config\.json|playit\.toml|\.cluster_session|\.server_active\.lock|\.lost_host_recovery\.json|core\.dat|rclone|rclone\.exe|playit|playit\.exe)$'; then
    echo "Refusing to package a private, local-state, or third-party binary file." >&2
    exit 1
fi

echo "Created and verified $archive_path"
