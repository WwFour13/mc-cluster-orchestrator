package com.cluster.cluster;

import com.cluster.util.ClusterUtils;
import com.cluster.util.MiniJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-Cluster Workspace Registry for Minecraft Cluster Orchestrator.
 * Manages multiple server instances on a single machine, storing cluster definitions
 * in ~/.minecraft-cluster/clusters.json (or local clusters.json).
 */
public class ClusterRegistry {

    private static ClusterRegistry instance;

    private Path registryFilePath;
    private String activeClusterId = "";
    private String storageRoot = "";
    private final List<ClusterProfile> clusters = new ArrayList<>();

    public static class ClusterProfile {
        public String id;
        public String name;
        public String path;
        public String bucket;
        public String serverAddress;
        public long lastActive;

        public ClusterProfile() {
            this.id = "";
            this.name = "";
            this.path = "";
            this.bucket = "";
            this.serverAddress = "";
            this.lastActive = System.currentTimeMillis();
        }

        public ClusterProfile(String id, String name, String path, String bucket, String serverAddress) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : id;
            this.path = path != null ? path : "";
            this.bucket = bucket != null ? bucket : "";
            this.serverAddress = serverAddress != null ? serverAddress : "";
            this.lastActive = System.currentTimeMillis();
        }

        @Override
        public String toString() {
            return name != null && !name.isEmpty() ? name : id;
        }

        public Path getDirectory() {
            return Paths.get(path);
        }
    }

    /** Returns the global orchestrator configuration directory ({@code ~/.minecraft-cluster}). */
    public static Path resolveGlobalConfigDirectory() {
        String userHome = System.getProperty("user.home", "");
        return Paths.get(userHome, ".minecraft-cluster").toAbsolutePath().normalize();
    }

    /** Returns the default storage root directory ({@code ~/MinecraftClusters}). */
    public static Path resolveDefaultStorageRoot() {
        String userHome = System.getProperty("user.home", "");
        return Paths.get(userHome, "MinecraftClusters").toAbsolutePath().normalize();
    }

    private ClusterRegistry(Path fallbackRoot) {
        // Resolve ~/.minecraft-cluster/clusters.json
        Path configDir = resolveGlobalConfigDirectory();
        try {
            if (!Files.exists(configDir)) {
                Files.createDirectories(configDir);
            }
            this.registryFilePath = configDir.resolve("clusters.json");
        } catch (Exception e) {
            // Fallback to workspace root
            this.registryFilePath = fallbackRoot.resolve("clusters.json");
        }

        // Default storage root for new servers: ~/MinecraftClusters
        this.storageRoot = resolveDefaultStorageRoot().toString();

        load(fallbackRoot);
    }

    public static synchronized ClusterRegistry getInstance(Path fallbackRoot) {
        if (instance == null) {
            instance = new ClusterRegistry(fallbackRoot);
        }
        return instance;
    }

    public synchronized List<ClusterProfile> getClusters() {
        return Collections.unmodifiableList(new ArrayList<>(clusters));
    }

    public synchronized ClusterProfile getActiveCluster() {
        for (ClusterProfile cp : clusters) {
            if (cp.id.equalsIgnoreCase(activeClusterId)) {
                return cp;
            }
        }
        if (!clusters.isEmpty()) {
            return clusters.get(0);
        }
        return null;
    }

    public synchronized Path getActiveClusterPath(Path fallback) {
        ClusterProfile active = getActiveCluster();
        if (active != null && !active.path.isEmpty()) {
            try {
                Path p = Paths.get(active.path);
                if (Files.exists(p)) {
                    return p;
                }
            } catch (Exception ignored) {}
        }
        return fallback;
    }

    public synchronized void setActiveClusterId(String id) {
        this.activeClusterId = id != null ? id : "";
        ClusterProfile cp = getActiveCluster();
        if (cp != null) {
            cp.lastActive = System.currentTimeMillis();
        }
        save();
    }

    public synchronized void registerCluster(ClusterProfile profile) {
        if (profile == null || profile.id.isEmpty()) return;
        boolean replaced = false;
        for (int i = 0; i < clusters.size(); i++) {
            if (clusters.get(i).id.equalsIgnoreCase(profile.id)) {
                clusters.set(i, profile);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            clusters.add(profile);
        }
        this.activeClusterId = profile.id;
        save();
    }

    public synchronized void removeCluster(String id) {
        clusters.removeIf(c -> c.id.equalsIgnoreCase(id));
        if (activeClusterId.equalsIgnoreCase(id)) {
            activeClusterId = !clusters.isEmpty() ? clusters.get(0).id : "";
        }
        save();
    }

    public synchronized String getStorageRoot() {
        if (storageRoot == null || storageRoot.isBlank()) {
            storageRoot = resolveDefaultStorageRoot().toString();
        }
        return storageRoot;
    }

    public synchronized void setStorageRoot(String storageRoot) {
        this.storageRoot = (storageRoot != null && !storageRoot.isBlank())
                ? storageRoot
                : resolveDefaultStorageRoot().toString();
        save();
    }

    public synchronized void load(Path fallbackRoot) {
        if (Files.exists(registryFilePath)) {
            try {
                String content = Files.readString(registryFilePath);
                parseJson(content);
                if (!clusters.isEmpty()) {
                    return;
                }
            } catch (Exception e) {
                System.err.println("[ClusterRegistry] Failed to parse existing clusters.json: " + e.getMessage());
            }
        }

        // Auto-migration: If no clusters are registered, check fallbackRoot/config.json
        Path localCfg = fallbackRoot.resolve("config.json");
        if (Files.exists(localCfg)) {
            try {
                String json = Files.readString(localCfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String domain = ClusterUtils.extractJsonString(json, "domain");
                String name = "Default Cluster";
                if (!bucket.isEmpty()) {
                    name = bucket;
                }

                ClusterProfile defaultProfile = new ClusterProfile(
                        "default-cluster",
                        name,
                        fallbackRoot.toAbsolutePath().toString(),
                        bucket,
                        domain
                );
                clusters.add(defaultProfile);
                activeClusterId = defaultProfile.id;
                if (fallbackRoot.getParent() != null) {
                    this.storageRoot = fallbackRoot.getParent().toString();
                }
                save();
                System.out.println("[ClusterRegistry] Auto-migrated active server to cluster profile: " + name);
            } catch (Exception e) {
                System.err.println("[ClusterRegistry] Auto-migration error: " + e.getMessage());
            }
        }
    }

    public synchronized void save() {
        try {
            if (registryFilePath.getParent() != null && !Files.exists(registryFilePath.getParent())) {
                Files.createDirectories(registryFilePath.getParent());
            }

            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"active_cluster\": \"").append(escapeJson(activeClusterId)).append("\",\n");
            sb.append("  \"storage_root\": \"").append(escapeJson(storageRoot)).append("\",\n");
            sb.append("  \"clusters\": [\n");

            for (int i = 0; i < clusters.size(); i++) {
                ClusterProfile cp = clusters.get(i);
                sb.append("    {\n");
                sb.append("      \"id\": \"").append(escapeJson(cp.id)).append("\",\n");
                sb.append("      \"name\": \"").append(escapeJson(cp.name)).append("\",\n");
                sb.append("      \"path\": \"").append(escapeJson(cp.path)).append("\",\n");
                sb.append("      \"bucket\": \"").append(escapeJson(cp.bucket)).append("\",\n");
                sb.append("      \"server_address\": \"").append(escapeJson(cp.serverAddress)).append("\",\n");
                sb.append("      \"last_active\": ").append(cp.lastActive).append("\n");
                sb.append("    }").append(i < clusters.size() - 1 ? "," : "").append("\n");
            }

            sb.append("  ]\n");
            sb.append("}\n");

            Path tmpFile = registryFilePath.resolveSibling(registryFilePath.getFileName().toString() + ".tmp");
            Files.writeString(tmpFile, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmpFile, registryFilePath,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, registryFilePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[ClusterRegistry] Failed to save clusters.json: " + e.getMessage());
        }
    }

    public static synchronized List<Path> peekRegisteredClusterDirectories() {
        List<Path> paths = new ArrayList<>();
        if (instance != null) {
            for (ClusterProfile cp : instance.clusters) {
                if (cp.path != null && !cp.path.isBlank()) {
                    try {
                        paths.add(Paths.get(cp.path).toAbsolutePath().normalize());
                    } catch (Exception ignored) {}
                }
            }
            return paths;
        }
        try {
            Path regFile = resolveGlobalConfigDirectory().resolve("clusters.json");
            if (Files.isRegularFile(regFile)) {
                String content = Files.readString(regFile);
                for (ClusterProfile cp : parseClusterProfiles(content)) {
                    if (cp.path != null && !cp.path.isBlank()) {
                        try {
                            paths.add(Paths.get(cp.path).toAbsolutePath().normalize());
                        } catch (Exception ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        return paths;
    }

    private void parseJson(String json) {
        clusters.clear();
        this.activeClusterId = ClusterUtils.extractJsonString(json, "active_cluster");
        String parsedStorageRoot = ClusterUtils.extractJsonString(json, "storage_root");
        if (parsedStorageRoot != null && !parsedStorageRoot.isBlank()) {
            this.storageRoot = parsedStorageRoot;
        } else if (this.storageRoot == null || this.storageRoot.isBlank()) {
            this.storageRoot = resolveDefaultStorageRoot().toString();
        }
        clusters.addAll(parseClusterProfiles(json));
    }

    private static List<ClusterProfile> parseClusterProfiles(String json) {
        List<ClusterProfile> parsed = new ArrayList<>();
        if (json == null || json.isBlank()) return parsed;
        MiniJson.JsonObject rootObj = MiniJson.parseObject(json);
        if (rootObj != null && rootObj.get("clusters") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof MiniJson.JsonObject obj) {
                    ClusterProfile cp = new ClusterProfile();
                    cp.id = obj.getString("id", "");
                    cp.name = obj.getString("name", "");
                    cp.path = obj.getString("path", "");
                    cp.bucket = obj.getString("bucket", "");
                    cp.serverAddress = obj.getString("server_address", "");
                    cp.lastActive = obj.getLong("last_active", System.currentTimeMillis());
                    if (!cp.id.isEmpty()) {
                        parsed.add(cp);
                    }
                }
            }
            return parsed;
        }
        Pattern clusterObjPattern = Pattern.compile("\\{[^{}]*\"id\"\\s*:\\s*\"([^\"]+)\"[^{}]*\\}", Pattern.DOTALL);
        Matcher matcher = clusterObjPattern.matcher(json);
        while (matcher.find()) {
            String obj = matcher.group(0);
            ClusterProfile cp = new ClusterProfile();
            cp.id = ClusterUtils.extractJsonString(obj, "id");
            cp.name = ClusterUtils.extractJsonString(obj, "name");
            cp.path = ClusterUtils.extractJsonString(obj, "path");
            cp.bucket = ClusterUtils.extractJsonString(obj, "bucket");
            cp.serverAddress = ClusterUtils.extractJsonString(obj, "server_address");
            cp.lastActive = ClusterUtils.extractJsonLong(obj, "last_active", System.currentTimeMillis());
            if (!cp.id.isEmpty()) {
                parsed.add(cp);
            }
        }
        return parsed;
    }

    private static String escapeJson(String raw) {
        return ClusterUtils.escapeJsonString(raw);
    }
}
