package com.cluster.cloud.sync;

import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.server.PaperDownloader;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.MiniJson;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * Reads, writes, and verifies local {@code .cluster_session} / {@code manifest.json} and remote cloud
 * {@code (generation, incremental_gen)} tuples and version gates.
 */
public final class ClusterManifest {

    public static final String SAVE_SOURCE_FLUSH_CONFIRMED = "flush_confirmed";
    public static final String SAVE_SOURCE_OFFLINE_PUSH = "offline_world_push";

    public record WorldTuple(int generation, int incrementalGen) implements Comparable<WorldTuple> {
        @Override
        public int compareTo(WorldTuple other) {
            int genCmp = Integer.compare(this.generation, other.generation);
            return genCmp != 0 ? genCmp : Integer.compare(this.incrementalGen, other.incrementalGen);
        }

        public String format() {
            return generation + "." + incrementalGen;
        }
    }

    private ClusterManifest() {}

    public static boolean isVersionCompatible(String minCloudVer) {
        return minCloudVer == null || minCloudVer.isBlank()
                || ClusterUtils.compareVersions(ClusterUtils.APP_VERSION, minCloudVer) >= 0;
    }

    public static CloudGenerationResult checkCloudGeneration(Path rootDir, String rclone, String b2Target) {
        if (b2Target == null || b2Target.isEmpty()) {
            CloudGenerationResult missing = new CloudGenerationResult(
                    -1, CloudGenerationResult.Status.ERROR, "No cloud target configured.");
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "manifest.read.result",
                    "status=ERROR, cloudGeneration=-1, cloudIncrementalGen=0, minVersion=none, exitCode=unavailable, detail="
                            + RuntimeLogger.quoteRuntimeLogField(missing.detailMessage()));
            return missing;
        }
        RuntimeLogger.logRuntimeEvent(rootDir, "DEBUG", "manifest.read.begin", "remoteObject=manifest.json");
        // Direct Class B read: manifest.json is present in established clusters; handles 404 as FRESH_BUCKET natively
        CommandResult res = ProcessRunner.runCommand(15, rootDir, rclone, "cat", b2Target + "/manifest.json", "--retries", "1");
        CloudGenerationResult result = parseManifestCommandResult(res);
        String level = (result.status() == CloudGenerationResult.Status.OK
                || result.status() == CloudGenerationResult.Status.FRESH_BUCKET) ? "INFO" : "WARN";
        RuntimeLogger.logRuntimeEvent(rootDir, level, "manifest.read.result",
                "status=" + result.status()
                        + ", cloudGeneration=" + result.generation()
                        + ", cloudIncrementalGen=" + result.incrementalGen()
                        + ", minVersion=" + (result.minOrchestratorVersion() != null ? result.minOrchestratorVersion() : "none")
                        + ", exitCode=" + res.exitCode()
                        + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr()))
                        + ", detail=" + RuntimeLogger.quoteRuntimeLogField(result.detailMessage()));
        return result;
    }

    public static CloudGenerationResult parseManifestCommandResult(CommandResult res) {
        if (res != null && res.exitCode() == 0 && (res.stdout() == null || res.stdout().trim().isEmpty())) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                    "Corrupted manifest.json in cloud (Empty 0-byte payload)");
        }
        if (res != null && res.exitCode() == 0 && res.stdout() != null && !res.stdout().isEmpty()) {
            MiniJson.JsonObject mObj;
            try {
                mObj = MiniJson.parseObjectStrict(res.stdout());
            } catch (Exception e) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                        "Corrupted manifest.json in cloud (Malformed JSON: " + e.getMessage() + ")");
            }
            if (!mObj.has("generation")) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                        "Corrupted manifest.json in cloud (Missing 'generation' key)");
            }
            int gen;
            try {
                gen = mObj.getStrictInt("generation");
            } catch (MiniJson.ParseException pe) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                        "Corrupted manifest.json in cloud (generation field invalid: " + pe.getMessage() + ")");
            }
            if (gen <= 0) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                        "Corrupted manifest.json in cloud (generation must be a positive integer, got: " + gen + ")");
            }

            int incGen = 0;
            if (mObj.has("incremental_gen")) {
                try {
                    incGen = mObj.getStrictInt("incremental_gen");
                } catch (MiniJson.ParseException pe) {
                    return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                            "Corrupted manifest.json in cloud (incremental_gen field invalid: " + pe.getMessage() + ")");
                }
                if (incGen < 0) {
                    return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                            "Corrupted manifest.json in cloud (incremental_gen must be non-negative, got: " + incGen + ")");
                }
            }

            String lastSaveTimestamp = "";
            if (mObj.has("last_save_timestamp")) {
                Object rawLastSave = mObj.get("last_save_timestamp");
                if (!(rawLastSave instanceof String s)) {
                    return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                            "Corrupted manifest.json in cloud (last_save_timestamp must be a JSON string)");
                }
                lastSaveTimestamp = s.trim();
                if (!lastSaveTimestamp.isEmpty()) {
                    try {
                        Instant.parse(lastSaveTimestamp);
                    } catch (Exception e) {
                        return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON,
                                "Corrupted manifest.json in cloud (last_save_timestamp invalid: " + e.getMessage() + ")");
                    }
                }
            }

            String lastSaveSource = mObj.getString("last_save_source", "");
            String minVer = mObj.getString("min_orchestrator_version");
            String ts = mObj.getString("timestamp");
            String lastHost = mObj.getString("last_host", "");
            String coreSource = mObj.getString("core_source", "");
            String mcVersion = mObj.getString("mc_version", "");
            int paperBuild = mObj.getInt("paper_build", 0);
            String coreSha256 = mObj.getString("core_sha256", "").toLowerCase(Locale.ROOT);
            return new CloudGenerationResult(
                    gen, incGen, CloudGenerationResult.Status.OK,
                    "Verified Cloud Generation #" + gen + (incGen > 0 ? "." + incGen : ""),
                    minVer, ts, lastSaveTimestamp, lastSaveSource, lastHost,
                    coreSource, mcVersion, paperBuild, coreSha256);
        }
        if (res != null && CloudSyncService.isQuotaExceeded(res)) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.QUOTA_EXCEEDED,
                    "Backblaze B2 daily download/transaction quota exceeded");
        }
        String err = (res != null && res.stderr() != null) ? res.stderr().toLowerCase(Locale.ROOT) : "";
        if (res != null && res.exitCode() == -1 && (err.contains("timed out") || res.stdout().isEmpty())) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.TIMEOUT,
                    "Cloud query timed out after 15s (Network latency or stalled socket)");
        }
        if (err.contains("unauthorized") || err.contains("bad_auth_token") || err.contains("invalid_key")
                || err.contains("accessdenied") || err.contains("signaturedoesnotmatch") || err.contains("401 unauthorized")
                || err.contains("invalidaccesskeyid") || err.contains("malformed access key") || err.contains("statuscode: 403")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.AUTH_ERROR,
                    "B2 Authentication Failed (Check Key ID & Application Key in Settings)");
        }
        if (err.contains("time may be set wrong") || err.contains("clock skew") || err.contains("different from this computer")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.CLOCK_SKEW,
                    "System Clock Skew Detected (VM/PC time desynchronized from cloud)");
        }
        if (CloudLockManager.isExplicitNotFound(res)) {
            return new CloudGenerationResult(1, 0, CloudGenerationResult.Status.FRESH_BUCKET,
                    "Fresh Bucket (No manifest found; starting Generation #1)",
                    null, null, null, null, null, null, null, 0, null);
        }
        if (err.contains("dial tcp") || err.contains("no such host") || err.contains("connection refused")
                || err.contains("network is unreachable") || err.contains("tls handshake timeout")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.NETWORK_ERROR,
                    "Network Unreachable (Unable to reach Backblaze B2)");
        }
        String stderr = res != null && res.stderr() != null ? res.stderr() : "";
        String nonNoticeErr = stderr.lines()
                .filter(line -> !line.contains("NOTICE:"))
                .collect(java.util.stream.Collectors.joining(" "))
                .trim();
        String summary = !nonNoticeErr.isEmpty() ? nonNoticeErr :
                (!stderr.isEmpty() ? stderr.lines().findFirst().orElse("Unknown error")
                        : "Command exited with code " + (res != null ? res.exitCode() : -1));
        return new CloudGenerationResult(-1, CloudGenerationResult.Status.ERROR, summary);
    }

    public static int readCloudGeneration(Path rootDir, String rclone, String b2Target) {
        return checkCloudGeneration(rootDir, rclone, b2Target).generation();
    }

    private static String buildManifestJson(
            Path rootDir,
            int gen,
            int incrementalGen,
            String host,
            String timestampIso,
            String lastSaveTimestamp,
            String lastSaveSource,
            String minOrchestratorVersion,
            PaperDownloader.CoreMetadata coreMetaOverride
    ) {
        String safeHost = ClusterUtils.escapeJsonString(host != null && !host.isBlank() ? host : "UnknownHost");
        String ts = (timestampIso != null && !timestampIso.isBlank())
                ? timestampIso
                : DateTimeFormatter.ISO_INSTANT.format(Instant.now());
        String minVer = (minOrchestratorVersion != null && !minOrchestratorVersion.isBlank())
                ? minOrchestratorVersion
                : ClusterUtils.APP_VERSION;

        StringBuilder sb = new StringBuilder();
        sb.append("{\"generation\":").append(gen)
                .append(",\"incremental_gen\":").append(Math.max(0, incrementalGen))
                .append(",\"last_host\":\"").append(safeHost).append("\"")
                .append(",\"timestamp\":\"").append(ClusterUtils.escapeJsonString(ts)).append("\"");
        if (lastSaveTimestamp != null && !lastSaveTimestamp.isBlank()) {
            sb.append(",\"last_save_timestamp\":\"").append(ClusterUtils.escapeJsonString(lastSaveTimestamp)).append("\"");
        }
        if (lastSaveSource != null && !lastSaveSource.isBlank()) {
            sb.append(",\"last_save_source\":\"").append(ClusterUtils.escapeJsonString(lastSaveSource)).append("\"");
        }
        sb.append(",\"orchestrator_version\":\"").append(ClusterUtils.escapeJsonString(ClusterUtils.APP_VERSION)).append("\"")
                .append(",\"min_orchestrator_version\":\"").append(ClusterUtils.escapeJsonString(minVer)).append("\"");

        PaperDownloader.CoreMetadata coreMeta = coreMetaOverride != null
                ? coreMetaOverride
                : PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && coreMeta.coreSha256() != null && !coreMeta.coreSha256().isBlank()) {
            sb.append(",\"core_source\":\"").append(ClusterUtils.escapeJsonString(
                    coreMeta.coreSource() != null && !coreMeta.coreSource().isBlank() ? coreMeta.coreSource() : "custom")).append("\"");
            if (coreMeta.mcVersion() != null && !coreMeta.mcVersion().isBlank()) {
                sb.append(",\"mc_version\":\"").append(ClusterUtils.escapeJsonString(coreMeta.mcVersion())).append("\"");
            }
            if (coreMeta.paperBuild() > 0) {
                sb.append(",\"paper_build\":").append(coreMeta.paperBuild());
            }
            sb.append(",\"core_sha256\":\"").append(ClusterUtils.escapeJsonString(coreMeta.coreSha256())).append("\"");
        }
        sb.append("}");
        return sb.toString();
    }

    public static boolean writeCloudGeneration(Path rootDir, String rclone, String b2Target, int gen, String host) {
        return writeCloudGeneration(rootDir, rclone, b2Target, gen, 0, host, "", "");
    }

    public static boolean writeCloudGeneration(
            Path rootDir,
            String rclone,
            String b2Target,
            int gen,
            int incrementalGen,
            String host,
            String lastSaveTimestamp,
            String lastSaveSource
    ) {
        String json = buildManifestJson(
                rootDir, gen, incrementalGen, host, null, lastSaveTimestamp, lastSaveSource,
                ClusterUtils.APP_VERSION, null);
        return writeAndVerifyCloudManifest(rootDir, rclone, b2Target, json, gen, incrementalGen, lastSaveTimestamp, null);
    }

    /**
     * Publishes a version-gate-only update to cloud {@code manifest.json}, setting
     * {@code min_orchestrator_version} to {@link ClusterUtils#APP_VERSION} while keeping
     * {@code generation}, {@code incremental_gen}, {@code last_save_timestamp}, and core pinning unchanged.
     */
    public static boolean publishVersionGateOnly(Path rootDir, String rclone, String b2Target, String host) {
        CloudGenerationResult current = checkCloudGeneration(rootDir, rclone, b2Target);
        if (current.status() != CloudGenerationResult.Status.OK) {
            System.err.println("[VERSION GATE] Cannot publish version gate: cloud manifest is not readable/OK ("
                    + current.detailMessage() + ")");
            return false;
        }
        PaperDownloader.CoreMetadata preservedCore = null;
        if (current.coreSha256() != null && !current.coreSha256().isBlank()) {
            preservedCore = new PaperDownloader.CoreMetadata(
                    current.coreSource(),
                    current.mcVersion(),
                    current.paperBuild(),
                    current.coreSha256(),
                    current.timestamp()
            );
        }
        String preservedHost = (current.lastHost() != null && !current.lastHost().isBlank()) ? current.lastHost() : host;
        String json = buildManifestJson(
                rootDir,
                current.generation(),
                current.incrementalGen(),
                preservedHost,
                current.timestamp(),
                current.lastSaveTimestamp(),
                current.lastSaveSource(),
                ClusterUtils.APP_VERSION,
                preservedCore
        );
        return writeAndVerifyCloudManifest(
                rootDir, rclone, b2Target, json,
                current.generation(), current.incrementalGen(),
                current.lastSaveTimestamp(), ClusterUtils.APP_VERSION);
    }

    private static boolean writeAndVerifyCloudManifest(
            Path rootDir,
            String rclone,
            String b2Target,
            String json,
            int expectedGen,
            int expectedIncGen,
            String expectedLastSaveTimestamp,
            String expectedMinVersion
    ) {
        CommandResult res = ProcessRunner.runCommandWithInput(15, json, rootDir, rclone, "rcat",
                b2Target + "/manifest.json", "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode() != 0) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "manifest.write.failed",
                    "generation=" + expectedGen + ", incrementalGen=" + expectedIncGen
                            + ", exitCode=" + res.exitCode()
                            + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr())));
            System.err.println("[SAFETY GUARD] Failed to write manifest.json to cloud (Code: " + res.exitCode() + "): " + res.stderr());
            return false;
        }
        CloudGenerationResult verification = checkCloudGeneration(rootDir, rclone, b2Target);
        boolean tupleMatches = verification.status() == CloudGenerationResult.Status.OK
                && verification.generation() == expectedGen
                && verification.incrementalGen() == expectedIncGen;
        boolean saveTsMatches = expectedLastSaveTimestamp == null || expectedLastSaveTimestamp.isBlank()
                || expectedLastSaveTimestamp.equals(verification.lastSaveTimestamp());
        boolean minVerMatches = expectedMinVersion == null || expectedMinVersion.isBlank()
                || expectedMinVersion.equals(verification.minOrchestratorVersion());
        if (!tupleMatches || !saveTsMatches || !minVerMatches) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "manifest.write.unverified",
                    "expectedGeneration=" + expectedGen + ", expectedIncrementalGen=" + expectedIncGen
                            + ", observedStatus=" + verification.status()
                            + ", observedGeneration=" + verification.generation()
                            + ", observedIncrementalGen=" + verification.incrementalGen()
                            + ", observedMinVersion=" + verification.minOrchestratorVersion());
            System.err.println("[SAFETY GUARD] Manifest write could not be verified at Generation #" + expectedGen
                    + "." + expectedIncGen + ". Observed: " + verification.detailMessage());
            return false;
        }
        return true;
    }

    public static boolean publishInitialManifestIfFresh(Path rootDir, String rclone, String b2Target, String host) {
        if (rootDir == null || rclone == null || b2Target == null || b2Target.isBlank()) return false;
        CloudGenerationResult check = checkCloudGeneration(rootDir, rclone, b2Target);
        if (check.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            return false;
        }
        PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && !"paper".equalsIgnoreCase(coreMeta.coreSource())) {
            Path coreDat = rootDir.resolve("bin").resolve("core.dat");
            if (Files.isRegularFile(coreDat)) {
                CommandResult uploadRes = ProcessRunner.runCommand(rootDir, rclone, "copyto",
                        coreDat.toAbsolutePath().toString(),
                        b2Target + "/dist/bin/core.dat",
                        "--s3-no-head", "--s3-no-head-object");
                if (uploadRes.exitCode() != 0) {
                    System.err.println("[WARN] Failed to upload custom server core to cloud dist: " + uploadRes.stderr());
                    return false;
                }
            }
        }
        if (writeCloudGeneration(rootDir, rclone, b2Target, 1, 0, host, "", "")) {
            writeLocalGeneration(rootDir, 1);
            System.out.println("[Core Pin] Initialized cloud manifest.json (Gen #1) with cluster core metadata.");
            return true;
        }
        return false;
    }

    public static String readCloudMinVersion(Path rootDir, String rclone, String b2Target) {
        return checkCloudGeneration(rootDir, rclone, b2Target).minOrchestratorVersion();
    }

    public static int readLocalGeneration(Path rootDir) {
        if (rootDir == null) return 1;
        ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
        if (inspection.sessionPresent() && !inspection.sessionCorrupt()) {
            return inspection.session().baseGeneration();
        }
        Path manifestFile = rootDir.resolve("manifest.json");
        if (Files.exists(manifestFile)) {
            try {
                String json = Files.readString(manifestFile);
                MiniJson.JsonObject mObj = MiniJson.parseObjectStrict(json);
                int gen = mObj.has("generation") ? mObj.getStrictInt("generation") : -1;
                int inc = mObj.has("incremental_gen") ? mObj.getStrictInt("incremental_gen") : 0;
                if (gen > 0 && inc >= 0) {
                    ClusterSessionState.updateBaseTuplePreservingState(rootDir, gen, inc);
                    return gen;
                }
            } catch (Exception ignored) {}
        }
        if (!ClusterUtils.isWorldEmpty(rootDir) && !inspection.sessionPresent()) {
            System.err.println("[WARN] Existing world files detected, but local cluster session is uninitialized. Defaulting to base generation #1.");
        }
        return inspection.session().baseGeneration();
    }

    public static int readLocalIncrementalGen(Path rootDir) {
        if (rootDir == null) return 0;
        return ClusterSessionState.inspect(rootDir).session().baseIncrementalGen();
    }

    public static WorldTuple readLocalTuple(Path rootDir) {
        if (rootDir == null) return new WorldTuple(1, 0);
        return ClusterSessionState.inspect(rootDir).session().baseTuple();
    }

    public static void writeLocalGeneration(Path rootDir, int gen) {
        writeLocalTupleAndManifest(rootDir, gen, 0, "", "");
    }

    public static void writeLocalTupleAndManifest(
            Path rootDir,
            int gen,
            int incrementalGen,
            String lastSaveTimestamp,
            String lastSaveSource
    ) {
        if (rootDir == null) return;
        ClusterSessionState.updateBaseTuplePreservingState(rootDir, gen, incrementalGen);
        writeLocalManifestFile(rootDir, gen, incrementalGen, lastSaveTimestamp, lastSaveSource);
    }

    public static void writeLocalManifestFile(
            Path rootDir,
            int gen,
            int incrementalGen,
            String lastSaveTimestamp,
            String lastSaveSource
    ) {
        if (rootDir == null) return;
        Path manifestFile = rootDir.resolve("manifest.json");
        try {
            String mJson = buildManifestJson(
                    rootDir, gen, incrementalGen, ClusterUtils.getHostName(),
                    null, lastSaveTimestamp, lastSaveSource, ClusterUtils.APP_VERSION, null);
            Path tmp = rootDir.resolve("manifest.json.tmp." + UUID.randomUUID().toString().substring(0, 8));
            try {
                Files.writeString(tmp, mJson, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                try {
                    Files.move(tmp, manifestFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, manifestFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }
}
