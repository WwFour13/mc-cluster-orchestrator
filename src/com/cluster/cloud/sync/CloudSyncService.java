package com.cluster.cloud.sync;

import com.cluster.app.ServerKiller;
import com.cluster.cloud.lock.CloudLockLease;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.lock.LeaseState;
import com.cluster.server.HostMotd;
import com.cluster.server.PaperDownloader;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.awt.GraphicsEnvironment;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Orchestrates cloud storage synchronization (Backblaze B2 via rclone), egress estimation,
 * world structure validation, core synchronization, and administrative distribution updates.
 */
public final class CloudSyncService {

    private static final AtomicBoolean isPushActive = new AtomicBoolean(false);
    private static volatile CompletableFuture<?> activeIncrementalPush = null;
    private static volatile boolean shuttingDown = false;

    private static final Set<String> IGNORED_NON_WORLD_ROOT_DIRS = Set.of(
            "backups", "bin", "cache", "logs", "crash-reports", ".paper",
            "libraries", "versions", "tools", "windows", "mac-linux",
            "dist", "plugins", "config", ".git", ".stfolder", ".stversions", ".gradle"
    );

    private static final Set<String> MODDED_OR_UNSYNCED_SPECIAL_DIRS = Set.of(
            "mods", "kubejs", "defaultconfigs", "datapacks"
    );

    private static final Set<String> WORLD_MARKER_FILES = Set.of(
            "level.dat", "level.dat_old", "uid.dat"
    );

    private static final Set<String> WORLD_MARKER_DIRS = Set.of(
            "region", "entities", "poi", "DIM-1", "DIM1", "dimensions",
            "playerdata", "datapacks", "stats", "advancements"
    );

    private CloudSyncService() {}

    public static void setShuttingDown(boolean value) {
        shuttingDown = value;
    }

    public static void cancelIncrementalPush() {
        if (activeIncrementalPush != null && !activeIncrementalPush.isDone()) {
            activeIncrementalPush.cancel(true);
        }
    }

    public static void awaitIncrementalPush(long timeoutSeconds) {
        if (activeIncrementalPush != null && !activeIncrementalPush.isDone()) {
            System.out.println("[Shutdown] Waiting for in-flight cloud autosave to complete before final push...");
            try {
                activeIncrementalPush.get(timeoutSeconds, TimeUnit.SECONDS);
            } catch (Exception e) {
                System.err.println("[Shutdown] Notice: In-flight autosave wait timed out or was interrupted.");
            }
        }
    }

    public static boolean pullFromB2(Path rootDir, String rclone, String b2Target, int staleMin, boolean force) {
        return pullFromB2(rootDir, rclone, b2Target, staleMin, force, -1, -1.0);
    }

    public static final double EMPTY_WORLD_EGRESS_BLOCK_THRESHOLD_MB = 50.0;
    public static final double HARD_EGRESS_BLOCK_THRESHOLD_MB = 600.0;

    /**
     * Evaluates whether an inbound cloud download should be blocked to preserve Backblaze B2 daily egress.
     * Sub-50 MB metadata/fresh-cluster pulls (including 0.0 MB manifest/config syncs before world creation)
     * are allowed so newly created clusters can bootstrap cleanly.
     */
    public static String getBlockedEgressReason(Path rootDir, double estMb) {
        if (estMb > HARD_EGRESS_BLOCK_THRESHOLD_MB) {
            return String.format(
                    "LARGE CLOUD DOWNLOAD BLOCKED (%.1f MB)\n\n"
                            + "This download would consume over 60%% of the cluster's daily free bandwidth.\n"
                            + "To prevent locking out the cluster, automatic cloud download is restricted.\n\n"
                            + "Workaround: Ask the active host for a 'YYYY-MM-DD-cohost-files-gen-#.zip' to sync with zero cloud egress.",
                    estMb);
        }
        if (estMb >= EMPTY_WORLD_EGRESS_BLOCK_THRESHOLD_MB && ClusterUtils.isWorldEmpty(rootDir)) {
            return String.format(
                    "INITIAL WORLD DOWNLOAD BLOCKED (%.1f MB)\n\n"
                            + "Your local world folder is empty and downloading the full cloud world would consume significant daily bandwidth.\n"
                            + "Workaround: Ask the active host for a 'YYYY-MM-DD-cohost-files-gen-#.zip' to initialize with zero cloud egress.",
                    estMb);
        }
        return null;
    }

    public static boolean pullFromB2(Path rootDir, String rclone, String b2Target, int staleMin, boolean force, int knownCloudGen, double knownEstMb) {
        return HostMotd.withTransferLock(() -> {
            long startedNanos = System.nanoTime();
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.pull.begin",
                    "force=" + force + ", knownCloudGeneration=" + knownCloudGen);
            boolean pulled = HostMotd.ensureHosterMotdSafeForTransfer(rootDir, "cloud pull")
                    && pullFromB2Locked(rootDir, rclone, b2Target, staleMin, force, knownCloudGen, knownEstMb);
            RuntimeLogger.logRuntimeEvent(rootDir, pulled ? "INFO" : "WARN",
                    pulled ? "sync.pull.complete" : "sync.pull.failed",
                    "force=" + force + ", localGeneration=" + ClusterManifest.readLocalGeneration(rootDir)
                            + ", elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return pulled;
        });
    }

    private static boolean pullFromB2Locked(Path rootDir, String rclone, String b2Target, int staleMin,
                                            boolean force, int knownCloudGen, double knownEstMb) {
        if (!SyncFilterValidator.ensureFilterIntegrity(rootDir)) return false;
        if (!force && CloudLockManager.isCloudLocked(rootDir, rclone, b2Target, staleMin)) {
            return false;
        }

        // Recovery Guard: If previous session was lost and marked divergent, preserve local world before pulling
        boolean recoveryPull = ServerKiller.hasDivergentMarker(rootDir);
        if (recoveryPull) {
            System.err.println("\n========================================================");
            System.err.println("[STALE-HOST RECOVERY] Local world was marked divergent from a lost session.");
            System.err.println("  Preserving local world into backups/ before syncing fresh cloud world.");
            System.err.println("========================================================\n");
            ServerKiller.preserveLocalWorldAsRecovery(rootDir);
        }

        int cloudGen = knownCloudGen > 0 ? knownCloudGen : ClusterManifest.readCloudGeneration(rootDir, rclone, b2Target);
        int localGen = ClusterManifest.readLocalGeneration(rootDir);

        // Zero-Egress Generation Short-Circuit:
        // If local generation matches cloud generation and local world exists, skip downloading
        if (!recoveryPull && localGen > 0 && cloudGen > 0 && localGen == cloudGen && !ClusterUtils.isWorldEmpty(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.pull.skipped",
                    "reason=generation_match, generation=" + cloudGen);
            System.out.printf("[B2 Sync] Local base matches Cloud Generation #%d. Zero-egress bypass active (0 MB cloud download).%n", cloudGen);
            return true;
        }

        // Quota Cap Resilience: If cloud is quota-capped but local world exists, allow local run
        if (cloudGen == -1 && !ClusterUtils.isWorldEmpty(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "sync.pull.skipped",
                    "reason=cloud_quota_or_generation_unavailable, localGeneration=" + localGen);
            System.out.println("[B2 Sync] Backblaze B2 daily download quota is active, but local world is intact.");
            System.out.printf("[B2 Sync] Launching existing local world (Generation #%d). Progress will push upon shutdown.%n", localGen);
            return true;
        }

        // Pre-Flight Egress Guard Calculation (use knownEstMb if already calculated by caller)
        double estMb = knownEstMb >= 0 ? knownEstMb : estimateEgressMb(rootDir, rclone, b2Target, cloudGen);
        if (knownEstMb < 0) {
            System.out.printf("[B2 Sync] Cloud sync volume: %.1f MB estimated.%n", estMb);
        }
        String egressBlockReason = getBlockedEgressReason(rootDir, estMb);
        if (egressBlockReason != null) {
            System.err.println("\n========================================================");
            System.err.println("[EGRESS GUARD] " + egressBlockReason.replace("\n\n", "\n  ").replace("\n", "\n  "));
            System.err.println("========================================================\n");
            return false;
        }
        if (estMb >= 350.0) {
            System.out.printf("[B2 Sync Advisory] Notice: Inbound sync will download %.1f MB (~%.0f%% of daily quota).%n", estMb, (estMb / 1000.0) * 100);
            if (knownEstMb < 0 && !GraphicsEnvironment.isHeadless()) {
                final boolean[] userApproved = new boolean[]{true};
                try {
                    SwingUtilities.invokeAndWait(() -> {
                        int choice = JOptionPane.showConfirmDialog(null,
                                String.format("Inbound cloud synchronization requires downloading %.1f MB\n" +
                                        "(~%.0f%% of cluster daily free bandwidth quota).\n\n" +
                                        "Do you wish to proceed with cloud synchronization?", estMb, (estMb / 1000.0) * 100),
                                "B2 Bandwidth Advisory", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                        userApproved[0] = (choice == JOptionPane.YES_OPTION);
                    });
                } catch (Exception ignored) {}
                if (!userApproved[0]) {
                    System.err.println("[B2 Sync] Download cancelled by user.");
                    return false;
                }
            }
        }

        // Newer-Local-File Guard: If local world exists and was modified AFTER the cloud generation timestamp,
        // do not blindly overwrite local files!
        if (rootDir != null && !ClusterUtils.isWorldEmpty(rootDir)) {
            Path localLevel = rootDir.resolve("world").resolve("level.dat");
            if (Files.exists(localLevel)) {
                try {
                    Instant localMod = Files.getLastModifiedTime(localLevel).toInstant();
                    CloudGenerationResult cGen = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
                    if (cGen.timestamp() != null && !cGen.timestamp().isEmpty()) {
                        Instant cloudInstant = Instant.parse(cGen.timestamp());
                        if (localMod.isAfter(cloudInstant.plus(Duration.ofMinutes(10)))) {
                            System.err.println("\n========================================================");
                            System.err.println("[CONFLICT DETECTED] Local world files are NEWER than cloud generation!");
                            System.err.printf("  Local world modified : %s%n", localMod);
                            System.err.printf("  Cloud manifest time  : %s%n", cloudInstant);
                            System.err.println("  Inbound pull halted to prevent overwriting newer unpushed progress.");
                            System.err.println("  Tip: If this machine holds the active progress, verify base generation.");
                            System.err.println("========================================================\n");
                            return false;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        System.out.printf("[B2 Sync] Pulling latest state from Backblaze B2 (Cloud Gen #%d vs Local Gen #%d)...%n", cloudGen, localGen);
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.pull.transfer.begin",
                "cloudGeneration=" + cloudGen + ", localGeneration=" + localGen
                        + ", estimatedMb=" + String.format(Locale.ROOT, "%.1f", estMb));
        Path filterPath = rootDir.resolve("rclone-filter.txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(rclone);
        cmd.add("copy");
        cmd.add(b2Target);
        cmd.add(".");
        if (Files.exists(filterPath)) {
            cmd.add("--filter-from");
            cmd.add(filterPath.toString());
        }
        cmd.add("--exclude");
        cmd.add("/config.json");
        cmd.add("--exclude");
        cmd.add("/\\[template\\]config.json");
        cmd.add("--exclude");
        cmd.add("/[template]config.json");
        cmd.add("--exclude");
        cmd.add("/*.template.json");
        cmd.add("--exclude");
        cmd.add("playit.toml");
        cmd.add("--exclude");
        cmd.add("*.toml");
        cmd.add("--exclude");
        cmd.add(".cluster_session");
        cmd.add("--exclude");
        cmd.add(".emergency_host.json");
        cmd.add("--exclude");
        cmd.add(".lost_host_recovery.json");
        cmd.add("--exclude");
        cmd.add(".server_active.lock");
        cmd.add("--exclude");
        cmd.add("*.zip");
        cmd.add("--exclude");
        cmd.add("*.tar*");
        cmd.add("--exclude");
        cmd.add("cohost-files*");
        cmd.add("--exclude");
        cmd.add("*-cohost-files*");
        cmd.add("--exclude");
        cmd.add("/backups/**");
        cmd.add("--fast-list");
        cmd.add("--use-server-modtime");

        CommandResult res = ProcessRunner.runCommand(rootDir, cmd.toArray(new String[0]));
        if (res.exitCode() == 0) {
            ClusterManifest.writeLocalGeneration(rootDir, cloudGen);
            ServerKiller.clearDivergentMarker(rootDir);
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.pull.transfer.success",
                    "generation=" + cloudGen);
            System.out.printf("[B2 Sync] Inbound synchronization complete (World Generation #%d).%n", cloudGen);
            return true;
        } else {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.pull.transfer.failed",
                    "exitCode=" + res.exitCode()
                            + ", quotaExceeded=" + isQuotaExceeded(res)
                            + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr())));
            if (isQuotaExceeded(res)) {
                System.err.println("\n========================================================");
                System.err.println("[QUOTA GUARD] Backblaze B2 daily download quota exceeded (403 Cap).");
                System.err.printf("  Free quota resets automatically at 00:00 UTC (in %s).%n", getTimeUntilUtcMidnightFormatted());
                System.err.println("  Purging incomplete temporary download artifacts...");
                purgeTemporaryFiles(rootDir);
                System.err.println("  Tip: Admins can export a 'YYYY-MM-DD-cohost-files-gen-#.zip' to onboard without cloud egress.");
                System.err.println("========================================================\n");
            } else {
                System.err.println("[WARN] Inbound sync returned code " + res.exitCode() + ": " + res.stderr());
            }
            return false;
        }
    }

    public static boolean pushToB2(Path rootDir, String rclone, String b2Target, String host, int staleMin, String bwLimit, boolean isNormalTeardown) {
        return HostMotd.withTransferLock(() -> {
            long startedNanos = System.nanoTime();
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.push.begin",
                    "host=" + host + ", finalTeardown=" + isNormalTeardown
                            + ", localGeneration=" + ClusterManifest.readLocalGeneration(rootDir));
            boolean pushed = HostMotd.ensureHosterMotdSafeForTransfer(rootDir, "cloud push")
                    && pushToB2Locked(rootDir, rclone, b2Target, host, staleMin, bwLimit, isNormalTeardown);
            RuntimeLogger.logRuntimeEvent(rootDir, pushed ? "INFO" : "ERROR",
                    pushed ? "sync.push.complete" : "sync.push.failed",
                    "host=" + host + ", finalTeardown=" + isNormalTeardown
                            + ", localGeneration=" + ClusterManifest.readLocalGeneration(rootDir)
                            + ", elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return pushed;
        });
    }

    private static boolean pushToB2Locked(Path rootDir, String rclone, String b2Target, String host,
                                          int staleMin, String bwLimit, boolean isNormalTeardown) {
        if (!SyncFilterValidator.ensureFilterIntegrity(rootDir)) return false;
        if (EmergencyModeFileState.isMarkerActive(rootDir)) {
            if (!isNormalTeardown) {
                System.err.println("[EMERGENCY MODE] Incremental cloud push blocked; the final push will release the persistent reservation.");
                return false;
            }
            if (!EmergencyHosting.verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
                System.err.println("[EMERGENCY RESERVATION] Final push refused because this host cannot verify its persistent cloud reservation.");
                return false;
            }
        }
        // Stale-host fail-stop validation: session must not be LOST and must have valid lease
        CloudLockLease session = CloudLockManager.getCurrentSession();
        if (session != null) {
            if (session.getState() == LeaseState.LOST) {
                System.err.println("[STALE-HOST GUARD] Outbound cloud push rejected: Hosting session is permanently LOST.");
                return false;
            }
            if (!session.isLeaseValid()) {
                CloudLockManager.triggerFailStop(rootDir, "Lease expired prior to outbound push.");
                return false;
            }
        }
        if (ServerKiller.hasDivergentMarker(rootDir)) {
            System.err.println("[STALE-HOST GUARD] Outbound cloud push rejected: Local world is marked divergent from a previously lost session.");
            return false;
        }

        if (!isNormalTeardown && CloudLockManager.isCloudLocked(rootDir, rclone, b2Target, staleMin)) {
            return false;
        }

        // Optimistic Concurrency Control: verify generation alignment
        int cloudGen = ClusterManifest.readCloudGeneration(rootDir, rclone, b2Target);
        int localGen = ClusterManifest.readLocalGeneration(rootDir);

        if (cloudGen > 0 && localGen > 0 && localGen < cloudGen) {
            System.err.println("\n========================================================");
            System.err.printf("[CONFLICT DETECTED] Cloud is on Generation #%d, but your local base is Generation #%d.%n", cloudGen, localGen);
            System.err.println("[REJECTED] Push aborted to prevent overwriting newer progress!");
            System.err.println("You must run 'sync_pull' first to update your local files.");
            System.err.println("========================================================\n");
            return false;
        }

        Path filterPath = rootDir.resolve("rclone-filter.txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(rclone);
        cmd.add("copy");
        if (Files.exists(filterPath)) {
            cmd.add(".");
            cmd.add(b2Target);
            cmd.add("--filter-from");
            cmd.add(filterPath.toString());
        } else {
            cmd.add("world");
            cmd.add(b2Target + "/world");
        }
        cmd.add("--exclude");
        cmd.add("/config.json");
        cmd.add("--exclude");
        cmd.add("/\\[template\\]config.json");
        cmd.add("--exclude");
        cmd.add("/[template]config.json");
        cmd.add("--exclude");
        cmd.add("/*.template.json");
        cmd.add("--exclude");
        cmd.add("playit.toml");
        cmd.add("--exclude");
        cmd.add("*.toml");
        cmd.add("--exclude");
        cmd.add(".cluster_session");
        cmd.add("--exclude");
        cmd.add(".emergency_host.json");
        cmd.add("--exclude");
        cmd.add(".lost_host_recovery.json");
        cmd.add("--exclude");
        cmd.add(".server_active.lock");
        cmd.add("--exclude");
        cmd.add("*.zip");
        cmd.add("--exclude");
        cmd.add("*.tar*");
        cmd.add("--exclude");
        cmd.add("*.7z");
        cmd.add("--exclude");
        cmd.add("*.rar");
        cmd.add("--exclude");
        cmd.add("cohost-files*");
        cmd.add("--exclude");
        cmd.add("*-cohost-files*");
        cmd.add("--exclude");
        cmd.add("/backups/**");
        cmd.add("--exclude");
        cmd.add("*.update");
        cmd.add("--exclude");
        cmd.add("*.tmp");
        cmd.add("--fast-list");
        cmd.add("--use-server-modtime");
        cmd.add("--update");
        cmd.add("--s3-no-head");
        cmd.add("--s3-no-head-object");
        if (!isNormalTeardown) {
            cmd.add("--bwlimit");
            cmd.add(bwLimit != null && !bwLimit.isEmpty() ? bwLimit : "10M");
        }

        CommandResult res = ProcessRunner.runCommand(rootDir, cmd.toArray(new String[0]));
        if (res.exitCode() == 0) {
            // Re-verify session state before writing manifest to prevent committing if lease was lost during upload
            if (session != null) {
                if (session.getState() == LeaseState.LOST) {
                    System.err.println("[STALE-HOST GUARD] World uploaded, but session became LOST during upload. Aborting manifest write.");
                    return false;
                }
                if (!session.isLeaseValid()) {
                    CloudLockManager.triggerFailStop(rootDir, "Lease expired during world copy upload.");
                    return false;
                }
            }
            int nextGen = Math.max(cloudGen, localGen) + 1;
            boolean genWritten = ClusterManifest.writeCloudGeneration(rootDir, rclone, b2Target, nextGen, host);
            if (!genWritten) {
                System.err.println("\n========================================================");
                System.err.println("[SAFETY GUARD] World files uploaded, but writing cloud manifest.json failed or timed out.");
                System.err.println("  Cloud lock will be RETAINED and local generation will NOT advance to prevent desynchronization.");
                System.err.println("========================================================\n");
                return false;
            }
            ClusterManifest.writeLocalGeneration(rootDir, nextGen);
            System.out.printf("[B2 Sync] Outbound synchronization complete (Advanced to Generation #%d).%n", nextGen);
            return true;
        } else {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.push.transfer.failed",
                    "exitCode=" + res.exitCode()
                            + ", quotaExceeded=" + isQuotaExceeded(res)
                            + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr())));
            System.err.println("[WARN] Outbound sync returned code " + res.exitCode() + ": " + res.stderr());
            return false;
        }
    }

    /**
     * Validates that all detected Minecraft world dimensions, server.properties level-name targets,
     * and modded/root directories inside {@code rootDir} are covered by the active rclone-filter.txt rules.
     * Prevents hosting cleanly when plugins, mods, or server configs create unsyncable world structures.
     */
    public static WorldStructureValidationResult validateWorldStructureForSync(Path rootDir) {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return new WorldStructureValidationResult(false,
                    List.of("Workspace directory does not exist: " + rootDir),
                    "Server workspace directory is invalid. Contact your cluster Admin.");
        }

        List<String> issues = new ArrayList<>();
        if (!SyncFilterValidator.ensureFilterIntegrity(rootDir)) {
            issues.add("rclone-filter.txt failed strict allow-list validation (Filter Guard rejected unverified filter rules).");
            return new WorldStructureValidationResult(false, Collections.unmodifiableList(issues),
                    buildStructureValidationMessage(issues));
        }

        List<String> filterRules;
        List<String> distRules = Collections.emptyList();
        try {
            filterRules = SyncFilterValidator.parseRcloneFilterRules(rootDir.resolve("rclone-filter.txt"));
            Path distFilter = rootDir.resolve("admin-dist-filter.txt");
            if (Files.isRegularFile(distFilter)) {
                distRules = SyncFilterValidator.parseRcloneFilterRules(distFilter);
            }
        } catch (IOException e) {
            issues.add("Could not read rclone-filter.txt: " + e.getMessage());
            return new WorldStructureValidationResult(false, Collections.unmodifiableList(issues),
                    buildStructureValidationMessage(issues));
        }

        // 1. Detect world/dimension artifacts unpacked directly at server root instead of world/
        List<String> rootMarkersFound = new ArrayList<>();
        for (String mf : WORLD_MARKER_FILES) {
            Path p = rootDir.resolve(mf);
            if (Files.isRegularFile(p) && !SyncFilterValidator.matchesRcloneRules(mf, filterRules)) {
                rootMarkersFound.add(mf);
            }
        }
        for (String md : WORLD_MARKER_DIRS) {
            Path p = rootDir.resolve(md);
            if (Files.isDirectory(p) && hasAnyEntries(p)) {
                boolean coveredByWorldFilter = SyncFilterValidator.matchesRcloneRules(md + "/sample.dat", filterRules);
                if (!coveredByWorldFilter) {
                    if ("datapacks".equals(md)) {
                        issues.add("Root 'datapacks/' directory sits outside 'world/datapacks/' and is excluded by rclone-filter.txt.");
                    } else {
                        rootMarkersFound.add(md + "/");
                    }
                }
            }
        }
        if (!rootMarkersFound.isEmpty()) {
            issues.add("Unpacked world data in server root (" + String.join(", ", rootMarkersFound)
                    + ") instead of inside 'world/'; rclone-filter.txt will NOT sync these files.");
        }

        // 2. Check server.properties level-name target against rclone-filter.txt
        Path propsPath = rootDir.resolve("server.properties");
        if (Files.isRegularFile(propsPath)) {
            try {
                Properties props = HostMotd.loadServerProperties(propsPath);
                String levelName = props.getProperty("level-name", "").trim();
                if (!levelName.isEmpty()) {
                    String normalizedLevel = levelName.replace('\\', '/').replaceAll("^/+|/+$", "");
                    if (!SyncFilterValidator.matchesRcloneRules(normalizedLevel + "/level.dat", filterRules)) {
                        issues.add("server.properties sets 'level-name=" + levelName
                                + "', which does not match rclone-filter.txt ('+ /world*/**') and will NOT sync.");
                    }
                }
            } catch (IOException ignored) {}
        }

        // 3. Scan top-level subdirectories for uncovered dimensions (plugins/mods) or modded dirs
        try (var stream = Files.list(rootDir)) {
            List<Path> topDirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path dir : topDirs) {
                String dirName = dir.getFileName().toString();
                String lower = dirName.toLowerCase(Locale.ROOT);
                if (IGNORED_NON_WORLD_ROOT_DIRS.contains(lower)) {
                    continue;
                }
                if (MODDED_OR_UNSYNCED_SPECIAL_DIRS.contains(lower)) {
                    if ("datapacks".equals(lower)) {
                        continue; // Already inspected under root marker check above
                    }
                    if (hasAnyEntries(dir)) {
                        String probe = "mods".equals(lower) ? dirName + "/mod-sample.jar" : dirName + "/sample.cfg";
                        boolean inWorldSync = SyncFilterValidator.matchesRcloneRules(probe, filterRules);
                        boolean inDistSync = !distRules.isEmpty() && SyncFilterValidator.matchesRcloneRules(probe, distRules);
                        if (!inWorldSync && !inDistSync) {
                            issues.add("Unsupported modded/external directory '" + dirName
                                    + "/' is blocked by default-deny sync filters and will not sync across hosts.");
                        }
                    }
                    continue;
                }

                if (containsWorldOrDimensionArtifacts(dir)) {
                    boolean covered = SyncFilterValidator.matchesRcloneRules(dirName + "/level.dat", filterRules)
                            && SyncFilterValidator.matchesRcloneRules(dirName + "/region/r.0.0.mca", filterRules);
                    if (!covered) {
                        issues.add("Uncovered world/dimension directory '" + dirName
                                + "/' contains world data outside rclone-filter.txt and will be skipped by cloud sync.");
                    }
                }
            }
        } catch (IOException e) {
            issues.add("Failed to inspect server root directories: " + e.getMessage());
        }

        return new WorldStructureValidationResult(
                issues.isEmpty(),
                Collections.unmodifiableList(issues),
                buildStructureValidationMessage(issues)
        );
    }

    private static boolean containsWorldOrDimensionArtifacts(Path dir) {
        for (String mf : WORLD_MARKER_FILES) {
            if (Files.isRegularFile(dir.resolve(mf))) return true;
        }
        for (String md : WORLD_MARKER_DIRS) {
            if (Files.isDirectory(dir.resolve(md))) return true;
        }
        return false;
    }

    private static boolean hasAnyEntries(Path dir) {
        try (var s = Files.list(dir)) {
            return s.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    private static String buildStructureValidationMessage(List<String> issues) {
        if (issues.isEmpty()) return "Server directory layout matches rclone-filter.txt coverage.";
        StringBuilder sb = new StringBuilder();
        sb.append("Detected directory or dimension structures that are NOT covered by rclone-filter.txt:\n");
        for (String issue : issues) {
            sb.append("  • ").append(issue).append("\n");
        }
        sb.append("\nLaunch was aborted to prevent unsynced world progress or silent data loss.\n")
          .append("Action Required: Contact your cluster Admin before hosting.\n\n")
          .append("How an Admin can resolve this:\n")
          .append("  1. Keep server.properties 'level-name=world' and name plugin multi-worlds starting with 'world_' ")
          .append("(e.g. world_lobby, world_creative), or keep datapack/mod dimensions inside 'world/dimensions/'.\n")
          .append("  2. Note: Manually editing rclone-filter.txt alone with custom '+' rules will be blocked by Filter Guard ")
          .append("unless SyncFilterValidator ALLOWED_FILTER_INCLUDES + templates/rclone-filter.txt are updated, rebuilt, and pushed via SYNC CONFIGS & PLUGINS.");
        return sb.toString();
    }

    private static List<String> resolveSyncableWorldDirectories(Path rootDir) {
        List<String> dirs = new ArrayList<>();
        if (rootDir == null || !Files.isDirectory(rootDir)) return dirs;
        List<String> rules = Collections.emptyList();
        try {
            Path filterPath = rootDir.resolve("rclone-filter.txt");
            if (Files.isRegularFile(filterPath)) {
                rules = SyncFilterValidator.parseRcloneFilterRules(filterPath);
            }
        } catch (IOException ignored) {}

        try (var stream = Files.list(rootDir)) {
            List<Path> candidates = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path candidate : candidates) {
                String name = candidate.getFileName().toString();
                if (name.startsWith("world")) {
                    if (rules.isEmpty() || SyncFilterValidator.matchesRcloneRules(name + "/level.dat", rules)) {
                        dirs.add(name);
                    }
                }
            }
        } catch (IOException ignored) {}
        return dirs;
    }

    public static void triggerIncrementalPush(Path rootDir, String rclone, String b2Target, String bwLimit, BufferedWriter mcStdin) {
        if (shuttingDown) {
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.incremental.skipped", "reason=shutdown_in_progress");
            return;
        }
        if (b2Target == null || b2Target.isEmpty()) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "sync.incremental.skipped", "reason=no_b2_target");
            return;
        }
        if (EmergencyModeFileState.isMarkerActive(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "sync.incremental.skipped", "reason=emergency_mode");
            System.err.println("[EMERGENCY MODE] Autosave cloud push skipped.");
            return;
        }
        CloudLockLease session = CloudLockManager.getCurrentSession();
        if (session != null) {
            if (session.getState() == LeaseState.LOST) {
                RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.incremental.skipped", "reason=session_lost");
                System.err.println("[STALE-HOST GUARD] Autosave cloud push skipped: Session is permanently LOST.");
                return;
            }
            if (!session.isLeaseValid()) {
                CloudLockManager.triggerFailStop(rootDir, "Lease expired prior to autosave cloud push.");
                return;
            }
        }
        if (ServerKiller.hasDivergentMarker(rootDir)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.incremental.skipped", "reason=divergent_world_marker");
            System.err.println("[STALE-HOST GUARD] Autosave cloud push skipped: World is marked divergent.");
            return;
        }

        if (!isPushActive.compareAndSet(false, true)) {
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.incremental.skipped", "reason=previous_push_still_running");
            System.out.println("[Autosave] Cloud sync already in flight; skipping overlapping cycle.");
            return;
        }

        RuntimeLogger.logBlankLine(rootDir);
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.incremental.begin",
                "localGeneration=" + ClusterManifest.readLocalGeneration(rootDir)
                        + ", bandwidthLimit=" + ((bwLimit != null && !bwLimit.isEmpty()) ? bwLimit : "10M"));
        activeIncrementalPush = CompletableFuture.runAsync(() -> {
            try {
                if (mcStdin != null) {
                    try {
                        synchronized (mcStdin) {
                            mcStdin.write("say [Cluster] Performing cloud checkpoint... A momentary micro-stutter may occur.\n");
                            mcStdin.write("save-off\n");
                            mcStdin.write("save-all flush\n");
                            mcStdin.flush();
                        }
                        System.out.println("[Autosave] Initiated atomic chunk save & disk flush. Settling disk cache...");
                        Thread.sleep(3000);
                    } catch (Exception ignored) {}
                }

                CloudLockLease pushSession = CloudLockManager.getCurrentSession();
                if (pushSession != null) {
                    if (pushSession.getState() == LeaseState.LOST) {
                        CloudLockManager.triggerFailStop(rootDir, "Session became LOST immediately before incremental upload.");
                        return;
                    }
                    if (!pushSession.isLeaseValid()) {
                        CloudLockManager.triggerFailStop(rootDir, "Lease expired immediately before incremental upload.");
                        return;
                    }
                }
                if (ServerKiller.hasDivergentMarker(rootDir)) {
                    CloudLockManager.triggerFailStop(rootDir, "Divergent marker detected immediately before incremental upload.");
                    return;
                }

                String limit = (bwLimit != null && !bwLimit.isEmpty()) ? bwLimit : "10M";
                List<String> worldDimNames = resolveSyncableWorldDirectories(rootDir);
                if (worldDimNames.isEmpty() && Files.exists(rootDir.resolve("world"))) {
                    worldDimNames = List.of("world");
                }
                boolean allOk = true;
                List<String> syncedDims = new ArrayList<>();
                for (String dimName : worldDimNames) {
                    CommandResult r = ProcessRunner.runCommand(rootDir, rclone, "copy", dimName, b2Target + "/" + dimName,
                            "--exclude", "**/session.lock",
                            "--exclude", "session.lock",
                            "--exclude", "*.tmp",
                            "--exclude", "*.log",
                            "--fast-list", "--use-server-modtime", "--update", "--s3-no-head", "--s3-no-head-object",
                            "--bwlimit", limit);
                    if (r.exitCode() == 0) {
                        syncedDims.add(dimName);
                        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.incremental.dimension.complete",
                                "dimension=" + dimName);
                    } else {
                        allOk = false;
                        RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.incremental.dimension.failed",
                                "dimension=" + dimName
                                        + ", exitCode=" + r.exitCode()
                                        + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(r.stderr())));
                        System.err.println("[Autosave] Warning: Incremental sync for '" + dimName + "' exited with code " + r.exitCode());
                    }
                }
                if (allOk && !syncedDims.isEmpty()) {
                    RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "sync.incremental.complete",
                            "dimensions=" + String.join(",", syncedDims));
                    System.out.println("[Autosave] Incremental world snapshot synced to Backblaze B2 (" + String.join(", ", syncedDims) + ").");
                } else if (syncedDims.isEmpty() && allOk) {
                    RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "sync.incremental.empty",
                            "reason=no_syncable_world_directories");
                } else {
                    RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.incremental.incomplete",
                            "successfulDimensions=" + String.join(",", syncedDims));
                }
                RuntimeLogger.logBlankLine(rootDir);
            } catch (RuntimeException e) {
                RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "sync.incremental.exception",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
                RuntimeLogger.logBlankLine(rootDir);
                throw e;
            } finally {
                if (mcStdin != null) {
                    try {
                        synchronized (mcStdin) {
                            mcStdin.write("save-on\n");
                            mcStdin.write("say [Cluster] Cloud checkpoint complete! Normal autosaving resumed.\n");
                            mcStdin.flush();
                        }
                    } catch (Exception ignored) {}
                }
                isPushActive.set(false);
            }
        });
    }

    public static boolean publishAdminUpdate(Path rootDir, String rclone, String b2Target) {
        return HostMotd.withSafeTransferLock(rootDir, "administrative cloud publish", () -> {
            int staleMin = 12;
            Path configPath = rootDir != null ? rootDir.resolve("config.json") : null;
            if (configPath != null && Files.exists(configPath)) {
                try {
                    staleMin = ClusterUtils.extractJsonInt(Files.readString(configPath), "stale_timeout_minutes", 12);
                } catch (IOException e) {
                    System.err.println("[ADMIN PUBLISH] Could not read the lock timeout from config.json: " + e.getMessage());
                    return false;
                }
            }
            try {
                CloudLockManager.MaintenanceResult<Boolean> result = CloudLockManager.withMaintenanceLock(
                        rootDir,
                        rclone,
                        b2Target,
                        ClusterUtils.getHostName(),
                        Math.max(1, staleMin),
                        "admin-publish-lease-heartbeat",
                        msg -> System.err.println("[ADMIN PUBLISH] " + msg),
                        null,
                        ServerKiller::clearActiveRuntimeProcesses,
                        context -> publishAdminUpdateLocked(rootDir, rclone, b2Target)
                );
                return Boolean.TRUE.equals(result.value()) && result.lockReleased();
            } catch (Exception e) {
                System.err.println("[ADMIN PUBLISH] " + e.getMessage());
                return false;
            }
        });
    }

    private static boolean publishAdminUpdateLocked(Path rootDir, String rclone, String b2Target) {
        CloudLockLease session = CloudLockManager.getCurrentSession();
        if (session != null && session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Administrative update publish rejected: Hosting session is permanently LOST.");
            return false;
        }
        if (session != null && !session.isLeaseValid()) {
            CloudLockManager.triggerFailStop(rootDir, "Lease expired before administrative update publish.");
            return false;
        }
        if (ServerKiller.hasDivergentMarker(rootDir)) {
            System.err.println("[STALE-HOST GUARD] Administrative update publish rejected: world is marked divergent.");
            return false;
        }

        System.out.println("\n========================================================");
        System.out.println("[MC Cluster] Publishing Administrative Update to Cloud...");
        System.out.println("========================================================");

        // Step 1: Validate cloud manifest BEFORE copying any files.
        // A corrupt or missing manifest should abort the publish before mutating dist.
        System.out.println("[1/3] Verifying cloud manifest preconditions...");
        CloudGenerationResult cCheck = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
        if (cCheck.status() != CloudGenerationResult.Status.OK && cCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            System.err.println("[ERROR] Cannot publish: failed to verify cloud generation: " + cCheck.detailMessage());
            return false;
        }
        int currentGen = cCheck.generation();
        if (currentGen < 0) {
            System.err.println("[ERROR] Cannot publish: invalid cloud generation (" + currentGen + ") detected. Aborting.");
            return false;
        }

        // Step 2: Synchronize runtime server assets (plugins, custom core.dat if needed, configs, daemons) to b2Target/dist.
        // rclone copy is idempotent; a partial failure here is safe to retry.
        PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && !"paper".equalsIgnoreCase(coreMeta.coreSource())) {
            Path coreDat = rootDir.resolve("bin").resolve("core.dat");
            if (Files.isRegularFile(coreDat)) {
                System.out.println("[2/3] Uploading custom server binary (bin/core.dat) to cloud dist channel...");
                CommandResult coreUpload = ProcessRunner.runCommand(rootDir, rclone, "copyto",
                        coreDat.toAbsolutePath().toString(),
                        b2Target + "/dist/bin/core.dat",
                        "--s3-no-head", "--s3-no-head-object");
                if (coreUpload.exitCode() != 0) {
                    System.err.println("[ERROR] Failed to upload custom server binary to B2 dist: " + coreUpload.stderr());
                    return false;
                }
            }
        }
        System.out.println("[2/3] Synchronizing runtime server assets (plugins, configs, daemons) to B2...");
        Path filterPath = rootDir.resolve("admin-dist-filter.txt");
        String[] cmd;
        if (Files.exists(filterPath)) {
            cmd = new String[]{rclone, "copy", ".", b2Target + "/dist", "--filter-from", filterPath.toString(),
                "--fast-list", "--use-server-modtime", "--update", "--s3-no-head"};
        } else {
            cmd = new String[]{rclone, "copy", "plugins", b2Target + "/dist/plugins",
                "--fast-list", "--use-server-modtime", "--update", "--s3-no-head"};
        }
        CommandResult res = ProcessRunner.runCommand(rootDir, cmd);

        if (res.exitCode() != 0) {
            System.err.println("[ERROR] Failed to publish administrative update (rclone copy failed): " + res.stderr());
            System.err.println("[WARN] A partial publish may have occurred. Retry is safe — rclone copy is idempotent.");
            return false;
        }

        if (session != null && session.getState() == LeaseState.LOST) {
            System.err.println("[STALE-HOST GUARD] Administrative update copy completed but the session became LOST.");
            return false;
        }
        if (session != null && !session.isLeaseValid()) {
            CloudLockManager.triggerFailStop(rootDir, "Lease expired during administrative update copy.");
            return false;
        }

        CloudGenerationResult postCopyCheck = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
        if (postCopyCheck.status() != CloudGenerationResult.Status.OK
                && postCopyCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            System.err.println("[ERROR] Cannot publish: cloud manifest changed to an invalid state during copy.");
            return false;
        }
        if (postCopyCheck.generation() != currentGen) {
            System.err.printf("[ERROR] Cannot publish: cloud generation changed during copy (was #%d, now #%d). Retry safely.%n",
                    currentGen, postCopyCheck.generation());
            return false;
        }

        // Step 3: Increment and write manifest generation.
        int nextGen = currentGen + 1;
        boolean manifestOk = ClusterManifest.writeCloudGeneration(rootDir, rclone, b2Target, nextGen, ClusterUtils.getHostName());
        if (!manifestOk) {
            System.err.println("[ERROR] Administrative update copied, but updating cloud manifest.json failed or timed out.");
            System.err.println("[WARN] Distribution was updated but generation counter was not incremented. Retry the publish to fix.");
            return false;
        }
        System.out.println("[3/3] Enforced orchestrator version v" + ClusterUtils.APP_VERSION + " in cloud manifest.");
        System.out.println("\n========================================================");
        System.out.println("[SUCCESS] Cluster update published successfully to Backblaze B2!");
        System.out.println("  Cloud channel: " + b2Target + "/dist");
        System.out.println("  World files, save generations, and active locks were untouched.");
        System.out.println("  Next time any hoster launches the cluster, their machine");
        System.out.println("  will silently pull the new core, plugins, configs, and binaries.");
        System.out.println("========================================================\n");
        return true;
    }

    public static void syncAdminDistribution(Path rootDir, String rclone, String b2Target) {
        HostMotd.withSafeTransferLock(rootDir, "administrative cloud pull", () -> {
            syncAdminDistributionLocked(rootDir, rclone, b2Target);
        });
    }

    private static void syncAdminDistributionLocked(Path rootDir, String rclone, String b2Target) {
        Path filterPath = rootDir.resolve("admin-dist-filter.txt");
        String[] cmd;
        if (Files.exists(filterPath)) {
            cmd = new String[]{rclone, "copy", b2Target + "/dist", ".", "--filter-from", filterPath.toString(),
                "--fast-list", "--use-server-modtime"};
        } else {
            cmd = new String[]{rclone, "copy", b2Target + "/dist/plugins", "plugins",
                "--fast-list", "--use-server-modtime"};
        }
        CommandResult res = ProcessRunner.runCommand(rootDir, cmd);
        if (res.exitCode() == 0) {
            System.out.println("[Runtime Sync] Administrative distribution synchronized from B2.");
        } else if (isQuotaExceeded(res)) {
            System.err.println("[QUOTA GUARD] Admin distribution sync halted: Backblaze B2 daily download quota exceeded.");
            purgeTemporaryFiles(rootDir);
        }
    }

    /**
     * Verifies that local bin/core.dat exists and matches the authoritative cluster core pinned in cloud manifest.json.
     * If missing or mismatched (e.g., new co-host without bundled core.dat, or Admin updated Paper/custom JAR),
     * forcibly downloads and SHA-256-verifies the matching JAR into a staging file and atomically replaces bin/core.dat.
     * Fails closed if the pinned core cannot be downloaded or verified.
     */
    public static boolean ensureCoreBinarySynchronized(
            Path rootDir,
            String rclone,
            String b2Target,
            CloudGenerationResult cloudCheck,
            Consumer<String> logger
    ) {
        if (rootDir == null) return false;
        Consumer<String> log = logger != null ? logger : System.out::println;
        Path binDir = rootDir.resolve("bin");
        Path coreDat = binDir.resolve("core.dat");

        if (cloudCheck == null || cloudCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET) {
            if (Files.isRegularFile(coreDat)) return true;
            log.accept("[Core Sync] Server binary missing (bin/core.dat) and cloud manifest has no pinned core yet.");
            return false;
        }

        String expectedSha = cloudCheck.coreSha256() != null ? cloudCheck.coreSha256().trim().toLowerCase(Locale.ROOT) : "";
        String mcVersion = cloudCheck.mcVersion() != null ? cloudCheck.mcVersion().trim() : "";
        int paperBuild = cloudCheck.paperBuild();
        String coreSource = cloudCheck.coreSource() != null ? cloudCheck.coreSource().trim() : "";

        // Legacy manifests created before core pinning carry no core metadata.
        if (expectedSha.isEmpty() && mcVersion.isEmpty() && paperBuild <= 0) {
            if (Files.isRegularFile(coreDat)) {
                return true;
            }
            if (downloadCustomCoreFromCloudDist(rootDir, rclone, b2Target, "", coreSource, mcVersion, paperBuild, log)) {
                return true;
            }
            log.accept("[Core Sync] Server binary missing (bin/core.dat) and cluster manifest has no pinned Paper version.");
            return false;
        }

        try {
            String localSha = Files.isRegularFile(coreDat) ? PaperDownloader.sha256Hex(coreDat) : "";
            if (!expectedSha.isEmpty() && expectedSha.equalsIgnoreCase(localSha)) {
                PaperDownloader.CoreMetadata existingState = PaperDownloader.readCoreState(rootDir);
                if (existingState == null || !expectedSha.equalsIgnoreCase(existingState.coreSha256())) {
                    PaperDownloader.writeCoreState(rootDir, new PaperDownloader.CoreMetadata(
                            !coreSource.isEmpty() ? coreSource : (paperBuild > 0 ? "paper" : "custom"),
                            mcVersion, paperBuild, localSha,
                            DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
                }
                return true;
            }

            if (expectedSha.isEmpty() && Files.isRegularFile(coreDat)) {
                PaperDownloader.CoreMetadata existingState = PaperDownloader.readCoreState(rootDir);
                if (existingState != null && mcVersion.equalsIgnoreCase(existingState.mcVersion())
                        && (paperBuild <= 0 || paperBuild == existingState.paperBuild())) {
                    return true;
                }
            }

            log.accept(Files.isRegularFile(coreDat)
                    ? "[Core Sync] Updating bin/core.dat (local core differs from cluster manifest pin: "
                            + (!mcVersion.isEmpty() ? "MC " + mcVersion + (paperBuild > 0 ? " #" + paperBuild : "") : "SHA mismatch") + ")..."
                    : "[Core Sync] bin/core.dat missing locally; provisioning cluster server core"
                            + (!mcVersion.isEmpty() ? " (MC " + mcVersion + (paperBuild > 0 ? " #" + paperBuild : "") + ")" : "") + "...");

            // 1. Official PaperMC build: download directly from PaperMC Fill v3 API (zero B2 egress!)
            if ("paper".equalsIgnoreCase(coreSource) && !mcVersion.isEmpty()) {
                try {
                    PaperDownloader.downloadPaperBuild(rootDir, mcVersion, paperBuild, expectedSha.isEmpty() ? null : expectedSha, log);
                    String updatedSha = Files.isRegularFile(coreDat) ? PaperDownloader.sha256Hex(coreDat) : "";
                    if (Files.isRegularFile(coreDat) && (expectedSha.isEmpty() || expectedSha.equalsIgnoreCase(updatedSha))) {
                        return true;
                    }
                } catch (Exception paperEx) {
                    log.accept("[Core Sync] PaperMC Fill v3 fetch failed (" + paperEx.getMessage() + "); checking cloud /dist fallback...");
                }
            }

            // 2. Custom JAR (or PaperMC API fallback): fetch from B2 /dist/bin/core.dat and enforce SHA-256 verification
            if (downloadCustomCoreFromCloudDist(rootDir, rclone, b2Target, expectedSha, coreSource, mcVersion, paperBuild, log)) {
                return true;
            }

            log.accept("[Core Sync] FAIL-CLOSED: Unable to acquire or verify authoritative bin/core.dat matching cloud manifest.");
            return false;
        } catch (Exception e) {
            log.accept("[Core Sync] FAIL-CLOSED error during server core synchronization: " + e.getMessage());
            return false;
        }
    }

    private static boolean downloadCustomCoreFromCloudDist(
            Path rootDir,
            String rclone,
            String b2Target,
            String expectedSha,
            String coreSource,
            String mcVersion,
            int paperBuild,
            Consumer<String> log
    ) {
        if (rclone == null || b2Target == null || b2Target.isBlank()) return false;
        // Zero-Class-B listing check before attempting copyto
        CommandResult lsRes = ProcessRunner.runCommand(15, rootDir, rclone, "lsf", b2Target + "/dist/bin", "--files-only", "--include", "/core.dat", "--retries", "1");
        if (lsRes.exitCode() != 0 || lsRes.stdout() == null || !lsRes.stdout().contains("core.dat")) {
            return false;
        }

        Path binDir = rootDir.resolve("bin");
        Path coreDat = binDir.resolve("core.dat");
        Path tempCore = binDir.resolve("core.dat.sync." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
        try {
            Files.createDirectories(binDir);
            log.accept("[Core Sync] Pulling server core binary from cloud dist channel (/dist/bin/core.dat)...");
            CommandResult copyRes = ProcessRunner.runCommand(rootDir, rclone, "copyto",
                    b2Target + "/dist/bin/core.dat",
                    tempCore.toAbsolutePath().toString(),
                    "--use-server-modtime");
            if (copyRes.exitCode() != 0 || !Files.isRegularFile(tempCore)) {
                log.accept("[Core Sync] Cloud dist core download failed (exit " + copyRes.exitCode() + ").");
                return false;
            }

            String downloadedSha = PaperDownloader.sha256Hex(tempCore);
            if (expectedSha != null && !expectedSha.isEmpty() && !expectedSha.equalsIgnoreCase(downloadedSha)) {
                log.accept("[Core Sync] INTEGRITY ERROR: Downloaded cloud dist core.dat SHA-256 (" + downloadedSha
                        + ") does not match manifest pin (" + expectedSha + ")!");
                return false;
            }

            PaperDownloader.CoreMetadata syncedMeta = new PaperDownloader.CoreMetadata(
                    !coreSource.isEmpty() ? coreSource : "custom",
                    mcVersion != null ? mcVersion : "",
                    paperBuild,
                    downloadedSha,
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
            PaperDownloader.commitCoreBinaryAndState(rootDir, tempCore, coreDat, syncedMeta);
            log.accept("[Core Sync] Synchronized bin/core.dat from cloud dist channel [SHA-256 verified].");
            return true;
        } catch (Exception e) {
            log.accept("[Core Sync] Error installing cloud dist core.dat: " + e.getMessage());
            return false;
        } finally {
            try { Files.deleteIfExists(tempCore); } catch (Exception ignored) {}
        }
    }

    public static void pushLauncherToB2(Path rootDir, String rclone, String b2Target) {
        System.out.println("[INFO] Software distribution is managed via GitHub Releases.");
        System.out.println("Admins and co-hosts update via: https://github.com/WwFour13/mc-cluster-orchestrator/releases");
    }

    public static boolean checkLauncherUpdate(Path rootDir, String rclone, String b2Target) {
        return false;
    }

    public static String getB2Remote(String bucket, String keyId, String appKey) {
        return getB2Remote(bucket, keyId, appKey, null);
    }

    public static String getB2Remote(String bucket, String keyId, String appKey, String endpoint) {
        if (bucket == null || bucket.trim().isEmpty()) return "";
        bucket = bucket.trim();
        if (keyId != null) keyId = keyId.trim().replaceAll("[^a-zA-Z0-9]", "");
        if (appKey != null) appKey = appKey.trim();
        if (endpoint != null) endpoint = endpoint.trim();

        String s3Endpoint = (endpoint != null && !endpoint.isEmpty()) ? endpoint : null;
        if (s3Endpoint == null && keyId != null && keyId.length() >= 3 && keyId.matches("^00[0-9].*")) {
            String cluster = keyId.substring(0, 3);
            String region = "us-west-";
            if (cluster.equals("005")) region = "us-east-";
            else if (cluster.equals("003")) region = "eu-central-";
            s3Endpoint = "s3." + region + cluster + ".backblazeb2.com";
        }

        if (s3Endpoint != null && keyId != null && !keyId.isEmpty() && appKey != null && !appKey.isEmpty()) {
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_TYPE", "s3");
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_PROVIDER", "Other");
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_ENDPOINT", s3Endpoint);
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_ACCESS_KEY_ID", keyId);
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_SECRET_ACCESS_KEY", appKey);
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_NO_CHECK_BUCKET", "true");
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_NO_HEAD", "true");

            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_TYPE", "b2");
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_ACCOUNT", keyId);
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_KEY", appKey);

            return "CLUSTER:" + bucket + "/server";
        }

        if (keyId != null && !keyId.isEmpty() && appKey != null && !appKey.isEmpty()) {
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_TYPE", "b2");
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_ACCOUNT", keyId);
            ProcessRunner.RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_KEY", appKey);
            return "CLUSTER_B2:" + bucket + "/server";
        }

        return "";
    }

    public static CommandResult purgeDeadRevisions(Path rootDir, String rclone, String b2Target) {
        if (b2Target == null || b2Target.isEmpty()) {
            System.err.println("[B2 Maintenance] Aborted: No Backblaze B2 target configured.");
            return new CommandResult(1, "", "No B2 target configured.");
        }
        System.out.println("[B2 Maintenance] Purging hidden chunk revisions & dead file versions...");
        System.out.println("  (Latest save state and active world remain 100% untouched)");
        // Ensure version purge executes against native B2: rclone S3 cleanup only clears incomplete
        // multipart uploads, whereas native B2 cleanup actively purges hidden/superseded file revisions.
        String nativeTarget = convertToNativeB2Target(b2Target);
        CommandResult res = ProcessRunner.runCommand(rootDir, rclone, "cleanup", nativeTarget);
        if (res.exitCode() == 0) {
            System.out.println("[B2 Maintenance] Cloud bucket storage cleaned successfully. Dead revisions purged.");
        } else {
            System.err.println("[B2 Maintenance] Cleanup notice: " + res.stderr());
        }
        return res;
    }

    public static String convertToNativeB2Target(String b2Target) {
        if (b2Target == null) return null;
        if (b2Target.startsWith("CLUSTER:")) {
            return "CLUSTER_B2:" + b2Target.substring("CLUSTER:".length());
        }
        if (b2Target.startsWith(":b2,")) return b2Target;
        if (b2Target.startsWith(":s3,")) {
            int lastColon = b2Target.lastIndexOf(':');
            if (lastColon > 0) {
                String bucketPath = b2Target.substring(lastColon + 1);
                String options = b2Target.substring(4, lastColon);
                String keyId = "";
                String appKey = "";
                for (String part : options.split(",")) {
                    if (part.startsWith("access_key_id=")) {
                        keyId = part.substring("access_key_id=".length());
                    } else if (part.startsWith("secret_access_key=")) {
                        appKey = part.substring("secret_access_key=".length());
                    }
                }
                if (!keyId.isEmpty() && !appKey.isEmpty()) {
                    return String.format(":b2,account=\"%s\",key=\"%s\":%s", keyId, appKey, bucketPath);
                }
            }
        }
        return b2Target;
    }

    public static boolean isQuotaExceeded(CommandResult res) {
        if (res == null) return false;
        String combined = ((res.stdout() != null ? res.stdout() : "") + " " + (res.stderr() != null ? res.stderr() : "")).toLowerCase();
        return combined.contains("download_cap_exceeded")
                || combined.contains("transaction_cap_exceeded")
                || (combined.contains("403") && combined.contains("cap"));
    }

    public static void purgeTemporaryFiles(Path rootDir) {
        try {
            Files.walk(rootDir, 2)
                    .filter(p -> p.toString().endsWith(".tmp") || p.getFileName().toString().startsWith(".rclone-tmp"))
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
        } catch (Exception ignored) {}
    }

    public static String getTimeUntilUtcMidnightFormatted() {
        ZonedDateTime nowUtc = ZonedDateTime.now(ZoneOffset.UTC);
        ZonedDateTime midnightUtc = nowUtc.toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC);
        Duration diff = Duration.between(nowUtc, midnightUtc);
        long hours = diff.toHours();
        long minutes = diff.toMinutesPart();
        return String.format("%d hours, %d minutes", hours, minutes);
    }

    public static double estimateEgressMb(Path rootDir, String rclone, String b2Target) {
        return estimateEgressMb(rootDir, rclone, b2Target, -1);
    }

    public static double estimateEgressMb(Path rootDir, String rclone, String b2Target, int knownCloudGen) {
        if (b2Target == null || b2Target.isEmpty()) return 0.0;
        if (!SyncFilterValidator.ensureFilterIntegrity(rootDir)) return Double.POSITIVE_INFINITY;

        // In-memory zero-egress short-circuit: If local generation matches cloud generation and world exists, egress is 0 MB
        int localGen = ClusterManifest.readLocalGeneration(rootDir);
        int cloudGen = knownCloudGen > 0 ? knownCloudGen : ClusterManifest.readCloudGeneration(rootDir, rclone, b2Target);
        if (localGen > 0 && cloudGen > 0 && localGen == cloudGen && !ClusterUtils.isWorldEmpty(rootDir)) {
            return 0.0;
        }

        Path filterPath = rootDir.resolve("rclone-filter.txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(rclone);
        cmd.add("copy");
        cmd.add(b2Target);
        cmd.add(".");
        if (Files.exists(filterPath)) {
            cmd.add("--filter-from");
            cmd.add(filterPath.toString());
        }
        cmd.add("--exclude");
        cmd.add("/config.json");
        cmd.add("--exclude");
        cmd.add("/\\[template\\]config.json");
        cmd.add("--exclude");
        cmd.add("/[template]config.json");
        cmd.add("--exclude");
        cmd.add("/*.template.json");
        cmd.add("--exclude");
        cmd.add("playit.toml");
        cmd.add("--exclude");
        cmd.add("*.toml");
        cmd.add("--exclude");
        cmd.add(".cluster_session");
        cmd.add("--exclude");
        cmd.add(".emergency_host.json");
        cmd.add("--exclude");
        cmd.add(".lost_host_recovery.json");
        cmd.add("--exclude");
        cmd.add(".server_active.lock");
        cmd.add("--exclude");
        cmd.add("*.zip");
        cmd.add("--exclude");
        cmd.add("*.tar*");
        cmd.add("--exclude");
        cmd.add("cohost-files*");
        cmd.add("--exclude");
        cmd.add("*-cohost-files*");
        cmd.add("--exclude");
        cmd.add("/backups/**");
        cmd.add("--fast-list");
        cmd.add("--use-server-modtime");
        cmd.add("--dry-run");

        CommandResult res = ProcessRunner.runCommand(rootDir, cmd.toArray(new String[0]));
        return parseTransferredMb(res.stdout() + " " + res.stderr());
    }

    public static double parseTransferredMb(String output) {
        if (output == null || output.isEmpty()) return 0.0;
        Pattern p = Pattern.compile("Transferred:\\s+([0-9.]+)\\s+(KiB|MiB|GiB|B|Bytes)", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(output);
        if (m.find()) {
            double val = Double.parseDouble(m.group(1));
            String unit = m.group(2).toLowerCase();
            if (unit.contains("gib")) return val * 1024.0;
            if (unit.contains("mib")) return val;
            if (unit.contains("kib")) return val / 1024.0;
            return val / (1024.0 * 1024.0);
        }
        return 0.0;
    }
}
