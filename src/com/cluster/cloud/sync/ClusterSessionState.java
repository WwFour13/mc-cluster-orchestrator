package com.cluster.cloud.sync;

import com.cluster.util.ClusterUtils;
import com.cluster.util.MiniJson;
import com.cluster.util.RuntimeLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.UUID;

/**
 * Manages the node-local {@code .cluster_session} state atomically, including dirty tracking,
 * active lock ownership, incremental base tracking, Playit PID metadata, and legacy migrations
 * from {@code .emergency_host.json} and {@code .lost_host_recovery.json}.
 */
public final class ClusterSessionState {

    public static final String SESSION_FILE = ".cluster_session";
    public static final String LEGACY_EMERGENCY_FILE = ".emergency_host.json";
    public static final String LEGACY_DIVERGENT_FILE = ".lost_host_recovery.json";

    private static final Object IO_LOCK = new Object();

    private final int baseGeneration;
    private final int baseIncrementalGen;
    private final boolean unpushedChanges;
    private final String activeLockId;
    private final String dirtySince;
    private final boolean supersededByForceUnlock;
    private final boolean emergencyMode;
    private final String quotaResetAt;
    private final String emergencyHost;
    private final long playitPid;
    private final String playitStartedAt;

    public ClusterSessionState(
            int baseGeneration,
            int baseIncrementalGen,
            boolean unpushedChanges,
            String activeLockId,
            String dirtySince,
            boolean supersededByForceUnlock,
            boolean emergencyMode,
            String quotaResetAt,
            String emergencyHost,
            long playitPid,
            String playitStartedAt
    ) {
        this.baseGeneration = baseGeneration;
        this.baseIncrementalGen = baseIncrementalGen;
        this.unpushedChanges = unpushedChanges;
        this.activeLockId = activeLockId != null ? activeLockId : "";
        this.dirtySince = dirtySince != null ? dirtySince : "";
        this.supersededByForceUnlock = supersededByForceUnlock;
        this.emergencyMode = emergencyMode;
        this.quotaResetAt = quotaResetAt != null ? quotaResetAt : "";
        this.emergencyHost = emergencyHost != null ? emergencyHost : "";
        this.playitPid = playitPid;
        this.playitStartedAt = playitStartedAt != null ? playitStartedAt : "";
    }

    public static ClusterSessionState defaultState(int baseGeneration) {
        return new ClusterSessionState(baseGeneration, 0, false, "", "", false, false, "", "", 0L, "");
    }

    public int baseGeneration() { return baseGeneration; }
    public int baseIncrementalGen() { return baseIncrementalGen; }
    public boolean unpushedChanges() { return unpushedChanges; }
    public String activeLockId() { return activeLockId; }
    public String dirtySince() { return dirtySince; }
    public boolean supersededByForceUnlock() { return supersededByForceUnlock; }
    public boolean emergencyMode() { return emergencyMode; }
    public String quotaResetAt() { return quotaResetAt; }
    public String emergencyHost() { return emergencyHost; }
    public long playitPid() { return playitPid; }
    public String playitStartedAt() { return playitStartedAt; }

    public ClusterManifest.WorldTuple baseTuple() {
        return new ClusterManifest.WorldTuple(baseGeneration, baseIncrementalGen);
    }

    public record RecoveryInspection(
            ClusterSessionState session,
            boolean sessionPresent,
            boolean sessionCorrupt,
            boolean legacyDivergentMarkerPresent,
            boolean legacyEmergencyMarkerPresent,
            boolean baseTupleReliable,
            String detailMessage
    ) {
        public boolean requiresRecoveryOrDirtyPrompt() {
            return sessionCorrupt
                    || session.unpushedChanges()
                    || !session.activeLockId().isBlank()
                    || session.emergencyMode()
                    || session.supersededByForceUnlock()
                    || legacyDivergentMarkerPresent
                    || legacyEmergencyMarkerPresent;
        }
    }

    public static ClusterSessionState readOrDefault(Path rootDir) {
        RecoveryInspection inspection = inspect(rootDir);
        return inspection.session();
    }

    /**
     * Reads {@code .cluster_session}, migrates any legacy {@code .emergency_host.json} atomically,
     * and inspects any legacy {@code .lost_host_recovery.json} without deleting it before recovery.
     */
    public static RecoveryInspection inspect(Path rootDir) {
        if (rootDir == null) {
            return new RecoveryInspection(defaultState(1), false, false, false, false, true, "");
        }
        synchronized (IO_LOCK) {
            boolean migratedEmergency = false;
            Path emergencyFile = rootDir.resolve(LEGACY_EMERGENCY_FILE);
            if (Files.exists(emergencyFile)) {
                migratedEmergency = migrateLegacyEmergencyMarkerLocked(rootDir);
            }

            Path sessionFile = rootDir.resolve(SESSION_FILE);
            boolean sessionPresent = Files.exists(sessionFile);
            ClusterSessionState parsedSession = null;
            boolean sessionCorrupt = false;
            StringBuilder detail = new StringBuilder();

            if (sessionPresent) {
                try {
                    parsedSession = parseStrict(Files.readString(sessionFile, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    sessionCorrupt = true;
                    detail.append("Corrupt .cluster_session: ").append(e.getMessage());
                }
            }

            if (parsedSession == null) {
                int fallbackGen = readManifestGenerationFallback(rootDir);
                parsedSession = defaultState(fallbackGen > 0 ? fallbackGen : 1);
            }

            boolean legacyDivergentPresent = Files.exists(rootDir.resolve(LEGACY_DIVERGENT_FILE));
            boolean baseTupleReliable = !sessionCorrupt && parsedSession.baseGeneration() > 0;
            boolean effectiveUnpushed = parsedSession.unpushedChanges() || legacyDivergentPresent;
            boolean effectiveSuperseded = parsedSession.supersededByForceUnlock() || legacyDivergentPresent;
            int effectiveBaseGen = parsedSession.baseGeneration();

            if (legacyDivergentPresent) {
                Path divergentFile = rootDir.resolve(LEGACY_DIVERGENT_FILE);
                try {
                    MiniJson.JsonObject divObj = MiniJson.parseObjectStrict(
                            Files.readString(divergentFile, StandardCharsets.UTF_8));
                    if (divObj.has("base_generation")) {
                        int divGen = divObj.getStrictInt("base_generation");
                        if (divGen <= 0) {
                            baseTupleReliable = false;
                            appendDetail(detail, "Legacy recovery marker has non-positive base_generation");
                        } else if (sessionPresent && !sessionCorrupt && parsedSession.baseGeneration() > 0) {
                            if (divGen != parsedSession.baseGeneration()) {
                                baseTupleReliable = false;
                                appendDetail(detail, "Legacy recovery marker base_generation (" + divGen
                                        + ") disagrees with .cluster_session (" + parsedSession.baseGeneration() + ")");
                            }
                        } else if (!sessionPresent) {
                            effectiveBaseGen = divGen;
                        }
                    } else {
                        baseTupleReliable = false;
                        appendDetail(detail, "Legacy recovery marker lacks base_generation");
                    }
                } catch (Exception e) {
                    baseTupleReliable = false;
                    appendDetail(detail, "Malformed legacy recovery marker: " + e.getMessage());
                }
            }

            if (parsedSession.emergencyMode()) {
                if (parsedSession.activeLockId().isBlank() || parsedSession.emergencyHost().isBlank()) {
                    appendDetail(detail, "Emergency session lacks reservation lock_id or host");
                }
            }

            ClusterSessionState effectiveSession = new ClusterSessionState(
                    effectiveBaseGen,
                    parsedSession.baseIncrementalGen(),
                    effectiveUnpushed,
                    parsedSession.activeLockId(),
                    parsedSession.dirtySince(),
                    effectiveSuperseded,
                    parsedSession.emergencyMode(),
                    parsedSession.quotaResetAt(),
                    parsedSession.emergencyHost(),
                    parsedSession.playitPid(),
                    parsedSession.playitStartedAt()
            );
            return new RecoveryInspection(
                    effectiveSession,
                    sessionPresent,
                    sessionCorrupt,
                    legacyDivergentPresent,
                    migratedEmergency || Files.exists(emergencyFile),
                    baseTupleReliable,
                    detail.toString()
            );
        }
    }

    private static void appendDetail(StringBuilder sb, String msg) {
        if (msg == null || msg.isBlank()) return;
        if (!sb.isEmpty()) sb.append("; ");
        sb.append(msg);
    }

    private static int readManifestGenerationFallback(Path rootDir) {
        Path manifestFile = rootDir.resolve("manifest.json");
        if (!Files.exists(manifestFile)) return -1;
        try {
            MiniJson.JsonObject mObj = MiniJson.parseObjectStrict(Files.readString(manifestFile, StandardCharsets.UTF_8));
            if (mObj.has("generation")) {
                int gen = mObj.getStrictInt("generation");
                if (gen > 0) return gen;
            }
        } catch (Exception ignored) {}
        return -1;
    }

    public static ClusterSessionState parseStrict(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("Session payload is empty");
        }
        MiniJson.JsonObject obj = MiniJson.parseObjectStrict(rawJson);

        int baseGen = 1;
        if (obj.has("base_generation")) {
            baseGen = obj.getStrictInt("base_generation");
            if (baseGen <= 0) {
                throw new IllegalArgumentException("base_generation must be positive, got " + baseGen);
            }
        }

        int baseInc = 0;
        if (obj.has("base_incremental_gen")) {
            baseInc = obj.getStrictInt("base_incremental_gen");
            if (baseInc < 0) {
                throw new IllegalArgumentException("base_incremental_gen must be >= 0, got " + baseInc);
            }
        }

        boolean unpushed = obj.has("unpushed_changes") && obj.getStrictBoolean("unpushed_changes");
        String activeLockId = obj.has("active_lock_id") ? requireString(obj, "active_lock_id") : "";
        String dirtySince = obj.has("dirty_since") ? requireString(obj, "dirty_since") : "";
        boolean superseded = obj.has("superseded_by_force_unlock") && obj.getStrictBoolean("superseded_by_force_unlock");
        boolean emergency = obj.has("emergency_mode") && obj.getStrictBoolean("emergency_mode");
        String quotaResetAt = obj.has("quota_reset_at") ? requireString(obj, "quota_reset_at") : "";
        String emergencyHost = obj.has("emergency_host") ? requireString(obj, "emergency_host") : "";

        long playitPid = 0L;
        if (obj.has("playit_pid")) {
            playitPid = obj.getStrictLong("playit_pid");
            if (playitPid < 0) {
                throw new IllegalArgumentException("playit_pid must be >= 0, got " + playitPid);
            }
        }
        String playitStartedAt = obj.has("playit_started_at") ? requireString(obj, "playit_started_at") : "";

        return new ClusterSessionState(
                baseGen, baseInc, unpushed, activeLockId, dirtySince,
                superseded, emergency, quotaResetAt, emergencyHost, playitPid, playitStartedAt);
    }

    private static String requireString(MiniJson.JsonObject obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Field '" + key + "' must be a JSON string");
        }
        return s;
    }

    private static boolean migrateLegacyEmergencyMarkerLocked(Path rootDir) {
        Path emergencyFile = rootDir.resolve(LEGACY_EMERGENCY_FILE);
        if (!Files.exists(emergencyFile)) return false;
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(
                    Files.readString(emergencyFile, StandardCharsets.UTF_8));
            if (!marker.has("host") || !marker.has("local_generation")) {
                return false;
            }
            String host = marker.getString("host");
            if (host == null || host.trim().isEmpty()) {
                return false;
            }
            int localGen = marker.getStrictInt("local_generation");
            if (localGen <= 0) {
                return false;
            }
            String lockId = marker.has("lock_id") ? marker.getString("lock_id", "") : "";
            String quotaResetAt = marker.has("quota_reset_at") ? marker.getString("quota_reset_at", "") : "";
            String activatedAt = marker.has("activated_at") ? marker.getString("activated_at", "") : "";
            if (activatedAt.isBlank()) {
                activatedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
            }

            ClusterSessionState base = readExistingOrDefaultSilent(rootDir, localGen);
            int mergedGen = Math.max(base.baseGeneration(), localGen);
            ClusterSessionState migrated = new ClusterSessionState(
                    mergedGen,
                    base.baseIncrementalGen(),
                    true,
                    !lockId.isBlank() ? lockId : base.activeLockId(),
                    !base.dirtySince().isBlank() ? base.dirtySince() : activatedAt,
                    base.supersededByForceUnlock(),
                    true,
                    !quotaResetAt.isBlank() ? quotaResetAt : base.quotaResetAt(),
                    host.trim(),
                    base.playitPid(),
                    base.playitStartedAt()
            );
            writeAtomicLocked(rootDir, migrated);
            Files.deleteIfExists(emergencyFile);
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "session.emergency.migrated",
                    "host=" + RuntimeLogger.sanitizeRuntimeLogValue(host.trim())
                            + ", localGeneration=" + mergedGen
                            + ", lockId=" + ClusterUtils.shortLockId(lockId));
            return true;
        } catch (Exception e) {
            System.err.println("[EMERGENCY MODE] Could not migrate legacy .emergency_host.json: " + e.getMessage());
            return false;
        }
    }

    private static ClusterSessionState readExistingOrDefaultSilent(Path rootDir, int defaultGen) {
        Path sessionFile = rootDir.resolve(SESSION_FILE);
        if (Files.exists(sessionFile)) {
            try {
                return parseStrict(Files.readString(sessionFile, StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
        int fallbackGen = defaultGen > 0 ? defaultGen : readManifestGenerationFallback(rootDir);
        return defaultState(fallbackGen > 0 ? fallbackGen : 1);
    }

    public static boolean writeState(Path rootDir, ClusterSessionState state) {
        if (rootDir == null || state == null) return false;
        synchronized (IO_LOCK) {
            try {
                writeAtomicLocked(rootDir, state);
                return true;
            } catch (IOException e) {
                System.err.println("[WARN] Failed to write .cluster_session: " + e.getMessage());
                return false;
            }
        }
    }

    public static boolean markHostingDirtyBeforeMcStart(
            Path rootDir,
            String activeLockId,
            int baseGen,
            int baseIncGen,
            boolean emergencyMode,
            String emergencyHost,
            String quotaResetAt
    ) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, baseGen > 0 ? baseGen : 1);
            if (cur.supersededByForceUnlock()) {
                RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "session.mark_dirty.rejected",
                        "reason=already_superseded");
                return false;
            }
            int effectiveGen = baseGen > 0 ? baseGen : cur.baseGeneration();
            int effectiveInc = baseIncGen >= 0 ? baseIncGen : cur.baseIncrementalGen();
            String dirtySince = !cur.dirtySince().isBlank()
                    ? cur.dirtySince()
                    : DateTimeFormatter.ISO_INSTANT.format(Instant.now());
            ClusterSessionState updated = new ClusterSessionState(
                    effectiveGen,
                    effectiveInc,
                    true,
                    activeLockId != null ? activeLockId : "",
                    dirtySince,
                    false,
                    emergencyMode,
                    emergencyMode ? (quotaResetAt != null ? quotaResetAt : cur.quotaResetAt()) : "",
                    emergencyMode ? (emergencyHost != null ? emergencyHost : cur.emergencyHost()) : "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            return writeStateQuietlyLocked(rootDir, updated);
        }
    }

    /**
     * Rolls back the pre-boot dirty flag only when the caller was clean prior to launch
     * and the PaperMC process failed to spawn at startup.
     */
    public static boolean rollbackUnstartedPreBootDirtyFlag(Path rootDir, String expectedLockId) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, 1);
            if (cur.supersededByForceUnlock() || cur.emergencyMode()) {
                return false;
            }
            if (expectedLockId != null && !expectedLockId.isBlank()
                    && !cur.activeLockId().isBlank() && !expectedLockId.equals(cur.activeLockId())) {
                return false;
            }
            ClusterSessionState updated = new ClusterSessionState(
                    cur.baseGeneration(),
                    cur.baseIncrementalGen(),
                    false,
                    cur.activeLockId(),
                    "",
                    false,
                    false,
                    "",
                    "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            return writeStateQuietlyLocked(rootDir, updated);
        }
    }

    public static boolean updateAfterIncrementalPush(Path rootDir, int generation, int newIncrementalGen) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, generation);
            ClusterSessionState updated = new ClusterSessionState(
                    generation > 0 ? generation : cur.baseGeneration(),
                    Math.max(0, newIncrementalGen),
                    true,
                    cur.activeLockId(),
                    !cur.dirtySince().isBlank() ? cur.dirtySince() : DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                    cur.supersededByForceUnlock(),
                    cur.emergencyMode(),
                    cur.quotaResetAt(),
                    cur.emergencyHost(),
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            return writeStateQuietlyLocked(rootDir, updated);
        }
    }

    public static boolean updateAfterFinalPush(Path rootDir, int newGeneration) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, newGeneration);
            ClusterSessionState updated = new ClusterSessionState(
                    newGeneration > 0 ? newGeneration : cur.baseGeneration(),
                    0,
                    false,
                    cur.activeLockId(),
                    "",
                    false,
                    cur.emergencyMode(),
                    cur.quotaResetAt(),
                    cur.emergencyHost(),
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            return writeStateQuietlyLocked(rootDir, updated);
        }
    }

    public static boolean clearCloudLockAndEmergencyFields(Path rootDir) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, -1);
            ClusterSessionState updated = new ClusterSessionState(
                    cur.baseGeneration(),
                    cur.baseIncrementalGen(),
                    cur.unpushedChanges(),
                    "",
                    cur.unpushedChanges() ? cur.dirtySince() : "",
                    cur.supersededByForceUnlock(),
                    false,
                    "",
                    "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            boolean ok = writeStateQuietlyLocked(rootDir, updated);
            if (ok) {
                try {
                    Files.deleteIfExists(rootDir.resolve(LEGACY_EMERGENCY_FILE));
                } catch (IOException ignored) {}
            }
            return ok;
        }
    }

    public static boolean clearEmergencyFieldsOnly(Path rootDir) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, -1);
            ClusterSessionState updated = new ClusterSessionState(
                    cur.baseGeneration(),
                    cur.baseIncrementalGen(),
                    cur.unpushedChanges(),
                    cur.emergencyMode() ? "" : cur.activeLockId(),
                    cur.dirtySince(),
                    cur.supersededByForceUnlock(),
                    false,
                    "",
                    "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            boolean ok = writeStateQuietlyLocked(rootDir, updated);
            try {
                Files.deleteIfExists(rootDir.resolve(LEGACY_EMERGENCY_FILE));
            } catch (IOException e) {
                return false;
            }
            return ok;
        }
    }

    public static boolean activateEmergencyReservation(
            Path rootDir,
            String host,
            int localGen,
            String lockId,
            String quotaResetAt
    ) {
        if (rootDir == null || lockId == null || lockId.isBlank()) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, localGen > 0 ? localGen : 1);
            String nowIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
            int effectiveGen = localGen > 0 ? localGen : cur.baseGeneration();
            ClusterSessionState updated = new ClusterSessionState(
                    effectiveGen,
                    cur.baseIncrementalGen(),
                    true,
                    lockId,
                    !cur.dirtySince().isBlank() ? cur.dirtySince() : nowIso,
                    false,
                    true,
                    quotaResetAt != null ? quotaResetAt : "",
                    host != null ? host.trim() : "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            boolean ok = writeStateQuietlyLocked(rootDir, updated);
            if (ok) {
                try {
                    Files.deleteIfExists(rootDir.resolve(LEGACY_EMERGENCY_FILE));
                } catch (IOException ignored) {}
            }
            return ok;
        }
    }

    public static boolean markSupersededByForceUnlock(Path rootDir) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, -1);
            String dirtySince = !cur.dirtySince().isBlank()
                    ? cur.dirtySince()
                    : DateTimeFormatter.ISO_INSTANT.format(Instant.now());
            ClusterSessionState updated = new ClusterSessionState(
                    cur.baseGeneration(),
                    cur.baseIncrementalGen(),
                    true,
                    "",
                    dirtySince,
                    true,
                    false,
                    "",
                    "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            boolean ok = writeStateQuietlyLocked(rootDir, updated);
            try {
                Files.deleteIfExists(rootDir.resolve(LEGACY_EMERGENCY_FILE));
            } catch (IOException ignored) {}
            return ok;
        }
    }

    public static boolean completeLocalResumeRecovery(Path rootDir, String newLockId, int baseGen, int baseIncGen) {
        if (rootDir == null || newLockId == null || newLockId.isBlank()) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, baseGen > 0 ? baseGen : 1);
            String dirtySince = !cur.dirtySince().isBlank()
                    ? cur.dirtySince()
                    : DateTimeFormatter.ISO_INSTANT.format(Instant.now());
            ClusterSessionState updated = new ClusterSessionState(
                    baseGen > 0 ? baseGen : cur.baseGeneration(),
                    Math.max(0, baseIncGen),
                    true,
                    newLockId,
                    dirtySince,
                    false,
                    false,
                    "",
                    "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            boolean ok = writeStateQuietlyLocked(rootDir, updated);
            if (ok) {
                try {
                    Files.deleteIfExists(rootDir.resolve(LEGACY_DIVERGENT_FILE));
                    Files.deleteIfExists(rootDir.resolve(LEGACY_EMERGENCY_FILE));
                } catch (IOException ignored) {}
            }
            return ok;
        }
    }

    public static boolean completeCleanCloudSync(Path rootDir, int cloudGen, int cloudIncGen) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, cloudGen > 0 ? cloudGen : 1);
            ClusterSessionState updated = new ClusterSessionState(
                    cloudGen > 0 ? cloudGen : cur.baseGeneration(),
                    Math.max(0, cloudIncGen),
                    false,
                    "",
                    "",
                    false,
                    false,
                    "",
                    "",
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            boolean ok = writeStateQuietlyLocked(rootDir, updated);
            if (ok) {
                try {
                    Files.deleteIfExists(rootDir.resolve(LEGACY_DIVERGENT_FILE));
                    Files.deleteIfExists(rootDir.resolve(LEGACY_EMERGENCY_FILE));
                } catch (IOException ignored) {}
            }
            return ok;
        }
    }

    public static boolean updateBaseTuplePreservingState(Path rootDir, int baseGen, int baseIncGen) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, baseGen > 0 ? baseGen : 1);
            ClusterSessionState updated = new ClusterSessionState(
                    baseGen > 0 ? baseGen : cur.baseGeneration(),
                    Math.max(0, baseIncGen),
                    cur.unpushedChanges(),
                    cur.activeLockId(),
                    cur.dirtySince(),
                    cur.supersededByForceUnlock(),
                    cur.emergencyMode(),
                    cur.quotaResetAt(),
                    cur.emergencyHost(),
                    cur.playitPid(),
                    cur.playitStartedAt()
            );
            return writeStateQuietlyLocked(rootDir, updated);
        }
    }

    public static boolean updatePlayitProcessInfo(Path rootDir, long pid, String startedAtIso) {
        if (rootDir == null) return false;
        synchronized (IO_LOCK) {
            ClusterSessionState cur = readExistingOrDefaultSilent(rootDir, -1);
            ClusterSessionState updated = new ClusterSessionState(
                    cur.baseGeneration(),
                    cur.baseIncrementalGen(),
                    cur.unpushedChanges(),
                    cur.activeLockId(),
                    cur.dirtySince(),
                    cur.supersededByForceUnlock(),
                    cur.emergencyMode(),
                    cur.quotaResetAt(),
                    cur.emergencyHost(),
                    Math.max(0L, pid),
                    startedAtIso != null ? startedAtIso : ""
            );
            return writeStateQuietlyLocked(rootDir, updated);
        }
    }

    public static boolean clearPlayitProcessInfo(Path rootDir) {
        return updatePlayitProcessInfo(rootDir, 0L, "");
    }

    private static boolean writeStateQuietlyLocked(Path rootDir, ClusterSessionState state) {
        try {
            writeAtomicLocked(rootDir, state);
            return true;
        } catch (IOException e) {
            System.err.println("[WARN] Failed to update .cluster_session: " + e.getMessage());
            return false;
        }
    }

    private static void writeAtomicLocked(Path rootDir, ClusterSessionState state) throws IOException {
        Files.createDirectories(rootDir);
        Path sessionFile = rootDir.resolve(SESSION_FILE);
        Path tmp = rootDir.resolve(SESSION_FILE + ".tmp." + UUID.randomUUID().toString().substring(0, 8));
        String json = toJson(state);
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(tmp, sessionFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, sessionFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
        }
    }

    public static String toJson(ClusterSessionState state) {
        return new StringBuilder()
                .append("{\"base_generation\":").append(state.baseGeneration())
                .append(",\"base_incremental_gen\":").append(state.baseIncrementalGen())
                .append(",\"unpushed_changes\":").append(state.unpushedChanges())
                .append(",\"active_lock_id\":\"").append(ClusterUtils.escapeJsonString(state.activeLockId())).append("\"")
                .append(",\"dirty_since\":\"").append(ClusterUtils.escapeJsonString(state.dirtySince())).append("\"")
                .append(",\"superseded_by_force_unlock\":").append(state.supersededByForceUnlock())
                .append(",\"emergency_mode\":").append(state.emergencyMode())
                .append(",\"quota_reset_at\":\"").append(ClusterUtils.escapeJsonString(state.quotaResetAt())).append("\"")
                .append(",\"emergency_host\":\"").append(ClusterUtils.escapeJsonString(state.emergencyHost())).append("\"")
                .append(",\"playit_pid\":").append(state.playitPid())
                .append(",\"playit_started_at\":\"").append(ClusterUtils.escapeJsonString(state.playitStartedAt())).append("\"")
                .append("}")
                .toString();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ClusterSessionState that)) return false;
        return baseGeneration == that.baseGeneration
                && baseIncrementalGen == that.baseIncrementalGen
                && unpushedChanges == that.unpushedChanges
                && supersededByForceUnlock == that.supersededByForceUnlock
                && emergencyMode == that.emergencyMode
                && playitPid == that.playitPid
                && Objects.equals(activeLockId, that.activeLockId)
                && Objects.equals(dirtySince, that.dirtySince)
                && Objects.equals(quotaResetAt, that.quotaResetAt)
                && Objects.equals(emergencyHost, that.emergencyHost)
                && Objects.equals(playitStartedAt, that.playitStartedAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(baseGeneration, baseIncrementalGen, unpushedChanges, activeLockId, dirtySince,
                supersededByForceUnlock, emergencyMode, quotaResetAt, emergencyHost, playitPid, playitStartedAt);
    }
}
