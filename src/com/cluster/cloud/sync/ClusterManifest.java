package com.cluster.cloud.sync;

import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.server.PaperDownloader;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.MiniJson;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Reads, writes, and verifies local {@code .cluster_session} / {@code manifest.json} and remote cloud generations.
 */
public final class ClusterManifest {

    private ClusterManifest() {}

    public static CloudGenerationResult checkCloudGeneration(Path rootDir, String rclone, String b2Target) {
        if (b2Target == null || b2Target.isEmpty()) {
            CloudGenerationResult missing = new CloudGenerationResult(
                    -1, CloudGenerationResult.Status.ERROR, "No cloud target configured.");
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "manifest.read.result",
                    "status=ERROR, cloudGeneration=-1, minVersion=none, exitCode=unavailable, detail="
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
                        + ", minVersion=" + (result.minOrchestratorVersion() != null ? result.minOrchestratorVersion() : "none")
                        + ", exitCode=" + res.exitCode()
                        + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr()))
                        + ", detail=" + RuntimeLogger.quoteRuntimeLogField(result.detailMessage()));
        return result;
    }

    private static CloudGenerationResult parseManifestCommandResult(CommandResult res) {
        if (res.exitCode() == 0 && !res.stdout().isEmpty()) {
            MiniJson.JsonObject mObj;
            try {
                mObj = MiniJson.parseObjectStrict(res.stdout());
            } catch (Exception e) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (Malformed JSON: " + e.getMessage() + ")");
            }
            if (!mObj.has("generation")) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (Missing 'generation' key)");
            }
            int gen;
            try {
                gen = mObj.getStrictInt("generation");
            } catch (MiniJson.ParseException pe) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (generation field invalid: " + pe.getMessage() + ")");
            }
            String minVer = mObj.getString("min_orchestrator_version");
            String ts = mObj.getString("timestamp");
            String coreSource = mObj.getString("core_source", "");
            String mcVersion = mObj.getString("mc_version", "");
            int paperBuild = mObj.getInt("paper_build", 0);
            String coreSha256 = mObj.getString("core_sha256", "").toLowerCase(Locale.ROOT);
            if (gen > 0) {
                return new CloudGenerationResult(gen, CloudGenerationResult.Status.OK, "Verified Cloud Generation #" + gen,
                        minVer, ts, coreSource, mcVersion, paperBuild, coreSha256);
            } else {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (generation must be a positive integer, got: " + gen + ")");
            }
        }
        if (CloudSyncService.isQuotaExceeded(res)) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.QUOTA_EXCEEDED, "Backblaze B2 daily download/transaction quota exceeded");
        }
        String err = res.stderr() != null ? res.stderr().toLowerCase() : "";
        if (res.exitCode() == -1 && (err.contains("timed out") || res.stdout().isEmpty())) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.TIMEOUT, "Cloud query timed out after 15s (Network latency or stalled socket)");
        }
        if (err.contains("unauthorized") || err.contains("bad_auth_token") || err.contains("invalid_key")
                || err.contains("accessdenied") || err.contains("signaturedoesnotmatch") || err.contains("401 unauthorized")
                || err.contains("invalidaccesskeyid") || err.contains("malformed access key") || err.contains("statuscode: 403")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.AUTH_ERROR, "B2 Authentication Failed (Check Key ID & Application Key in Settings)");
        }
        if (err.contains("time may be set wrong") || err.contains("clock skew") || err.contains("different from this computer")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.CLOCK_SKEW, "System Clock Skew Detected (VM/PC time desynchronized from cloud)");
        }
        if (CloudLockManager.isExplicitNotFound(res)) {
            return new CloudGenerationResult(1, CloudGenerationResult.Status.FRESH_BUCKET, "Fresh Bucket (No manifest found; starting Generation #1)");
        }
        if (err.contains("dial tcp") || err.contains("no such host") || err.contains("connection refused") || err.contains("network is unreachable") || err.contains("tls handshake timeout")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.NETWORK_ERROR, "Network Unreachable (Unable to reach Backblaze B2)");
        }
        String nonNoticeErr = res.stderr().lines()
                .filter(line -> !line.contains("NOTICE:"))
                .collect(java.util.stream.Collectors.joining(" "))
                .trim();
        String summary = !nonNoticeErr.isEmpty() ? nonNoticeErr :
                (!res.stderr().isEmpty() ? res.stderr().lines().findFirst().orElse("Unknown error") : "Command exited with code " + res.exitCode());
        return new CloudGenerationResult(-1, CloudGenerationResult.Status.ERROR, summary);
    }

    public static int readCloudGeneration(Path rootDir, String rclone, String b2Target) {
        return checkCloudGeneration(rootDir, rclone, b2Target).generation();
    }

    private static String buildManifestJson(Path rootDir, int gen, String host) {
        String safeHost = ClusterUtils.escapeJsonString(host != null ? host : "UnknownHost");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"generation\":").append(gen)
                .append(",\"last_host\":\"").append(safeHost).append("\"")
                .append(",\"timestamp\":\"").append(DateTimeFormatter.ISO_INSTANT.format(Instant.now())).append("\"")
                .append(",\"orchestrator_version\":\"").append(ClusterUtils.escapeJsonString(ClusterUtils.APP_VERSION)).append("\"")
                .append(",\"min_orchestrator_version\":\"").append(ClusterUtils.escapeJsonString(ClusterUtils.APP_VERSION)).append("\"");

        PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && coreMeta.coreSha256() != null && !coreMeta.coreSha256().isBlank()) {
            sb.append(",\"core_source\":\"").append(ClusterUtils.escapeJsonString(coreMeta.coreSource() != null ? coreMeta.coreSource() : "custom")).append("\"");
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
        String json = buildManifestJson(rootDir, gen, host);
        CommandResult res = ProcessRunner.runCommandWithInput(15, json, rootDir, rclone, "rcat", b2Target + "/manifest.json", "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode() != 0) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "manifest.write.failed",
                    "generation=" + gen
                            + ", exitCode=" + res.exitCode()
                            + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr())));
            System.err.println("[SAFETY GUARD] Failed to write manifest.json to cloud (Code: " + res.exitCode() + "): " + res.stderr());
            return false;
        }
        CloudGenerationResult verification = checkCloudGeneration(rootDir, rclone, b2Target);
        if (verification.status() != CloudGenerationResult.Status.OK || verification.generation() != gen) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "manifest.write.unverified",
                    "expectedGeneration=" + gen
                            + ", observedStatus=" + verification.status()
                            + ", observedGeneration=" + verification.generation());
            System.err.println("[SAFETY GUARD] Manifest write could not be verified at Generation #" + gen
                    + ". Observed: " + verification.detailMessage());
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
        if (writeCloudGeneration(rootDir, rclone, b2Target, 1, host)) {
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
        Path sessionFile = rootDir.resolve(".cluster_session");
        if (Files.exists(sessionFile)) {
            try {
                String json = Files.readString(sessionFile);
                int gen = ClusterUtils.extractJsonInt(json, "base_generation", -1);
                if (gen > 0) return gen;
            } catch (Exception ignored) {}
        }
        Path manifestFile = rootDir.resolve("manifest.json");
        if (Files.exists(manifestFile)) {
            try {
                String json = Files.readString(manifestFile);
                int gen = ClusterUtils.extractJsonInt(json, "generation", -1);
                if (gen > 0) {
                    writeLocalGeneration(rootDir, gen);
                    return gen;
                }
            } catch (Exception ignored) {}
        }
        if (!ClusterUtils.isWorldEmpty(rootDir)) {
            System.err.println("[WARN] Existing world files detected, but local cluster session is uninitialized. Defaulting to base generation #1.");
        }
        return 1;
    }

    public static void writeLocalGeneration(Path rootDir, int gen) {
        if (rootDir == null) return;
        Path sessionFile = rootDir.resolve(".cluster_session");
        Path manifestFile = rootDir.resolve("manifest.json");
        try {
            String json = String.format("{\"base_generation\":%d}", gen);
            Files.writeString(sessionFile, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {}
        // Dual Persistence: Also write local manifest.json so generation memory survives even if sessionFile is removed
        try {
            String mJson = buildManifestJson(rootDir, gen, ClusterUtils.getHostName());
            Files.writeString(manifestFile, mJson, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {}
    }
}
