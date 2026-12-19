package com.cluster.ui.panel;

import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cluster.ClusterRegistry;
import com.cluster.server.PingResult;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.component.ModernCard;
import com.cluster.ui.component.VerticalDivider;
import com.cluster.util.ClusterUtils;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.ActionListener;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.function.Consumer;

/**
 * Primary Dashboard tab: cluster switcher, telemetry radar strip, server start/stop control,
 * RAM allocation slider, milestone stepper, live console, and status/update banners.
 */
public final class DashboardPanel {

    private final GuiContext ctx;
    private Runnable manualRefreshHandler = () -> {};
    private Runnable emergencyPushHandler = () -> {};

    private JComboBox<ClusterRegistry.ClusterProfile> clusterSelector;
    private ActionListener clusterSelectorListener;
    private JLabel hostSubtitle;

    private JLabel statusBadge;
    private JLabel playerRadarBadge;
    private JLabel latencyRadarBadge;
    private JComponent telemetryDiv1;
    private JComponent telemetryDiv2;
    private ModernButton refreshBtn;

    private JTextField ipAddressField;
    private ModernButton copyIpBtn;
    private JSlider ramSlider;
    private JLabel ramValueLabel;
    private JLabel ramSystemInfoLabel;
    private ModernButton primaryActionBtn;

    private JPanel stepperPanel;
    private JLabel[] stepperLabels;
    private JProgressBar stepperProgressBar;

    private JTextArea liveConsoleArea;
    private JTextField commandInputField;
    private ModernButton sendCommandBtn;

    private JPanel updateBanner;
    private JLabel updateBannerText;
    private ModernButton updateDownloadBtn;
    private JPanel dashboardBottomBanners;
    private JPanel emergencyPushBanner;
    private JLabel emergencyPushBannerText;
    private ModernButton emergencyPushBtn;
    private ModernCard unconfiguredBanner;
    private ModernCard java25Banner;
    private volatile boolean updatingRamProgrammatically = false;
    private final JPanel rootPanel;

    public DashboardPanel(GuiContext ctx) {
        this.ctx = ctx;
        this.rootPanel = buildDashboardTab();
        syncRamFromConfig();
    }

    public JPanel getPanel() {
        return rootPanel;
    }

    public void setManualRefreshHandler(Runnable handler) {
        this.manualRefreshHandler = handler != null ? handler : () -> {};
    }

    public void setEmergencyPushHandler(Runnable handler) {
        this.emergencyPushHandler = handler != null ? handler : () -> {};
    }

    public int getSelectedRamGb() {
        return ramSlider != null ? ramSlider.getValue() : 6;
    }

    public String getSelectedClusterName() {
        Object sel = clusterSelector != null ? clusterSelector.getSelectedItem() : null;
        return sel != null ? sel.toString() : "Current Cluster";
    }

    public void setClusterSelectorEnabled(boolean enabled) {
        if (clusterSelector != null) {
            clusterSelector.setEnabled(enabled);
        }
    }

    public static final String UNASSIGNED_ADDRESS_PLACEHOLDER = "Not assigned yet";

    public static boolean isConfiguredAddress(String address) {
        if (address == null) return false;
        String trimmed = address.trim();
        return !trimmed.isEmpty()
                && !"Connecting...".equals(trimmed)
                && !"Resolving...".equals(trimmed)
                && !UNASSIGNED_ADDRESS_PLACEHOLDER.equals(trimmed);
    }

    public void setIpAddress(String address) {
        if (ipAddressField == null) return;
        boolean configured = isConfiguredAddress(address);
        ipAddressField.setText(configured ? address.trim() : UNASSIGNED_ADDRESS_PLACEHOLDER);
        if (copyIpBtn != null) {
            copyIpBtn.setEnabled(configured);
        }
    }

    public String getIpAddressText() {
        return ipAddressField != null ? ipAddressField.getText() : "";
    }

    public boolean isCopyIpEnabled() {
        return copyIpBtn != null && copyIpBtn.isEnabled();
    }

    public void setJava25BannerVisible(boolean visible) {
        if (java25Banner != null) {
            java25Banner.setVisible(visible);
        }
    }

    public void setUnconfiguredBannerVisible(boolean visible) {
        if (unconfiguredBanner != null) {
            unconfiguredBanner.setVisible(visible);
        }
    }

    public void updateHostSubtitle() {
        if (hostSubtitle != null && ctx.rootDir != null) {
            hostSubtitle.setText("Host: " + ClusterUtils.getHostName() + " | Local Storage: " + ctx.rootDir.toString());
        }
    }

    public void setRefreshButtonState(boolean enabled, String text) {
        if (refreshBtn != null) {
            refreshBtn.setEnabled(enabled);
            refreshBtn.setText(text);
        }
    }

    public void setStatusBadge(String text, Color color, String tooltip) {
        if (statusBadge != null) {
            statusBadge.setText(text);
            statusBadge.setForeground(color);
            statusBadge.setToolTipText(tooltip);
        }
    }

    public String getStatusBadgeText() {
        return statusBadge != null ? statusBadge.getText() : null;
    }

    public Color getStatusBadgeColor() {
        return statusBadge != null ? statusBadge.getForeground() : null;
    }

    public String getStatusBadgeTooltip() {
        return statusBadge != null ? statusBadge.getToolTipText() : null;
    }

    public void showRadarSaving() {
        SwingUtilities.invokeLater(() -> {
            if (!ctx.isServerStopping) return;
            if (playerRadarBadge != null) {
                playerRadarBadge.setText("Saving...");
                playerRadarBadge.setForeground(ClusterTheme.COLOR_AMBER);
                playerRadarBadge.setToolTipText("Server shutdown and final world backup/cloud sync are in progress.");
            }
            if (latencyRadarBadge != null) latencyRadarBadge.setVisible(false);
            if (telemetryDiv2 != null) telemetryDiv2.setVisible(false);
        });
    }

    public void showRadarOffline(String tooltip) {
        if (playerRadarBadge != null) {
            playerRadarBadge.setText("Offline");
            playerRadarBadge.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
            playerRadarBadge.setToolTipText(tooltip);
        }
        if (latencyRadarBadge != null) latencyRadarBadge.setVisible(false);
        if (telemetryDiv2 != null) telemetryDiv2.setVisible(false);
    }

    public void showRadarStarting() {
        if (playerRadarBadge != null) {
            playerRadarBadge.setText("Starting...");
            playerRadarBadge.setForeground(ClusterTheme.COLOR_AMBER);
            playerRadarBadge.setToolTipText("Server process is initializing, awaiting port 25565 bind...");
        }
        if (latencyRadarBadge != null) latencyRadarBadge.setVisible(false);
        if (telemetryDiv2 != null) telemetryDiv2.setVisible(false);
    }

    public void showRadarOnline(PingResult pr, String targetAddr) {
        if (playerRadarBadge != null) {
            playerRadarBadge.setText(String.format("%d / %d Online", pr.onlinePlayers, pr.maxPlayers));
            playerRadarBadge.setForeground(ClusterTheme.COLOR_EMERALD);

            String displayAddr = ctx.isServerRunning ? "127.0.0.1:25565 (Local Host)" : targetAddr;
            StringBuilder tip = new StringBuilder("<html>");
            tip.append("<b>Minecraft Server Online</b><br>");
            tip.append("<b>Endpoint:</b> ").append(ClusterTheme.escapeHtml(displayAddr)).append("<br>");
            tip.append("<b>Latency:</b> ").append(pr.latencyMs).append(" ms<br>");
            tip.append("<b>Players:</b> ").append(pr.onlinePlayers).append(" / ").append(pr.maxPlayers);
            if (pr.playerSample != null && !pr.playerSample.isEmpty()) {
                tip.append("<br><br><b>Connected Players:</b><br>");
                for (String p : pr.playerSample) {
                    tip.append("• ").append(ClusterTheme.escapeHtml(p)).append("<br>");
                }
            }
            tip.append("</html>");
            playerRadarBadge.setToolTipText(tip.toString());
        }
        if (latencyRadarBadge != null) {
            latencyRadarBadge.setText(String.format("%d ms", pr.latencyMs));
            if (pr.latencyMs < 75) {
                latencyRadarBadge.setForeground(ClusterTheme.COLOR_EMERALD);
            } else if (pr.latencyMs < 180) {
                latencyRadarBadge.setForeground(ClusterTheme.COLOR_AMBER);
            } else {
                latencyRadarBadge.setForeground(ClusterTheme.COLOR_ROSE);
            }
            latencyRadarBadge.setToolTipText("Roundtrip ping to Minecraft server: " + pr.latencyMs + " ms");
            latencyRadarBadge.setVisible(true);
        }
        if (telemetryDiv2 != null) {
            telemetryDiv2.setVisible(true);
        }
    }

    public void showUpdateNoticeBanner(String text) {
        if (updateBannerText != null && updateBanner != null) {
            updateBannerText.setText(text);
            updateBanner.setVisible(true);
            refreshBottomBannerLayout();
        }
    }

    public void bindUpdateDownloadAction(Consumer<ModernButton> onClick) {
        if (updateDownloadBtn != null) {
            updateDownloadBtn.addActionListener(e -> onClick.accept(updateDownloadBtn));
        }
    }

    public void setPrimaryActionStarting() {
        if (primaryActionBtn != null) {
            primaryActionBtn.setText("IGNITING ENGINE...");
            primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
            primaryActionBtn.setEnabled(false);
        }
    }

    public void setPrimaryActionLeaseLost() {
        if (primaryActionBtn != null) {
            primaryActionBtn.setText("LEASE LOST - STOPPING...");
            primaryActionBtn.setEnabled(false);
        }
    }

    public void setPrimaryActionShuttingDown() {
        if (primaryActionBtn != null) {
            primaryActionBtn.setText("SHUTTING DOWN...");
            primaryActionBtn.setEnabled(false);
        }
    }

    public void setPrimaryActionBootingSession() {
        if (ctx.isServerStopping) return;
        if (primaryActionBtn != null) {
            primaryActionBtn.setText("■  STOP SERVER (BOOTING)");
            primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
            primaryActionBtn.setEnabled(true);
        }
        if (statusBadge != null) {
            boolean em = EmergencyModeFileState.isMarkerActive(ctx.rootDir);
            statusBadge.setText(em ? "● Booting PaperMC (Emergency)" : "● Booting PaperMC...");
            statusBadge.setForeground(ClusterTheme.COLOR_AMBER);
        }
    }

    public void setPrimaryActionOnlineSession() {
        if (ctx.isServerStopping) return;
        if (primaryActionBtn != null) {
            primaryActionBtn.setText("■  SAFE SHUTDOWN & CLOUD PUSH");
            primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_ROSE);
            primaryActionBtn.setEnabled(true);
        }
        if (statusBadge != null) {
            boolean em = EmergencyModeFileState.isMarkerActive(ctx.rootDir);
            statusBadge.setText(em ? "● Hosting (Emergency Mode)" : "● Hosting Session (Local)");
            statusBadge.setForeground(em ? ClusterTheme.COLOR_AMBER : ClusterTheme.COLOR_BLUE);
        }
    }

    private JPanel buildDashboardTab() {
        JPanel dashboard = new JPanel(new BorderLayout(0, 12));
        dashboard.setBackground(ClusterTheme.COLOR_BG_DARK);
        dashboard.setBorder(new EmptyBorder(16, 22, 16, 22));

        JPanel subHeader = new JPanel(new BorderLayout(10, 0));
        subHeader.setOpaque(false);

        JPanel hostInfo = new JPanel(new GridLayout(2, 1, 0, 4));
        hostInfo.setOpaque(false);

        JPanel clusterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        clusterRow.setOpaque(false);

        clusterSelector = new JComboBox<>();
        clusterSelector.setFont(new Font("Segoe UI", Font.BOLD, 14));
        clusterSelector.setPreferredSize(new Dimension(280, 32));
        ClusterTheme.styleDarkComboBox(clusterSelector);

        clusterSelectorListener = e -> onClusterSelected();
        refreshClusterSelectorItems();

        ModernButton addClusterBtn = new ModernButton("+", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 14, 4);
        addClusterBtn.setToolTipText("Create, Join, or Import a Cluster");
        addClusterBtn.setPreferredSize(new Dimension(36, 32));
        addClusterBtn.addActionListener(e -> ctx.showOnboardingView());

        clusterRow.add(clusterSelector);
        clusterRow.add(addClusterBtn);

        hostSubtitle = new JLabel("Host: " + ClusterUtils.getHostName() + " | Local Storage: " + ctx.rootDir.toString());
        hostSubtitle.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        hostSubtitle.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        hostInfo.add(clusterRow);
        hostInfo.add(hostSubtitle);

        JPanel telemetryWrapper = new JPanel(new GridLayout(2, 1, 0, 4));
        telemetryWrapper.setOpaque(false);

        JPanel telemetryBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 12, 0));
        telemetryBar.setOpaque(false);

        statusBadge = new JLabel("● Checking Cluster Availability...");
        statusBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        statusBadge.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        telemetryDiv1 = new VerticalDivider(14);

        playerRadarBadge = new JLabel("Offline");
        playerRadarBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        playerRadarBadge.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        playerRadarBadge.setToolTipText("Probing server status...");

        telemetryDiv2 = new VerticalDivider(14);
        telemetryDiv2.setVisible(false);

        latencyRadarBadge = new JLabel("-- ms");
        latencyRadarBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        latencyRadarBadge.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        latencyRadarBadge.setVisible(false);

        refreshBtn = new ModernButton("Refresh", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        refreshBtn.setPreferredSize(new Dimension(74, 28));
        refreshBtn.addActionListener(e -> manualRefreshHandler.run());

        telemetryBar.add(statusBadge);
        telemetryBar.add(telemetryDiv1);
        telemetryBar.add(playerRadarBadge);
        telemetryBar.add(telemetryDiv2);
        telemetryBar.add(latencyRadarBadge);
        telemetryBar.add(refreshBtn);

        JPanel emptySpacer = new JPanel();
        emptySpacer.setOpaque(false);

        telemetryWrapper.add(telemetryBar);
        telemetryWrapper.add(emptySpacer);

        subHeader.add(hostInfo, BorderLayout.WEST);
        subHeader.add(telemetryWrapper, BorderLayout.EAST);

        JPanel center = new JPanel(new BorderLayout(0, 12));
        center.setOpaque(false);

        ModernCard controlCard = new ModernCard();
        controlCard.setLayout(new BorderLayout(20, 12));
        controlCard.setBorder(new EmptyBorder(16, 20, 16, 20));

        primaryActionBtn = new ModernButton("▶  START CLUSTER SERVER", ClusterTheme.COLOR_EMERALD, Color.WHITE, 15, 12);
        primaryActionBtn.setPreferredSize(new Dimension(320, 60));
        primaryActionBtn.addActionListener(e -> toggleServerAction());

        JPanel ramBlock = new JPanel(new BorderLayout(0, 6));
        ramBlock.setOpaque(false);

        int totalSysRam = detectTotalPhysicalRamGb();
        int maxSlider = Math.max(4, totalSysRam - 3);
        int defaultRam = Math.min(8, Math.max(2, totalSysRam / 2));

        ramValueLabel = new JLabel("Memory Allocation: " + defaultRam + " GB RAM");
        ramValueLabel.setFont(new Font("Segoe UI", Font.BOLD, 13));
        ramValueLabel.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        ramSystemInfoLabel = new JLabel("System Memory: " + totalSysRam + " GB Total | Recommended: 6 GB - 12 GB");
        ramSystemInfoLabel.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        ramSystemInfoLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        ramSlider = new JSlider(2, maxSlider, defaultRam);
        ramSlider.setOpaque(false);
        ramSlider.setMajorTickSpacing(2);
        ramSlider.setPaintTicks(true);
        ramSlider.addChangeListener(e -> {
            int val = ramSlider.getValue();
            ramValueLabel.setText("Memory Allocation: " + val + " GB RAM");
            if (!updatingRamProgrammatically && !ramSlider.getValueIsAdjusting()) {
                persistConfigRam(val + "G");
            }
        });

        JPanel ramLabelsStack = new JPanel(new GridLayout(2, 1, 0, 2));
        ramLabelsStack.setOpaque(false);
        ramLabelsStack.add(ramValueLabel);
        ramLabelsStack.add(ramSystemInfoLabel);

        ramBlock.add(ramLabelsStack, BorderLayout.NORTH);
        ramBlock.add(ramSlider, BorderLayout.CENTER);

        JPanel ipBlock = new JPanel(new GridLayout(2, 1, 0, 4));
        ipBlock.setOpaque(false);
        ipBlock.setPreferredSize(new Dimension(290, 56));

        JLabel addrLabel = new JLabel("Connection Address (PlayIt):");
        addrLabel.setFont(new Font("Segoe UI", Font.BOLD, 11));
        addrLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        JPanel copyIpRow = new JPanel(new BorderLayout(6, 0));
        copyIpRow.setOpaque(false);
        ipAddressField = ClusterTheme.createDarkTextFieldWithText("Resolving...");
        ipAddressField.setEditable(false);
        ipAddressField.setToolTipText("Click 'COPY IP' to copy server address to clipboard");
        copyIpBtn = new ModernButton("COPY IP", ClusterTheme.COLOR_BLUE, Color.WHITE, 11, 6);
        copyIpBtn.setPreferredSize(new Dimension(80, 28));
        copyIpBtn.setEnabled(false);
        copyIpBtn.addActionListener(e -> {
            String currentAddr = ipAddressField.getText().trim();
            if (!isConfiguredAddress(currentAddr)) return;
            ClusterTheme.copyToClipboard(currentAddr);
            copyIpBtn.setText("COPIED!");
            Timer t = new Timer(1500, ev -> copyIpBtn.setText("COPY IP"));
            t.setRepeats(false);
            t.start();
        });
        copyIpRow.add(ipAddressField, BorderLayout.CENTER);
        copyIpRow.add(copyIpBtn, BorderLayout.EAST);

        ipBlock.add(addrLabel);
        ipBlock.add(copyIpRow);

        controlCard.add(primaryActionBtn, BorderLayout.WEST);
        controlCard.add(ramBlock, BorderLayout.CENTER);
        controlCard.add(ipBlock, BorderLayout.EAST);

        stepperPanel = buildMilestoneStepperCard();

        ModernCard consoleCard = new ModernCard();
        consoleCard.setLayout(new BorderLayout(0, 8));
        consoleCard.setBorder(new EmptyBorder(10, 14, 10, 14));

        JLabel consoleHeader = new JLabel("Live Server Console & Command Stream");
        consoleHeader.setFont(new Font("Segoe UI", Font.BOLD, 12));
        consoleHeader.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        liveConsoleArea = new JTextArea();
        liveConsoleArea.setBackground(new Color(12, 12, 15));
        liveConsoleArea.setForeground(new Color(228, 228, 231));
        liveConsoleArea.setFont(new Font("Consolas", Font.PLAIN, 12));
        liveConsoleArea.setEditable(false);
        liveConsoleArea.setLineWrap(true);
        liveConsoleArea.setWrapStyleWord(true);
        JScrollPane consoleScroll = new JScrollPane(liveConsoleArea);
        consoleScroll.setBorder(new LineBorder(ClusterTheme.COLOR_BORDER, 1));
        consoleScroll.setPreferredSize(new Dimension(800, 240));

        JPanel cmdRow = new JPanel(new BorderLayout(8, 0));
        cmdRow.setOpaque(false);
        JLabel promptSymbol = new JLabel("Console: ");
        promptSymbol.setFont(new Font("Consolas", Font.BOLD, 13));
        promptSymbol.setForeground(ClusterTheme.COLOR_EMERALD);

        commandInputField = ClusterTheme.createDarkTextField("Type command (e.g. op Player, whitelist add Player, stop)...");
        commandInputField.setFont(new Font("Consolas", Font.PLAIN, 13));
        commandInputField.addActionListener(e -> dispatchConsoleCommand());

        sendCommandBtn = new ModernButton("EXECUTE", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        sendCommandBtn.setPreferredSize(new Dimension(95, 32));
        sendCommandBtn.addActionListener(e -> dispatchConsoleCommand());

        cmdRow.add(promptSymbol, BorderLayout.WEST);
        cmdRow.add(commandInputField, BorderLayout.CENTER);
        cmdRow.add(sendCommandBtn, BorderLayout.EAST);

        consoleCard.add(consoleHeader, BorderLayout.NORTH);
        consoleCard.add(consoleScroll, BorderLayout.CENTER);
        consoleCard.add(cmdRow, BorderLayout.SOUTH);

        JPanel upperDeck = new JPanel(new BorderLayout(0, 10));
        upperDeck.setOpaque(false);
        upperDeck.add(controlCard, BorderLayout.NORTH);
        upperDeck.add(stepperPanel, BorderLayout.SOUTH);

        center.add(upperDeck, BorderLayout.NORTH);
        center.add(consoleCard, BorderLayout.CENTER);

        updateBanner = buildUpdateBannerPanel();
        emergencyPushBanner = buildEmergencyPushBannerPanel();
        dashboardBottomBanners = new JPanel();
        dashboardBottomBanners.setLayout(new BoxLayout(dashboardBottomBanners, BoxLayout.Y_AXIS));
        dashboardBottomBanners.setOpaque(false);
        refreshBottomBannerLayout();

        unconfiguredBanner = buildUnconfiguredBannerPanel();
        java25Banner = buildJava25BannerPanel();
        JPanel bannersBox = new JPanel();
        bannersBox.setLayout(new BoxLayout(bannersBox, BoxLayout.Y_AXIS));
        bannersBox.setOpaque(false);
        bannersBox.add(unconfiguredBanner);
        bannersBox.add(Box.createVerticalStrut(6));
        bannersBox.add(java25Banner);

        JPanel topContainer = new JPanel(new BorderLayout(0, 8));
        topContainer.setOpaque(false);
        topContainer.add(subHeader, BorderLayout.NORTH);
        topContainer.add(bannersBox, BorderLayout.SOUTH);

        dashboard.add(topContainer, BorderLayout.NORTH);
        dashboard.add(center, BorderLayout.CENTER);
        dashboard.add(dashboardBottomBanners, BorderLayout.SOUTH);

        updatePrimaryButtonState();
        return dashboard;
    }

    private ModernCard buildUnconfiguredBannerPanel() {
        ModernCard banner = new ModernCard(8);
        banner.setCustomColors(new Color(38, 28, 14), new Color(180, 115, 20));
        banner.setLayout(new BorderLayout(14, 0));
        banner.setBorder(new EmptyBorder(8, 14, 8, 14));

        JLabel iconLbl = new JLabel("!");
        iconLbl.setFont(new Font("Segoe UI", Font.BOLD, 14));
        iconLbl.setForeground(ClusterTheme.COLOR_AMBER);

        JLabel textLbl = new JLabel("<html><b>Cluster Credentials Required:</b> Paste your invite token to link cloud synchronization and unlock server hosting.</html>");
        textLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        textLbl.setForeground(ClusterTheme.COLOR_AMBER);

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        left.add(iconLbl);
        left.add(textLbl);

        ModernButton enterKeyBtn = new ModernButton("Enter Invite Key", ClusterTheme.COLOR_AMBER, Color.WHITE, 11, 6);
        enterKeyBtn.setPreferredSize(new Dimension(140, 30));
        enterKeyBtn.addActionListener(e -> ctx.showClusterTokenDialog());

        banner.add(left, BorderLayout.CENTER);
        banner.add(enterKeyBtn, BorderLayout.EAST);
        banner.setVisible(!ctx.isConfigured());
        return banner;
    }

    private JPanel buildEmergencyPushBannerPanel() {
        JPanel banner = new JPanel(new BorderLayout(12, 0));
        banner.setBackground(new Color(48, 36, 18));
        banner.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(ClusterTheme.COLOR_AMBER, 1, true),
                new EmptyBorder(8, 16, 8, 16)
        ));
        banner.setVisible(false);

        emergencyPushBannerText = new JLabel();
        emergencyPushBannerText.setFont(new Font("Segoe UI", Font.BOLD, 12));
        emergencyPushBannerText.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        emergencyPushBtn = new ModernButton("PUSH & RELEASE", ClusterTheme.COLOR_AMBER, Color.WHITE, 12, 6);
        emergencyPushBtn.addActionListener(e -> emergencyPushHandler.run());

        banner.add(emergencyPushBannerText, BorderLayout.CENTER);
        banner.add(emergencyPushBtn, BorderLayout.EAST);
        return banner;
    }

    public void refreshBottomBannerLayout() {
        if (dashboardBottomBanners == null) return;
        dashboardBottomBanners.removeAll();
        boolean hasVisibleBanner = false;
        if (updateBanner != null && updateBanner.isVisible()) {
            dashboardBottomBanners.add(updateBanner);
            hasVisibleBanner = true;
        }
        if (emergencyPushBanner != null && emergencyPushBanner.isVisible()) {
            if (hasVisibleBanner) dashboardBottomBanners.add(Box.createVerticalStrut(6));
            dashboardBottomBanners.add(emergencyPushBanner);
        }
        dashboardBottomBanners.revalidate();
        dashboardBottomBanners.repaint();
    }

    public void updateEmergencyPushBanner(boolean cloudReachable) {
        ctx.emergencyPushAvailable = cloudReachable;
        boolean running = ctx.isServerRunning;
        boolean stopping = ctx.isServerStopping;
        boolean emergency = EmergencyModeFileState.isMarkerActive(ctx.rootDir);
        com.cluster.cloud.sync.ClusterSessionState.RecoveryInspection localInsp =
                com.cluster.cloud.sync.ClusterSessionState.inspect(ctx.rootDir);
        com.cluster.cloud.sync.ClusterSessionState s = localInsp.session();

        boolean showEmergencyPush = emergency && cloudReachable;
        boolean showNormalDirtyPush = !emergency && !running && !stopping && cloudReachable
                && !s.supersededByForceUnlock()
                && !localInsp.legacyDivergentMarkerPresent()
                && (s.unpushedChanges() || !s.activeLockId().isBlank())
                && !s.activeLockId().isBlank();
        boolean showCaseCMatchingPush = !emergency && !running && !stopping && !showNormalDirtyPush
                && cloudReachable
                && localInsp.requiresRecoveryOrDirtyPrompt()
                && ctx.caseCMatchingPushAvailable;
        boolean showRecoveryNotice = !emergency && !running && !stopping && !showNormalDirtyPush
                && !showCaseCMatchingPush
                && localInsp.requiresRecoveryOrDirtyPrompt();

        boolean show = showEmergencyPush || showNormalDirtyPush || showCaseCMatchingPush || showRecoveryNotice;
        emergencyPushBanner.setVisible(show);
        if (show) {
            if (showEmergencyPush) {
                emergencyPushBannerText.setText(running
                        ? "Backblaze B2 is reachable. Safely stop the server, push its final save, and release the emergency reservation."
                        : "Backblaze B2 is reachable. Push the final save and release the emergency reservation.");
                emergencyPushBtn.setText(running ? "STOP, PUSH & RELEASE" : "PUSH & RELEASE");
                emergencyPushBtn.setVisible(true);
                emergencyPushBtn.setEnabled(!stopping && !ctx.emergencyPushInProgress.get());
            } else if (showNormalDirtyPush) {
                String dirtyAge = com.cluster.app.LauncherApp.formatRelativeAge(s.dirtySince());
                boolean hasAge = dirtyAge != null && !"unknown age".equals(dirtyAge) && !"unknown".equals(dirtyAge);
                String ageClause = hasAge ? " (" + dirtyAge + ")" : "";
                if (s.unpushedChanges()) {
                    emergencyPushBannerText.setText("Unpushed local save detected" + ageClause
                            + ". Push & Unlock to publish your save, or press Start to resume.");
                } else {
                    emergencyPushBannerText.setText("Unreleased active cloud lock detected" + ageClause
                            + ". Click Push & Unlock to release the lock cleanly, or press Start to resume.");
                }
                emergencyPushBtn.setText("PUSH & UNLOCK");
                emergencyPushBtn.setVisible(true);
                emergencyPushBtn.setEnabled(!ctx.emergencyPushInProgress.get());
            } else if (showCaseCMatchingPush) {
                String dirtyAge = com.cluster.app.LauncherApp.formatRelativeAge(s.dirtySince());
                boolean hasAge = dirtyAge != null && !"unknown age".equals(dirtyAge) && !"unknown".equals(dirtyAge);
                String ageClause = hasAge ? " (" + dirtyAge + ")" : "";
                emergencyPushBannerText.setText("Local save matches cloud Gen #" + s.baseTuple().format()
                        + ageClause + " and cloud lock is free. Push & Unlock without starting, or press Start to resume.");
                emergencyPushBtn.setText("PUSH & UNLOCK");
                emergencyPushBtn.setVisible(true);
                emergencyPushBtn.setEnabled(!ctx.emergencyPushInProgress.get());
            } else {
                String dirtyAge = com.cluster.app.LauncherApp.formatRelativeAge(s.dirtySince());
                boolean hasAge = dirtyAge != null && !"unknown age".equals(dirtyAge) && !"unknown".equals(dirtyAge);
                String ageClause = hasAge ? " (" + dirtyAge + ")" : "";
                String detail = localInsp.detailMessage();
                String detailPart = (detail != null && !detail.isBlank()) ? ": " + detail : "";
                emergencyPushBannerText.setText("Recovery required" + ageClause
                        + detailPart
                        + ". Click Start above to Resume Local Save or Stash & Pull.");
                emergencyPushBtn.setVisible(false);
            }
        }
        refreshBottomBannerLayout();
    }

    private ModernCard buildJava25BannerPanel() {
        ModernCard banner = new ModernCard(8);
        banner.setCustomColors(new Color(38, 28, 14), new Color(180, 115, 20));
        banner.setLayout(new BorderLayout(14, 0));
        banner.setBorder(new EmptyBorder(8, 14, 8, 14));

        JLabel iconLbl = new JLabel("!");
        iconLbl.setFont(new Font("Segoe UI", Font.BOLD, 14));
        iconLbl.setForeground(ClusterTheme.COLOR_AMBER);

        JLabel textLbl = new JLabel("<html><b>Java 25 LTS Required:</b> PaperMC 26.x requires Java 25 or higher to run.</html>");
        textLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        textLbl.setForeground(ClusterTheme.COLOR_AMBER);

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        left.add(iconLbl);
        left.add(textLbl);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);

        ModernButton setupBtn = new ModernButton("Install / Setup Java 25", ClusterTheme.COLOR_AMBER, Color.WHITE, 11, 6);
        setupBtn.setPreferredSize(new Dimension(160, 30));
        setupBtn.addActionListener(e -> ctx.showJava25SetupDialog());

        ModernButton recheckBtn = new ModernButton("Re-Check", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        recheckBtn.setPreferredSize(new Dimension(85, 30));
        recheckBtn.addActionListener(e -> ctx.recheckJava25(true));

        right.add(setupBtn);
        right.add(recheckBtn);

        banner.add(left, BorderLayout.CENTER);
        banner.add(right, BorderLayout.EAST);
        banner.setVisible(false);
        return banner;
    }

    private JPanel buildMilestoneStepperCard() {
        ModernCard card = new ModernCard();
        card.setLayout(new BorderLayout(0, 6));
        card.setBorder(new EmptyBorder(10, 16, 10, 16));

        String[] titles = {
                "1. Update Check",
                "2. Cloud Lock",
                "3. Cloud Sync",
                "4. Engine Boot",
                "5. Server Ready"
        };

        JPanel stepsRow = new JPanel(new GridLayout(1, 5, 10, 0));
        stepsRow.setOpaque(false);
        stepperLabels = new JLabel[5];

        for (int i = 0; i < 5; i++) {
            JLabel lbl = new JLabel(titles[i], SwingConstants.CENTER);
            lbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
            lbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
            stepperLabels[i] = lbl;
            stepsRow.add(lbl);
        }

        stepperProgressBar = new JProgressBar(0, 100);
        stepperProgressBar.setValue(0);
        stepperProgressBar.setPreferredSize(new Dimension(800, 6));
        stepperProgressBar.setForeground(ClusterTheme.COLOR_EMERALD);
        stepperProgressBar.setBackground(ClusterTheme.COLOR_BG_INPUT);
        stepperProgressBar.setBorderPainted(false);

        card.add(stepsRow, BorderLayout.NORTH);
        card.add(stepperProgressBar, BorderLayout.SOUTH);
        return card;
    }

    public void updateMilestoneStep(int index, String text, Color color, int progressPct) {
        SwingUtilities.invokeLater(() -> {
            if (index >= 0 && index < stepperLabels.length) {
                stepperLabels[index].setText(text);
                stepperLabels[index].setForeground(color);
            }
            stepperProgressBar.setValue(progressPct);
        });
    }

    public void resetMilestones() {
        String[] titles = {
                "1. Update Check",
                "2. Cloud Lock",
                "3. Cloud Sync",
                "4. Engine Boot",
                "5. Server Ready"
        };
        for (int i = 0; i < stepperLabels.length; i++) {
            updateMilestoneStep(i, titles[i], ClusterTheme.COLOR_TEXT_MUTED, 0);
        }
    }

    private JPanel buildUpdateBannerPanel() {
        JPanel banner = new JPanel(new BorderLayout(12, 0));
        banner.setBackground(new Color(24, 38, 54));
        banner.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(ClusterTheme.COLOR_BLUE, 1, true),
                new EmptyBorder(8, 16, 8, 16)
        ));
        banner.setVisible(false);

        updateBannerText = new JLabel("A new platform release is available on GitHub!");
        updateBannerText.setFont(new Font("Segoe UI", Font.BOLD, 12));
        updateBannerText.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);

        updateDownloadBtn = new ModernButton("Update & Restart", ClusterTheme.COLOR_BLUE, Color.WHITE, 12, 6);
        ModernButton dismissBtn = new ModernButton("Dismiss", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 6);
        dismissBtn.addActionListener(e -> {
            banner.setVisible(false);
            refreshBottomBannerLayout();
        });

        actions.add(updateDownloadBtn);
        actions.add(dismissBtn);

        banner.add(updateBannerText, BorderLayout.CENTER);
        banner.add(actions, BorderLayout.EAST);
        return banner;
    }

    private void toggleServerAction() {
        if (!ctx.isServerRunning) {
            if (!ctx.isConfigured()) {
                ctx.showClusterTokenDialog();
                return;
            }
            if (ctx.cachedJava25Bin == null) {
                ctx.showJava25SetupDialog();
                return;
            }
            ctx.launchServerHandler.run();
        } else {
            ctx.terminateServerHandler.run();
        }
    }

    public void updatePrimaryButtonState() {
        SwingUtilities.invokeLater(() -> {
            if (ctx.isServerRunning || primaryActionBtn == null) return;
            boolean configured = ctx.isConfigured();
            if (!configured) {
                primaryActionBtn.setText("ENTER CLUSTER TOKEN");
                primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(true);
            } else if (ctx.cachedJava25Bin == null) {
                primaryActionBtn.setText("JAVA 25 LTS REQUIRED");
                primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(true);
            } else if (EmergencyModeFileState.isMarkerActive(ctx.rootDir)) {
                primaryActionBtn.setText("▶  START SERVER (EMERGENCY MODE)");
                primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            } else if (com.cluster.cloud.sync.ClusterSessionState.inspect(ctx.rootDir).requiresRecoveryOrDirtyPrompt()) {
                com.cluster.cloud.sync.ClusterSessionState.RecoveryInspection localInsp =
                        com.cluster.cloud.sync.ClusterSessionState.inspect(ctx.rootDir);
                if (localInsp.sessionCorrupt()
                        || localInsp.session().supersededByForceUnlock()
                        || localInsp.legacyDivergentMarkerPresent()
                        || localInsp.session().activeLockId().isBlank()) {
                    primaryActionBtn.setText("⚠  RECOVERY REQUIRED");
                } else {
                    primaryActionBtn.setText("▶  RESUME / PUSH LOCAL SAVE");
                }
                primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            } else if (ctx.lastCloudGenerationResult != null &&
                       ctx.lastCloudGenerationResult.status() != CloudGenerationResult.Status.OK &&
                       ctx.lastCloudGenerationResult.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
                if (ctx.lastCloudGenerationResult.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED && !ClusterUtils.isWorldEmpty(ctx.rootDir)) {
                    primaryActionBtn.setText("▶  START SERVER (EMERGENCY MODE)");
                    primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
                    primaryActionBtn.setEnabled(true);
                } else {
                    primaryActionBtn.setText("CLOUD STATE INDETERMINATE");
                    primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
                    primaryActionBtn.setEnabled(true);
                }
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            } else {
                primaryActionBtn.setText("▶  START CLUSTER SERVER");
                primaryActionBtn.setBackgroundColor(ClusterTheme.COLOR_EMERALD);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            }
        });
    }

    private void dispatchConsoleCommand() {
        String cmd = commandInputField.getText().trim();
        if (cmd.isEmpty()) return;
        commandInputField.setText("");

        if (!ctx.isServerRunning || ctx.activeMcStdin == null) {
            appendConsoleLog("[LOCAL] Server offline. Ignored command: " + cmd);
            return;
        }

        String lower = cmd.toLowerCase().trim();
        if (lower.equals("stop")) {
            appendConsoleLog("[GUI] Intercepted 'stop' command. Initiating safe cluster teardown & cloud push...");
            ctx.terminateServerHandler.run();
            return;
        }

        if (lower.equals("restart") || lower.equals("reset") || lower.equals("reload")) {
            appendConsoleLog("[CLUSTER GUARD] Command '" + cmd + "' intercepted!");
            appendConsoleLog("[CLUSTER GUARD] In a distributed cluster, uncoordinated in-engine restarts are blocked.");
            appendConsoleLog("[CLUSTER GUARD] Use '■ SAFE SHUTDOWN & CLOUD PUSH' to conclude the session cleanly.");
            return;
        }

        try {
            appendConsoleLog("> " + cmd);
            synchronized (ctx.activeMcStdin) {
                ctx.activeMcStdin.write(cmd + "\n");
                ctx.activeMcStdin.flush();
            }
        } catch (Exception e) {
            appendConsoleLog("[ERROR] Failed to dispatch command: " + e.getMessage());
        }
    }

    public void appendConsoleLog(String text) {
        Runnable append = () -> {
            if (liveConsoleArea != null) {
                liveConsoleArea.append(text + "\n");
                liveConsoleArea.setCaretPosition(liveConsoleArea.getDocument().getLength());
            }
        };
        if (SwingUtilities.isEventDispatchThread()) append.run();
        else SwingUtilities.invokeLater(append);
    }

    public void syncRamFromConfig() {
        if (ramSlider == null || ctx.rootDir == null) return;
        int targetGb = ramSlider.getValue();
        try {
            Path cfg = ctx.rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                String rawMem = ClusterUtils.extractJsonString(Files.readString(cfg), "java_memory");
                if (rawMem != null && !rawMem.isBlank()) {
                    String digits = rawMem.replaceAll("[^0-9]", "");
                    if (!digits.isEmpty()) {
                        int parsed = Integer.parseInt(digits);
                        targetGb = Math.max(ramSlider.getMinimum(), Math.min(ramSlider.getMaximum(), parsed));
                    }
                }
            }
        } catch (Exception ignored) {}
        final int finalGb = targetGb;
        SwingUtilities.invokeLater(() -> {
            updatingRamProgrammatically = true;
            try {
                ramSlider.setValue(finalGb);
                ramValueLabel.setText("Memory Allocation: " + finalGb + " GB RAM");
            } finally {
                updatingRamProgrammatically = false;
            }
        });
    }

    private void persistConfigRam(String memStr) {
        if (ctx.rootDir == null || memStr == null || memStr.isBlank()) return;
        ClusterUtils.updateConfigJsonStringField(ctx.rootDir, "java_memory", memStr);
    }

    private int detectTotalPhysicalRamGb() {
        try {
            long bytes = ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize();
            return (int) (bytes / (1024L * 1024L * 1024L));
        } catch (Throwable t) {
            return 16;
        }
    }

    private void onClusterSelected() {
        Object item = clusterSelector.getSelectedItem();
        if (item instanceof ClusterRegistry.ClusterProfile profile) {
            if (ctx.isServerRunning || ctx.isServerStopping || ctx.launchWorkerActive.get() || ctx.emergencyPushInProgress.get()) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Cannot switch cluster while a server session or push is active!\nPlease wait for it to finish or shut down first.",
                        "Cluster Switcher Locked", JOptionPane.WARNING_MESSAGE);
                refreshClusterSelectorItems();
                return;
            }
            try {
                Path newPath = Paths.get(profile.path).toAbsolutePath().normalize();
                Path currentPath = ctx.rootDir != null ? ctx.rootDir.toAbsolutePath().normalize() : null;
                if (!newPath.equals(currentPath)) {
                    if (Files.exists(newPath)) {
                        ctx.clusterRegistry.setActiveClusterId(profile.id);
                        ctx.activateClusterWorkspace(newPath, true);
                        appendConsoleLog("[Cluster Switcher] Active cluster switched to: " + profile.name);
                    } else {
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Directory for cluster '" + profile.name + "' not found at:\n" + profile.path,
                                "Cluster Directory Missing", JOptionPane.ERROR_MESSAGE);
                        refreshClusterSelectorItems();
                    }
                }
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Invalid cluster directory path: " + ex.getMessage(),
                        "Cluster Directory Error", JOptionPane.ERROR_MESSAGE);
                refreshClusterSelectorItems();
            }
        }
    }

    public void refreshClusterSelectorItems() {
        if (clusterSelector == null || ctx.clusterRegistry == null) return;
        clusterSelector.removeActionListener(clusterSelectorListener);
        clusterSelector.removeAllItems();
        List<ClusterRegistry.ClusterProfile> list = ctx.clusterRegistry.getClusters();
        ClusterRegistry.ClusterProfile active = ctx.clusterRegistry.getActiveCluster();
        ClusterRegistry.ClusterProfile toSelect = null;
        for (ClusterRegistry.ClusterProfile cp : list) {
            clusterSelector.addItem(cp);
            if (active != null && cp.id.equalsIgnoreCase(active.id)) {
                toSelect = cp;
            }
        }
        if (toSelect != null) {
            clusterSelector.setSelectedItem(toSelect);
        }
        clusterSelector.addActionListener(clusterSelectorListener);
    }
}
