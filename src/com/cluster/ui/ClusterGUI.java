package com.cluster.ui;

import com.cluster.cluster.ClusterRegistry;
import com.cluster.server.ClusterGuardUpdater;
import com.cluster.server.PlayitService;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.dialog.ClusterTokenDialog;
import com.cluster.ui.dialog.Java25SetupDialog;
import com.cluster.ui.dialog.StarterPackDialogs;
import com.cluster.ui.panel.ClusterAdminPanel;
import com.cluster.ui.panel.DashboardPanel;
import com.cluster.ui.panel.OnboardingPanel;
import com.cluster.ui.panel.SettingsPanel;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;
import com.cluster.util.ToolDownloader;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javax.swing.BorderFactory;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

/**
 * Main Swing frame coordinator for the Minecraft Cluster Orchestrator UI.
 */
public class ClusterGUI extends JFrame {

    private final GuiContext ctx;
    private final DashboardPanel dashboardPanel;
    private final SettingsPanel settingsPanel;
    private final ClusterAdminPanel adminPanel;
    private final OnboardingPanel onboardingPanel;
    private final ClusterStatusPoller statusPoller;
    private final GuiSessionCoordinator sessionCoordinator;

    private final CardLayout masterLayout = new CardLayout();
    private final JPanel masterContainer = new JPanel(masterLayout);

    private final CardLayout tabLayout = new CardLayout();
    private final JPanel tabContainer = new JPanel(tabLayout);

    private ModernButton navDashboardBtn;
    private ModernButton navAdminBtn;
    private ModernButton navSettingsBtn;

    public ClusterGUI(Path initialRootDir) {
        ClusterRegistry registry = ClusterRegistry.getInstance(initialRootDir);
        ClusterRegistry.ClusterProfile active = registry.getActiveCluster();
        Path activeRoot = initialRootDir;
        if (active != null && !active.path.isEmpty() && Files.exists(Paths.get(active.path))) {
            activeRoot = Paths.get(active.path);
        }
        RuntimeLogger.configureRuntimeLogging(activeRoot);

        this.ctx = new GuiContext(this, activeRoot, registry);

        setTitle("Minecraft Cluster Orchestrator [v" + ClusterUtils.getDisplayVersion() + "]");
        setSize(1020, 750);
        setMinimumSize(new Dimension(880, 640));
        setLocationRelativeTo(null);
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        getContentPane().setBackground(ClusterTheme.COLOR_BG_DARK);

        this.dashboardPanel = new DashboardPanel(ctx);
        this.settingsPanel = new SettingsPanel(ctx, this::handleSettingsSaved);
        this.adminPanel = new ClusterAdminPanel(
                ctx,
                this::handleManualRefresh,
                settingsPanel::setDisplayedInviteTokenIfUnfocused
        );
        this.onboardingPanel = new OnboardingPanel(ctx);
        this.statusPoller = new ClusterStatusPoller(ctx, dashboardPanel, adminPanel);
        this.sessionCoordinator = new GuiSessionCoordinator(ctx, dashboardPanel, statusPoller);

        dashboardPanel.setManualRefreshHandler(statusPoller::handleManualRefresh);
        dashboardPanel.setEmergencyPushHandler(statusPoller::handleEmergencyPushAction);
        wireContextCallbacks();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                sessionCoordinator.handleWindowClose();
            }
        });

        masterContainer.setBackground(ClusterTheme.COLOR_BG_DARK);
        masterContainer.add(buildMainAppDeck(), "VIEW_MAIN_APP");
        masterContainer.add(onboardingPanel.getPanel(), "VIEW_ONBOARDING");
        add(masterContainer);

        boolean configured = ctx.isConfigured();
        if (!configured) {
            onboardingPanel.prepareForDisplay();
        }
        masterLayout.show(masterContainer, configured ? "VIEW_MAIN_APP" : "VIEW_ONBOARDING");
        statusPoller.startAllPollers(configured);
        Java25SetupDialog.checkJava25OnStartup(ctx);
        ensureToolsOnStartupAsync();
        PlayitService.purgeLegacyPlayitPlugin(ctx.rootDir);
    }

    private void wireContextCallbacks() {
        ctx.consoleAppender = dashboardPanel::appendConsoleLog;
        ctx.primaryButtonUpdater = dashboardPanel::updatePrimaryButtonState;
        ctx.java25BannerSetter = dashboardPanel::setJava25BannerVisible;
        ctx.unconfiguredBannerSetter = dashboardPanel::setUnconfiguredBannerVisible;
        ctx.ramGbSupplier = dashboardPanel::getSelectedRamGb;
        ctx.ipAddressSetter = dashboardPanel::setIpAddress;
        ctx.selectedClusterNameSupplier = dashboardPanel::getSelectedClusterName;
        ctx.clusterSelectorRefresher = dashboardPanel::refreshClusterSelectorItems;
        ctx.clusterSelectorEnableSetter = dashboardPanel::setClusterSelectorEnabled;
        ctx.hostSubtitleUpdater = dashboardPanel::updateHostSubtitle;
        ctx.testLogControlsUpdater = adminPanel::updateTestLogControls;
        ctx.settingsLoader = settingsPanel::loadSettingsIntoFields;
        ctx.milestonesResetter = dashboardPanel::resetMilestones;
        ctx.ramSliderSyncer = dashboardPanel::syncRamFromConfig;
        ctx.adminLabelsResetter = adminPanel::resetLabelsForSwitch;
        ctx.emergencyBannerUpdater = dashboardPanel::updateEmergencyPushBanner;
        ctx.cloudCacheInvalidator = statusPoller::invalidateCloudCache;
        ctx.cloudStatusRefresher = statusPoller::refreshCloudLockStatus;
        ctx.liveRadarRefresher = statusPoller::refreshLiveRadarAsync;
        ctx.adminTabRefresher = adminPanel::refreshAdminTabState;
        ctx.launchServerHandler = sessionCoordinator::launchServerSession;
        ctx.terminateServerHandler = sessionCoordinator::terminateServerSession;
        ctx.mainAppViewShower = () -> masterLayout.show(masterContainer, "VIEW_MAIN_APP");
        ctx.onboardingViewShower = this::openOnboardingView;
        ctx.tabSwitcher = this::switchTab;
        ctx.tokenDialogHandler = () -> ClusterTokenDialog.show(
                ctx, () -> masterLayout.show(masterContainer, "VIEW_MAIN_APP"));
        ctx.java25DialogHandler = () -> Java25SetupDialog.show(ctx);
        ctx.java25Rechecker = showMsg -> Java25SetupDialog.recheckJava25(ctx, showMsg);
        ctx.exportStarterPackHandler = () -> StarterPackDialogs.exportStarterPackAction(ctx);
        ctx.importClusterHandler = () -> StarterPackDialogs.showImportClusterDialog(ctx);
        ctx.postPushExportPrompter = newGen -> StarterPackDialogs.showPostPushExportPrompt(ctx, newGen);
    }

    private void openOnboardingView() {
        if (ctx.isServerRunning || ctx.isServerStopping || ctx.launchWorkerActive.get() || ctx.emergencyPushInProgress.get()) {
            JOptionPane.showMessageDialog(this,
                    "Cannot add or switch clusters while a server session or push is active!\nPlease wait for it to finish or shut down first.",
                    "Cluster Switcher Locked", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (ctx.coreUpdateInProgress.get()) {
            JOptionPane.showMessageDialog(this,
                    "A server core update is currently in progress. Please wait for it to finish first.",
                    "Cluster Switcher Locked", JOptionPane.WARNING_MESSAGE);
            return;
        }
        onboardingPanel.prepareForDisplay();
        masterLayout.show(masterContainer, "VIEW_ONBOARDING");
    }

    private void handleSettingsSaved() {
        adminPanel.generateAndDisplayInviteToken();
    }

    private void handleManualRefresh() {
        statusPoller.handleManualRefresh();
    }

    private void ensureToolsOnStartupAsync() {
        ctx.workerPool.submit(() -> {
            ToolDownloader.ensureToolsInstalled(
                    ctx.rootDir, msg -> SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg)));
            ClusterGuardUpdater.syncStaleRegisteredClustersOnStartup(
                    ClusterUtils.APP_VERSION,
                    ctx.rootDir,
                    ClusterRegistry.peekRegisteredClusterDirectories(),
                    msg -> SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg)));
        });
    }

    private JPanel buildMainAppDeck() {
        JPanel panel = new JPanel(new BorderLayout(0, 0));
        panel.setBackground(ClusterTheme.COLOR_BG_DARK);

        JPanel navHeader = new JPanel(new BorderLayout(15, 0));
        navHeader.setBackground(new Color(22, 22, 28));
        navHeader.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, ClusterTheme.COLOR_BORDER),
                new EmptyBorder(12, 24, 12, 24)
        ));

        JPanel brandBlock = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        brandBlock.setOpaque(false);
        JLabel brandTitle = new JLabel("MINECRAFT CLUSTER");
        brandTitle.setFont(new Font("Segoe UI", Font.BOLD, 17));
        brandTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        String buildTag = ClusterUtils.getBuildTag();
        JLabel brandVer = new JLabel(buildTag.isEmpty()
                ? "v" + ClusterUtils.APP_VERSION
                : "v" + ClusterUtils.APP_VERSION + " [test " + buildTag + "]");
        brandVer.setFont(new Font("Segoe UI", Font.BOLD, 11));
        brandVer.setForeground(buildTag.isEmpty() ? ClusterTheme.COLOR_EMERALD : ClusterTheme.COLOR_AMBER);
        brandBlock.add(brandTitle);
        brandBlock.add(brandVer);

        JPanel tabsBlock = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        tabsBlock.setOpaque(false);

        navDashboardBtn = new ModernButton("Dashboard", ClusterTheme.COLOR_EMERALD, Color.WHITE, 12, 10);
        navAdminBtn = new ModernButton("Cluster Admin", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 10);
        navSettingsBtn = new ModernButton("Settings", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 10);

        navDashboardBtn.setPreferredSize(new Dimension(120, 36));
        navAdminBtn.setPreferredSize(new Dimension(135, 36));
        navSettingsBtn.setPreferredSize(new Dimension(110, 36));

        navDashboardBtn.addActionListener(e -> switchTab("TAB_DASHBOARD"));
        navAdminBtn.addActionListener(e -> switchTab("TAB_ADMIN"));
        navSettingsBtn.addActionListener(e -> switchTab("TAB_SETTINGS"));

        tabsBlock.add(navDashboardBtn);
        tabsBlock.add(navAdminBtn);
        tabsBlock.add(navSettingsBtn);

        navHeader.add(brandBlock, BorderLayout.WEST);
        navHeader.add(tabsBlock, BorderLayout.EAST);

        tabContainer.setBackground(ClusterTheme.COLOR_BG_DARK);
        tabContainer.add(dashboardPanel.getPanel(), "TAB_DASHBOARD");
        tabContainer.add(adminPanel.getPanel(), "TAB_ADMIN");
        tabContainer.add(settingsPanel.getPanel(), "TAB_SETTINGS");

        panel.add(navHeader, BorderLayout.NORTH);
        panel.add(tabContainer, BorderLayout.CENTER);

        return panel;
    }

    private void switchTab(String tabKey) {
        tabLayout.show(tabContainer, tabKey);

        navDashboardBtn.setBackgroundColor("TAB_DASHBOARD".equals(tabKey) ? ClusterTheme.COLOR_EMERALD : ClusterTheme.COLOR_BG_CARD);
        navDashboardBtn.setForeground("TAB_DASHBOARD".equals(tabKey) ? Color.WHITE : ClusterTheme.COLOR_TEXT_MUTED);

        navAdminBtn.setBackgroundColor("TAB_ADMIN".equals(tabKey) ? ClusterTheme.COLOR_BLUE : ClusterTheme.COLOR_BG_CARD);
        navAdminBtn.setForeground("TAB_ADMIN".equals(tabKey) ? Color.WHITE : ClusterTheme.COLOR_TEXT_MUTED);

        navSettingsBtn.setBackgroundColor("TAB_SETTINGS".equals(tabKey) ? new Color(107, 114, 128) : ClusterTheme.COLOR_BG_CARD);
        navSettingsBtn.setForeground("TAB_SETTINGS".equals(tabKey) ? Color.WHITE : ClusterTheme.COLOR_TEXT_MUTED);

        if ("TAB_ADMIN".equals(tabKey)) {
            adminPanel.updateTestLogControls();
            adminPanel.refreshAdminTabState();
        } else if ("TAB_DASHBOARD".equals(tabKey)) {
            statusPoller.refreshCloudLockStatus(false);
        }
    }

    public static void launch(Path rootDir) {
        SwingUtilities.invokeLater(() -> {
            ClusterGUI gui = new ClusterGUI(rootDir);
            gui.setVisible(true);
        });
    }
}
