package com.cluster.server;

import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.util.ClusterUtils;
import com.cluster.util.GitHubUpdateChecker;
import com.cluster.util.MiniJson;
import com.cluster.util.RuntimeLogger;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Provisions and upgrades {@code plugins/ClusterGuard.jar} directly from GitHub Releases
 * (falling back through earlier releases when absent in the newest release, and to the
 * locally installed app bundle when offline) so ClusterGuard never needs Backblaze B2 or
 * Co-Host Starter Packs.
 */
public final class ClusterGuardUpdater {

    public static final String PLUGIN_JAR_NAME = "ClusterGuard.jar";
    public static final String STATE_RELATIVE_PATH = "bin/.cluster_guard_state.json";
    private static final String FALLBACK_SOURCE_MARKER = "local-install-fallback";

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static volatile String releasesApiUrlOverrideForTesting = null;
    private static volatile Path fallbackJarOverrideForTesting = null;

    public record ReleaseAsset(String releaseVersion, String downloadUrl, String sha256) {}

    public record GuardState(String releaseVersion, String sha256, String assetUrl) {}

    public record ProvisionResult(
            boolean available,
            boolean updated,
            boolean usedFallbackCopy,
            String resolvedVersion,
            String detailMessage
    ) {}

    private ClusterGuardUpdater() {}

    public static void setReleasesApiUrlOverrideForTesting(String url) {
        releasesApiUrlOverrideForTesting = url;
    }

    public static void setFallbackJarOverrideForTesting(Path fallbackJar) {
        fallbackJarOverrideForTesting = fallbackJar;
    }

    /**
     * Ensures {@code <rootDir>/plugins/ClusterGuard.jar} exists and matches the latest available
     * release (when missing, untagged, or older than {@code ClusterUtils.APP_VERSION}). Falls back
     * cleanly to {@code <installDir>/plugins/ClusterGuard.jar} if GitHub Releases cannot provide one.
     */
    public static ProvisionResult ensureClusterGuardForServerStart(Path rootDir, Consumer<String> logger) {
        Consumer<String> log = logger != null ? logger : s -> {};
        if (rootDir == null) {
            return new ProvisionResult(false, false, false, null, "Cluster root directory is null.");
        }

        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path pluginPath = normalizedRoot.resolve("plugins").resolve(PLUGIN_JAR_NAME);
        boolean pluginPresent = isValidZipJarFile(pluginPath);
        GuardState currentState = readGuardState(normalizedRoot);

        if (pluginPresent && currentState != null) {
            String currentSha = safeSha256Hex(pluginPath);
            boolean hashAligned = !currentSha.isEmpty() && currentSha.equalsIgnoreCase(currentState.sha256());
            boolean versionCurrent = ClusterUtils.compareVersions(currentState.releaseVersion(), ClusterUtils.APP_VERSION) >= 0;
            boolean isRemoteBacked = !FALLBACK_SOURCE_MARKER.equals(currentState.assetUrl());
            if (hashAligned && versionCurrent && isRemoteBacked) {
                return new ProvisionResult(true, false, false, currentState.releaseVersion(),
                        "ClusterGuard up to date (v" + currentState.releaseVersion() + ").");
            }
        }

        if (pluginPresent && EmergencyModeFileState.isMarkerActive(normalizedRoot)) {
            String ver = currentState != null ? currentState.releaseVersion() : "existing";
            return new ProvisionResult(true, false, false, ver,
                    "Emergency offline mode: retaining existing ClusterGuard.jar (" + ver + ").");
        }

        ReleaseAsset releaseAsset = findBestClusterGuardRelease(null, GitHubUpdateChecker.DEFAULT_REPO);
        if (releaseAsset != null) {
            try {
                boolean alreadyMatching = isAlreadySyncedToRelease(pluginPath, currentState, releaseAsset);
                if (alreadyMatching) {
                    if (currentState == null || !releaseAsset.releaseVersion().equals(currentState.releaseVersion())
                            || FALLBACK_SOURCE_MARKER.equals(currentState.assetUrl())) {
                        String diskSha = safeSha256Hex(pluginPath);
                        if (!diskSha.isEmpty()) {
                            writeGuardState(normalizedRoot, new GuardState(
                                    releaseAsset.releaseVersion(), diskSha, releaseAsset.downloadUrl()));
                        }
                    }
                    return new ProvisionResult(true, false, false, releaseAsset.releaseVersion(),
                            "ClusterGuard up to date (v" + releaseAsset.releaseVersion() + ").");
                }
                byte[] bytes = downloadVerifiedAssetBytes(releaseAsset);
                String newSha = sha256Hex(bytes);
                installPluginBytesAtomically(normalizedRoot, bytes,
                        new GuardState(releaseAsset.releaseVersion(), newSha, releaseAsset.downloadUrl()));
                log.accept("[ClusterGuard] Installed v" + releaseAsset.releaseVersion() + " from GitHub Releases.");
                RuntimeLogger.logRuntimeEvent(normalizedRoot, "INFO", "clusterguard.release.installed",
                        "version=" + releaseAsset.releaseVersion() + ", sha256=" + newSha.substring(0, 12));
                return new ProvisionResult(true, true, false, releaseAsset.releaseVersion(),
                        "Installed ClusterGuard v" + releaseAsset.releaseVersion() + " from GitHub Releases.");
            } catch (Exception e) {
                log.accept("[ClusterGuard] Warning: Release download failed (" + e.getMessage() + ").");
                RuntimeLogger.logRuntimeEvent(normalizedRoot, "WARN", "clusterguard.release.download_failed",
                        "reason=" + RuntimeLogger.quoteRuntimeLogField(e.getMessage()));
            }
        }

        if (pluginPresent) {
            String ver = currentState != null ? currentState.releaseVersion() : "existing";
            return new ProvisionResult(true, false, false, ver,
                    "GitHub Releases unavailable; keeping existing ClusterGuard.jar.");
        }

        Path fallbackJar = resolveLocalFallbackJar(normalizedRoot);
        if (fallbackJar != null) {
            try {
                byte[] bytes = Files.readAllBytes(fallbackJar);
                if (!hasZipMagic(bytes)) {
                    throw new IOException("Local fallback ClusterGuard.jar is not a valid JAR archive.");
                }
                String sha = sha256Hex(bytes);
                installPluginBytesAtomically(normalizedRoot, bytes,
                        new GuardState(ClusterUtils.APP_VERSION, sha, FALLBACK_SOURCE_MARKER));
                log.accept("[ClusterGuard] GitHub release asset unavailable; copied local app fallback into plugins/ClusterGuard.jar.");
                RuntimeLogger.logRuntimeEvent(normalizedRoot, "INFO", "clusterguard.fallback.installed",
                        "source=" + fallbackJar.getFileName() + ", sha256=" + sha.substring(0, 12));
                return new ProvisionResult(true, true, true, ClusterUtils.APP_VERSION,
                        "Installed ClusterGuard.jar from local app install directory.");
            } catch (Exception e) {
                log.accept("[ClusterGuard] Warning: Could not copy local fallback plugin: " + e.getMessage());
            }
        }

        log.accept("[ClusterGuard] Warning: Could not fetch ClusterGuard.jar from GitHub Releases or local install folder.");
        RuntimeLogger.logRuntimeEvent(normalizedRoot, "WARN", "clusterguard.missing",
                "reason=no_release_asset_or_local_fallback");
        return new ProvisionResult(false, false, false, null,
                "ClusterGuard.jar could not be provisioned.");
    }

    /**
     * During an orchestrator upgrade (e.g. v2.1.16 -> v2.1.17), resolves ClusterGuard.jar once
     * from {@code targetAppVersion} (or the newest earlier release containing it) and updates all
     * registered cluster workspaces whose installed ClusterGuard lags behind.
     */
    public static int syncClusterGuardOnAppUpdate(
            String targetAppVersion,
            Path activeRoot,
            Collection<Path> registeredRoots,
            Consumer<String> logger
    ) {
        Consumer<String> log = logger != null ? logger : s -> {};
        Set<Path> uniqueTargets = collectClusterTargets(activeRoot, registeredRoots);
        if (uniqueTargets.isEmpty()) return 0;

        ReleaseAsset releaseAsset = findBestClusterGuardRelease(targetAppVersion, GitHubUpdateChecker.DEFAULT_REPO);
        byte[] downloadedBytes = null;
        String downloadedSha = null;
        if (releaseAsset != null) {
            boolean anyNeedsRelease = uniqueTargets.stream()
                    .anyMatch(dir -> needsReleaseUpgrade(dir, releaseAsset));
            if (anyNeedsRelease) {
                try {
                    downloadedBytes = downloadVerifiedAssetBytes(releaseAsset);
                    downloadedSha = sha256Hex(downloadedBytes);
                } catch (Exception e) {
                    log.accept("[ClusterGuard] Warning: Could not download v" + releaseAsset.releaseVersion()
                            + " during app update (" + e.getMessage() + ").");
                    downloadedBytes = null;
                }
            }
        }

        Path fallbackJar = resolveLocalFallbackJar(activeRoot);
        byte[] fallbackBytes = null;
        String fallbackSha = null;
        if (downloadedBytes == null && fallbackJar != null) {
            try {
                byte[] candidate = Files.readAllBytes(fallbackJar);
                if (hasZipMagic(candidate)) {
                    fallbackBytes = candidate;
                    fallbackSha = sha256Hex(candidate);
                }
            } catch (IOException ignored) {}
        }

        int updatedCount = 0;
        for (Path dir : uniqueTargets) {
            Path pluginPath = dir.resolve("plugins").resolve(PLUGIN_JAR_NAME);
            if (downloadedBytes != null && needsReleaseUpgrade(dir, releaseAsset)) {
                try {
                    installPluginBytesAtomically(dir, downloadedBytes,
                            new GuardState(releaseAsset.releaseVersion(), downloadedSha, releaseAsset.downloadUrl()));
                    updatedCount++;
                    RuntimeLogger.logRuntimeEvent(dir, "INFO", "clusterguard.app_update.synced",
                            "version=" + releaseAsset.releaseVersion());
                } catch (Exception e) {
                    log.accept("[ClusterGuard] Warning: Failed updating " + dir + ": " + e.getMessage());
                }
            } else if (releaseAsset != null && isValidZipJarFile(pluginPath) && readGuardState(dir) == null) {
                String diskSha = safeSha256Hex(pluginPath);
                if (!diskSha.isEmpty() && (releaseAsset.sha256().isEmpty() || releaseAsset.sha256().equalsIgnoreCase(diskSha))) {
                    try {
                        writeGuardState(dir, new GuardState(
                                releaseAsset.releaseVersion(), diskSha, releaseAsset.downloadUrl()));
                    } catch (IOException ignored) {}
                }
            } else if (downloadedBytes == null && !isValidZipJarFile(pluginPath) && fallbackBytes != null) {
                try {
                    installPluginBytesAtomically(dir, fallbackBytes,
                            new GuardState(targetAppVersion != null ? targetAppVersion : ClusterUtils.APP_VERSION,
                                    fallbackSha, FALLBACK_SOURCE_MARKER));
                    updatedCount++;
                } catch (Exception ignored) {}
            }
        }

        if (updatedCount > 0 && releaseAsset != null) {
            log.accept("[ClusterGuard] Updated plugins/ClusterGuard.jar to v" + releaseAsset.releaseVersion()
                    + " across " + updatedCount + " cluster folder(s).");
        }
        return updatedCount;
    }

    /**
     * Checks registered workspaces on application startup (for example right after an installer
     * upgrade to a newer {@code ClusterUtils.APP_VERSION}). Performs zero network requests if all
     * existing cluster folders already record {@code >= currentAppVersion}.
     */
    public static int syncStaleRegisteredClustersOnStartup(
            String currentAppVersion,
            Path activeRoot,
            Collection<Path> registeredRoots,
            Consumer<String> logger
    ) {
        Set<Path> uniqueTargets = collectClusterTargets(activeRoot, registeredRoots);
        boolean anyNeedsCheck = false;
        for (Path dir : uniqueTargets) {
            Path pluginPath = dir.resolve("plugins").resolve(PLUGIN_JAR_NAME);
            GuardState state = readGuardState(dir);
            if (!isValidZipJarFile(pluginPath)
                    || state == null
                    || FALLBACK_SOURCE_MARKER.equals(state.assetUrl())
                    || ClusterUtils.compareVersions(state.releaseVersion(), currentAppVersion) < 0) {
                anyNeedsCheck = true;
                break;
            }
        }
        if (!anyNeedsCheck) return 0;
        return syncClusterGuardOnAppUpdate(currentAppVersion, activeRoot, uniqueTargets, logger);
    }

    /**
     * Queries GitHub Releases and returns the highest-version non-draft release containing
     * {@code ClusterGuard.jar} (capped at {@code preferredMaxVersion} when supplied). If the
     * target release does not attach {@code ClusterGuard.jar}, earlier releases are searched.
     */
    public static ReleaseAsset findBestClusterGuardRelease(String preferredMaxVersion, String repo) {
        String apiUrl = resolveReleasesApiUrl(repo);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("User-Agent", "MC-Cluster-Orchestrator/" + ClusterUtils.APP_VERSION)
                    .header("Accept", "application/vnd.github.v3+json")
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return null;
            }
            return selectBestReleaseFromJson(resp.body(), preferredMaxVersion);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static ReleaseAsset selectBestReleaseFromJson(String releasesJson, String preferredMaxVersion) {
        if (releasesJson == null || releasesJson.isBlank()) return null;
        try {
            List<Object> releases = MiniJson.parseArrayStrict(releasesJson);
            String cleanMax = normalizeVersionTag(preferredMaxVersion);
            ReleaseAsset best = null;

            for (Object entry : releases) {
                if (!(entry instanceof MiniJson.JsonObject releaseObj)) continue;
                if (releaseObj.getBoolean("draft", false)) continue;

                String tagName = normalizeVersionTag(releaseObj.getString("tag_name"));
                if (tagName.isEmpty()) continue;

                boolean prerelease = releaseObj.getBoolean("prerelease", false);
                if (prerelease && (cleanMax.isEmpty() || !cleanMax.equalsIgnoreCase(tagName))) {
                    continue;
                }
                if (!cleanMax.isEmpty() && ClusterUtils.compareVersions(tagName, cleanMax) > 0) {
                    continue;
                }

                Object assetsRaw = releaseObj.get("assets");
                if (!(assetsRaw instanceof List<?> assets)) continue;

                for (Object assetEntry : assets) {
                    if (!(assetEntry instanceof MiniJson.JsonObject assetObj)) continue;
                    if (!PLUGIN_JAR_NAME.equalsIgnoreCase(assetObj.getString("name"))) continue;

                    String downloadUrl = assetObj.getString("browser_download_url");
                    if (!downloadUrl.startsWith("https://") && !downloadUrl.startsWith("http://")) continue;

                    String sha = parseSha256Digest(assetObj.getString("digest"));
                    ReleaseAsset candidate = new ReleaseAsset(tagName, downloadUrl, sha);
                    if (best == null || ClusterUtils.compareVersions(candidate.releaseVersion(), best.releaseVersion()) > 0) {
                        best = candidate;
                    }
                    break;
                }
            }
            return best;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static GuardState readGuardState(Path rootDir) {
        if (rootDir == null) return null;
        Path statePath = rootDir.resolve(STATE_RELATIVE_PATH);
        if (!Files.isRegularFile(statePath)) return null;
        try {
            MiniJson.JsonObject obj = MiniJson.parseObject(Files.readString(statePath, StandardCharsets.UTF_8));
            if (obj == null) return null;
            String ver = normalizeVersionTag(obj.getString("release_version"));
            String sha = obj.getString("sha256");
            String url = obj.getString("asset_url");
            if (ver.isEmpty() || sha.isEmpty()) return null;
            return new GuardState(ver, sha, url);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean needsReleaseUpgrade(Path clusterDir, ReleaseAsset asset) {
        Path pluginPath = clusterDir.resolve("plugins").resolve(PLUGIN_JAR_NAME);
        if (!isValidZipJarFile(pluginPath)) return true;
        GuardState state = readGuardState(clusterDir);
        return !isAlreadySyncedToRelease(pluginPath, state, asset);
    }

    private static boolean isAlreadySyncedToRelease(Path pluginPath, GuardState state, ReleaseAsset asset) {
        if (!isValidZipJarFile(pluginPath) || asset == null) return false;
        String diskSha = safeSha256Hex(pluginPath);
        if (diskSha.isEmpty()) return false;
        if (!asset.sha256().isEmpty()) {
            return asset.sha256().equalsIgnoreCase(diskSha);
        }
        if (state == null || FALLBACK_SOURCE_MARKER.equals(state.assetUrl())) {
            return false;
        }
        return diskSha.equalsIgnoreCase(state.sha256())
                && ClusterUtils.compareVersions(state.releaseVersion(), asset.releaseVersion()) >= 0;
    }

    private static Set<Path> collectClusterTargets(Path activeRoot, Collection<Path> registeredRoots) {
        Set<Path> unique = new LinkedHashSet<>();
        if (registeredRoots != null) {
            for (Path p : registeredRoots) {
                if (isExistingClusterDirectory(p)) {
                    unique.add(p.toAbsolutePath().normalize());
                }
            }
        }
        if (isExistingClusterDirectory(activeRoot)) {
            unique.add(activeRoot.toAbsolutePath().normalize());
        }
        return unique;
    }

    private static boolean isExistingClusterDirectory(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return false;
        return Files.isRegularFile(dir.resolve("config.json"))
                || Files.isDirectory(dir.resolve("plugins"))
                || Files.isDirectory(dir.resolve("world"));
    }

    private static Path resolveLocalFallbackJar(Path workspaceRoot) {
        Path override = fallbackJarOverrideForTesting;
        if (override != null && isValidZipJarFile(override)) {
            return override;
        }
        try {
            Path runningJar = ClusterUtils.getRunningJarPath();
            Path jarDir = runningJar != null ? runningJar.getParent() : null;
            if (jarDir != null) {
                Path appPlugin = jarDir.resolve("plugins").resolve(PLUGIN_JAR_NAME);
                if (isValidZipJarFile(appPlugin)) return appPlugin;
                Path flatAppPlugin = jarDir.resolve(PLUGIN_JAR_NAME);
                if (isValidZipJarFile(flatAppPlugin)) return flatAppPlugin;
            }
        } catch (Exception ignored) {}
        if (workspaceRoot != null) {
            Path flatWorkspacePlugin = workspaceRoot.resolve(PLUGIN_JAR_NAME);
            if (isValidZipJarFile(flatWorkspacePlugin)) return flatWorkspacePlugin;
        }
        return null;
    }

    private static byte[] downloadVerifiedAssetBytes(ReleaseAsset asset) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(asset.downloadUrl()))
                .header("User-Agent", "MC-Cluster-Orchestrator/" + ClusterUtils.APP_VERSION)
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<InputStream> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            InputStream errBody = resp.body();
            if (errBody != null) {
                errBody.close();
            }
            throw new IOException("HTTP " + resp.statusCode() + " downloading " + PLUGIN_JAR_NAME);
        }
        byte[] bytes;
        try (InputStream in = resp.body()) {
            bytes = in.readAllBytes();
        }
        if (!hasZipMagic(bytes)) {
            throw new IOException("Downloaded " + PLUGIN_JAR_NAME + " is not a valid JAR archive.");
        }
        if (asset.sha256() != null && !asset.sha256().isEmpty()) {
            String actualSha = sha256Hex(bytes);
            if (!asset.sha256().equalsIgnoreCase(actualSha)) {
                throw new IOException("SHA-256 mismatch on downloaded " + PLUGIN_JAR_NAME
                        + " (expected " + asset.sha256() + ", got " + actualSha + ")");
            }
        }
        return bytes;
    }

    private static void installPluginBytesAtomically(Path rootDir, byte[] bytes, GuardState state) throws IOException {
        Path pluginsDir = rootDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        Path target = pluginsDir.resolve(PLUGIN_JAR_NAME);
        Path temp = pluginsDir.resolve(PLUGIN_JAR_NAME + ".tmp-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            Files.write(temp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            atomicMove(temp, target);
        } finally {
            try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
        writeGuardState(rootDir, state);
    }

    private static void writeGuardState(Path rootDir, GuardState state) throws IOException {
        Path statePath = rootDir.resolve(STATE_RELATIVE_PATH);
        Path parent = statePath.getParent();
        if (parent != null) Files.createDirectories(parent);
        String json = "{\n"
                + "  \"release_version\": \"" + ClusterUtils.escapeJsonString(state.releaseVersion()) + "\",\n"
                + "  \"sha256\": \"" + ClusterUtils.escapeJsonString(state.sha256()) + "\",\n"
                + "  \"asset_url\": \"" + ClusterUtils.escapeJsonString(state.assetUrl()) + "\"\n"
                + "}\n";
        Path temp = Files.createTempFile(parent, ".cluster_guard_state-", ".tmp");
        try {
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            atomicMove(temp, statePath);
        } finally {
            try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }

    private static void atomicMove(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String resolveReleasesApiUrl(String repo) {
        String override = releasesApiUrlOverrideForTesting;
        if (override != null && !override.isBlank()) {
            return override;
        }
        String r = (repo == null || repo.isBlank()) ? GitHubUpdateChecker.DEFAULT_REPO : repo;
        return "https://api.github.com/repos/" + r + "/releases?per_page=15";
    }

    private static String normalizeVersionTag(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        return t.trim();
    }

    private static String parseSha256Digest(String digest) {
        if (digest == null || digest.isBlank()) return "";
        String d = digest.trim().toLowerCase();
        if (d.startsWith("sha256:")) d = d.substring("sha256:".length());
        return d.matches("[0-9a-f]{64}") ? d : "";
    }

    private static boolean isValidZipJarFile(Path p) {
        if (p == null || !Files.isRegularFile(p)) return false;
        try {
            if (Files.size(p) < 4) return false;
            try (InputStream in = Files.newInputStream(p)) {
                byte[] header = in.readNBytes(2);
                return header.length == 2 && header[0] == 0x50 && header[1] == 0x4B;
            }
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasZipMagic(byte[] bytes) {
        return bytes != null && bytes.length >= 4 && bytes[0] == 0x50 && bytes[1] == 0x4B;
    }

    private static String safeSha256Hex(Path p) {
        try {
            return PaperDownloader.sha256Hex(p);
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
