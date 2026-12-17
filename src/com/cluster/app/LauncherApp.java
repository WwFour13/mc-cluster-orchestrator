package com.cluster.app;

import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.cloud.sync.SyncFilterValidator;
import com.cluster.cluster.ClusterRegistry;
import com.cluster.cluster.StarterPackArchive;
import com.cluster.server.MinecraftServerPinger;
import com.cluster.server.PingResult;
import com.cluster.server.PlayitService;
import com.cluster.ui.ClusterGUI;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.GitHubUpdateChecker;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;
import com.cluster.util.ToolDownloader;

import java.awt.GraphicsEnvironment;
import javax.swing.JOptionPane;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Primary application entry point, CLI subcommand router, GUI launcher, and self-update relauncher.
 */
public class LauncherApp {

    public static void applyUpdateAndRelaunch(Path targetJar, Path updateJar) {
        if (!Files.exists(updateJar)) {
            System.err.println("[Update] No update JAR found at: " + updateJar);
            System.exit(1);
            return;
        }

        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        try {
            Path parentDir = targetJar.getParent() != null ? targetJar.getParent() : Paths.get("").toAbsolutePath();
            if (isWindows) {
                String cmd = String.format("ping 127.0.0.1 -n 2 >nul & move /y \"%s\" \"%s\" & start \"\" javaw -jar \"%s\"",
                        updateJar.toAbsolutePath(), targetJar.toAbsolutePath(), targetJar.toAbsolutePath());
                new ProcessBuilder("cmd.exe", "/c", cmd)
                        .directory(parentDir.toFile())
                        .start();
            } else {
                String sh = String.format("sleep 1 && mv -f \"%s\" \"%s\" && (nohup java -jar \"%s\" >/dev/null 2>&1 &)",
                        updateJar.toAbsolutePath(), targetJar.toAbsolutePath(), targetJar.toAbsolutePath());
                new ProcessBuilder("sh", "-c", sh)
                        .directory(parentDir.toFile())
                        .start();
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(100);
        }
    }

    public static void relaunchWithJava(String javaBinary) {
        Path jarPath = ClusterUtils.getRunningJarPath();
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        try {
            Path parentDir = jarPath.getParent() != null ? jarPath.getParent() : Paths.get("").toAbsolutePath();
            String bin = (javaBinary != null && !javaBinary.isEmpty()) ? javaBinary : "java";
            if (isWindows) {
                String javaw = bin.toLowerCase().endsWith("java.exe") ? bin.substring(0, bin.length() - 8) + "javaw.exe" : bin;
                String launchBin = Files.exists(Paths.get(javaw)) ? javaw : bin;
                new ProcessBuilder("cmd.exe", "/c", "start", "\"\"", launchBin, "-jar", jarPath.toAbsolutePath().toString())
                        .directory(parentDir.toFile())
                        .start();
            } else {
                new ProcessBuilder("sh", "-c", "nohup \"" + bin + "\" -jar \"" + jarPath.toAbsolutePath() + "\" >/dev/null 2>&1 &")
                        .directory(parentDir.toFile())
                        .start();
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void main(String[] args) {
        Path runningJar = ClusterUtils.getRunningJarPath();
        Path pendingUpdate = runningJar.resolveSibling(runningJar.getFileName().toString() + ".update");
        if (Files.exists(pendingUpdate)) {
            if (!ClusterUtils.isSameContent(runningJar, pendingUpdate)) {
                System.out.println("[Startup] Detected pending orchestrator update payload. Applying and relaunching...");
                applyUpdateAndRelaunch(runningJar, pendingUpdate);
                return;
            } else {
                try { Files.deleteIfExists(pendingUpdate); } catch (Exception ignored) {}
            }
        }

        Path baseDir = Paths.get("").toAbsolutePath();
        if (!Files.exists(baseDir.resolve("config.json")) && Files.exists(baseDir.resolve("minecraft-server").resolve("config.json"))) {
            baseDir = baseDir.resolve("minecraft-server");
        }
        ClusterRegistry registry = ClusterRegistry.getInstance(baseDir);
        Path activeRoot = registry.getActiveClusterPath(baseDir);
        RuntimeLogger.configureRuntimeLogging(activeRoot);
        PlayitService.reapOrphanedPlayitProcess(activeRoot);

        boolean forceCli = false;
        String initialTestLogTitle = null;
        List<String> positionalArgs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--cli".equalsIgnoreCase(a) || "--nogui".equalsIgnoreCase(a)) {
                forceCli = true;
            } else if (a.startsWith("--test-log=")) {
                initialTestLogTitle = a.substring("--test-log=".length());
            } else if ("--test-log".equalsIgnoreCase(a) && i + 1 < args.length) {
                initialTestLogTitle = args[++i];
            } else {
                positionalArgs.add(a);
            }
        }
        if (initialTestLogTitle != null && !initialTestLogTitle.isBlank()) {
            RuntimeLogger.startTestLog(activeRoot, initialTestLogTitle, new RuntimeLogger.TestLogContext(
                    ClusterManifest.readLocalGeneration(activeRoot),
                    ClusterUtils.isWorldEmpty(activeRoot),
                    ServerKiller.hasDivergentMarker(activeRoot),
                    EmergencyModeFileState.isMarkerActive(activeRoot),
                    Files.exists(activeRoot.resolve(".server_active.lock"))));
        }
        args = positionalArgs.toArray(new String[0]);

        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "application.start",
                "version=" + ClusterUtils.APP_VERSION);

        boolean isSubcommand = false;
        if (args.length > 0 && !args[0].startsWith("-")) {
            String cmd = args[0].toLowerCase();
            if ("install-tools".equals(cmd) || "bootstrap-tools".equals(cmd)) {
                ToolDownloader.ProvisionResult toolRes = ToolDownloader.ensureToolsInstalled(activeRoot, System.out::println);
                if (!toolRes.rcloneAvailable()) {
                    if (toolRes.errorMessage() != null && !toolRes.errorMessage().isBlank()) {
                        System.err.println("[ERROR] " + toolRes.errorMessage());
                    }
                    System.exit(1);
                }
                return;
            }
            isSubcommand = switch (cmd) {
                case "pull", "push", "publish-update", "publish", "push-update", "publish-version-gate", "push-launcher",
                     "update", "unlock", "remote-stop", "cancel-stop", "status", "export-starterpack", "import-starterpack", "cleanup" -> true;
                default -> false;
            };
        }

        if (!SyncFilterValidator.ensureFilterIntegrity(activeRoot)) {
            String filterErr = "Strict sync filter could not be verified in:\n" + activeRoot
                    + "\n\nStartup aborted before cloud access. Replace rclone-filter.txt with the latest template.";
            RuntimeLogger.logRuntimeEvent(activeRoot, "ERROR", "filter.integrity.failed",
                    "root=" + activeRoot);
            System.err.println("[ERROR] Strict sync filter could not be established. Startup aborted before cloud access.");
            if (!forceCli && !isSubcommand && !GraphicsEnvironment.isHeadless()) {
                JOptionPane.showMessageDialog(null, filterErr, "Minecraft Cluster Startup Error", JOptionPane.ERROR_MESSAGE);
            }
            System.exit(1);
            return;
        }

        if (!forceCli && !isSubcommand && !GraphicsEnvironment.isHeadless()) {
            ClusterGUI.launch(activeRoot);
            return;
        }

        final Path rootDir = activeRoot;
        Path configPath = rootDir.resolve("config.json");
        Path lockPath = rootDir.resolve(".server_active.lock");

        if (!Files.exists(configPath)) {
            System.err.println("[ERROR] config.json not found in " + rootDir);
            if (Files.exists(rootDir.resolve("[template]config.json"))) {
                System.err.println("[TIP] Found '[template]config.json'! Copy it to 'config.json' and fill in your keys.");
            }
            return;
        }

        try {
            String configJson = Files.readString(configPath);
            String b2Bucket = ClusterUtils.extractJsonString(configJson, "b2_bucket");
            String b2KeyId = ClusterUtils.extractJsonString(configJson, "b2_key_id");
            String b2AppKey = ClusterUtils.extractJsonString(configJson, "b2_application_key");
            String b2Endpoint = ClusterUtils.extractJsonString(configJson, "b2_endpoint");

            String duckDomain = ClusterUtils.extractJsonString(configJson, "domain");
            String duckToken = ClusterUtils.extractJsonString(configJson, "token");
            String javaMemory = ClusterUtils.extractJsonString(configJson, "java_memory");
            if (javaMemory == null || javaMemory.isEmpty()) javaMemory = "6G";

            int staleMin = ClusterUtils.extractJsonInt(configJson, "stale_timeout_minutes", 12);
            int configuredHeartbeatSec = ClusterUtils.extractJsonInt(configJson, "heartbeat_seconds", 300);
            int heartbeatSec = CloudLockManager.getEffectiveHeartbeatSeconds(staleMin, configuredHeartbeatSec);
            if (heartbeatSec != configuredHeartbeatSec) {
                System.err.printf("[CONFIG] heartbeat_seconds=%d exceeds the safe lease interval; using %d seconds.%n",
                        configuredHeartbeatSec, heartbeatSec);
            }
            int saveIntervalMin = ClusterUtils.extractJsonInt(configJson, "save_interval_minutes", 60);
            String b2BandwidthLimit = ClusterUtils.extractJsonString(configJson, "b2_bandwidth_limit");
            if (b2BandwidthLimit == null || b2BandwidthLimit.isEmpty()) b2BandwidthLimit = "10M";

            boolean hasB2 = (b2Bucket != null && !b2Bucket.isEmpty() && !b2Bucket.startsWith("YOUR_")
                    && b2KeyId != null && !b2KeyId.isEmpty() && !b2KeyId.startsWith("YOUR_")
                    && b2AppKey != null && !b2AppKey.isEmpty() && !b2AppKey.startsWith("YOUR_"));

            if (!isSubcommand) {
                ToolDownloader.ProvisionResult toolRes = ToolDownloader.ensureToolsInstalled(rootDir, System.out::println);
                if (hasB2 && !toolRes.rcloneAvailable()) {
                    System.err.println("[ERROR] Could not locate or download verified rclone binary: "
                            + (toolRes.errorMessage() != null ? toolRes.errorMessage() : "unknown error"));
                    System.exit(1);
                    return;
                }
            } else if (hasB2 && args.length > 0) {
                String cliCmd = args[0].toLowerCase();
                if (!"update".equals(cliCmd) && !"push-launcher".equals(cliCmd)
                        && !"export-starterpack".equals(cliCmd) && !"import-starterpack".equals(cliCmd)) {
                    if (!ToolDownloader.ensureRcloneInstalled(rootDir, System.out::println)) {
                        System.err.println("[ERROR] Could not locate or download verified rclone binary.");
                        System.exit(1);
                        return;
                    }
                }
            }

            String rclone = ClusterUtils.findRclone(rootDir);
            String b2Target = hasB2 ? CloudSyncService.getB2Remote(b2Bucket, b2KeyId, b2AppKey, b2Endpoint) : null;
            String localHost = ClusterUtils.getHostName();

            // Handle CLI Subcommands
            if (args.length > 0) {
                handleCliSubcommand(args, registry, rootDir, lockPath, rclone, b2Target,
                        localHost, staleMin, b2BandwidthLimit, configJson, hasB2);
                return;
            }

            // Normal Headless Hosting Flow
            ServerStarter.startHeadlessSession(rootDir, configJson, localHost, hasB2, rclone, b2Target,
                    staleMin, heartbeatSec, saveIntervalMin, b2BandwidthLimit, duckDomain, duckToken, javaMemory);
        } catch (Exception e) {
            System.err.println("[ERROR] Fatal exception in orchestrator runtime: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private static void handleCliSubcommand(
            String[] args,
            ClusterRegistry registry,
            Path rootDir,
            Path lockPath,
            String rclone,
            String b2Target,
            String localHost,
            int staleMin,
            String b2BandwidthLimit,
            String configJson,
            boolean hasB2
    ) throws IOException {
        String cmd = args[0].toLowerCase();
        boolean force = (args.length > 1 && ("--force".equalsIgnoreCase(args[1]) || "-f".equalsIgnoreCase(args[1])));

        switch (cmd) {
            case "pull":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                ClusterSessionState.RecoveryInspection pullInsp = ClusterSessionState.inspect(rootDir);
                if (pullInsp.requiresRecoveryOrDirtyPrompt() && !force) {
                    System.err.println("[RECOVERY GUARD] Local unpushed, emergency, or divergent state is active.");
                    System.err.println("  Use the GUI or CLI hosting flow to choose Resume Local Save vs. Stash & Pull, or pass --force to stash and pull.");
                    System.exit(1);
                    return;
                }
                boolean pullOk = CloudSyncService.pullFromB2(
                        rootDir, rclone, b2Target, staleMin, force, -1, -1, -1.0, force, force);
                if (!pullOk) {
                    System.exit(1);
                }
                return;

            case "push":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                boolean pushOk = CloudSyncService.pushToB2(rootDir, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, false);
                if (!pushOk) {
                    System.exit(1);
                }
                return;

            case "publish-version-gate":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                boolean gateOk = CloudSyncService.publishVersionGateOnly(rootDir, rclone, b2Target);
                if (!gateOk) {
                    System.exit(1);
                }
                System.out.println("[SUCCESS] Published version-gate-only manifest update (v" + ClusterUtils.APP_VERSION + ") without incrementing world generation.");
                return;

            case "publish-update":
            case "publish":
            case "push-update":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                boolean pubOk = CloudSyncService.publishAdminUpdate(rootDir, rclone, b2Target);
                if (!pubOk) {
                    System.exit(1);
                }
                return;

            case "push-launcher":
                System.out.println("[INFO] Software distribution is managed via GitHub Releases.");
                System.out.println("Admins and co-hosts update via: https://github.com/WwFour13/mc-cluster-orchestrator/releases");
                return;

            case "update":
                System.out.println("[INFO] Checking GitHub for orchestrator updates...");
                GitHubUpdateChecker.UpdateInfo info = GitHubUpdateChecker.checkForUpdate(ClusterUtils.APP_VERSION, GitHubUpdateChecker.DEFAULT_REPO);
                if (info.hasUpdate()) {
                    System.out.printf("[UPDATE] New release v%s available! Visit: https://github.com/%s/releases%n",
                            info.latestVersion(), GitHubUpdateChecker.DEFAULT_REPO);
                } else {
                    System.out.println("[UPDATE] Orchestrator is already up to date (v" + ClusterUtils.APP_VERSION + ").");
                }
                return;

            case "unlock":
                handleCliGuardedForceUnlock(rootDir, lockPath, configJson, rclone, b2Target, hasB2, force);
                return;

            case "remote-stop":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                String reason = (args.length > 1) ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "Admin maintenance";
                if (!RemoteStopService.dispatchRemoteStop(rootDir, rclone, b2Target, localHost, reason)) {
                    System.exit(1);
                }
                return;

            case "cancel-stop":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
                return;

            case "status":
                System.out.println("[STATUS] Checking cluster lock & sync status...");
                ClusterSessionState.RecoveryInspection statusLocal = ClusterSessionState.inspect(rootDir);
                if (hasB2) {
                    CloudLockInspection lockInsp = CloudLockManager.inspectCloudLock(rootDir, rclone, b2Target);
                    switch (lockInsp.status()) {
                        case RELEASED, NOT_FOUND -> System.out.println("Cloud Lock: FREE (" + lockInsp.detailMessage() + ")");
                        case ACTIVE_NORMAL -> System.out.printf("Active Cloud Lock: host=%s, lock_id=%s, heartbeat=%s%n",
                                lockInsp.host(), ClusterUtils.shortLockId(lockInsp.lockId()), lockInsp.timestamp());
                        case ACTIVE_EMERGENCY -> System.out.printf("Active Emergency Reservation: host=%s, lock_id=%s, quota_reset_at=%s%n",
                                lockInsp.host(), ClusterUtils.shortLockId(lockInsp.lockId()), lockInsp.quotaResetAt());
                        default -> System.out.println("Cloud Lock: INDETERMINATE (" + lockInsp.status() + ": " + lockInsp.detailMessage() + ")");
                    }
                    CommandResult lsSignal = ProcessRunner.runCommand(10, rootDir, rclone, "lsf", b2Target, "--files-only", "--include", "/remote_stop.signal", "--retries", "1");
                    if (lsSignal.exitCode() == 0 && lsSignal.stdout() != null && lsSignal.stdout().contains("remote_stop.signal")) {
                        CommandResult signalRes = ProcessRunner.runCommand(15, rootDir, rclone, "cat", b2Target + "/remote_stop.signal", "--retries", "1");
                        if (signalRes.exitCode() == 0 && !signalRes.stdout().isEmpty()) {
                            System.out.println("Pending Remote Stop: " + signalRes.stdout());
                        } else {
                            System.out.println("Pending Remote Stop: None");
                        }
                    } else {
                        System.out.println("Pending Remote Stop: None");
                    }
                    CloudGenerationResult cloudRes = ClusterManifest.checkCloudGeneration(rootDir, rclone, b2Target);
                    System.out.printf("Cloud World Tuple: #%s | Local Base Tuple: #%s | Unpushed: %b | Superseded: %b | Emergency: %b%n",
                            cloudRes.worldTuple().format(),
                            statusLocal.session().baseTuple().format(),
                            statusLocal.session().unpushedChanges(),
                            statusLocal.session().supersededByForceUnlock(),
                            statusLocal.session().emergencyMode());
                    if (cloudRes.lastSaveTimestamp() != null && !cloudRes.lastSaveTimestamp().isBlank()) {
                        System.out.printf("Last Confirmed Cloud Snapshot: %s (%s)%n",
                                cloudRes.lastSaveTimestamp(),
                                cloudRes.lastSaveSource() != null && !cloudRes.lastSaveSource().isBlank() ? cloudRes.lastSaveSource() : "recorded");
                    }
                }
                if (Files.exists(lockPath)) {
                    System.out.println("Local Lock File: Present (" + Files.readString(lockPath) + ")");
                } else {
                    System.out.println("Local Lock File: None");
                }
                String statusAddr = PlayitService.sanitizeConfiguredServerAddress(
                        ClusterUtils.extractJsonString(configJson, "server_address"));
                if (statusAddr == null) {
                    statusAddr = PlayitService.resolvePlayitAddressFromToml(rootDir);
                    if (statusAddr != null && !statusAddr.isEmpty()) {
                        ClusterUtils.saveServerAddressToConfig(rootDir, statusAddr);
                    }
                }
                if (statusAddr == null || statusAddr.isEmpty()) {
                    statusAddr = ClusterUtils.extractJsonString(configJson, "domain");
                    if (statusAddr != null && !statusAddr.isEmpty()) statusAddr += ".duckdns.org";
                }
                if (statusAddr != null && !statusAddr.isEmpty()) {
                    PingResult pr = MinecraftServerPinger.pingMinecraftServer(statusAddr);
                    if (pr.isOnline) {
                        System.out.printf("Public Tunnel Ping (%s): LIVE (%d/%d online | %dms | MOTD: %s)%n", statusAddr, pr.onlinePlayers, pr.maxPlayers, pr.latencyMs, pr.motd);
                        if (!pr.playerSample.isEmpty()) {
                            System.out.println("  Players: " + String.join(", ", pr.playerSample));
                        }
                    } else {
                        System.out.printf("Public Tunnel Ping (%s): OFFLINE%n", statusAddr);
                    }
                }
                return;

            case "cleanup":
                if (!hasB2) {
                    System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                    return;
                }
                CloudSyncService.purgeDeadRevisions(rootDir, rclone, b2Target);
                return;

            case "export-starterpack":
                int defaultGen = ClusterManifest.readLocalGeneration(rootDir);
                String defaultZip = String.format("%s-cohost-files-gen-%d.zip",
                        LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE), defaultGen);
                Path outZip = args.length > 1 ? Paths.get(args[1]) : rootDir.resolve(defaultZip);
                StarterPackArchive.exportStarterPack(rootDir, outZip, System.out::println);
                return;

            case "import-starterpack":
                if (args.length < 2) {
                    System.err.println("[ERROR] Usage: java -jar MinecraftCluster.jar import-starterpack <path-to-zip> [target-folder]");
                    return;
                }
                Path inZip = Paths.get(args[1]);
                Path targetF = args.length > 2 ? Paths.get(args[2]) : Paths.get(registry.getStorageRoot(), "imported-cluster");
                StarterPackArchive.importStarterPack(inZip, targetF, registry, System.out::println);
                return;

            default:
                System.err.println("[ERROR] Unknown argument: " + cmd + " (Available: pull, push, publish-update, publish-version-gate, push-launcher, update, install-tools, unlock, status, remote-stop, cancel-stop, export-starterpack, import-starterpack)");
        }
    }

    private static void handleCliGuardedForceUnlock(
            Path rootDir,
            Path lockPath,
            String configJson,
            String rclone,
            String b2Target,
            boolean hasB2,
            boolean force
    ) throws IOException {
        if (!hasB2) {
            Files.deleteIfExists(lockPath);
            System.out.println("[UNLOCK] Local cluster lock removed.");
            return;
        }

        String addr = resolveServerAddressForChecks(rootDir, configJson);
        if (addr != null && !addr.isEmpty()) {
            PingResult pr = MinecraftServerPinger.pingMinecraftServer(addr);
            if (pr.isOnline) {
                System.err.printf("[BLOCKED] Server and Playit tunnel '%s' are currently LIVE (%d/%d online).%n",
                        addr, pr.onlinePlayers, pr.maxPlayers);
                System.err.println("  Cannot Force Unlock while reachable — wait or use 'remote-stop'.");
                System.exit(1);
                return;
            }
        }

        CloudLockManager.ForceUnlockPreflight preflight = CloudLockManager.prepareForceUnlock(rootDir, rclone, b2Target);
        if (preflight.status() == CloudLockManager.ForceUnlockPreflight.Status.ALREADY_FREE) {
            Files.deleteIfExists(lockPath);
            System.out.println("[UNLOCK] " + preflight.detailMessage());
            return;
        }
        if (preflight.status() == CloudLockManager.ForceUnlockPreflight.Status.BLOCKED) {
            System.err.println("[BLOCKED] " + preflight.detailMessage());
            System.exit(1);
            return;
        }

        CloudLockInspection li = preflight.lockInspection();
        CloudGenerationResult mf = preflight.manifestResult();
        String snapshotTs = (mf.lastSaveTimestamp() != null && !mf.lastSaveTimestamp().isBlank())
                ? mf.lastSaveTimestamp()
                : mf.timestamp();
        System.out.println("\n========================================================");
        System.out.println("[FORCE UNLOCK WARNING]");
        System.out.printf("  Lock Holder    : %s%n", li.host());
        if (li.emergency()) {
            System.out.printf("  Lock Type      : Persistent Emergency Reservation (resets: %s)%n", li.quotaResetAt());
            System.out.println("  Notice         : Wait for the emergency host to push after quota recovery unless accepting data-loss risk.");
        } else {
            System.out.printf("  Last Heartbeat : %s (%s)%n", li.timestamp(), formatRelativeAge(li.timestamp()));
        }
        System.out.printf("  Cloud Snapshot : Gen #%s | %s (%s)%n",
                mf.worldTuple().format(),
                snapshotTs != null && !snapshotTs.isBlank() ? snapshotTs : "unknown",
                formatRelativeAge(snapshotTs));
        System.out.printf("  Data-Loss Risk : Gameplay on '%s' since that snapshot may not be synced and could be lost!%n", li.host());
        System.out.printf("  Zombie Playit  : Confirm '%s' PC and Playit process are completely closed.%n", li.host());
        System.out.println("========================================================");

        if (!force) {
            System.out.print("Type 'UNLOCK' to confirm Force Unlock: ");
            BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String answer = br.readLine();
            if (answer == null || !"UNLOCK".equalsIgnoreCase(answer.trim())) {
                System.out.println("[UNLOCK] Force Unlock cancelled.");
                return;
            }
        }

        CloudLockManager.ForceUnlockExecutionResult exec =
                CloudLockManager.executeGuardedForceUnlock(rootDir, rclone, b2Target, preflight);
        if (exec.alreadyFree()) {
            Files.deleteIfExists(lockPath);
            System.out.println("[UNLOCK] " + exec.detailMessage());
            return;
        }
        if (!exec.unlocked()) {
            System.err.println("[UNLOCK ABORTED] " + exec.detailMessage());
            System.exit(1);
            return;
        }

        Files.deleteIfExists(lockPath);
        if (EmergencyModeFileState.isMarkerActive(rootDir)
                || !ClusterSessionState.inspect(rootDir).session().activeLockId().isBlank()) {
            ServerKiller.preserveLocalWorldAsRecovery(rootDir);
            ClusterSessionState.markSupersededByForceUnlock(rootDir);
            EmergencyHosting.clearEmergencyMode(rootDir);
        }
        RemoteStopService.cancelRemoteStop(rootDir, rclone, b2Target);
        System.out.println("[UNLOCK] Cloud lock forcefully released and verified.");
    }

    public static String resolveServerAddressForChecks(Path rootDir, String configJson) {
        String addr = PlayitService.sanitizeConfiguredServerAddress(
                ClusterUtils.extractJsonString(configJson, "server_address"));
        if (addr == null) {
            addr = PlayitService.resolvePlayitAddressFromToml(rootDir);
        }
        if (addr == null || addr.isEmpty()) {
            String domain = ClusterUtils.extractJsonString(configJson, "domain");
            if (domain != null && !domain.isEmpty()) addr = domain + ".duckdns.org";
        }
        return addr;
    }

    public static String formatRelativeAge(String isoTimestamp) {
        if (isoTimestamp == null || isoTimestamp.isBlank()) return "unknown age";
        try {
            Instant parsed = Instant.parse(isoTimestamp);
            long mins = Math.max(0L, Duration.between(parsed, Instant.now()).toMinutes());
            if (mins < 1) return "<1 min ago";
            if (mins < 60) return mins + " min ago";
            long hrs = mins / 60;
            long remMins = mins % 60;
            return hrs + "h " + remMins + "m ago";
        } catch (Exception e) {
            return "unknown age";
        }
    }
}
