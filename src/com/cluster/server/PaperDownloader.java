package com.cluster.server;

import com.cluster.util.ClusterUtils;
import com.cluster.util.MiniJson;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.*;

/**
 * Resolves PaperMC versions/builds via the PaperMC Fill v3 API, verifies SHA-256 checksums,
 * manages local bin/.core_state.json pinning, and handles custom/adopted server cores.
 */
public class PaperDownloader {

    public static final String DEFAULT_API_BASE_URL = "https://fill.papermc.io/v3";
    private static final String USER_AGENT =
            "mc-cluster-orchestrator/" + ClusterUtils.APP_VERSION + " (https://github.com/WwFour13/mc-cluster-orchestrator)";
    public static final String CORE_STATE_RELATIVE_PATH = "bin/.core_state.json";

    private static volatile String apiBaseUrlOverride = null;

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public static final String[] SUPPORTED_VERSIONS = {
            "26.3", "26.2", "26.1.2",
            "1.21.11", "1.21.10", "1.21.8", "1.21.4", "1.21.3", "1.21.1",
            "1.20.6", "1.20.4", "1.20.2", "1.20.1"
    };

    public record CoreMetadata(
            String coreSource,
            String mcVersion,
            int paperBuild,
            String coreSha256,
            String updatedAt
    ) {
        public boolean isOfficialPaper() {
            return "paper".equalsIgnoreCase(coreSource)
                    && mcVersion != null && !mcVersion.isBlank()
                    && paperBuild > 0;
        }
    }

    public record PaperBuildInfo(
            String mcVersion,
            int build,
            String channel,
            String fileName,
            String downloadUrl,
            String sha256
    ) {}

    public static void setApiBaseUrlForTesting(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            apiBaseUrlOverride = null;
        } else {
            apiBaseUrlOverride = baseUrl.replaceAll("/+$", "");
        }
    }

    public static String getApiBaseUrl() {
        String override = apiBaseUrlOverride;
        return (override != null && !override.isBlank()) ? override : DEFAULT_API_BASE_URL;
    }

    /**
     * Fetches all PaperMC versions from Fill v3 API in descending release order.
     * Falls back to SUPPORTED_VERSIONS if offline or unreachable.
     */
    public static List<String> fetchAvailableVersions() {
        try {
            String url = getApiBaseUrl() + "/projects/paper";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", USER_AGENT)
                    .timeout(Duration.ofSeconds(12))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return Arrays.asList(SUPPORTED_VERSIONS);
            }
            MiniJson.JsonObject root = MiniJson.parseObjectStrict(resp.body());
            Object versionsRaw = root.get("versions");
            if (!(versionsRaw instanceof MiniJson.JsonObject versionsObj)) {
                return Arrays.asList(SUPPORTED_VERSIONS);
            }
            List<String> versions = new ArrayList<>();
            for (String family : versionsObj.keySet()) {
                Object listRaw = versionsObj.get(family);
                if (listRaw instanceof List<?> list) {
                    for (Object item : list) {
                        if (item != null) {
                            String v = item.toString().trim();
                            if (!v.isEmpty() && !versions.contains(v)) {
                                versions.add(v);
                            }
                        }
                    }
                }
            }
            return versions.isEmpty() ? Arrays.asList(SUPPORTED_VERSIONS) : versions;
        } catch (Exception ignored) {
            return Arrays.asList(SUPPORTED_VERSIONS);
        }
    }

    /**
     * Queries Fill v3 API for the requested Paper build (or latest STABLE build when requestedBuild <= 0).
     */
    public static PaperBuildInfo fetchBuild(String mcVersion, int requestedBuild) throws Exception {
        if (mcVersion == null || mcVersion.isBlank()) {
            throw new IllegalArgumentException("Minecraft version must not be blank.");
        }
        String trimmedVersion = mcVersion.trim();
        String encodedVersion = URLEncoder.encode(trimmedVersion, StandardCharsets.UTF_8).replace("+", "%20");
        String buildsUrl = getApiBaseUrl() + "/projects/paper/versions/" + encodedVersion + "/builds";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(buildsUrl))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("Failed to query PaperMC Fill API (HTTP " + resp.statusCode() + ") for version " + trimmedVersion);
        }

        List<Object> builds = MiniJson.parseArrayStrict(resp.body());
        if (builds.isEmpty()) {
            throw new IOException("No builds found for PaperMC " + trimmedVersion);
        }

        MiniJson.JsonObject selected = null;
        int bestStableId = -1;
        MiniJson.JsonObject fallbackBuild = null;
        int bestFallbackId = -1;

        for (Object item : builds) {
            if (!(item instanceof MiniJson.JsonObject obj)) continue;
            int id = obj.getInt("id", -1);
            if (id <= 0) continue;

            if (requestedBuild > 0) {
                if (id == requestedBuild) {
                    selected = obj;
                    break;
                }
                continue;
            }

            String channel = obj.getString("channel", "");
            if ("STABLE".equalsIgnoreCase(channel) && id > bestStableId) {
                bestStableId = id;
                selected = obj;
            }
            if (id > bestFallbackId) {
                bestFallbackId = id;
                fallbackBuild = obj;
            }
        }

        if (selected == null && requestedBuild <= 0) {
            selected = fallbackBuild;
        }
        if (selected == null) {
            throw new IOException("Requested PaperMC build #" + requestedBuild + " for " + trimmedVersion + " was not found.");
        }

        int resolvedId = selected.getStrictInt("id");
        String resolvedChannel = selected.getString("channel", "STABLE");
        MiniJson.JsonObject downloads = selected.get("downloads") instanceof MiniJson.JsonObject d ? d : null;
        if (downloads == null) {
            throw new IOException("PaperMC build #" + resolvedId + " response missing 'downloads' metadata.");
        }

        MiniJson.JsonObject primaryDownload = downloads.get("server:default") instanceof MiniJson.JsonObject sd ? sd : null;
        if (primaryDownload == null) {
            for (String key : downloads.keySet()) {
                if (downloads.get(key) instanceof MiniJson.JsonObject candidate) {
                    primaryDownload = candidate;
                    break;
                }
            }
        }
        if (primaryDownload == null) {
            throw new IOException("PaperMC build #" + resolvedId + " missing server JAR download entry.");
        }

        String fileName = primaryDownload.getString("name", "paper-" + trimmedVersion + "-" + resolvedId + ".jar");
        String downloadUrl = primaryDownload.getString("url", "");
        if (downloadUrl.isEmpty()) {
            throw new IOException("PaperMC build #" + resolvedId + " missing download URL.");
        }

        String apiSha256 = "";
        if (primaryDownload.get("checksums") instanceof MiniJson.JsonObject checksums) {
            apiSha256 = checksums.getString("sha256", "").toLowerCase(Locale.ROOT);
        }

        return new PaperBuildInfo(trimmedVersion, resolvedId, resolvedChannel, fileName, downloadUrl, apiSha256);
    }

    /**
     * Downloads the specified PaperMC version/build (or latest stable if requestedBuild <= 0),
     * verifies SHA-256 against Fill v3 checksum metadata and optional expectedSha256 pin,
     * atomically writes bin/core.dat, and persists bin/.core_state.json.
     */
    public static CoreMetadata downloadPaperBuild(
            Path rootDir,
            String mcVersion,
            int requestedBuild,
            String expectedSha256,
            Consumer<String> statusCallback
    ) throws Exception {
        Consumer<String> log = statusCallback != null ? statusCallback : s -> {};
        Path binDir = rootDir.resolve("bin");
        Files.createDirectories(binDir);
        Path corePath = binDir.resolve("core.dat");

        log.accept("Querying PaperMC Fill v3 API for Minecraft " + mcVersion
                + (requestedBuild > 0 ? " (build #" + requestedBuild + ")" : " (latest stable build)") + "...");
        PaperBuildInfo buildInfo = fetchBuild(mcVersion, requestedBuild);

        boolean apiChecksumValid = buildInfo.sha256() != null
                && buildInfo.sha256().matches("(?i)[0-9a-f]{64}");
        boolean hasExpectedSha = expectedSha256 != null && !expectedSha256.isBlank();
        if (hasExpectedSha && !expectedSha256.trim().matches("(?i)[0-9a-f]{64}")) {
            throw new IOException("Cluster manifest contains an invalid SHA-256 pin for Paper "
                    + buildInfo.mcVersion() + " build #" + buildInfo.build() + ".");
        }
        if (!apiChecksumValid && !hasExpectedSha) {
            throw new IOException("PaperMC Fill v3 response did not include a valid SHA-256 checksum for "
                    + buildInfo.mcVersion() + " build #" + buildInfo.build() + ".");
        }
        if (apiChecksumValid && hasExpectedSha
                && !expectedSha256.trim().equalsIgnoreCase(buildInfo.sha256())) {
            throw new IOException(String.format(
                    "PaperMC Fill v3 SHA-256 mismatch before download for %s #%d (expected %s, API reported %s).",
                    buildInfo.mcVersion(), buildInfo.build(), expectedSha256, buildInfo.sha256()));
        }

        log.accept("Downloading Paper " + buildInfo.mcVersion() + " (Build #" + buildInfo.build() + ")...");
        HttpRequest dlReq = HttpRequest.newBuilder()
                .uri(URI.create(buildInfo.downloadUrl()))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofMinutes(3))
                .GET()
                .build();
        HttpResponse<InputStream> dlResp = HTTP_CLIENT.send(dlReq, HttpResponse.BodyHandlers.ofInputStream());
        if (dlResp.statusCode() != 200) {
            InputStream errorBody = dlResp.body();
            if (errorBody != null) {
                try {
                    errorBody.close();
                } catch (IOException closeErr) {
                    // Best-effort cleanup before throwing HTTP status error.
                }
            }
            throw new IOException("Failed to download Paper binary (HTTP " + dlResp.statusCode() + ")");
        }

        Path tempDownload = binDir.resolve("core.dat.download." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
        String actualSha;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = dlResp.body();
                 DigestInputStream dis = new DigestInputStream(in, md)) {
                Files.copy(dis, tempDownload, StandardCopyOption.REPLACE_EXISTING);
            }
            actualSha = bytesToHex(md.digest());

            if (apiChecksumValid && !buildInfo.sha256().equalsIgnoreCase(actualSha)) {
                throw new IOException("Downloaded Paper JAR failed Fill v3 SHA-256 checksum verification!");
            }
            if (hasExpectedSha
                    && !expectedSha256.trim().equalsIgnoreCase(actualSha)) {
                throw new IOException("Downloaded Paper JAR SHA-256 (" + actualSha
                        + ") does not match cluster manifest pin (" + expectedSha256 + ")!");
            }

            CoreMetadata meta = new CoreMetadata(
                    "paper",
                    buildInfo.mcVersion(),
                    buildInfo.build(),
                    actualSha,
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now())
            );
            commitCoreBinaryAndState(rootDir, tempDownload, corePath, meta);
            log.accept("Installed Paper " + meta.mcVersion() + " (Build #" + meta.paperBuild() + ") [SHA-256 verified].");
            return meta;
        } finally {
            try { Files.deleteIfExists(tempDownload); } catch (Exception ignored) {}
        }
    }

    public static void setupFreshServer(Path rootDir, String version, Consumer<String> statusCallback) throws Exception {
        Consumer<String> log = statusCallback != null ? statusCallback : s -> {};
        CoreMetadata meta = downloadPaperBuild(rootDir, version, -1, null, log);

        log.accept("Provisioning eula.txt and default server properties...");
        Path eulaPath = rootDir.resolve("eula.txt");
        Files.writeString(eulaPath, "# Automatically accepted by MC Cluster Orchestrator\neula=true\n", StandardCharsets.UTF_8);

        Path propsPath = rootDir.resolve("server.properties");
        if (!Files.exists(propsPath)) {
            String defaultProps = """
                    server-port=25565
                    online-mode=true
                    white-list=false
                    enforce-whitelist=false
                    enable-rcon=false
                    motd=\\u00a7aMinecraft Cluster Server\\u00a7r - Shared Distributed Cloud
                    difficulty=normal
                    gamemode=survival
                    max-players=20
                    spawn-protection=0
                    sync-chunk-writes=true
                    network-compression-threshold=256
                    simulation-distance=8
                    view-distance=10
                    """;
            Files.writeString(propsPath, defaultProps, StandardCharsets.UTF_8);
        }

        log.accept("Fresh server setup complete for Paper " + meta.mcVersion() + " (Build #" + meta.paperBuild() + ")!");
    }

    public static CoreMetadata installCustomCoreJar(
            Path rootDir,
            Path sourceJar,
            String optionalMcVersion,
            Consumer<String> statusCallback
    ) throws Exception {
        Consumer<String> log = statusCallback != null ? statusCallback : s -> {};
        if (sourceJar == null || !Files.isRegularFile(sourceJar)) {
            throw new IOException("Selected server JAR file does not exist: " + sourceJar);
        }
        Path binDir = rootDir.resolve("bin");
        Files.createDirectories(binDir);
        Path corePath = binDir.resolve("core.dat");
        Path tempFile = binDir.resolve("core.dat.custom." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");

        log.accept("Importing server binary (" + sourceJar.getFileName() + ") -> bin/core.dat...");
        try {
            Files.copy(sourceJar, tempFile, StandardCopyOption.REPLACE_EXISTING);
            String sha = sha256Hex(tempFile);
            String detectedVer = (optionalMcVersion != null && !optionalMcVersion.isBlank())
                    ? optionalMcVersion.trim()
                    : inferMcVersionFromFilename(sourceJar.getFileName().toString());
            CoreMetadata meta = new CoreMetadata(
                    "custom",
                    detectedVer,
                    0,
                    sha,
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now())
            );
            commitCoreBinaryAndState(rootDir, tempFile, corePath, meta);
            return meta;
        } finally {
            try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
        }
    }

    public static void adoptExistingServer(Path rootDir, Path existingServerDir, Consumer<String> statusCallback) throws Exception {
        if (statusCallback == null) statusCallback = s -> {};

        if (!Files.isDirectory(existingServerDir)) {
            throw new IOException("Selected path is not a directory: " + existingServerDir);
        }

        statusCallback.accept("Scanning existing server folder: " + existingServerDir.getFileName() + "...");

        // 1. Find server jar
        Path foundJar = null;
        try (var stream = Files.list(existingServerDir)) {
            for (Path file : stream.toList()) {
                String name = file.getFileName().toString().toLowerCase();
                if (name.endsWith(".jar") && !name.contains("launcher") && !name.contains("installer") && !name.contains("backup")) {
                    if (name.contains("paper") || name.contains("spigot") || name.contains("server") || name.contains("purpur") || name.contains("fabric")) {
                        foundJar = file;
                        break;
                    }
                    if (foundJar == null) foundJar = file;
                }
            }
        }

        if (foundJar != null) {
            installCustomCoreJar(rootDir, foundJar, null, statusCallback);
        } else {
            throw new IOException("No server jar found in the selected folder. Expected paper.jar, spigot.jar, or server.jar.");
        }

        // 2. Import config & tunnel identity files
        String[] configFiles = {
                "server.properties", "eula.txt", "bukkit.yml", "spigot.yml", "paper-global.yml",
                "ops.json", "whitelist.json", "banned-players.json", "banned-ips.json", "playit.toml"
        };
        for (String cfg : configFiles) {
            Path srcFile = existingServerDir.resolve(cfg);
            if (Files.exists(srcFile)) {
                Files.copy(srcFile, rootDir.resolve(cfg), StandardCopyOption.REPLACE_EXISTING);
                statusCallback.accept("Imported " + cfg);
            }
        }

        Path eula = rootDir.resolve("eula.txt");
        if (!Files.exists(eula)) {
            Files.writeString(eula, "eula=true\n", StandardCharsets.UTF_8);
        }

        // 3. Import plugins directory
        Path srcPlugins = existingServerDir.resolve("plugins");
        if (Files.isDirectory(srcPlugins)) {
            statusCallback.accept("Importing plugins directory...");
            Path destPlugins = rootDir.resolve("plugins");
            Files.createDirectories(destPlugins);
            copyDirectory(srcPlugins, destPlugins);
        }

        // 4. Import world folders
        String[] worldDirs = {"world", "world_nether", "world_the_end"};
        for (String w : worldDirs) {
            Path srcWorld = existingServerDir.resolve(w);
            if (Files.isDirectory(srcWorld)) {
                statusCallback.accept("Importing " + w + "...");
                Path destWorld = rootDir.resolve(w);
                Files.createDirectories(destWorld);
                copyDirectory(srcWorld, destWorld);
            }
        }

        statusCallback.accept("Successfully adopted existing Minecraft server!");
    }

    /**
     * Resolves the effective CoreMetadata matching bin/core.dat on disk.
     * Returns null if bin/core.dat does not exist. If bin/core.dat was swapped manually outside
     * PaperDownloader, automatically promotes the detected SHA-256 as "custom".
     */
    public static CoreMetadata resolveEffectiveCoreMetadata(Path rootDir) {
        if (rootDir == null) return null;
        Path coreDat = rootDir.resolve("bin").resolve("core.dat");
        if (!Files.isRegularFile(coreDat)) {
            return null;
        }
        try {
            String actualSha = sha256Hex(coreDat);
            CoreMetadata recorded = readCoreState(rootDir);
            if (recorded != null && actualSha.equalsIgnoreCase(recorded.coreSha256())) {
                return recorded;
            }
            // Manually replaced or legacy local core.dat with no matching .core_state.json
            String prevVer = recorded != null ? recorded.mcVersion() : "";
            CoreMetadata manualCustom = new CoreMetadata(
                    "custom",
                    prevVer != null ? prevVer : "",
                    0,
                    actualSha,
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now())
            );
            try {
                writeCoreState(rootDir, manualCustom);
            } catch (IOException writeErr) {
                System.err.println("[Core State ERROR] Failed to persist " + CORE_STATE_RELATIVE_PATH + ": " + writeErr.getMessage());
            }
            return manualCustom;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static CoreMetadata readCoreState(Path rootDir) {
        if (rootDir == null) return null;
        Path statePath = rootDir.resolve(CORE_STATE_RELATIVE_PATH);
        if (!Files.isRegularFile(statePath)) return null;
        try {
            MiniJson.JsonObject obj = MiniJson.parseObject(Files.readString(statePath, StandardCharsets.UTF_8));
            if (obj == null) return null;
            return new CoreMetadata(
                    obj.getString("core_source", ""),
                    obj.getString("mc_version", ""),
                    obj.getInt("paper_build", 0),
                    obj.getString("core_sha256", "").toLowerCase(Locale.ROOT),
                    obj.getString("updated_at", "")
            );
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Atomically installs {@code stagedCoreFile} to {@code targetCoreFile} and persists {@link CoreMetadata}
     * into {@value #CORE_STATE_RELATIVE_PATH}. If persisting metadata fails, restores any previous core binary
     * and propagates the {@link IOException} so callers never report partial success or misclassify Paper as custom.
     */
    public static void commitCoreBinaryAndState(Path rootDir, Path stagedCoreFile, Path targetCoreFile, CoreMetadata meta) throws IOException {
        if (rootDir == null || stagedCoreFile == null || targetCoreFile == null || meta == null) {
            throw new IOException("Cannot commit server core binary without valid paths and metadata.");
        }
        Path backupCore = null;
        if (Files.exists(targetCoreFile)) {
            backupCore = targetCoreFile.resolveSibling("core.dat.backup." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
            moveAtomically(targetCoreFile, backupCore);
        }
        boolean promotedCore = false;
        try {
            moveAtomically(stagedCoreFile, targetCoreFile);
            promotedCore = true;
            writeCoreState(rootDir, meta);
            if (backupCore != null) {
                try { Files.deleteIfExists(backupCore); } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            if (promotedCore) {
                try {
                    if (backupCore != null && Files.exists(backupCore)) {
                        moveAtomically(backupCore, targetCoreFile);
                    } else {
                        Files.deleteIfExists(targetCoreFile);
                    }
                } catch (IOException rollbackErr) {
                    e.addSuppressed(rollbackErr);
                }
            } else if (backupCore != null && Files.exists(backupCore) && !Files.exists(targetCoreFile)) {
                try {
                    moveAtomically(backupCore, targetCoreFile);
                } catch (IOException rollbackErr) {
                    e.addSuppressed(rollbackErr);
                }
            }
            throw e;
        }
    }

    public static void writeCoreState(Path rootDir, CoreMetadata meta) throws IOException {
        if (rootDir == null || meta == null) {
            throw new IOException("Cannot persist core metadata without workspace root and metadata.");
        }
        Path statePath = rootDir.resolve(CORE_STATE_RELATIVE_PATH);
        try {
            Files.createDirectories(statePath.getParent());
            StringBuilder sb = new StringBuilder("{\n");
            sb.append("  \"core_source\": \"").append(escapeJson(meta.coreSource())).append("\",\n");
            sb.append("  \"mc_version\": \"").append(escapeJson(meta.mcVersion())).append("\",\n");
            sb.append("  \"paper_build\": ").append(meta.paperBuild()).append(",\n");
            sb.append("  \"core_sha256\": \"").append(escapeJson(meta.coreSha256())).append("\",\n");
            sb.append("  \"updated_at\": \"").append(escapeJson(meta.updatedAt())).append("\"\n");
            sb.append("}\n");
            Path tmp = statePath.resolveSibling(".core_state." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
            try {
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                moveAtomically(tmp, statePath);
            } finally {
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            throw new IOException("Failed to persist " + CORE_STATE_RELATIVE_PATH + ": " + e.getMessage(), e);
        }
    }

    public static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream is = Files.newInputStream(file);
             DigestInputStream dis = new DigestInputStream(is, md)) {
            byte[] buf = new byte[65536];
            while (dis.read(buf) != -1) {
                // Digest updated via stream
            }
        }
        return bytesToHex(md.digest());
    }

    private static String inferMcVersionFromFilename(String name) {
        if (name == null) return "";
        Matcher m = Pattern.compile("(?:^|[-_])(26\\.\\d+(?:\\.\\d+)?(?:-[a-z0-9-]+)?|1\\.\\d+(?:\\.\\d+)?)(?:[-_.]|$)", Pattern.CASE_INSENSITIVE).matcher(name);
        return m.find() ? m.group(1) : "";
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String escapeJson(String val) {
        if (val == null) return "";
        return val.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void copyDirectory(Path source, Path target) throws IOException {
        try (var stream = Files.walk(source)) {
            stream.forEach(src -> {
                try {
                    Path dest = target.resolve(source.relativize(src));
                    if (Files.isDirectory(src)) {
                        if (!Files.exists(dest)) Files.createDirectories(dest);
                    } else {
                        Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }
}
