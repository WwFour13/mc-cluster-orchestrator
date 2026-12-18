package com.cluster.ui.panel;

import com.cluster.app.LauncherApp;
import com.cluster.app.ServerKiller;
import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.cluster.ClusterToken;
import com.cluster.server.MinecraftServerPinger;
import com.cluster.server.PaperDownloader;
import com.cluster.server.PingResult;
import com.cluster.server.PlayitService;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.component.ModernCard;
import com.cluster.ui.dialog.CoreSwitchDialog;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.RuntimeLogger;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Administrative Governance tab: co-host invite token management, zero-egress sync pack triggers,
 * remote shutdown / emergency force unlock, config/core cloud publishing, and storage cleanup.
 */
public final class ClusterAdminPanel {

    private final GuiContext ctx;
    private final Runnable manualRefreshTrigger;
    private final Consumer<String> settingsInviteTokenMirror;

    private JLabel adminClusterHeaderLabel;
    private JLabel testLogStatusLabel;
    private ModernButton openLogsBtn;
    private ModernButton testLogToggleBtn;
    private JTextField adminInviteKeyField;
    private ModernButton adminCopyKeyBtn;
    private ModernButton adminRefreshKeyBtn;
    private ModernButton adminRemoteStopBtn;
    private ModernButton adminForceUnlockBtn;
    private JLabel adminGenLabel;
    private JLabel adminCoreLabel;
    private JLabel adminCloudLabel;
    private ModernButton refreshCloudBtn;
    private final JPanel rootPanel;

    public ClusterAdminPanel(
            GuiContext ctx,
            Runnable manualRefreshTrigger,
            Consumer<String> settingsInviteTokenMirror
    ) {
        this.ctx = ctx;
        this.manualRefreshTrigger = manualRefreshTrigger;
        this.settingsInviteTokenMirror = settingsInviteTokenMirror;
        this.rootPanel = buildClusterAdminTab();
    }

    public JPanel getPanel() {
        return rootPanel;
    }

    public ModernButton getRefreshCloudButton() {
        return refreshCloudBtn;
    }

    private JPanel buildClusterAdminTab() {
        JPanel panel = new JPanel(new BorderLayout(0, 16));
        panel.setBackground(ClusterTheme.COLOR_BG_DARK);
        panel.setBorder(new EmptyBorder(20, 30, 20, 30));

        // Header Title + Dedicated Test Log Control
        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setOpaque(false);

        JPanel headerText = new JPanel(new GridLayout(2, 1, 0, 4));
        headerText.setOpaque(false);
        adminClusterHeaderLabel = new JLabel("CLUSTER GOVERNANCE");
        adminClusterHeaderLabel.setFont(new Font("Segoe UI", Font.BOLD, 18));
        adminClusterHeaderLabel.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JLabel headerSubtitle = new JLabel("Administrative operational controls, security unlock routines, and co-host invite key management.");
        headerSubtitle.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        headerSubtitle.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        headerText.add(adminClusterHeaderLabel);
        headerText.add(headerSubtitle);

        JPanel testLogBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        testLogBar.setOpaque(false);

        testLogStatusLabel = new JLabel();
        testLogStatusLabel.setFont(new Font("Segoe UI", Font.BOLD, 11));
        testLogStatusLabel.setForeground(ClusterTheme.COLOR_AMBER);
        testLogStatusLabel.setVisible(false);

        openLogsBtn = new ModernButton("Open Logs", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 11, 6);
        openLogsBtn.setPreferredSize(new Dimension(92, 28));
        openLogsBtn.setToolTipText("Open the central orchestrator logs folder (" + RuntimeLogger.getGlobalLogsDirectory() + ")");
        openLogsBtn.addActionListener(e -> openGlobalLogsDirectory());

        testLogToggleBtn = new ModernButton("Start Test Log", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 11, 6);
        testLogToggleBtn.setPreferredSize(new Dimension(118, 28));
        testLogToggleBtn.setToolTipText("Start a dedicated titled log file in " + RuntimeLogger.getGlobalLogsDirectory() + " for isolated break testing");
        testLogToggleBtn.addActionListener(e -> toggleTestLogSession());

        testLogBar.add(testLogStatusLabel);
        testLogBar.add(openLogsBtn);
        testLogBar.add(testLogToggleBtn);
        updateTestLogControls();

        header.add(headerText, BorderLayout.WEST);
        header.add(testLogBar, BorderLayout.EAST);

        // Content Body
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setOpaque(false);

        // Section 1: Cohost Access & Invite Key
        ModernCard inviteCard = new ModernCard();
        inviteCard.setLayout(new BorderLayout(10, 8));
        inviteCard.setBorder(new EmptyBorder(14, 18, 14, 18));
        inviteCard.setMaximumSize(new Dimension(Integer.MAX_VALUE, 125));

        JLabel inviteTitle = new JLabel("COHOST ACCESS & INVITE KEY");
        inviteTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
        inviteTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JPanel keyRow = new JPanel(new BorderLayout(8, 0));
        keyRow.setOpaque(false);
        keyRow.setPreferredSize(new Dimension(0, 34));
        keyRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));

        adminInviteKeyField = ClusterTheme.createDarkTextFieldWithText("mc-cluster://...");
        adminInviteKeyField.setFont(new Font("Consolas", Font.PLAIN, 12));
        adminInviteKeyField.setEditable(false);
        adminInviteKeyField.setPreferredSize(new Dimension(0, 34));

        JPanel keyActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        keyActions.setOpaque(false);
        adminCopyKeyBtn = new ModernButton("COPY KEY", ClusterTheme.COLOR_BLUE, Color.WHITE, 12, 6);
        adminCopyKeyBtn.setPreferredSize(new Dimension(100, 32));
        adminCopyKeyBtn.addActionListener(e -> {
            ClusterTheme.copyToClipboard(adminInviteKeyField.getText().trim());
            adminCopyKeyBtn.setText("COPIED!");
            Timer t = new Timer(1500, ev -> adminCopyKeyBtn.setText("COPY KEY"));
            t.setRepeats(false);
            t.start();
        });

        adminRefreshKeyBtn = new ModernButton("REFRESH", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 11, 6);
        adminRefreshKeyBtn.setPreferredSize(new Dimension(90, 32));
        adminRefreshKeyBtn.addActionListener(e -> generateAndDisplayInviteToken());

        keyActions.add(adminCopyKeyBtn);
        keyActions.add(adminRefreshKeyBtn);

        keyRow.add(adminInviteKeyField, BorderLayout.CENTER);
        keyRow.add(keyActions, BorderLayout.EAST);

        JLabel shareNote = new JLabel("Share this key with trusted friends so they can import it and co-host anytime with zero setup.");
        shareNote.setFont(new Font("Segoe UI", Font.ITALIC, 11));
        shareNote.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        inviteCard.add(inviteTitle, BorderLayout.NORTH);
        inviteCard.add(keyRow, BorderLayout.CENTER);
        inviteCard.add(shareNote, BorderLayout.SOUTH);

        // Section 1.5: Zero-Bandwidth Cohost Starter Pack (Export & Import)
        ModernCard starterPackCard = new ModernCard();
        starterPackCard.setLayout(new BorderLayout(10, 12));
        starterPackCard.setBorder(new EmptyBorder(16, 20, 16, 20));
        starterPackCard.setPreferredSize(new Dimension(0, 145));
        starterPackCard.setMinimumSize(new Dimension(0, 135));
        starterPackCard.setMaximumSize(new Dimension(Integer.MAX_VALUE, 160));

        JLabel starterTitle = new JLabel("CO-HOST SYNC PACK (ZERO CLOUD EGRESS)");
        starterTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
        starterTitle.setForeground(ClusterTheme.COLOR_EMERALD);

        JLabel starterDesc = new JLabel("<html>Export world, plugins, and runtime to 'YYYY-MM-DD-cohost-files-gen-#.zip' to sync with co-hosts offline without spending Backblaze download quota.</html>");
        starterDesc.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        starterDesc.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        JPanel textStack = new JPanel(new GridLayout(2, 1, 0, 4));
        textStack.setOpaque(false);
        textStack.add(starterTitle);
        textStack.add(starterDesc);

        JPanel starterActions = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        starterActions.setOpaque(false);

        ModernButton exportZipBtn = new ModernButton("EXPORT COHOST FILES (.zip)", ClusterTheme.COLOR_EMERALD, Color.WHITE, 12, 8);
        exportZipBtn.setPreferredSize(new Dimension(240, 42));
        exportZipBtn.addActionListener(e -> ctx.exportStarterPackAction());

        ModernButton importZipBtn = new ModernButton("IMPORT COHOST FILES (.zip)", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 12, 8);
        importZipBtn.setPreferredSize(new Dimension(240, 42));
        importZipBtn.addActionListener(e -> ctx.showImportClusterDialog());

        starterActions.add(exportZipBtn);
        starterActions.add(Box.createHorizontalStrut(12));
        starterActions.add(importZipBtn);

        starterPackCard.add(textStack, BorderLayout.NORTH);
        starterPackCard.add(starterActions, BorderLayout.SOUTH);

        // Section 2: Operational Controls (Remote Stop, Force Unlock, Core Update, & Cloud Config Sync)
        ModernCard opsCard = new ModernCard();
        opsCard.setLayout(new GridLayout(5, 1, 0, 10));
        opsCard.setBorder(new EmptyBorder(14, 18, 14, 18));
        opsCard.setMaximumSize(new Dimension(Integer.MAX_VALUE, 345));

        JPanel stopRow = new JPanel(new BorderLayout(12, 0));
        stopRow.setOpaque(false);
        adminRemoteStopBtn = new ModernButton("REQUEST REMOTE STOP", ClusterTheme.COLOR_ROSE, Color.WHITE, 12, 8);
        adminRemoteStopBtn.setPreferredSize(new Dimension(240, 42));
        adminRemoteStopBtn.addActionListener(e -> handleRemoteStopRequest());

        JPanel stopInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        stopInfo.setOpaque(false);
        JLabel stopTitle = new JLabel("Order Graceful Remote Shutdown");
        stopTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        stopTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        JLabel stopDesc = new JLabel("Broadcasts a 30s countdown to the active host and orders a graceful save and cloud sync.");
        stopDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        stopDesc.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        stopInfo.add(stopTitle);
        stopInfo.add(stopDesc);

        stopRow.add(adminRemoteStopBtn, BorderLayout.WEST);
        stopRow.add(stopInfo, BorderLayout.CENTER);

        JPanel unlockRow = new JPanel(new BorderLayout(12, 0));
        unlockRow.setOpaque(false);
        adminForceUnlockBtn = new ModernButton("EMERGENCY FORCE UNLOCK", ClusterTheme.COLOR_AMBER, Color.WHITE, 12, 8);
        adminForceUnlockBtn.setPreferredSize(new Dimension(240, 42));
        adminForceUnlockBtn.addActionListener(e -> handleEmergencyUnlockRequest());

        JPanel unlockInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        unlockInfo.setOpaque(false);
        JLabel unlockTitle = new JLabel("Release Stuck Distributed Cloud Lock");
        unlockTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        unlockTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        JLabel unlockDesc = new JLabel("Releases stuck cloud lock if a hoster suffered a hard crash or power outage.");
        unlockDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        unlockDesc.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        unlockInfo.add(unlockTitle);
        unlockInfo.add(unlockDesc);

        unlockRow.add(adminForceUnlockBtn, BorderLayout.WEST);
        unlockRow.add(unlockInfo, BorderLayout.CENTER);

        JPanel syncDistRow = new JPanel(new BorderLayout(12, 0));
        syncDistRow.setOpaque(false);
        ModernButton adminSyncDistBtn = new ModernButton("SYNC CONFIGS & PLUGINS", ClusterTheme.COLOR_BLUE, Color.WHITE, 12, 8);
        adminSyncDistBtn.setPreferredSize(new Dimension(240, 42));
        adminSyncDistBtn.addActionListener(e -> handlePublishAdminDistribution(adminSyncDistBtn));

        JPanel syncDistInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        syncDistInfo.setOpaque(false);
        JLabel syncDistTitle = new JLabel("Push Server Runtime, Plugins & Configurations");
        syncDistTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        syncDistTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        JLabel syncDistDesc = new JLabel("Uploads plugins/, server.properties, spigot/bukkit configs, and custom binaries to the cluster cloud.");
        syncDistDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        syncDistDesc.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        syncDistInfo.add(syncDistTitle);
        syncDistInfo.add(syncDistDesc);

        syncDistRow.add(adminSyncDistBtn, BorderLayout.WEST);
        syncDistRow.add(syncDistInfo, BorderLayout.CENTER);

        JPanel updateCoreRow = new JPanel(new BorderLayout(12, 0));
        updateCoreRow.setOpaque(false);
        ModernButton adminUpdateCoreBtn = new ModernButton("UPDATE PAPER CORE", ClusterTheme.COLOR_EMERALD, Color.WHITE, 12, 8);
        adminUpdateCoreBtn.setPreferredSize(new Dimension(240, 42));
        adminUpdateCoreBtn.addActionListener(e -> CoreSwitchDialog.show(ctx, adminUpdateCoreBtn));

        JPanel updateCoreInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        updateCoreInfo.setOpaque(false);
        JLabel updateCoreTitle = new JLabel("Update / Switch Minecraft Server Core (PaperMC / Custom JAR)");
        updateCoreTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        updateCoreTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        JLabel updateCoreDesc = new JLabel("Upgrades bin/core.dat and pins its SHA-256 in cloud manifest.json, forcing co-hosts to match on next boot.");
        updateCoreDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        updateCoreDesc.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        updateCoreInfo.add(updateCoreTitle);
        updateCoreInfo.add(updateCoreDesc);

        updateCoreRow.add(adminUpdateCoreBtn, BorderLayout.WEST);
        updateCoreRow.add(updateCoreInfo, BorderLayout.CENTER);

        JPanel cleanStorageRow = new JPanel(new BorderLayout(12, 0));
        cleanStorageRow.setOpaque(false);
        ModernButton adminCleanStorageBtn = new ModernButton("CLEAN CLOUD STORAGE", ClusterTheme.COLOR_PURPLE, Color.WHITE, 12, 8);
        adminCleanStorageBtn.setPreferredSize(new Dimension(240, 42));
        adminCleanStorageBtn.addActionListener(e -> handleCleanStorage(adminCleanStorageBtn));

        JPanel cleanStorageInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        cleanStorageInfo.setOpaque(false);
        JLabel cleanStorageTitle = new JLabel("Purge Dead Chunk Revisions & Free Storage");
        cleanStorageTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        cleanStorageTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        JLabel cleanStorageDesc = new JLabel("Deletes hidden superseded chunk revisions on B2, preserving the latest active save.");
        cleanStorageDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        cleanStorageDesc.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        cleanStorageInfo.add(cleanStorageTitle);
        cleanStorageInfo.add(cleanStorageDesc);

        cleanStorageRow.add(adminCleanStorageBtn, BorderLayout.WEST);
        cleanStorageRow.add(cleanStorageInfo, BorderLayout.CENTER);

        opsCard.add(stopRow);
        opsCard.add(unlockRow);
        opsCard.add(syncDistRow);
        opsCard.add(updateCoreRow);
        opsCard.add(cleanStorageRow);

        // Section 3: World State & Storage Shortcuts
        ModernCard stateCard = new ModernCard();
        stateCard.setLayout(new BorderLayout(12, 0));
        stateCard.setBorder(new EmptyBorder(14, 18, 14, 18));
        stateCard.setMaximumSize(new Dimension(Integer.MAX_VALUE, 118));

        JPanel statsStack = new JPanel(new GridLayout(3, 1, 0, 4));
        statsStack.setOpaque(false);
        adminGenLabel = new JLabel("Active World Generation: Checking cloud status...");
        adminGenLabel.setFont(new Font("Segoe UI", Font.BOLD, 13));
        adminGenLabel.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        adminCoreLabel = new JLabel("Server Core Binary: Checking bin/core.dat...");
        adminCoreLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        adminCoreLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        adminCloudLabel = new JLabel("Cloud Provider: Backblaze B2 (Isolated Bucket) | Anti-Collision OCC Active");
        adminCloudLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        adminCloudLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        statsStack.add(adminGenLabel);
        statsStack.add(adminCoreLabel);
        statsStack.add(adminCloudLabel);

        JPanel folderActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
        folderActions.setOpaque(false);

        refreshCloudBtn = new ModernButton("Refresh Cloud", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_BLUE, 11, 6);
        refreshCloudBtn.setToolTipText("Re-query Backblaze B2 for latest cloud world generation & status (15s cooldown)");
        refreshCloudBtn.addActionListener(e -> manualRefreshTrigger.run());

        ModernButton openDirBtn = new ModernButton("Open Server Folder", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        openDirBtn.addActionListener(e -> ClusterTheme.openPathInExplorer(ctx.rootDir));

        ModernButton openPluginsBtn = new ModernButton("Open Plugins Folder", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        openPluginsBtn.addActionListener(e -> ClusterTheme.openPathInExplorer(ctx.rootDir.resolve("plugins")));

        folderActions.add(refreshCloudBtn);
        folderActions.add(openDirBtn);
        folderActions.add(openPluginsBtn);

        stateCard.add(statsStack, BorderLayout.CENTER);
        stateCard.add(folderActions, BorderLayout.EAST);

        body.add(inviteCard);
        body.add(Box.createVerticalStrut(14));
        body.add(starterPackCard);
        body.add(Box.createVerticalStrut(14));
        body.add(opsCard);
        body.add(Box.createVerticalStrut(14));
        body.add(stateCard);
        body.add(Box.createVerticalGlue());

        panel.add(header, BorderLayout.NORTH);

        JScrollPane adminScroll = new JScrollPane(body);
        adminScroll.setBorder(null);
        adminScroll.setOpaque(false);
        adminScroll.getViewport().setOpaque(false);
        adminScroll.getVerticalScrollBar().setUnitIncrement(16);
        panel.add(adminScroll, BorderLayout.CENTER);

        return panel;
    }

    public void resetLabelsForSwitch() {
        if (adminGenLabel != null) {
            adminGenLabel.setText("Active World Generation: Checking cloud status...");
            adminGenLabel.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
            adminGenLabel.setToolTipText(null);
        }
        if (adminCoreLabel != null) {
            adminCoreLabel.setText("Server Core Binary: Checking bin/core.dat...");
            adminCoreLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        }
        if (adminCloudLabel != null) {
            adminCloudLabel.setText("Cloud Provider: Backblaze B2");
            adminCloudLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        }
        if (adminInviteKeyField != null) {
            adminInviteKeyField.setText("");
        }
        if (settingsInviteTokenMirror != null) {
            settingsInviteTokenMirror.accept("");
        }
    }

    public void updateAdminLabels(CloudGenerationResult cloudCheck, String bucket) {
        if (adminGenLabel == null || adminCloudLabel == null || cloudCheck == null) return;
        ClusterManifest.WorldTuple localTuple = ClusterManifest.readLocalTuple(ctx.rootDir);
        if (cloudCheck.status() == CloudGenerationResult.Status.OK) {
            adminGenLabel.setText("Active World Generation: #" + cloudCheck.worldTuple().format()
                    + " (Local Base: #" + localTuple.format() + ")");
            adminGenLabel.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
            String saveTs = (cloudCheck.lastSaveTimestamp() != null && !cloudCheck.lastSaveTimestamp().isBlank())
                    ? cloudCheck.lastSaveTimestamp()
                    : cloudCheck.timestamp();
            String saveSource = (cloudCheck.lastSaveSource() != null && !cloudCheck.lastSaveSource().isBlank())
                    ? cloudCheck.lastSaveSource()
                    : "save";
            adminGenLabel.setToolTipText("Cloud tuple verified | Last save (" + saveSource + "): "
                    + (saveTs != null && !saveTs.isBlank()
                    ? saveTs + " (" + LauncherApp.formatRelativeAge(saveTs) + ")"
                    : "unknown"));
            adminCloudLabel.setText("Cloud Provider: Backblaze B2 (" + (bucket != null ? bucket : "") + ") | Anti-Collision Active");
            adminCloudLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        } else if (cloudCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET) {
            adminGenLabel.setText("Active World Generation: #1.0 [Fresh Bucket] (Local Base: #" + localTuple.format() + ")");
            adminGenLabel.setForeground(ClusterTheme.COLOR_BLUE);
            adminGenLabel.setToolTipText("No remote manifest found; starting fresh generation");
            adminCloudLabel.setText("Cloud Provider: Backblaze B2 (" + (bucket != null ? bucket : "") + ") | Initializing");
            adminCloudLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        } else {
            adminGenLabel.setText("Active World Generation: [Error: " + cloudCheck.status() + "] (Local Base: #" + localTuple.format() + ")");
            adminGenLabel.setForeground(ClusterTheme.COLOR_ROSE);
            adminGenLabel.setToolTipText(cloudCheck.detailMessage());
            adminCloudLabel.setText("Cloud Error: " + cloudCheck.detailMessage());
            adminCloudLabel.setForeground(ClusterTheme.COLOR_ROSE);
        }
        if (adminCoreLabel != null) {
            PaperDownloader.CoreMetadata localCore = PaperDownloader.resolveEffectiveCoreMetadata(ctx.rootDir);
            String localSummary = localCore != null
                    ? (localCore.isOfficialPaper()
                            ? "Paper " + localCore.mcVersion() + " #" + localCore.paperBuild()
                            : "Custom JAR" + (localCore.mcVersion() != null && !localCore.mcVersion().isEmpty() ? " (" + localCore.mcVersion() + ")" : ""))
                    : "Not installed locally (downloads on boot)";
            String cloudSha = cloudCheck.coreSha256() != null ? cloudCheck.coreSha256() : "";
            String cloudVer = cloudCheck.mcVersion() != null ? cloudCheck.mcVersion() : "";
            if (!cloudSha.isEmpty()) {
                String cloudSummary = ("paper".equalsIgnoreCase(cloudCheck.coreSource()) && !cloudVer.isEmpty())
                        ? "Paper " + cloudVer + (cloudCheck.paperBuild() > 0 ? " #" + cloudCheck.paperBuild() : "")
                        : "Custom" + (!cloudVer.isEmpty() ? " (" + cloudVer + ")" : "");
                boolean matches = localCore != null && cloudSha.equalsIgnoreCase(localCore.coreSha256());
                String shortSha = cloudSha.substring(0, Math.min(8, cloudSha.length()));
                adminCoreLabel.setText("Server Core: Local [" + localSummary + "] | Cloud Pin [" + cloudSummary + ", sha:" + shortSha + "]");
                adminCoreLabel.setForeground(matches ? ClusterTheme.COLOR_EMERALD : ClusterTheme.COLOR_AMBER);
            } else {
                adminCoreLabel.setText("Server Core: Local [" + localSummary + "] | Cloud Pin: Unpinned (legacy manifest)");
                adminCoreLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
            }
        }
    }

    public void refreshAdminTabState() {
        generateAndDisplayInviteToken();
        if (ctx.lastCloudGenerationResult != null) {
            Path cfg = ctx.rootDir.resolve("config.json");
            String bucket = "";
            try {
                if (Files.exists(cfg)) {
                    bucket = ClusterUtils.extractJsonString(Files.readString(cfg), "b2_bucket");
                }
            } catch (Exception ignored) {}
            updateAdminLabels(ctx.lastCloudGenerationResult, bucket);
        } else {
            ctx.refreshCloudLockStatus(false);
        }
    }

    public void generateAndDisplayInviteToken() {
        Path activeRoot = ctx.rootDir;
        if (activeRoot == null) return;
        try {
            Path cfg = activeRoot.resolve("config.json");
            if (!Files.exists(cfg)) {
                adminInviteKeyField.setText("");
                if (settingsInviteTokenMirror != null) settingsInviteTokenMirror.accept("");
                return;
            }
            String json = Files.readString(cfg);
            String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
            String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
            String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
            if (bucket == null || bucket.isEmpty() || keyId == null || keyId.isEmpty() || appKey == null || appKey.isEmpty()) {
                adminInviteKeyField.setText("");
                if (settingsInviteTokenMirror != null) settingsInviteTokenMirror.accept("");
                return;
            }
            int stale = ClusterUtils.extractJsonInt(json, "stale_timeout_minutes", 12);
            String bw = ClusterUtils.extractJsonString(json, "b2_bandwidth_limit");
            if (bw == null || bw.isEmpty()) bw = "10M";

            String domain = ClusterUtils.extractJsonString(json, "domain");
            if (domain == null || domain.isEmpty()) {
                domain = ClusterUtils.extractJsonString(json, "server_address");
            }
            if (domain == null || domain.isEmpty()) {
                domain = ClusterUtils.extractJsonString(json, "playit_address");
            }
            String tokenVal = ClusterUtils.extractJsonString(json, "token");

            ClusterToken.ClusterConfig config = new ClusterToken.ClusterConfig(bucket, keyId, appKey, stale, bw, domain, tokenVal);
            String token = ClusterToken.encode(config);
            adminInviteKeyField.setText(token);
            if (settingsInviteTokenMirror != null) {
                settingsInviteTokenMirror.accept(token);
            }
            if (domain == null || domain.isEmpty()) {
                final String finalBw = bw;
                ctx.workerPool.submit(() -> {
                    String resolvedDomain = PlayitService.resolvePlayitAddressFromToml(activeRoot);
                    if (resolvedDomain != null && !resolvedDomain.isBlank()) {
                        ClusterUtils.saveServerAddressToConfig(activeRoot, resolvedDomain);
                        if (activeRoot.equals(ctx.rootDir)) {
                            String enrichedToken = ClusterToken.encode(new ClusterToken.ClusterConfig(
                                    bucket, keyId, appKey, stale, finalBw, resolvedDomain, tokenVal));
                            SwingUtilities.invokeLater(() -> {
                                if (activeRoot.equals(ctx.rootDir)) {
                                    adminInviteKeyField.setText(enrichedToken);
                                    if (settingsInviteTokenMirror != null) {
                                        settingsInviteTokenMirror.accept(enrichedToken);
                                    }
                                }
                            });
                        }
                    }
                });
            }
        } catch (Exception ignored) {}
    }

    public void updateTestLogControls() {
        if (testLogToggleBtn == null || testLogStatusLabel == null) return;
        boolean active = RuntimeLogger.isTestLogActive();
        if (active) {
            Path activeFile = RuntimeLogger.getActiveTestLogFile();
            String fileName = activeFile != null ? activeFile.getFileName().toString() : "test.log";
            String title = RuntimeLogger.getActiveTestLogTitle();
            testLogStatusLabel.setText("● Test Log: " + fileName);
            testLogStatusLabel.setToolTipText("Title: " + (title != null ? title : "") + " (" + activeFile + ")");
            testLogStatusLabel.setVisible(true);
            testLogToggleBtn.setText("End Test Log");
            testLogToggleBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
            testLogToggleBtn.setForeground(Color.WHITE);
            testLogToggleBtn.setToolTipText("Close '" + fileName + "' and return to " + RuntimeLogger.getMainLogFile());
        } else {
            testLogStatusLabel.setText("");
            testLogStatusLabel.setVisible(false);
            testLogToggleBtn.setText("Start Test Log");
            testLogToggleBtn.setBackgroundColor(ClusterTheme.COLOR_BG_CARD);
            testLogToggleBtn.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
            testLogToggleBtn.setToolTipText("Start a dedicated titled log file in " + RuntimeLogger.getGlobalLogsDirectory() + " for isolated break testing");
        }
    }

    private void openGlobalLogsDirectory() {
        Path logsDir = RuntimeLogger.getGlobalLogsDirectory();
        try {
            Files.createDirectories(logsDir);
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(logsDir.toFile());
                return;
            }
        } catch (IOException | UnsupportedOperationException ignored) {}
        ClusterTheme.copyToClipboard(logsDir.toString());
        JOptionPane.showMessageDialog(ctx.frame,
                "Orchestrator logs directory copied to clipboard:\n" + logsDir,
                "Orchestrator Logs Folder", JOptionPane.INFORMATION_MESSAGE);
    }

    private void toggleTestLogSession() {
        Path activeRoot = ctx.rootDir;
        if (RuntimeLogger.isTestLogActive()) {
            Path ended = RuntimeLogger.endTestLog(activeRoot);
            updateTestLogControls();
            if (ended != null) {
                ctx.appendConsoleLog("[Test Log] Ended '" + ended.getFileName() + "'; resumed " + RuntimeLogger.getMainLogFile() + ".");
            }
            return;
        }
        String rawTitle = JOptionPane.showInputDialog(ctx.frame,
                "Enter a title for this break-test log file\n(e.g., Simultaneous Start Race 1):",
                "Start Dedicated Test Log",
                JOptionPane.PLAIN_MESSAGE);
        if (rawTitle == null) return;
        String trimmed = rawTitle.trim();
        if (trimmed.isEmpty()) {
            JOptionPane.showMessageDialog(ctx.frame,
                    "Please enter a non-empty test title.",
                    "Test Log Title Required", JOptionPane.WARNING_MESSAGE);
            return;
        }
        Path started = RuntimeLogger.startTestLog(activeRoot, trimmed, new RuntimeLogger.TestLogContext(
                ClusterManifest.readLocalGeneration(activeRoot),
                ClusterUtils.isWorldEmpty(activeRoot),
                ServerKiller.hasDivergentMarker(activeRoot),
                EmergencyModeFileState.isMarkerActive(activeRoot),
                Files.exists(activeRoot.resolve(".server_active.lock"))));
        updateTestLogControls();
        if (started != null) {
            CloudGenerationResult cached = ctx.lastCloudGenerationResult;
            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "gui.test.context",
                    "serverRunning=" + ctx.isServerRunning
                            + ", cachedCloudStatus=" + (cached != null ? cached.status() : "none")
                            + ", cachedCloudGeneration=" + (cached != null ? cached.generation() : -1)
                            + ", cachedMinVersion=" + (cached != null && cached.minOrchestratorVersion() != null ? cached.minOrchestratorVersion() : "none"));
            ctx.appendConsoleLog("[Test Log] Recording '" + trimmed + "' -> " + started);
        }
    }

    private void handleRemoteStopRequest() {
        Path activeRoot = ctx.rootDir;
        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "ui.prompt.shown", "dialog=remote_stop_reason");
        String reason = JOptionPane.showInputDialog(ctx.frame, "Enter reason for remote stop request:", "Host Maintenance");
        if (reason == null || reason.isBlank()) {
            RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "ui.prompt.choice",
                    "dialog=remote_stop_reason, choice=CANCEL");
            return;
        }
        RuntimeLogger.logRuntimeEvent(activeRoot, "INFO", "ui.prompt.choice",
                "dialog=remote_stop_reason, choice=SUBMIT");

        ctx.appendConsoleLog("[REMOTE STOP] Dispatching remote stop signal to cloud...");
        ctx.workerPool.submit(() -> {
            try {
                Path cfg = activeRoot.resolve("config.json");
                String json = Files.readString(cfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String rclone = ctx.ensureAndFindRclone(activeRoot);
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);

                boolean dispatched = RemoteStopService.dispatchRemoteStop(
                        activeRoot, rclone, b2Target, ClusterUtils.getHostName(), reason);
                ctx.appendConsoleLog(dispatched
                        ? "[REMOTE STOP] Stop signal published to B2. Host will shut down in 30 seconds."
                        : "[ERROR] Remote stop signal could not be verified as published. See the runtime log for details.");
                ctx.invalidateCloudCache();
                ctx.refreshCloudLockStatus(true);
            } catch (Exception ex) {
                RuntimeLogger.logRuntimeEvent(activeRoot, "ERROR", "remote_stop.dispatch.error",
                        "reason=" + RuntimeLogger.quoteRuntimeLogField(ex.getMessage()));
                ctx.appendConsoleLog("[ERROR] Failed to send remote stop: " + ex.getMessage());
            }
        });
    }

    private void handleEmergencyUnlockRequest() {
        Path activeRoot = ctx.rootDir;
        if (ctx.isServerRunning) {
            JOptionPane.showMessageDialog(ctx.frame,
                    "This machine is currently running a Minecraft server session.\nStop the server cleanly instead of Force Unlocking.",
                    "Force Unlock Blocked", JOptionPane.WARNING_MESSAGE);
            return;
        }

        ctx.appendConsoleLog("[UNLOCK] Running Guarded Force Unlock preflight (live ping + cloud lock + manifest)...");
        ctx.workerPool.submit(() -> {
            try {
                Path cfg = activeRoot.resolve("config.json");
                if (!Files.exists(cfg)) {
                    Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
                    ctx.appendConsoleLog("[UNLOCK] No config.json found; cleared local lock file only.");
                    return;
                }
                String json = Files.readString(cfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                if (bucket == null || bucket.isBlank() || keyId == null || keyId.isBlank() || appKey == null || appKey.isBlank()) {
                    Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
                    ctx.appendConsoleLog("[UNLOCK] B2 is not configured; cleared local lock file.");
                    ctx.invalidateCloudCache();
                    ctx.refreshCloudLockStatus(true);
                    return;
                }

                // 1. Live Server Ping Guard before allowing Force Unlock
                String addr = LauncherApp.resolveServerAddressForChecks(activeRoot, json);
                if (addr != null && !addr.isBlank()) {
                    PingResult pr = MinecraftServerPinger.pingMinecraftServer(addr);
                    if (pr.isOnline) {
                        RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "lock.force_unlock.blocked_live_server",
                                "address=" + addr + ", players=" + pr.onlinePlayers + "/" + pr.maxPlayers);
                        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                                "Force Unlock BLOCKED!\n\n"
                                        + "The server & Playit tunnel (" + addr + ") are currently LIVE ("
                                        + pr.onlinePlayers + "/" + pr.maxPlayers + " players online).\n"
                                        + "Do not Force Unlock while another host is still running. Ask the hoster to stop cleanly or use Remote Stop.",
                                "Live Server Detected", JOptionPane.ERROR_MESSAGE));
                        ctx.appendConsoleLog("[UNLOCK BLOCKED] Server at " + addr + " is LIVE (" + pr.onlinePlayers + "/" + pr.maxPlayers + " online).");
                        return;
                    }
                }

                String rclone = ctx.ensureAndFindRclone(activeRoot);
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);

                // 2. Strict preflight check on BOTH cluster.lock AND manifest.json
                CloudLockManager.ForceUnlockPreflight preflight = CloudLockManager.prepareForceUnlock(activeRoot, rclone, b2Target);
                if (preflight.status() == CloudLockManager.ForceUnlockPreflight.Status.ALREADY_FREE) {
                    Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
                    ctx.appendConsoleLog("[UNLOCK] " + preflight.detailMessage());
                    ctx.invalidateCloudCache();
                    ctx.refreshCloudLockStatus(true);
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                            preflight.detailMessage(), "Cluster Lock Already Free", JOptionPane.INFORMATION_MESSAGE));
                    return;
                }
                if (preflight.status() == CloudLockManager.ForceUnlockPreflight.Status.BLOCKED) {
                    RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "lock.force_unlock.preflight_blocked",
                            "reason=" + RuntimeLogger.quoteRuntimeLogField(preflight.detailMessage()));
                    ctx.appendConsoleLog("[UNLOCK BLOCKED] " + preflight.detailMessage());
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                            "Guarded Force Unlock BLOCKED.\n\n" + preflight.detailMessage()
                                    + "\n\nCloud locks are never wiped when lock or manifest metadata cannot be verified.",
                            "Force Unlock Blocked", JOptionPane.WARNING_MESSAGE));
                    return;
                }

                CloudLockInspection li = preflight.lockInspection();
                CloudGenerationResult mf = preflight.manifestResult();
                String snapshotTs = (mf.lastSaveTimestamp() != null && !mf.lastSaveTimestamp().isBlank())
                        ? mf.lastSaveTimestamp()
                        : mf.timestamp();
                String snapshotSource = (mf.lastSaveSource() != null && !mf.lastSaveSource().isBlank())
                        ? mf.lastSaveSource()
                        : "save";
                String lockDetail = li.emergency()
                        ? "Persistent EMERGENCY RESERVATION (Quota resets: " + li.quotaResetAt() + ")\n"
                                + "Warning: Unless the emergency hoster abandoned recovery, let them push after quota resets!"
                        : "Last Heartbeat: " + li.timestamp() + " (" + LauncherApp.formatRelativeAge(li.timestamp()) + ")";

                String promptMsg = "GUARDED FORCE UNLOCK WARNING\n\n"
                        + "Current Lock Holder : " + li.host() + "\n"
                        + lockDetail + "\n\n"
                        + "Last Cloud Snapshot : Gen #" + mf.worldTuple().format() + " (" + snapshotSource + ")\n"
                        + "Snapshot Age        : " + (snapshotTs != null && !snapshotTs.isBlank()
                                ? snapshotTs + " (" + LauncherApp.formatRelativeAge(snapshotTs) + ")"
                                : "unknown") + "\n\n"
                        + "DATA-LOSS RISK: Gameplay on '" + li.host() + "' after Gen #" + mf.worldTuple().format()
                        + " is NOT in Backblaze B2 and may be permanently lost if you take over.\n\n"
                        + "ZOMBIE PLAYIT CHECK: Confirm '" + li.host() + "'s PC and Playit tunnel process are completely closed.\n\n"
                        + "Proceed with Force Unlock?";

                SwingUtilities.invokeLater(() -> {
                    RuntimeLogger.logRuntimeEvent(activeRoot, "WARN", "ui.prompt.shown", "dialog=force_unlock_confirm");
                    int confirm = JOptionPane.showConfirmDialog(ctx.frame, promptMsg,
                            "Confirm Guarded Force Unlock", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                    RuntimeLogger.logRuntimeEvent(activeRoot, confirm == JOptionPane.YES_OPTION ? "WARN" : "INFO",
                            "ui.prompt.choice",
                            "dialog=force_unlock_confirm, choice=" + (confirm == JOptionPane.YES_OPTION ? "YES" : "NO"));
                    if (confirm != JOptionPane.YES_OPTION) {
                        ctx.appendConsoleLog("[UNLOCK] Force Unlock cancelled by operator.");
                        return;
                    }

                    // 3. Revalidate both lock & manifest immediately before tombstone write
                    ctx.workerPool.submit(() -> {
                        try {
                            CloudLockManager.ForceUnlockExecutionResult exec =
                                    CloudLockManager.executeGuardedForceUnlock(activeRoot, rclone, b2Target, preflight);
                            if (exec.alreadyFree()) {
                                Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
                                ctx.appendConsoleLog("[UNLOCK] " + exec.detailMessage());
                                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                                        exec.detailMessage(), "Cluster Lock Already Free", JOptionPane.INFORMATION_MESSAGE));
                            } else if (!exec.unlocked()) {
                                ctx.appendConsoleLog("[UNLOCK ABORTED] " + exec.detailMessage());
                                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                                        "Force Unlock was ABORTED during pre-write revalidation:\n\n" + exec.detailMessage(),
                                        "Force Unlock Aborted", JOptionPane.WARNING_MESSAGE));
                            } else {
                                Files.deleteIfExists(activeRoot.resolve(".server_active.lock"));
                                String localLockId = ClusterSessionState.inspect(activeRoot).session().activeLockId();
                                final boolean recoveryPreserved;
                                if (EmergencyModeFileState.isMarkerActive(activeRoot)
                                        || (!localLockId.isBlank() && localLockId.equals(li.lockId()))) {
                                    boolean worldEmpty = ClusterUtils.isWorldEmpty(activeRoot);
                                    recoveryPreserved = worldEmpty || ServerKiller.preserveLocalWorldAsRecovery(activeRoot) != null;
                                    ClusterSessionState.markSupersededByForceUnlock(activeRoot);
                                    EmergencyHosting.clearEmergencyMode(activeRoot);
                                } else {
                                    recoveryPreserved = true;
                                }
                                RemoteStopService.cancelRemoteStop(activeRoot, rclone, b2Target);
                                String preserveMsg = recoveryPreserved
                                        ? "All pre-existing world/local states were preserved."
                                        : "Warning: automatic recovery copy into backups/ failed, but your original world remains in world/.";
                                ctx.appendConsoleLog("[UNLOCK] Cluster lock forcefully released and verified. " + preserveMsg);
                                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                                        "Cloud lock forcefully released and verified.\n" + preserveMsg,
                                        "Force Unlock Complete",
                                        recoveryPreserved ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE));
                            }
                            ctx.invalidateCloudCache();
                            ctx.refreshCloudLockStatus(true);
                        } catch (Exception ex) {
                            RuntimeLogger.logRuntimeEvent(activeRoot, "ERROR", "lock.force_unlock.error",
                                    "reason=" + RuntimeLogger.quoteRuntimeLogField(ex.getMessage()));
                            ctx.appendConsoleLog("[ERROR] Unlock failed: " + ex.getMessage());
                        }
                    });
                });
            } catch (Exception ex) {
                RuntimeLogger.logRuntimeEvent(activeRoot, "ERROR", "lock.force_unlock.error",
                        "reason=" + RuntimeLogger.quoteRuntimeLogField(ex.getMessage()));
                ctx.appendConsoleLog("[ERROR] Unlock preflight failed: " + ex.getMessage());
            }
        });
    }

    private void handlePublishAdminDistribution(ModernButton btn) {
        if (ctx.isServerRunning || ctx.isServerStopping || ctx.emergencyPushInProgress.get()) {
            JOptionPane.showMessageDialog(ctx.frame,
                    "Stop the active server session or pending push before publishing an admin distribution.",
                    "Publish Blocked", JOptionPane.WARNING_MESSAGE);
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(ctx.frame,
                "This will upload your local plugins/, server.properties, spigot/bukkit configs,\n" +
                "and runtime binaries to the cluster cloud distribution.\n\n" +
                "All co-hosts will automatically synchronize these files prior to their next boot.\n\n" +
                "Proceed with Cloud Synchronization?",
                "Publish Runtime & Configurations", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) return;

        btn.setEnabled(false);
        btn.setText("SYNCING...");
        ctx.appendConsoleLog("[CLOUD SYNC] Starting administrative distribution push to Backblaze B2...");
        Path activeRoot = ctx.rootDir;

        ctx.workerPool.submit(() -> {
            try {
                Path cfg = activeRoot.resolve("config.json");
                if (!Files.exists(cfg)) {
                    ctx.appendConsoleLog("[ERROR] config.json missing. Cannot determine cluster target.");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("SYNC CONFIGS & PLUGINS");
                        btn.setEnabled(true);
                    });
                    return;
                }
                String json = Files.readString(cfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String rclone = ctx.ensureAndFindRclone(activeRoot);
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);

                boolean published = CloudSyncService.publishAdminUpdate(activeRoot, rclone, b2Target);
                if (published) {
                    ctx.appendConsoleLog("[CLOUD SYNC] Successfully published runtime configurations & plugins to B2!");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("SYNCED!");
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Server configurations and plugins were published to the cloud successfully!\nAll co-hosts will automatically receive them on their next session.",
                                "Cloud Sync Complete", JOptionPane.INFORMATION_MESSAGE);
                        Timer t = new Timer(2000, ev -> {
                            btn.setText("SYNC CONFIGS & PLUGINS");
                            btn.setEnabled(true);
                        });
                        t.setRepeats(false);
                        t.start();
                    });
                } else {
                    ctx.appendConsoleLog("[ERROR] Cloud sync failed: Distribution copy or cloud manifest update rejected.");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("RETRY SYNC");
                        btn.setEnabled(true);
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Failed to publish distribution to Backblaze B2.\nPlease verify network connectivity and cloud permissions.",
                                "Cloud Sync Error", JOptionPane.ERROR_MESSAGE);
                    });
                }
            } catch (Exception ex) {
                ctx.appendConsoleLog("[ERROR] Cloud sync failed: " + ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    btn.setText("RETRY SYNC");
                    btn.setEnabled(true);
                    JOptionPane.showMessageDialog(ctx.frame, "Failed to publish distribution:\n" + ex.getMessage(),
                            "Sync Error", JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private void handleCleanStorage(ModernButton btn) {
        int confirm = JOptionPane.showConfirmDialog(ctx.frame,
                "This will purge all hidden and superseded chunk revisions from Backblaze B2.\n" +
                "The current live save state and world files remain completely safe and untouched.\n\n" +
                "Proceed with Cloud Storage Cleanup?",
                "Purge Dead Revisions", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) return;

        btn.setEnabled(false);
        btn.setText("CLEANING...");
        ctx.appendConsoleLog("[B2 MAINTENANCE] Starting storage cleanup on Backblaze B2...");
        Path activeRoot = ctx.rootDir;

        ctx.workerPool.submit(() -> {
            try {
                Path cfg = activeRoot.resolve("config.json");
                if (!Files.exists(cfg)) {
                    ctx.appendConsoleLog("[ERROR] config.json missing. Cannot determine cluster target.");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("CLEAN CLOUD STORAGE");
                        btn.setEnabled(true);
                    });
                    return;
                }
                String json = Files.readString(cfg);
                String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                String rclone = ctx.ensureAndFindRclone(activeRoot);
                String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);

                CommandResult res = CloudSyncService.purgeDeadRevisions(activeRoot, rclone, b2Target);
                if (res.exitCode() == 0) {
                    ctx.appendConsoleLog("[B2 MAINTENANCE] Bucket cleaned successfully! Dead revisions purged.");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("CLEANED!");
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Storage cleanup complete!\nAll hidden chunk revisions have been purged while preserving the latest save.",
                                "Storage Cleaned", JOptionPane.INFORMATION_MESSAGE);
                        Timer t = new Timer(2000, ev -> {
                            btn.setText("CLEAN CLOUD STORAGE");
                            btn.setEnabled(true);
                        });
                        t.setRepeats(false);
                        t.start();
                    });
                } else {
                    ctx.appendConsoleLog("[ERROR] Cleanup failed (code " + res.exitCode() + "): " + res.stderr());
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("RETRY CLEAN");
                        btn.setEnabled(true);
                    });
                }
            } catch (Exception ex) {
                ctx.appendConsoleLog("[ERROR] Cleanup failed: " + ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    btn.setText("RETRY CLEAN");
                    btn.setEnabled(true);
                });
            }
        });
    }
}
