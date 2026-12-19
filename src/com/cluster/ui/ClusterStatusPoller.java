package com.cluster.ui;

import com.cluster.app.LauncherApp;
import com.cluster.app.RecoveryCoordinator;
import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.cluster.ClusterRegistry;
import com.cluster.server.ClusterGuardUpdater;
import com.cluster.server.MinecraftServerPinger;
import com.cluster.server.PingResult;
import com.cluster.server.PlayitService;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.panel.ClusterAdminPanel;
import com.cluster.ui.panel.DashboardPanel;
import com.cluster.util.ClusterUtils;
import com.cluster.util.GitHubUpdateChecker;
import com.cluster.util.RuntimeLogger;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Coordinates periodic cloud-lock status checks, live player/ping radar polling,
 * emergency reservation reachability monitoring, and GitHub orchestrator release checks.
 */
public final class ClusterStatusPoller {

    private final GuiContext ctx;
    private final DashboardPanel dashboard;
    private final ClusterAdminPanel adminPanel;

    private Timer liveRadarTimer;
    private Timer refreshCooldownTimer = null;
    private Timer emergencyReachabilityTimer;
    private int refreshCooldownRemaining = 0;
    private final AtomicBoolean pendingCloudRefresh = new AtomicBoolean(false);

    public ClusterStatusPoller(GuiContext ctx, DashboardPanel dashboard, ClusterAdminPanel adminPanel) {
        this.ctx = ctx;
        this.dashboard = dashboard;
        this.adminPanel = adminPanel;
    }

    public void startAllPollers(boolean initiallyConfigured) {
        if (initiallyConfigured) {
            invalidateCloudCache();
            refreshCloudLockStatus(true);
        }
        initEmergencyReservationPolling();
        initGitHubUpdatePolling();
        initLiveRadarPolling();
    }

    public void stopLiveRadarTimer() {
        if (liveRadarTimer != null) {
            try { liveRadarTimer.stop(); } catch (Exception ignored) {}
        }
    }

    public void invalidateCloudCache() {
        ctx.lastCloudCheckTimestamp = 0L;
        ctx.lastCloudGenerationResult = null;
        ctx.lastStatusBadgeText = null;
        ctx.lastStatusBadgeColor = null;
        ctx.lastStatusBadgeTooltip = null;
    }

    public void handleManualRefresh() {
        if (refreshCooldownRemaining > 0) return;
        refreshCooldownRemaining = 15;
        dashboard.setRefreshButtonState(false, "⟳ 15s");
        ModernButton refreshCloudBtn = adminPanel.getRefreshCloudButton();
        if (refreshCloudBtn != null) {
            refreshCloudBtn.setEnabled(false);
            refreshCloudBtn.setText("⟳ 15s");
        }
        if (refreshCooldownTimer != null && refreshCooldownTimer.isRunning()) {
            refreshCooldownTimer.stop();
        }
        refreshCooldownTimer = new Timer(1000, ev -> {
            refreshCooldownRemaining--;
            if (refreshCooldownRemaining > 0) {
                dashboard.setRefreshButtonState(false, "⟳ " + refreshCooldownRemaining + "s");
                if (refreshCloudBtn != null) {
                    refreshCloudBtn.setText("⟳ " + refreshCooldownRemaining + "s");
                }
            } else {
                if (refreshCooldownTimer != null) {
                    refreshCooldownTimer.stop();
                }
                dashboard.setRefreshButtonState(true, "⟳ Refresh");
                if (refreshCloudBtn != null) {
                    refreshCloudBtn.setEnabled(true);
                    refreshCloudBtn.setText("Refresh Cloud");
                }
            }
        });
        refreshCooldownTimer.start();
        invalidateCloudCache();
        refreshLiveRadarAsync();
        refreshCloudLockStatus(true);
        pollEmergencyReservationReachability();
    }

    public void refreshCloudLockStatus(boolean force) {
        if (!ctx.isConfigured()) {
            SwingUtilities.invokeLater(() -> {
                dashboard.setStatusBadge("● Credentials Required", ClusterTheme.COLOR_AMBER, null);
                ctx.lastStatusBadgeText = "● Credentials Required";
                ctx.lastStatusBadgeColor = ClusterTheme.COLOR_AMBER;
                ctx.lastStatusBadgeTooltip = null;
                adminPanel.resetLabelsForSwitch();
                dashboard.updateEmergencyPushBanner(false);
                dashboard.updatePrimaryButtonState();
            });
            return;
        }

        long elapsed = System.currentTimeMillis() - ctx.lastCloudCheckTimestamp;
        if (!force && elapsed < GuiContext.CLOUD_STATUS_TTL_MS && ctx.lastCloudGenerationResult != null) {
            SwingUtilities.invokeLater(() -> {
                if (!ctx.isServerRunning && !ctx.isServerStopping && ctx.lastStatusBadgeText != null) {
                    dashboard.setStatusBadge(ctx.lastStatusBadgeText, ctx.lastStatusBadgeColor, ctx.lastStatusBadgeTooltip);
                }
                Path cfg = ctx.rootDir.resolve("config.json");
                String bucket = "";
                try {
                    if (Files.exists(cfg)) {
                        bucket = ClusterUtils.extractJsonString(Files.readString(cfg), "b2_bucket");
                    }
                } catch (Exception ignored) {}
                adminPanel.updateAdminLabels(ctx.lastCloudGenerationResult, bucket);
                dashboard.updatePrimaryButtonState();
            });
            return;
        }

        if (!ctx.isPollingCloud.compareAndSet(false, true)) {
            if (force) {
                pendingCloudRefresh.set(true);
            }
            return;
        }

        SwingUtilities.invokeLater(() -> {
            dashboard.setStatusBadge("● Polling Cloud...", ClusterTheme.COLOR_AMBER, null);
            dashboard.updatePrimaryButtonState();
        });

        Path workspace = ctx.rootDir;
        ctx.workerPool.submit(() -> {
            try {
                Path cfg = workspace.resolve("config.json");
                if (!Files.exists(cfg)) return;
                String json = Files.readString(cfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String rclone = ctx.ensureAndFindRclone(workspace);
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);

                CloudLockInspection lockInsp = CloudLockManager.inspectCloudLock(workspace, rclone, b2Target);
                CloudGenerationResult genCheck = ClusterManifest.checkCloudGeneration(workspace, rclone, b2Target);
                String resolvedAddr = resolveDynamicServerAddress(workspace);
                boolean hasResolvedAddr = DashboardPanel.isConfiguredAddress(resolvedAddr);

                ClusterSessionState.RecoveryInspection localInsp = ClusterSessionState.inspect(workspace);
                String activeHost = lockInsp.host();
                boolean remoteLocked = lockInsp.isActiveLock();
                boolean ownNormalDirtyLock = !ctx.isServerRunning
                        && (localInsp.session().unpushedChanges() || !localInsp.session().activeLockId().isBlank())
                        && !localInsp.session().supersededByForceUnlock()
                        && !localInsp.legacyDivergentMarkerPresent()
                        && !localInsp.session().emergencyMode()
                        && lockInsp.status() == CloudLockInspection.Status.ACTIVE_NORMAL
                        && !localInsp.session().activeLockId().isBlank()
                        && localInsp.session().activeLockId().equals(lockInsp.lockId());
                boolean emergencyMarker = EmergencyModeFileState.isMarkerActive(workspace);
                boolean ownEmergencyReachable = emergencyMarker
                        && lockInsp.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY
                        && (localInsp.session().activeLockId().isBlank()
                                || localInsp.session().activeLockId().equals(lockInsp.lockId()));
                boolean caseCMatchingPushReady = !ctx.isServerRunning
                        && !emergencyMarker
                        && !ownNormalDirtyLock
                        && !remoteLocked
                        && localInsp.requiresRecoveryOrDirtyPrompt()
                        && localInsp.baseTupleReliable()
                        && (lockInsp.status() == CloudLockInspection.Status.RELEASED
                                || lockInsp.status() == CloudLockInspection.Status.NOT_FOUND)
                        && (genCheck.status() == CloudGenerationResult.Status.OK
                                || genCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET)
                        && localInsp.session().baseTuple().equals(genCheck.worldTuple());

                boolean shouldPingTunnel = !ctx.isServerRunning
                        && !emergencyMarker
                        && (genCheck.status() == CloudGenerationResult.Status.OK || genCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET)
                        && !remoteLocked
                        && hasResolvedAddr;
                PingResult tunnelPing = shouldPingTunnel
                        ? MinecraftServerPinger.pingMinecraftServer(resolvedAddr)
                        : PingResult.offline();

                final String finalActiveHost = activeHost;
                final boolean pushReady = emergencyMarker
                        ? ownEmergencyReachable
                        : (ownNormalDirtyLock || caseCMatchingPushReady);
                SwingUtilities.invokeLater(() -> {
                    if (!workspace.equals(ctx.rootDir)) return;
                    ctx.lastCloudGenerationResult = genCheck;
                    ctx.lastCloudCheckTimestamp = System.currentTimeMillis();
                    ctx.caseCMatchingPushAvailable = caseCMatchingPushReady;
                    String minCloudVer = genCheck.minOrchestratorVersion();
                    if (minCloudVer != null && ClusterUtils.compareVersions(ClusterUtils.APP_VERSION, minCloudVer) < 0) {
                        dashboard.showUpdateNoticeBanner("Notice: Cloud World Requires Orchestrator v" + minCloudVer + " (Local is v" + ClusterUtils.APP_VERSION + "). Please update!");
                    }
                    if (!ctx.isServerRunning || hasResolvedAddr) {
                        dashboard.setIpAddress(hasResolvedAddr ? resolvedAddr : "");
                    }
                    if (ctx.isServerRunning) {
                        if (emergencyMarker) {
                            dashboard.setStatusBadge("● Hosting (Emergency Mode)", ClusterTheme.COLOR_AMBER, null);
                        } else {
                            dashboard.setStatusBadge("● Hosting Session (Local)", ClusterTheme.COLOR_BLUE, null);
                        }
                    } else if (emergencyMarker) {
                        dashboard.setStatusBadge("● Emergency Local Mode", ClusterTheme.COLOR_AMBER,
                                EmergencyHosting.getEmergencyQuotaResetInstructions(workspace)
                                        + " The reservation persists until pushed or Force Unlocked.");
                    } else if (lockInsp.status() == CloudLockInspection.Status.CORRUPT_OR_INVALID) {
                        dashboard.setStatusBadge("● Lock Metadata Corrupt", ClusterTheme.COLOR_ROSE, lockInsp.detailMessage());
                    } else if (genCheck.status() != CloudGenerationResult.Status.OK && genCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
                        dashboard.setStatusBadge("● Cloud Error (" + genCheck.status() + ")", ClusterTheme.COLOR_ROSE, genCheck.detailMessage());
                    } else if (lockInsp.status() == CloudLockInspection.Status.TRANSIENT_ERROR) {
                        dashboard.setStatusBadge("● Lock Check Failed", ClusterTheme.COLOR_ROSE, lockInsp.detailMessage());
                    } else if (ownNormalDirtyLock) {
                        String dirtyAge = LauncherApp.formatRelativeAge(localInsp.session().dirtySince());
                        boolean hasAge = dirtyAge != null && !"unknown age".equals(dirtyAge) && !"unknown".equals(dirtyAge);
                        dashboard.setStatusBadge(
                                localInsp.session().unpushedChanges() ? "● Unpushed Save (Lock Held)" : "● Unreleased Lock Held",
                                ClusterTheme.COLOR_AMBER,
                                "Session held lock " + ClusterUtils.shortLockId(lockInsp.lockId())
                                        + (hasAge ? " (" + dirtyAge + ")" : "")
                                        + ". Click Push & Unlock or Start to resume.");
                    } else if (lockInsp.status() == CloudLockInspection.Status.ACTIVE_EMERGENCY) {
                        dashboard.setStatusBadge("● Emergency Lock on " + finalActiveHost, ClusterTheme.COLOR_AMBER,
                                "Persistent emergency reservation held by " + finalActiveHost
                                        + ". Do not Force Unlock unless hoster abandoned recovery.");
                    } else if (lockInsp.status() == CloudLockInspection.Status.ACTIVE_NORMAL) {
                        String lockAge = LauncherApp.formatRelativeAge(lockInsp.timestamp());
                        boolean hasLockAge = lockAge != null && !"unknown age".equals(lockAge) && !"unknown".equals(lockAge);
                        dashboard.setStatusBadge("● Active on " + finalActiveHost, ClusterTheme.COLOR_AMBER,
                                "Persistent lock held by " + finalActiveHost
                                        + (hasLockAge ? " (" + lockAge + ")" : "")
                                        + ". Never expires automatically.");
                    } else if (localInsp.requiresRecoveryOrDirtyPrompt()) {
                        String detail = localInsp.detailMessage();
                        String detailClause = (detail != null && !detail.isBlank()) ? " (" + detail + ")" : "";
                        String actionHint = caseCMatchingPushReady
                                ? " Click Push & Unlock or Start to resume, push, or stash."
                                : " Click Start to Resume Local Save or Stash & Pull.";
                        dashboard.setStatusBadge("● Recovery Required", ClusterTheme.COLOR_AMBER,
                                "Local save needs recovery" + detailClause + "." + actionHint);
                    } else {
                        updateIdleOrTunnelStatus(tunnelPing);
                    }
                    ctx.lastStatusBadgeText = dashboard.getStatusBadgeText();
                    ctx.lastStatusBadgeColor = dashboard.getStatusBadgeColor();
                    ctx.lastStatusBadgeTooltip = dashboard.getStatusBadgeTooltip();
                    adminPanel.updateAdminLabels(genCheck, bucket);
                    dashboard.updatePrimaryButtonState();
                    dashboard.updateEmergencyPushBanner(pushReady);
                    refreshLiveRadarAsync();
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    if (workspace.equals(ctx.rootDir)) {
                        dashboard.setStatusBadge("● Status Check Failed", ClusterTheme.COLOR_TEXT_MUTED, null);
                    }
                });
            } finally {
                ctx.isPollingCloud.set(false);
                if (pendingCloudRefresh.compareAndSet(true, false)) {
                    SwingUtilities.invokeLater(() -> refreshCloudLockStatus(true));
                }
            }
        });
    }

    private void updateIdleOrTunnelStatus(PingResult tunnelPing) {
        if (tunnelPing != null && tunnelPing.isOnline) {
            dashboard.setStatusBadge(String.format("● Live on Tunnel (%d Online)", tunnelPing.onlinePlayers), ClusterTheme.COLOR_AMBER, null);
        } else {
            dashboard.setStatusBadge("● Cluster Available", ClusterTheme.COLOR_EMERALD, null);
        }
    }

    private void initEmergencyReservationPolling() {
        emergencyReachabilityTimer = new Timer(300_000, e -> pollEmergencyReservationReachability());
        emergencyReachabilityTimer.setInitialDelay(10_000);
        emergencyReachabilityTimer.start();
        pollEmergencyReservationReachability();
    }

    public void pollEmergencyReservationReachability() {
        Path workspace = ctx.rootDir;
        ClusterSessionState.RecoveryInspection localInsp = ClusterSessionState.inspect(workspace);
        boolean emergencyActive = EmergencyModeFileState.isMarkerActive(workspace);
        boolean normalDirtyOwnedCheck = !ctx.isServerRunning
                && (localInsp.session().unpushedChanges() || !localInsp.session().activeLockId().isBlank())
                && !localInsp.session().supersededByForceUnlock()
                && !localInsp.legacyDivergentMarkerPresent()
                && !localInsp.session().emergencyMode()
                && !localInsp.session().activeLockId().isBlank();
        if (!emergencyActive && !normalDirtyOwnedCheck) {
            SwingUtilities.invokeLater(() -> dashboard.updateEmergencyPushBanner(false));
            return;
        }
        if (!ctx.isConfigured() || !ctx.isPollingEmergencyReservation.compareAndSet(false, true)) return;

        ctx.workerPool.submit(() -> {
            boolean reachable = false;
            try {
                Path configPath = workspace.resolve("config.json");
                String json = Files.readString(configPath);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String rclone = ctx.ensureAndFindRclone(workspace);
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);
                if (emergencyActive) {
                    reachable = EmergencyHosting.isEmergencyCloudReservationReachable(workspace, rclone, b2Target);
                } else {
                    CloudLockInspection lockInsp = CloudLockManager.inspectCloudLock(workspace, rclone, b2Target);
                    ClusterSessionState.RecoveryInspection latest = ClusterSessionState.inspect(workspace);
                    reachable = lockInsp.status() == CloudLockInspection.Status.ACTIVE_NORMAL
                            && !latest.session().activeLockId().isBlank()
                            && latest.session().activeLockId().equals(lockInsp.lockId());
                }
            } catch (Exception ignored) {
                // Transient probe failures keep the push action hidden; the button reports actionable errors.
            } finally {
                ctx.isPollingEmergencyReservation.set(false);
            }
            boolean result = reachable;
            SwingUtilities.invokeLater(() -> {
                if (workspace.equals(ctx.rootDir)) dashboard.updateEmergencyPushBanner(result);
            });
        });
    }

    public void handleEmergencyPushAction() {
        ClusterSessionState.RecoveryInspection initialInsp = ClusterSessionState.inspect(ctx.rootDir);
        boolean emergencyActive = EmergencyModeFileState.isMarkerActive(ctx.rootDir);
        boolean normalDirtyOwned = !ctx.isServerRunning
                && (initialInsp.session().unpushedChanges() || !initialInsp.session().activeLockId().isBlank())
                && !initialInsp.session().supersededByForceUnlock()
                && !initialInsp.legacyDivergentMarkerPresent()
                && !initialInsp.session().emergencyMode()
                && !initialInsp.session().activeLockId().isBlank();

        if (!ctx.emergencyPushAvailable || (!emergencyActive && !normalDirtyOwned)) return;
        if (!ctx.emergencyPushInProgress.compareAndSet(false, true)) return;
        dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
        RuntimeLogger.logRuntimeEvent(ctx.rootDir, "INFO", "emergency.push.requested",
                "source=gui, emergency=" + emergencyActive + ", serverRunning=" + ctx.isServerRunning
                        + ", localGeneration=" + ClusterManifest.readLocalGeneration(ctx.rootDir));

        if (emergencyActive && ctx.isServerRunning) {
            ctx.appendConsoleLog("[EMERGENCY PUSH] Safe shutdown requested. The final save will be pushed before the reservation is released.");
            ctx.terminateServerHandler.run();
            return;
        }

        ctx.appendConsoleLog(emergencyActive
                ? "[EMERGENCY PUSH] Starting final cloud push and emergency artifact cleanup..."
                : "[PUSH & UNLOCK] Verifying cloud ownership and pushing unpushed local save...");
        Path workspace = ctx.rootDir;
        ctx.workerPool.submit(() -> {
            boolean completed = false;
            String detailMsg = "";
            try {
                String json = Files.readString(workspace.resolve("config.json"));
                String host = ClusterUtils.extractJsonString(json, "host_name");
                if (host == null || host.isBlank()) host = ClusterUtils.getHostName();
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String rclone = ctx.ensureAndFindRclone(workspace);
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);
                int staleMin = ClusterUtils.extractJsonInt(json, "stale_timeout_minutes", 12);
                int configuredHeartbeatSec = ClusterUtils.extractJsonInt(json, "heartbeat_seconds", 300);
                int heartbeatSec = CloudLockManager.getEffectiveHeartbeatSeconds(staleMin, configuredHeartbeatSec);
                String bwLimit = ClusterUtils.extractJsonString(json, "b2_bandwidth_limit");

                if (emergencyActive) {
                    String emHost = initialInsp.session().emergencyHost();
                    if (emHost == null || emHost.isBlank()) emHost = host;
                    completed = EmergencyHosting.retryEmergencyFinalPush(
                            workspace, rclone, b2Target, emHost, staleMin, bwLimit, ctx::appendConsoleLog);
                } else {
                    RecoveryCoordinator.RecoveryProbe probe = RecoveryCoordinator.probe(workspace, rclone, b2Target);
                    if (probe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_A_OWNED_NORMAL
                            || probe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_A_OWNED_EMERGENCY) {
                        RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseAPushAndUnlock(
                                workspace, rclone, b2Target, host, staleMin, bwLimit, probe, ctx::appendConsoleLog);
                        completed = outcome.success();
                        detailMsg = outcome.message();
                    } else if (probe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_MATCHING_TUPLE) {
                        RecoveryCoordinator.RecoveryActionOutcome outcome = RecoveryCoordinator.executeCaseCPushAndUnlock(
                                workspace, rclone, b2Target, host, staleMin, heartbeatSec, bwLimit, probe, ctx::appendConsoleLog);
                        completed = outcome.success();
                        detailMsg = outcome.message();
                    } else {
                        detailMsg = probe.summaryMessage();
                        ctx.appendConsoleLog("[PUSH & UNLOCK] Cannot push directly: " + detailMsg);
                    }
                }
            } catch (Exception e) {
                detailMsg = e.getMessage();
                ctx.appendConsoleLog("[PUSH & UNLOCK] Could not complete push: " + detailMsg);
            }

            boolean result = completed;
            String finalMsg = detailMsg;
            SwingUtilities.invokeLater(() -> {
                ctx.emergencyPushInProgress.set(false);
                if (workspace.equals(ctx.rootDir)) {
                    ctx.caseCMatchingPushAvailable = false;
                    if (result) {
                        ctx.appendConsoleLog(emergencyActive
                                ? "[SUCCESS] Emergency hosting is fully synchronized. The cloud lock and local emergency marker are cleared."
                                : "[SUCCESS] " + finalMsg);
                        invalidateCloudCache();
                        refreshCloudLockStatus(true);
                        dashboard.updateEmergencyPushBanner(false);
                        ctx.showPostPushExportPrompt(ClusterManifest.readLocalGeneration(workspace));
                    } else {
                        ctx.appendConsoleLog(emergencyActive
                                ? "[WARN] Emergency push is incomplete. Local world data and any unreleased reservation were retained."
                                : "[WARN] Push & Unlock did not complete: " + finalMsg);
                        dashboard.updateEmergencyPushBanner(false);
                        refreshCloudLockStatus(true);
                        pollEmergencyReservationReachability();
                    }
                }
            });
        });
    }

    private void initGitHubUpdatePolling() {
        GitHubUpdateChecker.checkAsync(ClusterUtils.APP_VERSION, GitHubUpdateChecker.DEFAULT_REPO)
                .thenAccept(info -> {
                    if (info.hasUpdate() && info.downloadUrl() != null) {
                        SwingUtilities.invokeLater(() -> {
                            dashboard.showUpdateNoticeBanner("New Release Available: v" + info.latestVersion() + "! Click to update.");
                            dashboard.bindUpdateDownloadAction(btn -> {
                                if (ctx.isServerRunning || ctx.isServerStopping || ctx.emergencyPushInProgress.get() || ctx.launchWorkerActive.get()) {
                                    JOptionPane.showMessageDialog(ctx.frame,
                                            "Cannot install an orchestrator update while a server session or push is active.\n"
                                                    + "Please stop the server cleanly first.",
                                            "Update Blocked", JOptionPane.WARNING_MESSAGE);
                                    return;
                                }
                                btn.setEnabled(false);
                                btn.setText("Downloading...");
                                ctx.workerPool.submit(() -> {
                                    try {
                                        Path runningJar = ClusterUtils.getRunningJarPath();
                                        Path updateFile = runningJar.resolveSibling(runningJar.getFileName().toString() + ".update");
                                        GitHubUpdateChecker.downloadUpdate(info.downloadUrl(), updateFile, pct ->
                                                SwingUtilities.invokeLater(() -> btn.setText("Downloading " + pct + "%")),
                                                info.expectedSha256()
                                        );
                                        ClusterGuardUpdater.syncClusterGuardOnAppUpdate(
                                                info.latestVersion(),
                                                ctx.rootDir,
                                                ClusterRegistry.peekRegisteredClusterDirectories(),
                                                msg -> SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg))
                                        );
                                        SwingUtilities.invokeLater(() -> {
                                            if (ctx.isServerRunning || ctx.isServerStopping || ctx.emergencyPushInProgress.get()) {
                                                btn.setEnabled(true);
                                                btn.setText("Update Ready (Restart Later)");
                                                JOptionPane.showMessageDialog(ctx.frame,
                                                        "Update downloaded and staged for next restart, because a server session became active.",
                                                        "Update Staged", JOptionPane.INFORMATION_MESSAGE);
                                                return;
                                            }
                                            JOptionPane.showMessageDialog(ctx.frame, "Update downloaded successfully!\nRelaunching...",
                                                    "Update Ready", JOptionPane.INFORMATION_MESSAGE);
                                            LauncherApp.applyUpdateAndRelaunch(runningJar, updateFile);
                                        });
                                    } catch (Exception ex) {
                                        SwingUtilities.invokeLater(() -> {
                                            btn.setEnabled(true);
                                            btn.setText("Retry Update");
                                            JOptionPane.showMessageDialog(ctx.frame, "Failed to download update: " + ex.getMessage(),
                                                    "Error", JOptionPane.ERROR_MESSAGE);
                                        });
                                    }
                                });
                            });
                        });
                    }
                });
    }

    private void initLiveRadarPolling() {
        liveRadarTimer = new Timer(12000, e -> refreshLiveRadarAsync());
        liveRadarTimer.setInitialDelay(1500);
        liveRadarTimer.start();
    }

    public void showServerStoppingRadarStatus() {
        dashboard.showRadarSaving();
    }

    public void refreshLiveRadarAsync() {
        Path workspace = ctx.rootDir;
        if (workspace == null) return;
        ctx.workerPool.submit(() -> {
            if (!workspace.equals(ctx.rootDir)) return;
            if (ctx.isServerStopping) {
                showServerStoppingRadarStatus();
                return;
            }
            try {
                String configuredAddr = resolveDynamicServerAddress(workspace);
                boolean hasConfiguredAddr = DashboardPanel.isConfiguredAddress(configuredAddr);
                String targetAddr = ctx.isServerRunning ? "127.0.0.1:25565" : configuredAddr;

                if (!workspace.equals(ctx.rootDir)) return;

                if (!ctx.isServerRunning && !hasConfiguredAddr) {
                    SwingUtilities.invokeLater(() -> {
                        if (!workspace.equals(ctx.rootDir)) return;
                        dashboard.setIpAddress("");
                        dashboard.showRadarOffline("No server endpoint configured");
                    });
                    return;
                }

                PingResult pr = MinecraftServerPinger.pingMinecraftServer(targetAddr);
                SwingUtilities.invokeLater(() -> {
                    if (!workspace.equals(ctx.rootDir)) return;
                    if (ctx.isServerStopping) {
                        showServerStoppingRadarStatus();
                        return;
                    }
                    if (!ctx.isServerRunning || hasConfiguredAddr) {
                        dashboard.setIpAddress(hasConfiguredAddr ? configuredAddr : "");
                    }
                    if (pr.isOnline) {
                        dashboard.showRadarOnline(pr, targetAddr);
                    } else if (ctx.isServerRunning) {
                        dashboard.showRadarStarting();
                    } else {
                        dashboard.showRadarOffline("Server is offline at " + ClusterTheme.escapeHtml(targetAddr));
                    }
                });
            } catch (Exception ignored) {}
        });
    }

    public String resolveDynamicServerAddress() {
        return resolveDynamicServerAddress(ctx.rootDir);
    }

    public static String resolveDynamicServerAddress(Path workspace) {
        if (workspace == null) return "Connecting...";
        try {
            Path cfg = workspace.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                String addr = PlayitService.sanitizeConfiguredServerAddress(
                        ClusterUtils.extractJsonString(json, "server_address"));
                if (addr == null) {
                    addr = PlayitService.sanitizeConfiguredServerAddress(
                            ClusterUtils.extractJsonString(json, "playit_address"));
                }
                if (addr == null) {
                    addr = PlayitService.sanitizeConfiguredServerAddress(
                            ClusterUtils.extractJsonString(json, "domain"));
                }
                if (addr != null) {
                    return addr.contains(".") ? addr : addr + ".duckdns.org:25565";
                }
            }
        } catch (Exception ignored) {}

        try {
            String playitAddr = PlayitService.resolvePlayitAddressFromToml(workspace);
            if (playitAddr != null && !playitAddr.isEmpty()) {
                ClusterUtils.saveServerAddressToConfig(workspace, playitAddr);
                return playitAddr;
            }
        } catch (Exception ignored) {}

        try {
            Path logFile = workspace.resolve("logs").resolve("latest.log");
            if (Files.exists(logFile)) {
                List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
                for (int i = lines.size() - 1; i >= 0; i--) {
                    String detected = extractDetectedServerAddress(lines.get(i));
                    if (detected != null) {
                        ClusterUtils.saveServerAddressToConfig(workspace, detected);
                        return detected;
                    }
                }
            }
        } catch (Exception ignored) {}

        try {
            Path cfg = workspace.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                String domain = PlayitService.sanitizeConfiguredServerAddress(
                        ClusterUtils.extractJsonString(json, "domain"));
                if (domain != null && !domain.isEmpty() && !domain.startsWith("YOUR_")) {
                    return domain.contains(".") ? domain : domain + ".duckdns.org:25565";
                }
            }
        } catch (Exception ignored) {}

        return "Connecting...";
    }

    private static final Pattern TUNNEL_LOG_ADDRESS_PATTERN = Pattern.compile(
            "(?:found minecraft java tunnel:\\s*|playit\\.gg:\\s*|tunnel:\\s*|address:\\s*|=>\\s*)([a-zA-Z0-9.-]+\\.(?:ply\\.gg|playit\\.gg|play\\.gg|joinmc\\.link|duckdns\\.org)(?::\\d+)?)",
            Pattern.CASE_INSENSITIVE
    );

    public static String extractDetectedServerAddress(String line) {
        if (line == null) return null;
        String cleaned = PlayitService.stripAnsi(line);
        if (cleaned.isEmpty() || cleaned.contains("<") || PlayitService.isPlayitClaimPromptLine(cleaned)) return null;
        String lower = cleaned.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("chat thread") || PlayitService.isTunnelDiagnosticOrErrorLine(lower)) {
            return null;
        }
        if (!lower.contains("ply.gg") && !lower.contains("playit.gg") && !lower.contains("play.gg")
                && !lower.contains("joinmc.link") && !lower.contains("duckdns.org") && !lower.contains("tunnel")) {
            return null;
        }
        Matcher m = TUNNEL_LOG_ADDRESS_PATTERN.matcher(cleaned);
        while (m.find()) {
            String candidate = m.group(1).trim();
            if (PlayitService.isValidTunnelAddressCandidate(candidate)) {
                return candidate;
            }
        }
        Matcher bareMatcher = PlayitService.PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(cleaned);
        while (bareMatcher.find()) {
            String candidate = bareMatcher.group().trim();
            if (PlayitService.isValidTunnelAddressCandidate(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    public void checkLineForServerAddress(String line) {
        String detected = extractDetectedServerAddress(line);
        if (detected != null) {
            Path activeWorkspace = ctx.rootDir;
            SwingUtilities.invokeLater(() -> dashboard.setIpAddress(detected));
            ClusterUtils.saveServerAddressToConfig(activeWorkspace, detected);
        }
    }
}
