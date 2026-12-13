package com.cluster.ui;

import com.cluster.app.LauncherApp;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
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
import com.cluster.util.CommandResult;
import com.cluster.util.GitHubUpdateChecker;
import com.cluster.util.RuntimeLogger;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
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
                dashboard.updatePrimaryButtonState();
            });
            return;
        }

        long elapsed = System.currentTimeMillis() - ctx.lastCloudCheckTimestamp;
        if (!force && elapsed < GuiContext.CLOUD_STATUS_TTL_MS && ctx.lastCloudGenerationResult != null) {
            SwingUtilities.invokeLater(() -> {
                if (ctx.lastStatusBadgeText != null) {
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

        dashboard.setStatusBadge("● Polling Cloud...", ClusterTheme.COLOR_AMBER, null);
        dashboard.updatePrimaryButtonState();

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

                CommandResult catRes = CloudLockManager.readCloudLock(workspace, rclone, b2Target);
                CloudGenerationResult genCheck = ClusterManifest.checkCloudGeneration(workspace, rclone, b2Target);
                String resolvedAddr = resolveDynamicServerAddress(workspace);
                boolean hasResolvedAddr = DashboardPanel.isConfiguredAddress(resolvedAddr);

                String activeHost = null;
                boolean remoteLocked = false;
                if (catRes.exitCode() == 0 && !catRes.stdout().isBlank()) {
                    activeHost = ClusterUtils.extractJsonString(catRes.stdout(), "host");
                    boolean released = ClusterUtils.extractJsonBoolean(catRes.stdout(), "released", false);
                    String timestampStr = ClusterUtils.extractJsonString(catRes.stdout(), "timestamp");
                    boolean isStale = false;
                    if (timestampStr != null && !timestampStr.isEmpty()) {
                        try {
                            Instant lastBeat = Instant.parse(timestampStr);
                            long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                            if (elapsedMinutes >= 12) isStale = true;
                        } catch (Exception ignored) {}
                    }
                    remoteLocked = !released && activeHost != null && !activeHost.isEmpty() && !isStale;
                }

                boolean shouldPingTunnel = !ctx.isServerRunning
                        && !EmergencyModeFileState.isMarkerActive(workspace)
                        && (genCheck.status() == CloudGenerationResult.Status.OK || genCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET)
                        && !remoteLocked
                        && hasResolvedAddr;
                PingResult tunnelPing = shouldPingTunnel
                        ? MinecraftServerPinger.pingMinecraftServer(resolvedAddr)
                        : PingResult.offline();

                final String finalActiveHost = activeHost;
                final boolean finalRemoteLocked = remoteLocked;
                SwingUtilities.invokeLater(() -> {
                    if (!workspace.equals(ctx.rootDir)) return;
                    ctx.lastCloudGenerationResult = genCheck;
                    ctx.lastCloudCheckTimestamp = System.currentTimeMillis();
                    String minCloudVer = genCheck.minOrchestratorVersion();
                    if (minCloudVer != null && ClusterUtils.compareVersions(ClusterUtils.APP_VERSION, minCloudVer) < 0) {
                        dashboard.showUpdateNoticeBanner("Notice: Cloud World Requires Orchestrator v" + minCloudVer + " (Local is v" + ClusterUtils.APP_VERSION + "). Please update!");
                    }
                    if (!ctx.isServerRunning || hasResolvedAddr) {
                        dashboard.setIpAddress(hasResolvedAddr ? resolvedAddr : "");
                    }
                    if (ctx.isServerRunning) {
                        if (EmergencyModeFileState.isMarkerActive(workspace)) {
                            dashboard.setStatusBadge("● Hosting (Emergency Mode)", ClusterTheme.COLOR_AMBER, null);
                        } else {
                            dashboard.setStatusBadge("● Hosting Session (Local)", ClusterTheme.COLOR_BLUE, null);
                        }
                    } else if (EmergencyModeFileState.isMarkerActive(workspace)) {
                        dashboard.setStatusBadge("● Emergency Local Mode", ClusterTheme.COLOR_AMBER,
                                EmergencyHosting.getEmergencyQuotaResetInstructions(workspace)
                                        + " The reservation remains until the hoster pushes their save.");
                    } else if (genCheck.status() != CloudGenerationResult.Status.OK && genCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
                        dashboard.setStatusBadge("● Cloud Error (" + genCheck.status() + ")", ClusterTheme.COLOR_ROSE, genCheck.detailMessage());
                    } else if (finalRemoteLocked) {
                        dashboard.setStatusBadge("● Active on " + finalActiveHost, ClusterTheme.COLOR_AMBER, null);
                    } else {
                        updateIdleOrTunnelStatus(tunnelPing);
                    }
                    ctx.lastStatusBadgeText = dashboard.getStatusBadgeText();
                    ctx.lastStatusBadgeColor = dashboard.getStatusBadgeColor();
                    ctx.lastStatusBadgeTooltip = dashboard.getStatusBadgeTooltip();
                    adminPanel.updateAdminLabels(genCheck, bucket);
                    dashboard.updatePrimaryButtonState();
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
        if (!EmergencyModeFileState.isMarkerActive(workspace)) {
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
                reachable = EmergencyHosting.isEmergencyCloudReservationReachable(workspace, rclone, b2Target);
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
        if (!ctx.emergencyPushAvailable || !EmergencyModeFileState.isMarkerActive(ctx.rootDir)) return;
        if (!ctx.emergencyPushInProgress.compareAndSet(false, true)) return;
        dashboard.updateEmergencyPushBanner(ctx.emergencyPushAvailable);
        RuntimeLogger.logRuntimeEvent(ctx.rootDir, "INFO", "emergency.push.requested",
                "source=gui, serverRunning=" + ctx.isServerRunning
                        + ", localGeneration=" + ClusterManifest.readLocalGeneration(ctx.rootDir));

        if (ctx.isServerRunning) {
            ctx.appendConsoleLog("[EMERGENCY PUSH] Safe shutdown requested. The final save will be pushed before the reservation is released.");
            ctx.terminateServerHandler.run();
            return;
        }

        ctx.appendConsoleLog("[EMERGENCY PUSH] Starting final cloud push and emergency artifact cleanup...");
        Path workspace = ctx.rootDir;
        ctx.workerPool.submit(() -> {
            boolean completed = false;
            try {
                String json = Files.readString(workspace.resolve("config.json"));
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String rclone = ctx.ensureAndFindRclone(workspace);
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);
                int staleMin = ClusterUtils.extractJsonInt(json, "stale_timeout_minutes", 12);
                String bwLimit = ClusterUtils.extractJsonString(json, "b2_bandwidth_limit");
                String host = ClusterUtils.extractJsonString(
                        Files.readString(workspace.resolve(".emergency_host.json")), "host");
                completed = EmergencyHosting.retryEmergencyFinalPush(
                        workspace, rclone, b2Target, host, staleMin, bwLimit, ctx::appendConsoleLog);
            } catch (Exception e) {
                ctx.appendConsoleLog("[EMERGENCY PUSH] Could not complete final push: " + e.getMessage());
            }

            boolean result = completed;
            SwingUtilities.invokeLater(() -> {
                ctx.emergencyPushInProgress.set(false);
                if (workspace.equals(ctx.rootDir)) {
                    if (result) {
                        ctx.appendConsoleLog("[SUCCESS] Emergency hosting is fully synchronized. The cloud lock and local emergency marker are cleared.");
                        invalidateCloudCache();
                        refreshCloudLockStatus(true);
                        dashboard.updateEmergencyPushBanner(false);
                        ctx.showPostPushExportPrompt(ClusterManifest.readLocalGeneration(workspace));
                    } else {
                        ctx.appendConsoleLog("[WARN] Emergency push is incomplete. Local world data and any unreleased reservation were retained.");
                        dashboard.updateEmergencyPushBanner(false);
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
                                btn.setEnabled(false);
                                btn.setText("Downloading...");
                                ctx.workerPool.submit(() -> {
                                    try {
                                        Path runningJar = ClusterUtils.getRunningJarPath();
                                        Path updateFile = runningJar.resolveSibling(runningJar.getFileName().toString() + ".update");
                                        GitHubUpdateChecker.downloadUpdate(info.downloadUrl(), updateFile, pct ->
                                                SwingUtilities.invokeLater(() -> btn.setText("Downloading " + pct + "%"))
                                        );
                                        ClusterGuardUpdater.syncClusterGuardOnAppUpdate(
                                                info.latestVersion(),
                                                ctx.rootDir,
                                                ClusterRegistry.peekRegisteredClusterDirectories(),
                                                msg -> SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg))
                                        );
                                        SwingUtilities.invokeLater(() -> {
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
                String addr = ClusterUtils.extractJsonString(json, "server_address");
                if (addr == null || addr.isEmpty()) {
                    addr = ClusterUtils.extractJsonString(json, "playit_address");
                }
                if (addr == null || addr.isEmpty()) {
                    addr = ClusterUtils.extractJsonString(json, "domain");
                }
                if (addr != null && !addr.isEmpty() && !addr.contains("auto.tun")) {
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
                String domain = ClusterUtils.extractJsonString(json, "domain");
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
        if (cleaned.isEmpty() || PlayitService.isPlayitClaimPromptLine(cleaned)) return null;
        String lower = cleaned.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("http://") || lower.contains("https://")) {
            return null;
        }
        if (!lower.contains("ply.gg") && !lower.contains("playit.gg") && !lower.contains("play.gg")
                && !lower.contains("joinmc.link") && !lower.contains("duckdns.org") && !lower.contains("tunnel")) {
            return null;
        }
        Matcher m = TUNNEL_LOG_ADDRESS_PATTERN.matcher(cleaned);
        if (m.find()) {
            return m.group(1).trim();
        }
        Matcher bareMatcher = PlayitService.PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(cleaned);
        if (bareMatcher.find()) {
            return bareMatcher.group().trim();
        }
        return null;
    }

    public void checkLineForServerAddress(String line) {
        String detected = extractDetectedServerAddress(line);
        if (detected != null) {
            SwingUtilities.invokeLater(() -> dashboard.setIpAddress(detected));
            saveServerAddressToConfig(detected);
        }
    }

    private void saveServerAddressToConfig(String address) {
        ClusterUtils.saveServerAddressToConfig(ctx.rootDir, address);
    }
}
