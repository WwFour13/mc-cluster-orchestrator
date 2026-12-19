package com.cluster.ui;

import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cluster.ClusterRegistry;
import com.cluster.cluster.ClusterToken;
import com.cluster.server.PlayitService;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;
import com.cluster.util.ToolDownloader;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Shared UI state, runtime flags, thread pool, and decoupled panel/coordinator callbacks
 * backing {@link ClusterGUI} and its extracted views and dialogs.
 */
public final class GuiContext {

    public static final long CLOUD_STATUS_TTL_MS = 60_000L;

    public final JFrame frame;
    public final ClusterRegistry clusterRegistry;
    public final ExecutorService workerPool = Executors.newCachedThreadPool();

    public volatile Path rootDir;
    public volatile boolean isServerRunning = false;
    public volatile boolean isServerStopping = false;
    public volatile Process activeMcProcess = null;
    public volatile Process activePlayitProcess = null;
    public volatile BufferedWriter activeMcStdin = null;
    public volatile ScheduledExecutorService heartbeatScheduler = null;
    public volatile Future<?> activeLaunchTask = null;
    public final AtomicBoolean closeWindowAfterShutdown = new AtomicBoolean(false);

    public volatile CloudGenerationResult lastCloudGenerationResult = null;
    public volatile long lastCloudCheckTimestamp = 0L;
    public volatile String lastStatusBadgeText = null;
    public volatile Color lastStatusBadgeColor = null;
    public volatile String lastStatusBadgeTooltip = null;
    public volatile String cachedJava25Bin = null;
    public volatile boolean emergencyPushAvailable = false;
    public volatile boolean caseCMatchingPushAvailable = false;

    public final AtomicBoolean isPollingCloud = new AtomicBoolean(false);
    public final AtomicBoolean isPollingEmergencyReservation = new AtomicBoolean(false);
    public final AtomicBoolean emergencyPushInProgress = new AtomicBoolean(false);
    public final AtomicBoolean coreUpdateInProgress = new AtomicBoolean(false);
    public final AtomicBoolean launchLeaseLost = new AtomicBoolean(false);
    public final AtomicBoolean launchWorkerActive = new AtomicBoolean(false);
    public final AtomicBoolean launchAborted = new AtomicBoolean(false);

    // UI callbacks wired by ClusterGUI and extracted panels/coordinators
    public volatile Consumer<String> consoleAppender = text -> {};
    public volatile Runnable primaryButtonUpdater = () -> {};
    public volatile Consumer<Boolean> java25BannerSetter = visible -> {};
    public volatile Consumer<Boolean> unconfiguredBannerSetter = visible -> {};
    public volatile IntSupplier ramGbSupplier = () -> 6;
    public volatile Consumer<String> ipAddressSetter = addr -> {};
    public volatile Supplier<String> selectedClusterNameSupplier = () -> "Current Cluster";
    public volatile Runnable clusterSelectorRefresher = () -> {};
    public volatile Runnable testLogControlsUpdater = () -> {};
    public volatile Runnable hostSubtitleUpdater = () -> {};
    public volatile Runnable settingsLoader = () -> {};
    public volatile Runnable milestonesResetter = () -> {};
    public volatile Runnable cloudCacheInvalidator = () -> {};
    public volatile Consumer<Boolean> cloudStatusRefresher = force -> {};
    public volatile Runnable liveRadarRefresher = () -> {};
    public volatile Runnable adminTabRefresher = () -> {};
    public volatile Runnable ramSliderSyncer = () -> {};
    public volatile Runnable adminLabelsResetter = () -> {};
    public volatile Consumer<Boolean> emergencyBannerUpdater = b -> {};
    public volatile Runnable mainAppViewShower = () -> {};
    public volatile Runnable onboardingViewShower = () -> {};
    public volatile Consumer<String> tabSwitcher = tab -> {};
    public volatile Consumer<String> lineAddressChecker = line -> {};
    public volatile Runnable stoppingRadarStatusSetter = () -> {};
    public volatile Consumer<Boolean> primaryBtnEnableSetter = enabled -> {};
    public volatile Consumer<String> statusBadgeOnlineSetter = null;
    public volatile MilestoneUpdater milestoneUpdater = (idx, text, color, pct) -> {};
    public volatile Consumer<Boolean> emergencyBannerVisibilitySetter = null;
    public volatile Consumer<CloudGenerationResult> adminLabelsUpdater = null;
    public volatile Runnable clusterSelectorLocker = () -> {};
    public volatile Consumer<Boolean> clusterSelectorEnableSetter = enabled -> {};
    public volatile Consumer<Boolean> primaryBtnStopModeSetter = running -> {};
    public volatile Runnable launchServerHandler = () -> {};
    public volatile Runnable terminateServerHandler = () -> {};
    public volatile Runnable tokenDialogHandler = () -> {};
    public volatile Runnable java25DialogHandler = () -> {};
    public volatile Consumer<Boolean> java25Rechecker = showMsg -> {};
    public volatile Runnable exportStarterPackHandler = () -> {};
    public volatile Runnable importClusterHandler = () -> {};
    public volatile IntConsumer postPushExportPrompter = gen -> {};

    @FunctionalInterface
    public interface MilestoneUpdater {
        void update(int index, String text, Color color, int progressPct);
    }

    public GuiContext(JFrame frame, Path initialRootDir, ClusterRegistry clusterRegistry) {
        this.frame = frame;
        this.rootDir = initialRootDir;
        this.clusterRegistry = clusterRegistry;
    }

    public boolean isConfigured() {
        Path currentRoot = rootDir;
        if (currentRoot == null) return false;
        Path cfg = currentRoot.resolve("config.json");
        if (!Files.exists(cfg)) return false;
        try {
            String json = Files.readString(cfg);
            String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
            String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
            String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
            return (bucket != null && !bucket.isEmpty() && !bucket.startsWith("YOUR_")
                    && keyId != null && !keyId.isEmpty() && !keyId.startsWith("YOUR_")
                    && appKey != null && !appKey.isEmpty() && !appKey.startsWith("YOUR_"));
        } catch (Exception e) {
            return false;
        }
    }

    public String ensureAndFindRclone(Path workspace) {
        ToolDownloader.ensureRcloneInstalled(
                workspace, msg -> SwingUtilities.invokeLater(() -> appendConsoleLog(msg)));
        return ClusterUtils.findRclone(workspace);
    }

    public void appendConsoleLog(String text) {
        consoleAppender.accept(text);
    }

    public void updatePrimaryButtonState() {
        primaryButtonUpdater.run();
    }

    public void setJava25BannerVisible(boolean visible) {
        java25BannerSetter.accept(visible);
    }

    public void setUnconfiguredBannerVisible(boolean visible) {
        unconfiguredBannerSetter.accept(visible);
    }

    public void refreshClusterSelectorItems() {
        clusterSelectorRefresher.run();
    }

    public void updateTestLogControls() {
        testLogControlsUpdater.run();
    }

    public void loadSettingsIntoFields() {
        settingsLoader.run();
    }

    public void resetMilestones() {
        milestonesResetter.run();
    }

    public void invalidateCloudCache() {
        cloudCacheInvalidator.run();
    }

    public void refreshCloudLockStatus(boolean force) {
        cloudStatusRefresher.accept(force);
    }

    public void refreshLiveRadarAsync() {
        liveRadarRefresher.run();
    }

    public void refreshAdminTabState() {
        adminTabRefresher.run();
    }

    public void switchTab(String tabKey) {
        tabSwitcher.accept(tabKey);
    }

    public void showMainAppView() {
        mainAppViewShower.run();
    }

    public void showOnboardingView() {
        onboardingViewShower.run();
    }

    public void activateClusterWorkspace(Path newRoot, boolean refreshRadar) {
        if (newRoot == null) return;
        this.rootDir = newRoot;
        this.caseCMatchingPushAvailable = false;
        RuntimeLogger.configureRuntimeLogging(this.rootDir);
        RemoteStopService.resetSessionState();
        invalidateCloudCache();
        workerPool.submit(() -> {
            if (!isServerRunning && !launchWorkerActive.get() && ClusterUtils.isPortAvailable(25565)) {
                PlayitService.reapOrphanedPlayitProcess(newRoot);
            }
        });
        runOnEdt(() -> {
            ipAddressSetter.accept("");
            updateTestLogControls();
            refreshClusterSelectorItems();
            hostSubtitleUpdater.run();
            loadSettingsIntoFields();
            ramSliderSyncer.run();
            adminLabelsResetter.run();
            emergencyBannerUpdater.accept(false);
            resetMilestones();
            showMainAppView();
            updatePrimaryButtonState();
        });
        refreshCloudLockStatus(true);
        if (refreshRadar) {
            refreshLiveRadarAsync();
        }
    }

    private static void runOnEdt(Runnable task) {
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            SwingUtilities.invokeLater(task);
        }
    }

    public void showClusterTokenDialog() {
        tokenDialogHandler.run();
    }

    public void showJava25SetupDialog() {
        java25DialogHandler.run();
    }

    public void recheckJava25(boolean showMessage) {
        java25Rechecker.accept(showMessage);
    }

    public void exportStarterPackAction() {
        exportStarterPackHandler.run();
    }

    public void showImportClusterDialog() {
        importClusterHandler.run();
    }

    public void showPostPushExportPrompt(int newGen) {
        postPushExportPrompter.accept(newGen);
    }

    public void saveConfigFromToken(ClusterToken.ClusterConfig cfg) {
        Path currentRoot = rootDir;
        if (currentRoot == null) return;
        Path cfgPath = currentRoot.resolve("config.json");
        int ramGb = ramGbSupplier.getAsInt();
        String existingDomain = "";
        String existingAddr = "";
        String existingEndpoint = "";
        String existingHostName = "";
        if (Files.exists(cfgPath)) {
            try {
                String oldJson = Files.readString(cfgPath);
                existingDomain = ClusterUtils.extractJsonString(oldJson, "domain");
                existingAddr = ClusterUtils.extractJsonString(oldJson, "server_address");
                existingEndpoint = ClusterUtils.extractJsonString(oldJson, "b2_endpoint");
                existingHostName = ClusterUtils.extractJsonString(oldJson, "host_name");
            } catch (IOException ignored) {}
        }
        String domain = cfg.domain();
        if ((domain == null || domain.trim().isEmpty()) && !existingDomain.isEmpty()) {
            domain = existingDomain;
        }
        if ((domain == null || domain.trim().isEmpty()) && !existingAddr.isEmpty()) {
            domain = existingAddr;
        }
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"server_jar\": \"bin/core.dat\",\n");
        sb.append("  \"b2_bucket\": \"").append(ClusterUtils.escapeJsonString(cfg.bucket().trim())).append("\",\n");
        sb.append("  \"b2_key_id\": \"").append(ClusterUtils.escapeJsonString(cfg.keyId().trim().replaceAll("[^a-zA-Z0-9]", ""))).append("\",\n");
        sb.append("  \"b2_application_key\": \"").append(ClusterUtils.escapeJsonString(cfg.appKey().trim())).append("\",\n");
        if (existingEndpoint != null && !existingEndpoint.isEmpty()) {
            sb.append("  \"b2_endpoint\": \"").append(ClusterUtils.escapeJsonString(existingEndpoint.trim())).append("\",\n");
        }
        if (existingHostName != null && !existingHostName.isEmpty()) {
            sb.append("  \"host_name\": \"").append(ClusterUtils.escapeJsonString(existingHostName.trim())).append("\",\n");
        }
        sb.append("  \"java_memory\": \"").append(ramGb > 0 ? ramGb + "G" : "6G").append("\",\n");
        sb.append("  \"stale_timeout_minutes\": ").append(cfg.staleMinutes() > 0 ? cfg.staleMinutes() : 12).append(",\n");
        String bw = cfg.bandwidthLimit() != null && !cfg.bandwidthLimit().isEmpty() ? cfg.bandwidthLimit().trim() : "10M";
        sb.append("  \"b2_bandwidth_limit\": \"").append(ClusterUtils.escapeJsonString(bw)).append("\",\n");
        sb.append("  \"heartbeat_seconds\": 300,\n");
        sb.append("  \"save_interval_minutes\": 60");
        if (domain != null && !domain.trim().isEmpty()) {
            String cleanDomain = ClusterUtils.escapeJsonString(domain.trim());
            sb.append(",\n  \"domain\": \"").append(cleanDomain).append("\"");
            sb.append(",\n  \"server_address\": \"").append(cleanDomain).append("\"");
        }
        if (cfg.token() != null && !cfg.token().trim().isEmpty()) {
            sb.append(",\n  \"token\": \"").append(ClusterUtils.escapeJsonString(cfg.token().trim())).append("\"");
        }
        sb.append("\n}\n");
        try {
            ClusterUtils.writeConfigJsonAtomically(currentRoot, sb.toString());
            appendConsoleLog("[Config] Written new cluster configuration for bucket: " + cfg.bucket());
            final String finalDomain = domain;
            SwingUtilities.invokeLater(() -> {
                if (finalDomain != null && !finalDomain.isEmpty()) {
                    ipAddressSetter.accept(finalDomain);
                }
            });
            if (finalDomain == null || finalDomain.trim().isEmpty()) {
                workerPool.submit(() -> {
                    String resolved = PlayitService.resolvePlayitAddressFromToml(currentRoot);
                    if (resolved != null && !resolved.isBlank()) {
                        ClusterUtils.saveServerAddressToConfig(currentRoot, resolved);
                        if (currentRoot.equals(rootDir)) {
                            SwingUtilities.invokeLater(() -> ipAddressSetter.accept(resolved));
                        }
                    }
                });
            }
        } catch (IOException ex) {
            appendConsoleLog("[ERROR] Failed to save config.json: " + ex.getMessage());
        }
    }

    public String buildEmergencyReservationBlockedReason(String emergencyHost) {
        return "EMERGENCY HOST HAS NOT PUSHED YET\n\n" +
                emergencyHost + " still holds the persistent emergency reservation, so this launch is blocked.\n\n" +
                EmergencyHosting.getEmergencyQuotaResetInstructions(rootDir) + "\n\n" +
                "The reset time only restores the opportunity to sync; it does not unlock the cluster. " +
                emergencyHost + " must stop safely, push the local world, and verify the release before anyone else can host.\n\n" +
                "If that host is unavailable, an administrator must use Emergency Force Unlock.";
    }
}
