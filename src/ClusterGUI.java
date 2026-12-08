import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.awt.font.GlyphVector;
import java.awt.geom.Rectangle2D;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class ClusterGUI extends JFrame {

    // Modern Dark Theme Palette
    public static final Color COLOR_BG_DARK = new Color(18, 18, 22);       // Deep charcoal
    public static final Color COLOR_BG_CARD = new Color(28, 28, 34);       // Card surface
    public static final Color COLOR_BG_INPUT = new Color(36, 36, 44);      // Text fields
    public static final Color COLOR_BORDER = new Color(50, 50, 62);        // Subtle outline
    public static final Color COLOR_TEXT_PRIMARY = new Color(245, 245, 247);// Pure text
    public static final Color COLOR_TEXT_MUTED = new Color(156, 163, 175); // Zinc-400
    public static final Color COLOR_EMERALD = new Color(16, 185, 129);     // Green #10b981
    public static final Color COLOR_BLUE = new Color(59, 130, 246);        // Blue #3b82f6
    public static final Color COLOR_ROSE = new Color(239, 68, 68);         // Crimson #ef4444
    public static final Color COLOR_AMBER = new Color(245, 158, 11);       // Amber #f59e0b
    public static final Color COLOR_PURPLE = new Color(139, 92, 246);      // Violet #8b5cf6

    private Path rootDir;
    private final ClusterRegistry clusterRegistry;
    private JComboBox<ClusterRegistry.ClusterProfile> clusterSelector;
    private java.awt.event.ActionListener clusterSelectorListener;

    // View Switching
    private final CardLayout masterLayout = new CardLayout();
    private final JPanel masterContainer = new JPanel(masterLayout);

    // Tab Navigation
    private final CardLayout tabLayout = new CardLayout();
    private final JPanel tabContainer = new JPanel(tabLayout);
    private ModernButton navDashboardBtn;
    private ModernButton navAdminBtn;
    private ModernButton navSettingsBtn;

    // Dashboard View Components
    private JLabel statusBadge;
    private JLabel playerRadarBadge;
    private JLabel latencyRadarBadge;
    private JComponent telemetryDiv1;
    private JComponent telemetryDiv2;
    private JLabel testLogStatusLabel;
    private ModernButton testLogToggleBtn;
    private javax.swing.Timer liveRadarTimer;
    private JLabel hostSubtitle;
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
    private volatile String cachedJava25Bin = null;

    // Admin Governance Components
    private JLabel adminClusterHeaderLabel;
    private JTextField adminInviteKeyField;
    private ModernButton adminCopyKeyBtn;
    private ModernButton adminRefreshKeyBtn;
    private ModernButton adminRemoteStopBtn;
    private ModernButton adminForceUnlockBtn;
    private JLabel adminGenLabel;
    private JLabel adminCoreLabel;
    private JLabel adminCloudLabel;
    private ModernButton refreshCloudBtn;

    // Settings Components
    private JTextField settingsStorageField;
    private PlaceholderTextField settingsTokenField;
    private JLabel settingsTokenFeedbackLbl;
    private JTextField settingsBucketField;
    private JTextField settingsKeyIdField;
    private JTextField settingsAppKeyField;
    private JTextField settingsBwLimitField;
    private JSpinner settingsHeartbeatSpinner;
    private JSpinner settingsAutosaveSpinner;

    // Runtime state
    private volatile boolean isServerRunning = false;
    private volatile boolean isServerStopping = false;
    private Process activeMcProcess = null;
    private Process activePlayitProcess = null;
    private BufferedWriter activeMcStdin = null;
    private ScheduledExecutorService heartbeatScheduler;
    private final ExecutorService workerPool = Executors.newCachedThreadPool();
    private volatile ServerLauncher.CloudGenerationResult lastCloudGenerationResult = null;
    private volatile long lastCloudCheckTimestamp = 0L;
    private static final long CLOUD_STATUS_TTL_MS = 60_000L;
    private volatile String lastStatusBadgeText = null;
    private volatile Color lastStatusBadgeColor = null;
    private volatile String lastStatusBadgeTooltip = null;
    private ModernButton refreshBtn;
    private javax.swing.Timer refreshCooldownTimer = null;
    private javax.swing.Timer emergencyReachabilityTimer;
    private int refreshCooldownRemaining = 0;
    private final AtomicBoolean isPollingCloud = new AtomicBoolean(false);
    private final AtomicBoolean isPollingEmergencyReservation = new AtomicBoolean(false);
    private final AtomicBoolean emergencyPushInProgress = new AtomicBoolean(false);
    private final AtomicBoolean coreUpdateInProgress = new AtomicBoolean(false);
    private final AtomicBoolean launchLeaseLost = new AtomicBoolean(false);
    private final AtomicBoolean launchWorkerActive = new AtomicBoolean(false);
    private final AtomicBoolean launchAborted = new AtomicBoolean(false);
    private volatile boolean emergencyPushAvailable = false;

    public ClusterGUI(Path rootDir) {
        this.clusterRegistry = ClusterRegistry.getInstance(rootDir);
        ClusterRegistry.ClusterProfile active = clusterRegistry.getActiveCluster();
        if (active != null && !active.path.isEmpty() && Files.exists(Paths.get(active.path))) {
            this.rootDir = Paths.get(active.path);
        } else {
            this.rootDir = rootDir;
        }
        ServerLauncher.configureRuntimeLogging(this.rootDir);
        setTitle("Minecraft Cluster Orchestrator [v" + ServerLauncher.APP_VERSION + "]");
        setSize(1020, 750);
        setMinimumSize(new Dimension(880, 640));
        setLocationRelativeTo(null);
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        getContentPane().setBackground(COLOR_BG_DARK);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                handleWindowClose();
            }
        });

        masterContainer.setBackground(COLOR_BG_DARK);
        masterContainer.add(buildMainAppDeck(), "VIEW_MAIN_APP");
        masterContainer.add(buildOnboardingDeck(), "VIEW_ONBOARDING");
        add(masterContainer);

        if (isConfigured()) {
            masterLayout.show(masterContainer, "VIEW_MAIN_APP");
            invalidateCloudCache();
            refreshCloudLockStatus(true);
        } else {
            masterLayout.show(masterContainer, "VIEW_ONBOARDING");
        }
        initEmergencyReservationPolling();

        initGitHubUpdatePolling();
        checkJava25OnStartup();
        ensureToolsOnStartupAsync();
        ServerLauncher.purgeLegacyPlayitPlugin(rootDir);
        initLiveRadarPolling();
    }

    private void ensureToolsOnStartupAsync() {
        workerPool.submit(() -> ToolDownloader.ensureToolsInstalled(
                rootDir, msg -> SwingUtilities.invokeLater(() -> appendConsoleLog(msg))));
    }

    private String ensureAndFindRclone(Path workspace) {
        ToolDownloader.ensureRcloneInstalled(
                workspace, msg -> SwingUtilities.invokeLater(() -> appendConsoleLog(msg)));
        return ServerLauncher.findRclone(workspace);
    }

    private boolean isConfigured() {
        Path cfg = rootDir.resolve("config.json");
        if (!Files.exists(cfg)) return false;
        try {
            String json = Files.readString(cfg);
            String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
            String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
            String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
            return (bucket != null && !bucket.isEmpty() && !bucket.startsWith("YOUR_")
                    && keyId != null && !keyId.isEmpty() && !keyId.startsWith("YOUR_")
                    && appKey != null && !appKey.isEmpty() && !appKey.startsWith("YOUR_"));
        } catch (Exception e) {
            return false;
        }
    }

    // =========================================================================
    // Master Application Deck (With Top Tabs: Dashboard, Admin, Settings)
    // =========================================================================
    private JPanel buildMainAppDeck() {
        JPanel panel = new JPanel(new BorderLayout(0, 0));
        panel.setBackground(COLOR_BG_DARK);

        // Top Navigation Header
        JPanel navHeader = new JPanel(new BorderLayout(15, 0));
        navHeader.setBackground(new Color(22, 22, 28));
        navHeader.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, COLOR_BORDER),
                new EmptyBorder(12, 24, 12, 24)
        ));

        // Left Branding
        JPanel brandBlock = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        brandBlock.setOpaque(false);
        JLabel brandTitle = new JLabel("MINECRAFT CLUSTER");
        brandTitle.setFont(new Font("Segoe UI", Font.BOLD, 17));
        brandTitle.setForeground(COLOR_TEXT_PRIMARY);
        JLabel brandVer = new JLabel("v" + ServerLauncher.APP_VERSION);
        brandVer.setFont(new Font("Segoe UI", Font.BOLD, 11));
        brandVer.setForeground(COLOR_EMERALD);
        brandBlock.add(brandTitle);
        brandBlock.add(brandVer);

        // Center / Right Navigation Tabs
        JPanel tabsBlock = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        tabsBlock.setOpaque(false);

        navDashboardBtn = new ModernButton("Dashboard", COLOR_EMERALD, Color.WHITE, 12, 10);
        navAdminBtn = new ModernButton("Cluster Admin", COLOR_BG_CARD, COLOR_TEXT_MUTED, 12, 10);
        navSettingsBtn = new ModernButton("Settings", COLOR_BG_CARD, COLOR_TEXT_MUTED, 12, 10);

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

        // Tab Container
        tabContainer.setBackground(COLOR_BG_DARK);
        tabContainer.add(buildDashboardTab(), "TAB_DASHBOARD");
        tabContainer.add(buildClusterAdminTab(), "TAB_ADMIN");
        tabContainer.add(buildSettingsTab(), "TAB_SETTINGS");

        panel.add(navHeader, BorderLayout.NORTH);
        panel.add(tabContainer, BorderLayout.CENTER);

        return panel;
    }

    private void switchTab(String tabKey) {
        tabLayout.show(tabContainer, tabKey);

        navDashboardBtn.setBackgroundColor("TAB_DASHBOARD".equals(tabKey) ? COLOR_EMERALD : COLOR_BG_CARD);
        navDashboardBtn.setForeground("TAB_DASHBOARD".equals(tabKey) ? Color.WHITE : COLOR_TEXT_MUTED);

        navAdminBtn.setBackgroundColor("TAB_ADMIN".equals(tabKey) ? COLOR_BLUE : COLOR_BG_CARD);
        navAdminBtn.setForeground("TAB_ADMIN".equals(tabKey) ? Color.WHITE : COLOR_TEXT_MUTED);

        navSettingsBtn.setBackgroundColor("TAB_SETTINGS".equals(tabKey) ? new Color(107, 114, 128) : COLOR_BG_CARD);
        navSettingsBtn.setForeground("TAB_SETTINGS".equals(tabKey) ? Color.WHITE : COLOR_TEXT_MUTED);

        if ("TAB_ADMIN".equals(tabKey)) {
            updateTestLogControls();
            refreshAdminTabState();
        } else if ("TAB_DASHBOARD".equals(tabKey)) {
            refreshCloudLockStatus(false);
        }
    }

    // =========================================================================
    // TAB 1: Dashboard (Pre-Launch & Live Runtime Observation)
    // =========================================================================
    private JPanel buildDashboardTab() {
        JPanel dashboard = new JPanel(new BorderLayout(0, 12));
        dashboard.setBackground(COLOR_BG_DARK);
        dashboard.setBorder(new EmptyBorder(16, 22, 16, 22));

        // Subheader: Host info and status radar
        JPanel subHeader = new JPanel(new BorderLayout(10, 0));
        subHeader.setOpaque(false);

        JPanel hostInfo = new JPanel(new GridLayout(2, 1, 0, 4));
        hostInfo.setOpaque(false);

        JPanel clusterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        clusterRow.setOpaque(false);

        clusterSelector = new JComboBox<>();
        clusterSelector.setFont(new Font("Segoe UI", Font.BOLD, 14));
        clusterSelector.setPreferredSize(new Dimension(280, 32));
        styleDarkComboBox(clusterSelector);

        clusterSelectorListener = e -> onClusterSelected();
        refreshClusterSelectorItems();

        ModernButton addClusterBtn = new ModernButton("+", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 14, 4);
        addClusterBtn.setToolTipText("Import or Create New Cluster Profile");
        addClusterBtn.setPreferredSize(new Dimension(36, 32));
        addClusterBtn.addActionListener(e -> showImportClusterDialog());

        clusterRow.add(clusterSelector);
        clusterRow.add(addClusterBtn);

        hostSubtitle = new JLabel("Host: " + ServerLauncher.getHostName() + " | Local Storage: " + rootDir.toString());
        hostSubtitle.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        hostSubtitle.setForeground(COLOR_TEXT_MUTED);

        hostInfo.add(clusterRow);
        hostInfo.add(hostSubtitle);

        JPanel telemetryWrapper = new JPanel(new GridLayout(2, 1, 0, 4));
        telemetryWrapper.setOpaque(false);

        JPanel telemetryBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 12, 0));
        telemetryBar.setOpaque(false);

        statusBadge = new JLabel("● Checking Cluster Availability...");
        statusBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        statusBadge.setForeground(COLOR_TEXT_MUTED);

        telemetryDiv1 = new VerticalDivider(14);

        playerRadarBadge = new JLabel("Offline");
        playerRadarBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        playerRadarBadge.setForeground(COLOR_TEXT_MUTED);
        playerRadarBadge.setToolTipText("Probing server status...");

        telemetryDiv2 = new VerticalDivider(14);
        telemetryDiv2.setVisible(false);

        latencyRadarBadge = new JLabel("-- ms");
        latencyRadarBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        latencyRadarBadge.setForeground(COLOR_TEXT_MUTED);
        latencyRadarBadge.setVisible(false);

        this.refreshBtn = new ModernButton("Refresh", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        refreshBtn.setPreferredSize(new Dimension(74, 28));
        refreshBtn.addActionListener(e -> handleManualRefresh());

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

        // Main Center Workspace
        JPanel center = new JPanel(new BorderLayout(0, 12));
        center.setOpaque(false);

        // Control & Memory Card
        ModernCard controlCard = new ModernCard();
        controlCard.setLayout(new BorderLayout(20, 12));
        controlCard.setBorder(new EmptyBorder(16, 20, 16, 20));

        // Left: Big Primary Action Button
        primaryActionBtn = new ModernButton("▶  START CLUSTER SERVER", COLOR_EMERALD, Color.WHITE, 15, 12);
        primaryActionBtn.setPreferredSize(new Dimension(320, 60));
        primaryActionBtn.addActionListener(e -> toggleServerAction());

        // Center: Dynamic RAM Allocation Slider
        JPanel ramBlock = new JPanel(new BorderLayout(0, 6));
        ramBlock.setOpaque(false);

        int totalSysRam = detectTotalPhysicalRamGb();
        int maxSlider = Math.max(4, totalSysRam - 3);
        int defaultRam = Math.min(8, Math.max(2, totalSysRam / 2));

        ramValueLabel = new JLabel("Memory Allocation: " + defaultRam + " GB RAM");
        ramValueLabel.setFont(new Font("Segoe UI", Font.BOLD, 13));
        ramValueLabel.setForeground(COLOR_TEXT_PRIMARY);

        ramSystemInfoLabel = new JLabel("System Memory: " + totalSysRam + " GB Total | Recommended: 6 GB - 12 GB");
        ramSystemInfoLabel.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        ramSystemInfoLabel.setForeground(COLOR_TEXT_MUTED);

        ramSlider = new JSlider(2, maxSlider, defaultRam);
        ramSlider.setOpaque(false);
        ramSlider.setMajorTickSpacing(2);
        ramSlider.setPaintTicks(true);
        ramSlider.addChangeListener(e -> {
            int val = ramSlider.getValue();
            ramValueLabel.setText("Memory Allocation: " + val + ".0 GB RAM");
            persistConfigRam(val + "G");
        });

        JPanel ramLabelsStack = new JPanel(new GridLayout(2, 1, 0, 2));
        ramLabelsStack.setOpaque(false);
        ramLabelsStack.add(ramValueLabel);
        ramLabelsStack.add(ramSystemInfoLabel);

        ramBlock.add(ramLabelsStack, BorderLayout.NORTH);
        ramBlock.add(ramSlider, BorderLayout.CENTER);

        // Right: Connection Address / Copy IP
        JPanel ipBlock = new JPanel(new GridLayout(2, 1, 0, 4));
        ipBlock.setOpaque(false);
        ipBlock.setPreferredSize(new Dimension(290, 56));

        JLabel addrLabel = new JLabel("Connection Address (PlayIt):");
        addrLabel.setFont(new Font("Segoe UI", Font.BOLD, 11));
        addrLabel.setForeground(COLOR_TEXT_MUTED);

        JPanel copyIpRow = new JPanel(new BorderLayout(6, 0));
        copyIpRow.setOpaque(false);
        ipAddressField = createDarkTextFieldWithText(resolveDynamicServerAddress());
        ipAddressField.setEditable(false);
        ipAddressField.setToolTipText("Click 'COPY IP' to copy server address to clipboard");
        copyIpBtn = new ModernButton("COPY IP", COLOR_BLUE, Color.WHITE, 11, 6);
        copyIpBtn.setPreferredSize(new Dimension(80, 28));
        copyIpBtn.addActionListener(e -> {
            copyToClipboard(ipAddressField.getText().trim());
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

        // Milestone Progress Stepper Card
        stepperPanel = buildMilestoneStepperCard();

        // Live Console and Command Deck
        ModernCard consoleCard = new ModernCard();
        consoleCard.setLayout(new BorderLayout(0, 8));
        consoleCard.setBorder(new EmptyBorder(10, 14, 10, 14));

        JLabel consoleHeader = new JLabel("Live Server Console & Command Stream");
        consoleHeader.setFont(new Font("Segoe UI", Font.BOLD, 12));
        consoleHeader.setForeground(COLOR_TEXT_MUTED);

        liveConsoleArea = new JTextArea();
        liveConsoleArea.setBackground(new Color(12, 12, 15));
        liveConsoleArea.setForeground(new Color(228, 228, 231));
        liveConsoleArea.setFont(new Font("Consolas", Font.PLAIN, 12));
        liveConsoleArea.setEditable(false);
        liveConsoleArea.setLineWrap(true);
        liveConsoleArea.setWrapStyleWord(true);
        JScrollPane consoleScroll = new JScrollPane(liveConsoleArea);
        consoleScroll.setBorder(new LineBorder(COLOR_BORDER, 1));
        consoleScroll.setPreferredSize(new Dimension(800, 240));

        JPanel cmdRow = new JPanel(new BorderLayout(8, 0));
        cmdRow.setOpaque(false);
        JLabel promptSymbol = new JLabel("Console: ");
        promptSymbol.setFont(new Font("Consolas", Font.BOLD, 13));
        promptSymbol.setForeground(COLOR_EMERALD);

        commandInputField = createDarkTextField("Type command (e.g. op Player, whitelist add Player, stop)...");
        commandInputField.setFont(new Font("Consolas", Font.PLAIN, 13));
        commandInputField.addActionListener(e -> dispatchConsoleCommand());

        sendCommandBtn = new ModernButton("EXECUTE", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        sendCommandBtn.setPreferredSize(new Dimension(95, 32));
        sendCommandBtn.addActionListener(e -> dispatchConsoleCommand());

        cmdRow.add(promptSymbol, BorderLayout.WEST);
        cmdRow.add(commandInputField, BorderLayout.CENTER);
        cmdRow.add(sendCommandBtn, BorderLayout.EAST);

        consoleCard.add(consoleHeader, BorderLayout.NORTH);
        consoleCard.add(consoleScroll, BorderLayout.CENTER);
        consoleCard.add(cmdRow, BorderLayout.SOUTH);

        // Assemble Upper Deck
        JPanel upperDeck = new JPanel(new BorderLayout(0, 10));
        upperDeck.setOpaque(false);
        upperDeck.add(controlCard, BorderLayout.NORTH);
        upperDeck.add(stepperPanel, BorderLayout.SOUTH);

        center.add(upperDeck, BorderLayout.NORTH);
        center.add(consoleCard, BorderLayout.CENTER);

        // Bottom: stack banners so simultaneous notices remain visible.
        updateBanner = buildUpdateBannerPanel();
        emergencyPushBanner = buildEmergencyPushBannerPanel();
        dashboardBottomBanners = new JPanel();
        dashboardBottomBanners.setLayout(new BoxLayout(dashboardBottomBanners, BoxLayout.Y_AXIS));
        dashboardBottomBanners.setOpaque(false);
        refreshBottomBannerLayout();

        // Top Section: Subheader + Warning Banners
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
        iconLbl.setForeground(COLOR_AMBER);

        JLabel textLbl = new JLabel("<html><b>Cluster Credentials Required:</b> Paste your invite token to link cloud synchronization and unlock server hosting.</html>");
        textLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        textLbl.setForeground(COLOR_AMBER);

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        left.add(iconLbl);
        left.add(textLbl);

        ModernButton enterKeyBtn = new ModernButton("Enter Invite Key", COLOR_AMBER, Color.WHITE, 11, 6);
        enterKeyBtn.setPreferredSize(new Dimension(140, 30));
        enterKeyBtn.addActionListener(e -> showClusterTokenDialog());

        banner.add(left, BorderLayout.CENTER);
        banner.add(enterKeyBtn, BorderLayout.EAST);
        banner.setVisible(!isConfigured());
        return banner;
    }

    private JPanel buildEmergencyPushBannerPanel() {
        JPanel banner = new JPanel(new BorderLayout(12, 0));
        banner.setBackground(new Color(48, 36, 18));
        banner.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(COLOR_AMBER, 1, true),
                new EmptyBorder(8, 16, 8, 16)
        ));
        banner.setVisible(false);

        emergencyPushBannerText = new JLabel();
        emergencyPushBannerText.setFont(new Font("Segoe UI", Font.BOLD, 12));
        emergencyPushBannerText.setForeground(COLOR_TEXT_PRIMARY);

        emergencyPushBtn = new ModernButton("PUSH & RELEASE", COLOR_AMBER, Color.WHITE, 12, 6);
        emergencyPushBtn.addActionListener(e -> handleEmergencyPushAction());

        banner.add(emergencyPushBannerText, BorderLayout.CENTER);
        banner.add(emergencyPushBtn, BorderLayout.EAST);
        return banner;
    }

    private void refreshBottomBannerLayout() {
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

    private void updateEmergencyPushBanner(boolean cloudReachable) {
        emergencyPushAvailable = cloudReachable;
        boolean show = cloudReachable && ServerLauncher.isEmergencyModeActive(rootDir);
        emergencyPushBanner.setVisible(show);
        if (show) {
            boolean running = isServerRunning;
            emergencyPushBannerText.setText(running
                    ? "Backblaze B2 is reachable. Safely stop the server, push its final save, and release the emergency reservation."
                    : "Backblaze B2 is reachable. Push the final save and release the emergency reservation.");
            emergencyPushBtn.setText(running ? "STOP, PUSH & RELEASE" : "PUSH & RELEASE");
            emergencyPushBtn.setEnabled(!isServerStopping && !emergencyPushInProgress.get());
        }
        refreshBottomBannerLayout();
    }

    private void initEmergencyReservationPolling() {
        emergencyReachabilityTimer = new javax.swing.Timer(300_000, e -> pollEmergencyReservationReachability());
        emergencyReachabilityTimer.setInitialDelay(10_000);
        emergencyReachabilityTimer.start();
        pollEmergencyReservationReachability();
    }

    private void pollEmergencyReservationReachability() {
        Path workspace = rootDir;
        if (!ServerLauncher.isEmergencyModeActive(workspace)) {
            SwingUtilities.invokeLater(() -> updateEmergencyPushBanner(false));
            return;
        }
        if (!isConfigured() || !isPollingEmergencyReservation.compareAndSet(false, true)) return;

        workerPool.submit(() -> {
            boolean reachable = false;
            try {
                Path configPath = workspace.resolve("config.json");
                String json = Files.readString(configPath);
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String rclone = ensureAndFindRclone(workspace);
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);
                reachable = ServerLauncher.isEmergencyCloudReservationReachable(workspace, rclone, b2Target);
            } catch (Exception ignored) {
                // Transient probe failures keep the push action hidden; the button reports actionable errors.
            } finally {
                isPollingEmergencyReservation.set(false);
            }
            boolean result = reachable;
            SwingUtilities.invokeLater(() -> {
                if (workspace.equals(rootDir)) updateEmergencyPushBanner(result);
            });
        });
    }

    private void handleEmergencyPushAction() {
        if (!emergencyPushAvailable || !ServerLauncher.isEmergencyModeActive(rootDir)) return;
        if (!emergencyPushInProgress.compareAndSet(false, true)) return;
        updateEmergencyPushBanner(emergencyPushAvailable);
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "emergency.push.requested",
                "source=gui, serverRunning=" + isServerRunning
                        + ", localGeneration=" + ServerLauncher.readLocalGeneration(rootDir));

        if (isServerRunning) {
            appendConsoleLog("[EMERGENCY PUSH] Safe shutdown requested. The final save will be pushed before the reservation is released.");
            terminateServerSession();
            return;
        }

        appendConsoleLog("[EMERGENCY PUSH] Starting final cloud push and emergency artifact cleanup...");
        Path workspace = rootDir;
        workerPool.submit(() -> {
            boolean completed = false;
            try {
                String json = Files.readString(workspace.resolve("config.json"));
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String rclone = ensureAndFindRclone(workspace);
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);
                int staleMin = ServerLauncher.extractJsonInt(json, "stale_timeout_minutes", 12);
                String bwLimit = ServerLauncher.extractJsonString(json, "b2_bandwidth_limit");
                String host = ServerLauncher.extractJsonString(
                        Files.readString(workspace.resolve(".emergency_host.json")), "host");
                completed = ServerLauncher.retryEmergencyFinalPush(
                        workspace, rclone, b2Target, host, staleMin, bwLimit, this::appendConsoleLog);
            } catch (Exception e) {
                appendConsoleLog("[EMERGENCY PUSH] Could not complete final push: " + e.getMessage());
            }

            boolean result = completed;
            SwingUtilities.invokeLater(() -> {
                emergencyPushInProgress.set(false);
                if (workspace.equals(rootDir)) {
                    if (result) {
                        appendConsoleLog("[SUCCESS] Emergency hosting is fully synchronized. The cloud lock and local emergency marker are cleared.");
                        invalidateCloudCache();
                        refreshCloudLockStatus(true);
                        updateEmergencyPushBanner(false);
                        showPostPushExportPrompt(ServerLauncher.readLocalGeneration(workspace));
                    } else {
                        appendConsoleLog("[WARN] Emergency push is incomplete. Local world data and any unreleased reservation were retained.");
                        updateEmergencyPushBanner(false);
                        pollEmergencyReservationReachability();
                    }
                }
            });
        });
    }

    private ModernCard buildJava25BannerPanel() {
        ModernCard banner = new ModernCard(8);
        banner.setCustomColors(new Color(38, 28, 14), new Color(180, 115, 20));
        banner.setLayout(new BorderLayout(14, 0));
        banner.setBorder(new EmptyBorder(8, 14, 8, 14));

        JLabel iconLbl = new JLabel("!");
        iconLbl.setFont(new Font("Segoe UI", Font.BOLD, 14));
        iconLbl.setForeground(COLOR_AMBER);

        JLabel textLbl = new JLabel("<html><b>Java 25 LTS Required:</b> PaperMC 26.x requires Java 25 or higher to run.</html>");
        textLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        textLbl.setForeground(COLOR_AMBER);

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        left.add(iconLbl);
        left.add(textLbl);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);

        ModernButton setupBtn = new ModernButton("Install / Setup Java 25", COLOR_AMBER, Color.WHITE, 11, 6);
        setupBtn.setPreferredSize(new Dimension(160, 30));
        setupBtn.addActionListener(e -> showJava25SetupDialog());

        ModernButton recheckBtn = new ModernButton("Re-Check", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        recheckBtn.setPreferredSize(new Dimension(85, 30));
        recheckBtn.addActionListener(e -> recheckJava25(true));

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
            lbl.setForeground(COLOR_TEXT_MUTED);
            stepperLabels[i] = lbl;
            stepsRow.add(lbl);
        }

        stepperProgressBar = new JProgressBar(0, 100);
        stepperProgressBar.setValue(0);
        stepperProgressBar.setPreferredSize(new Dimension(800, 6));
        stepperProgressBar.setForeground(COLOR_EMERALD);
        stepperProgressBar.setBackground(COLOR_BG_INPUT);
        stepperProgressBar.setBorderPainted(false);

        card.add(stepsRow, BorderLayout.NORTH);
        card.add(stepperProgressBar, BorderLayout.SOUTH);
        return card;
    }

    private void updateMilestoneStep(int index, String text, Color color, int progressPct) {
        SwingUtilities.invokeLater(() -> {
            if (index >= 0 && index < stepperLabels.length) {
                stepperLabels[index].setText(text);
                stepperLabels[index].setForeground(color);
            }
            stepperProgressBar.setValue(progressPct);
        });
    }

    private void resetMilestones() {
        String[] titles = {
                "1. Update Check",
                "2. Cloud Lock",
                "3. Cloud Sync",
                "4. Engine Boot",
                "5. Server Ready"
        };
        for (int i = 0; i < stepperLabels.length; i++) {
            updateMilestoneStep(i, titles[i], COLOR_TEXT_MUTED, 0);
        }
    }

    private JPanel buildUpdateBannerPanel() {
        JPanel banner = new JPanel(new BorderLayout(12, 0));
        banner.setBackground(new Color(24, 38, 54));
        banner.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(COLOR_BLUE, 1, true),
                new EmptyBorder(8, 16, 8, 16)
        ));
        banner.setVisible(false);

        updateBannerText = new JLabel("A new platform release is available on GitHub!");
        updateBannerText.setFont(new Font("Segoe UI", Font.BOLD, 12));
        updateBannerText.setForeground(COLOR_TEXT_PRIMARY);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);

        updateDownloadBtn = new ModernButton("Update & Restart", COLOR_BLUE, Color.WHITE, 12, 6);
        ModernButton dismissBtn = new ModernButton("Dismiss", COLOR_BG_CARD, COLOR_TEXT_MUTED, 12, 6);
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

    // =========================================================================
    // TAB 2: Cluster Admin (The Exact Governance Deck)
    // =========================================================================
    private JPanel buildClusterAdminTab() {
        JPanel panel = new JPanel(new BorderLayout(0, 16));
        panel.setBackground(COLOR_BG_DARK);
        panel.setBorder(new EmptyBorder(20, 30, 20, 30));

        // Header Title + Dedicated Test Log Control
        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setOpaque(false);

        JPanel headerText = new JPanel(new GridLayout(2, 1, 0, 4));
        headerText.setOpaque(false);
        adminClusterHeaderLabel = new JLabel("CLUSTER GOVERNANCE");
        adminClusterHeaderLabel.setFont(new Font("Segoe UI", Font.BOLD, 18));
        adminClusterHeaderLabel.setForeground(COLOR_TEXT_PRIMARY);

        JLabel headerSubtitle = new JLabel("Administrative operational controls, security unlock routines, and co-host invite key management.");
        headerSubtitle.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        headerSubtitle.setForeground(COLOR_TEXT_MUTED);
        headerText.add(adminClusterHeaderLabel);
        headerText.add(headerSubtitle);

        JPanel testLogBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        testLogBar.setOpaque(false);

        testLogStatusLabel = new JLabel();
        testLogStatusLabel.setFont(new Font("Segoe UI", Font.BOLD, 11));
        testLogStatusLabel.setForeground(COLOR_AMBER);
        testLogStatusLabel.setVisible(false);

        testLogToggleBtn = new ModernButton("Start Test Log", COLOR_BG_CARD, COLOR_TEXT_MUTED, 11, 6);
        testLogToggleBtn.setPreferredSize(new Dimension(118, 28));
        testLogToggleBtn.setToolTipText("Start a dedicated titled log file under logs/ for isolated break testing");
        testLogToggleBtn.addActionListener(e -> toggleTestLogSession());

        testLogBar.add(testLogStatusLabel);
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
        inviteTitle.setForeground(COLOR_TEXT_PRIMARY);

        JPanel keyRow = new JPanel(new BorderLayout(8, 0));
        keyRow.setOpaque(false);
        keyRow.setPreferredSize(new Dimension(0, 34));
        keyRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));

        adminInviteKeyField = createDarkTextFieldWithText("mc-cluster://...");
        adminInviteKeyField.setFont(new Font("Consolas", Font.PLAIN, 12));
        adminInviteKeyField.setEditable(false);
        adminInviteKeyField.setPreferredSize(new Dimension(0, 34));

        JPanel keyActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        keyActions.setOpaque(false);
        adminCopyKeyBtn = new ModernButton("COPY KEY", COLOR_BLUE, Color.WHITE, 12, 6);
        adminCopyKeyBtn.setPreferredSize(new Dimension(100, 32));
        adminCopyKeyBtn.addActionListener(e -> {
            copyToClipboard(adminInviteKeyField.getText().trim());
            adminCopyKeyBtn.setText("COPIED!");
            Timer t = new Timer(1500, ev -> adminCopyKeyBtn.setText("COPY KEY"));
            t.setRepeats(false);
            t.start();
        });

        adminRefreshKeyBtn = new ModernButton("REFRESH", COLOR_BG_CARD, COLOR_TEXT_MUTED, 11, 6);
        adminRefreshKeyBtn.setPreferredSize(new Dimension(90, 32));
        adminRefreshKeyBtn.addActionListener(e -> generateAndDisplayInviteToken());

        keyActions.add(adminCopyKeyBtn);
        keyActions.add(adminRefreshKeyBtn);

        keyRow.add(adminInviteKeyField, BorderLayout.CENTER);
        keyRow.add(keyActions, BorderLayout.EAST);

        JLabel shareNote = new JLabel("Share this key with trusted friends so they can import it and co-host anytime with zero setup.");
        shareNote.setFont(new Font("Segoe UI", Font.ITALIC, 11));
        shareNote.setForeground(COLOR_TEXT_MUTED);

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
        starterTitle.setForeground(COLOR_EMERALD);

        JLabel starterDesc = new JLabel("<html>Export world, plugins, and runtime to 'YYYY-MM-DD-cohost-files-gen-#.zip' to sync with co-hosts offline without spending Backblaze download quota.</html>");
        starterDesc.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        starterDesc.setForeground(COLOR_TEXT_MUTED);

        JPanel textStack = new JPanel(new GridLayout(2, 1, 0, 4));
        textStack.setOpaque(false);
        textStack.add(starterTitle);
        textStack.add(starterDesc);

        JPanel starterActions = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        starterActions.setOpaque(false);

        ModernButton exportZipBtn = new ModernButton("EXPORT COHOST FILES (.zip)", COLOR_EMERALD, Color.WHITE, 12, 8);
        exportZipBtn.setPreferredSize(new Dimension(240, 42));
        exportZipBtn.addActionListener(e -> exportStarterPackAction());

        ModernButton importZipBtn = new ModernButton("IMPORT COHOST FILES (.zip)", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 12, 8);
        importZipBtn.setPreferredSize(new Dimension(240, 42));
        importZipBtn.addActionListener(e -> showImportClusterDialog());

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

        // Sub-Card A: Remote Stop
        JPanel stopRow = new JPanel(new BorderLayout(12, 0));
        stopRow.setOpaque(false);
        adminRemoteStopBtn = new ModernButton("REQUEST REMOTE STOP", COLOR_ROSE, Color.WHITE, 12, 8);
        adminRemoteStopBtn.setPreferredSize(new Dimension(240, 42));
        adminRemoteStopBtn.addActionListener(e -> handleRemoteStopRequest());

        JPanel stopInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        stopInfo.setOpaque(false);
        JLabel stopTitle = new JLabel("Order Graceful Remote Shutdown");
        stopTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        stopTitle.setForeground(COLOR_TEXT_PRIMARY);
        JLabel stopDesc = new JLabel("Broadcasts a 30s countdown to the active host and orders a graceful save and cloud sync.");
        stopDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        stopDesc.setForeground(COLOR_TEXT_MUTED);
        stopInfo.add(stopTitle);
        stopInfo.add(stopDesc);

        stopRow.add(adminRemoteStopBtn, BorderLayout.WEST);
        stopRow.add(stopInfo, BorderLayout.CENTER);

        // Sub-Card B: Emergency Force Unlock
        JPanel unlockRow = new JPanel(new BorderLayout(12, 0));
        unlockRow.setOpaque(false);
        adminForceUnlockBtn = new ModernButton("EMERGENCY FORCE UNLOCK", COLOR_AMBER, Color.WHITE, 12, 8);
        adminForceUnlockBtn.setPreferredSize(new Dimension(240, 42));
        adminForceUnlockBtn.addActionListener(e -> handleEmergencyUnlockRequest());

        JPanel unlockInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        unlockInfo.setOpaque(false);
        JLabel unlockTitle = new JLabel("Release Stuck Distributed Cloud Lock");
        unlockTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        unlockTitle.setForeground(COLOR_TEXT_PRIMARY);
        JLabel unlockDesc = new JLabel("Releases stuck cloud lock if a hoster suffered a hard crash or power outage.");
        unlockDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        unlockDesc.setForeground(COLOR_TEXT_MUTED);
        unlockInfo.add(unlockTitle);
        unlockInfo.add(unlockDesc);

        unlockRow.add(adminForceUnlockBtn, BorderLayout.WEST);
        unlockRow.add(unlockInfo, BorderLayout.CENTER);

        // Sub-Card C: Cloud Runtime & Config Distribution
        JPanel syncDistRow = new JPanel(new BorderLayout(12, 0));
        syncDistRow.setOpaque(false);
        ModernButton adminSyncDistBtn = new ModernButton("SYNC CONFIGS & PLUGINS", COLOR_BLUE, Color.WHITE, 12, 8);
        adminSyncDistBtn.setPreferredSize(new Dimension(240, 42));
        adminSyncDistBtn.addActionListener(e -> handlePublishAdminDistribution(adminSyncDistBtn));

        JPanel syncDistInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        syncDistInfo.setOpaque(false);
        JLabel syncDistTitle = new JLabel("Push Server Runtime, Plugins & Configurations");
        syncDistTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        syncDistTitle.setForeground(COLOR_TEXT_PRIMARY);
        JLabel syncDistDesc = new JLabel("Uploads plugins/, server.properties, spigot/bukkit configs, and custom binaries to the cluster cloud.");
        syncDistDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        syncDistDesc.setForeground(COLOR_TEXT_MUTED);
        syncDistInfo.add(syncDistTitle);
        syncDistInfo.add(syncDistDesc);

        syncDistRow.add(adminSyncDistBtn, BorderLayout.WEST);
        syncDistRow.add(syncDistInfo, BorderLayout.CENTER);

        // Sub-Card C2: Update / Switch Minecraft Server Core (PaperMC or Custom JAR)
        JPanel updateCoreRow = new JPanel(new BorderLayout(12, 0));
        updateCoreRow.setOpaque(false);
        ModernButton adminUpdateCoreBtn = new ModernButton("UPDATE PAPER CORE", COLOR_EMERALD, Color.WHITE, 12, 8);
        adminUpdateCoreBtn.setPreferredSize(new Dimension(240, 42));
        adminUpdateCoreBtn.addActionListener(e -> handleUpdateCoreDialog(adminUpdateCoreBtn));

        JPanel updateCoreInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        updateCoreInfo.setOpaque(false);
        JLabel updateCoreTitle = new JLabel("Update / Switch Minecraft Server Core (PaperMC / Custom JAR)");
        updateCoreTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        updateCoreTitle.setForeground(COLOR_TEXT_PRIMARY);
        JLabel updateCoreDesc = new JLabel("Upgrades bin/core.dat and pins its SHA-256 in cloud manifest.json, forcing co-hosts to match on next boot.");
        updateCoreDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        updateCoreDesc.setForeground(COLOR_TEXT_MUTED);
        updateCoreInfo.add(updateCoreTitle);
        updateCoreInfo.add(updateCoreDesc);

        updateCoreRow.add(adminUpdateCoreBtn, BorderLayout.WEST);
        updateCoreRow.add(updateCoreInfo, BorderLayout.CENTER);

        // Sub-Card D: Cloud Storage Cleanup
        JPanel cleanStorageRow = new JPanel(new BorderLayout(12, 0));
        cleanStorageRow.setOpaque(false);
        ModernButton adminCleanStorageBtn = new ModernButton("CLEAN CLOUD STORAGE", COLOR_PURPLE, Color.WHITE, 12, 8);
        adminCleanStorageBtn.setPreferredSize(new Dimension(240, 42));
        adminCleanStorageBtn.addActionListener(e -> handleCleanStorage(adminCleanStorageBtn));

        JPanel cleanStorageInfo = new JPanel(new GridLayout(2, 1, 0, 2));
        cleanStorageInfo.setOpaque(false);
        JLabel cleanStorageTitle = new JLabel("Purge Dead Chunk Revisions & Free Storage");
        cleanStorageTitle.setFont(new Font("Segoe UI", Font.BOLD, 12));
        cleanStorageTitle.setForeground(COLOR_TEXT_PRIMARY);
        JLabel cleanStorageDesc = new JLabel("Deletes hidden superseded chunk revisions on B2, preserving the latest active save.");
        cleanStorageDesc.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        cleanStorageDesc.setForeground(COLOR_TEXT_MUTED);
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
        adminGenLabel.setForeground(COLOR_TEXT_PRIMARY);

        adminCoreLabel = new JLabel("Server Core Binary: Checking bin/core.dat...");
        adminCoreLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        adminCoreLabel.setForeground(COLOR_TEXT_MUTED);

        adminCloudLabel = new JLabel("Cloud Provider: Backblaze B2 (Isolated Bucket) | Anti-Collision OCC Active");
        adminCloudLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        adminCloudLabel.setForeground(COLOR_TEXT_MUTED);
        statsStack.add(adminGenLabel);
        statsStack.add(adminCoreLabel);
        statsStack.add(adminCloudLabel);

        JPanel folderActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
        folderActions.setOpaque(false);

        refreshCloudBtn = new ModernButton("Refresh Cloud", COLOR_BG_CARD, COLOR_BLUE, 11, 6);
        refreshCloudBtn.setToolTipText("Re-query Backblaze B2 for latest cloud world generation & status (15s cooldown)");
        refreshCloudBtn.addActionListener(e -> handleManualRefresh());

        ModernButton openDirBtn = new ModernButton("Open Server Folder", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        openDirBtn.addActionListener(e -> openPathInExplorer(rootDir));

        ModernButton openPluginsBtn = new ModernButton("Open Plugins Folder", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        openPluginsBtn.addActionListener(e -> openPathInExplorer(rootDir.resolve("plugins")));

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

    private void updateAdminLabels(ServerLauncher.CloudGenerationResult cloudCheck, String bucket) {
        if (adminGenLabel == null || adminCloudLabel == null || cloudCheck == null) return;
        int localGen = ServerLauncher.readLocalGeneration(rootDir);
        if (cloudCheck.status() == ServerLauncher.CloudGenerationResult.Status.OK) {
            adminGenLabel.setText("Active World Generation: #" + cloudCheck.generation() + " (Local Base: #" + localGen + ")");
            adminGenLabel.setForeground(COLOR_TEXT_PRIMARY);
            adminGenLabel.setToolTipText("Cloud generation verified from Backblaze B2");
            adminCloudLabel.setText("Cloud Provider: Backblaze B2 (" + (bucket != null ? bucket : "") + ") | Anti-Collision Active");
            adminCloudLabel.setForeground(COLOR_TEXT_MUTED);
        } else if (cloudCheck.status() == ServerLauncher.CloudGenerationResult.Status.FRESH_BUCKET) {
            adminGenLabel.setText("Active World Generation: #1 [Fresh Bucket] (Local Base: #" + localGen + ")");
            adminGenLabel.setForeground(COLOR_BLUE);
            adminGenLabel.setToolTipText("No remote manifest found; starting fresh generation");
            adminCloudLabel.setText("Cloud Provider: Backblaze B2 (" + (bucket != null ? bucket : "") + ") | Initializing");
            adminCloudLabel.setForeground(COLOR_TEXT_MUTED);
        } else {
            adminGenLabel.setText("Active World Generation: [Error: " + cloudCheck.status() + "] (Local Base: #" + localGen + ")");
            adminGenLabel.setForeground(COLOR_ROSE);
            adminGenLabel.setToolTipText(cloudCheck.detailMessage());
            adminCloudLabel.setText("Cloud Error: " + cloudCheck.detailMessage());
            adminCloudLabel.setForeground(COLOR_ROSE);
        }
        if (adminCoreLabel != null) {
            PaperDownloader.CoreMetadata localCore = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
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
                adminCoreLabel.setForeground(matches ? COLOR_EMERALD : COLOR_AMBER);
            } else {
                adminCoreLabel.setText("Server Core: Local [" + localSummary + "] | Cloud Pin: Unpinned (legacy manifest)");
                adminCoreLabel.setForeground(COLOR_TEXT_MUTED);
            }
        }
    }

    private void refreshAdminTabState() {
        generateAndDisplayInviteToken();
        if (lastCloudGenerationResult != null) {
            Path cfg = rootDir.resolve("config.json");
            String bucket = "";
            try {
                if (Files.exists(cfg)) {
                    bucket = ServerLauncher.extractJsonString(Files.readString(cfg), "b2_bucket");
                }
            } catch (Exception ignored) {}
            updateAdminLabels(lastCloudGenerationResult, bucket);
        } else {
            refreshCloudLockStatus(false);
        }
    }

    private void generateAndDisplayInviteToken() {
        try {
            Path cfg = rootDir.resolve("config.json");
            if (!Files.exists(cfg)) return;
            String json = Files.readString(cfg);
            String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
            String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
            String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
            int stale = ServerLauncher.extractJsonInt(json, "stale_timeout_minutes", 10);
            String bw = ServerLauncher.extractJsonString(json, "b2_bandwidth_limit");
            if (bw == null || bw.isEmpty()) bw = "10M";

            String domain = ServerLauncher.extractJsonString(json, "domain");
            if (domain == null || domain.isEmpty()) {
                domain = ServerLauncher.extractJsonString(json, "server_address");
            }
            if (domain == null || domain.isEmpty()) {
                domain = ServerLauncher.extractJsonString(json, "playit_address");
            }
            if (domain == null || domain.isEmpty()) {
                domain = ServerLauncher.resolvePlayitAddressFromToml(rootDir);
                if (domain != null && !domain.isEmpty()) {
                    ServerLauncher.saveServerAddressToConfig(rootDir, domain);
                }
            }
            String tokenVal = ServerLauncher.extractJsonString(json, "token");

            ClusterToken.ClusterConfig config = new ClusterToken.ClusterConfig(bucket, keyId, appKey, stale, bw, domain, tokenVal);
            String token = ClusterToken.encode(config);
            adminInviteKeyField.setText(token);
            if (settingsTokenField != null && !settingsTokenField.hasFocus()) {
                settingsTokenField.setText(token);
            }
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // TAB 3: Settings (Directory Selection, Backblaze B2 Keys & Throttle Limits)
    // =========================================================================
    private JPanel buildSettingsTab() {
        JPanel panel = new JPanel(new BorderLayout(0, 16));
        panel.setBackground(COLOR_BG_DARK);
        panel.setBorder(new EmptyBorder(20, 30, 20, 30));

        JPanel header = new JPanel(new GridLayout(2, 1, 0, 4));
        header.setOpaque(false);
        JLabel title = new JLabel("Cluster Settings & Configuration");
        title.setFont(new Font("Segoe UI", Font.BOLD, 18));
        title.setForeground(COLOR_TEXT_PRIMARY);
        JLabel sub = new JLabel("Adjust local storage pathways, Backblaze B2 credentials, and sync throttle limits.");
        sub.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        sub.setForeground(COLOR_TEXT_MUTED);
        header.add(title);
        header.add(sub);

        ModernCard formCard = new ModernCard();
        formCard.setLayout(new BoxLayout(formCard, BoxLayout.Y_AXIS));
        formCard.setBorder(new EmptyBorder(20, 24, 20, 24));

        // Row 1: Storage directory
        JPanel pathRow = new JPanel(new BorderLayout(10, 0));
        pathRow.setOpaque(false);
        pathRow.setPreferredSize(new Dimension(0, 36));
        pathRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        settingsStorageField = createDarkTextFieldWithText(rootDir.toString());
        settingsStorageField.setPreferredSize(new Dimension(0, 36));
        settingsStorageField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        ModernButton browseBtn = new ModernButton("Browse...", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        browseBtn.setPreferredSize(new Dimension(90, 36));
        browseBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser(rootDir.toFile());
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                settingsStorageField.setText(chooser.getSelectedFile().getAbsolutePath());
            }
        });

        JLabel pathLbl = new JLabel("Storage Directory:");
        pathLbl.setPreferredSize(new Dimension(180, 36));
        pathLbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        pathLbl.setForeground(COLOR_TEXT_MUTED);

        pathRow.add(pathLbl, BorderLayout.WEST);
        pathRow.add(settingsStorageField, BorderLayout.CENTER);
        pathRow.add(browseBtn, BorderLayout.EAST);

        // Row 2: Master Cluster Invite Key (One-String Authentication)
        JPanel tokenRow = new JPanel(new BorderLayout(8, 0));
        tokenRow.setOpaque(false);
        tokenRow.setPreferredSize(new Dimension(0, 36));
        tokenRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        settingsTokenField = new PlaceholderTextField("", "mc-cluster://...");
        settingsTokenField.setFont(new Font("Consolas", Font.PLAIN, 12));
        settingsTokenField.setPreferredSize(new Dimension(0, 36));

        ModernButton copyTokenBtn = new ModernButton("Copy", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        copyTokenBtn.setPreferredSize(new Dimension(85, 36));
        copyTokenBtn.addActionListener(e -> {
            String val = settingsTokenField.getText().trim();
            if (!val.isEmpty()) {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(val), null);
                copyTokenBtn.setText("Copied!");
                Timer t = new Timer(1500, ev -> copyTokenBtn.setText("Copy"));
                t.setRepeats(false);
                t.start();
            }
        });

        tokenRow.add(settingsTokenField, BorderLayout.CENTER);
        tokenRow.add(copyTokenBtn, BorderLayout.EAST);

        settingsTokenFeedbackLbl = new JLabel("Paste an mc-cluster:// invite token to instantly configure cluster credentials");
        settingsTokenFeedbackLbl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        settingsTokenFeedbackLbl.setForeground(COLOR_TEXT_MUTED);

        settingsTokenField.addKeyListener(new KeyAdapter() {
            @Override
            public void keyReleased(KeyEvent e) {
                String raw = settingsTokenField.getText().trim();
                if (raw.startsWith(ClusterToken.PREFIX)) {
                    ClusterToken.ClusterConfig cfg = ClusterToken.decode(raw);
                    if (cfg != null && cfg.bucket() != null && !cfg.bucket().isEmpty()) {
                        settingsBucketField.setText(cfg.bucket());
                        settingsKeyIdField.setText(cfg.keyId());
                        settingsAppKeyField.setText(cfg.appKey());
                        if (cfg.bandwidthLimit() != null && !cfg.bandwidthLimit().isEmpty()) {
                            settingsBwLimitField.setText(cfg.bandwidthLimit());
                        }
                        settingsTokenFeedbackLbl.setText("✔ Valid token detected: " + cfg.bucket() + " (Click 'Save Configuration' below to apply)");
                        settingsTokenFeedbackLbl.setForeground(COLOR_EMERALD);
                        return;
                    }
                }
                if (raw.isEmpty()) {
                    settingsTokenFeedbackLbl.setText("Paste an mc-cluster:// invite token to configure cluster credentials");
                    settingsTokenFeedbackLbl.setForeground(COLOR_TEXT_MUTED);
                } else {
                    settingsTokenFeedbackLbl.setText("✖ Invalid mc-cluster:// token format");
                    settingsTokenFeedbackLbl.setForeground(COLOR_ROSE);
                }
            }
        });

        // Advanced Manual B2 Credentials Panel
        settingsBucketField = createDarkTextField("e.g. my-minecraft-cluster");
        settingsKeyIdField = createDarkTextField("e.g. 004a1b2c3d4e5f00000000001");
        settingsAppKeyField = createDarkTextField("e.g. K004xxxxxxxxxxxxxxxxxxxxxxxxx");
        settingsBwLimitField = createDarkTextField("e.g. 10M (optional)");

        // Heartbeat and Autosave spinners
        JPanel timingRow = new JPanel(new GridLayout(1, 2, 20, 0));
        timingRow.setOpaque(false);
        timingRow.setPreferredSize(new Dimension(0, 36));
        timingRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        JPanel hbBlock = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        hbBlock.setOpaque(false);
        JLabel hbLbl = new JLabel("Heartbeat Interval (sec):");
        hbLbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        hbLbl.setForeground(COLOR_TEXT_MUTED);
        hbBlock.add(hbLbl);
        settingsHeartbeatSpinner = new JSpinner(new SpinnerNumberModel(300, 30, 600, 10));
        styleDarkSpinner(settingsHeartbeatSpinner, 85, 32);
        hbBlock.add(settingsHeartbeatSpinner);

        JPanel asBlock = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        asBlock.setOpaque(false);
        JLabel asLbl = new JLabel("Autosave Snapshot (min):");
        asLbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        asLbl.setForeground(COLOR_TEXT_MUTED);
        asBlock.add(asLbl);
        settingsAutosaveSpinner = new JSpinner(new SpinnerNumberModel(15, 5, 120, 5));
        styleDarkSpinner(settingsAutosaveSpinner, 85, 32);
        asBlock.add(settingsAutosaveSpinner);

        timingRow.add(hbBlock);
        timingRow.add(asBlock);

        JPanel advancedPanel = new JPanel();
        advancedPanel.setLayout(new BoxLayout(advancedPanel, BoxLayout.Y_AXIS));
        advancedPanel.setOpaque(false);
        advancedPanel.setVisible(false);

        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("Backblaze Bucket:", settingsBucketField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("Application Key ID:", settingsKeyIdField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("Application Key Secret:", settingsAppKeyField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("Upload Bandwidth Limit:", settingsBwLimitField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(timingRow);

        JButton toggleAdvancedBtn = new JButton("▶  Advanced Configuration (Manual B2 Credentials)");
        toggleAdvancedBtn.setFont(new Font("Segoe UI", Font.BOLD, 12));
        toggleAdvancedBtn.setForeground(COLOR_TEXT_MUTED);
        toggleAdvancedBtn.setContentAreaFilled(false);
        toggleAdvancedBtn.setBorderPainted(false);
        toggleAdvancedBtn.setFocusPainted(false);
        toggleAdvancedBtn.setCursor(new Cursor(Cursor.HAND_CURSOR));
        toggleAdvancedBtn.setHorizontalAlignment(SwingConstants.LEFT);
        toggleAdvancedBtn.addActionListener(e -> {
            boolean vis = !advancedPanel.isVisible();
            advancedPanel.setVisible(vis);
            toggleAdvancedBtn.setText(vis ? "▼  Advanced Configuration (Manual B2 Credentials)" : "▶  Advanced Configuration (Manual B2 Credentials)");
            formCard.revalidate();
            formCard.repaint();
        });

        formCard.add(pathRow);
        formCard.add(Box.createVerticalStrut(14));
        formCard.add(createLabeledRow("Cluster Invite Key:", tokenRow));
        formCard.add(Box.createVerticalStrut(4));

        JPanel feedbackRow = new JPanel(new BorderLayout(10, 0));
        feedbackRow.setOpaque(false);
        feedbackRow.add(Box.createHorizontalStrut(190), BorderLayout.WEST);
        feedbackRow.add(settingsTokenFeedbackLbl, BorderLayout.CENTER);
        formCard.add(feedbackRow);

        formCard.add(Box.createVerticalStrut(16));
        formCard.add(toggleAdvancedBtn);
        formCard.add(advancedPanel);

        // Populate initial values
        loadSettingsIntoFields();

        // Footer Actions
        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footer.setOpaque(false);

        ModernButton saveBtn = new ModernButton("Save Configuration", COLOR_EMERALD, Color.WHITE, 13, 8);
        saveBtn.setPreferredSize(new Dimension(180, 40));
        saveBtn.addActionListener(e -> saveSettingsFromFields());

        footer.add(saveBtn);

        JPanel contentWrap = new JPanel(new BorderLayout());
        contentWrap.setOpaque(false);
        contentWrap.add(formCard, BorderLayout.NORTH);

        panel.add(header, BorderLayout.NORTH);
        panel.add(contentWrap, BorderLayout.CENTER);
        panel.add(footer, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel createLabeledRow(String label, JComponent comp) {
        JPanel p = new JPanel(new BorderLayout(10, 0));
        p.setOpaque(false);
        p.setPreferredSize(new Dimension(0, 36));
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        JLabel l = new JLabel(label);
        l.setPreferredSize(new Dimension(180, 36));
        l.setFont(new Font("Segoe UI", Font.BOLD, 12));
        l.setForeground(COLOR_TEXT_MUTED);

        comp.setPreferredSize(new Dimension(0, 36));
        comp.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        p.add(l, BorderLayout.WEST);
        p.add(comp, BorderLayout.CENTER);
        return p;
    }

    private void loadSettingsIntoFields() {
        try {
            Path cfg = rootDir.resolve("config.json");
            if (!Files.exists(cfg)) return;
            String json = Files.readString(cfg);
            String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
            String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
            String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
            String bw = ServerLauncher.extractJsonString(json, "b2_bandwidth_limit");

            settingsBucketField.setText(bucket != null ? bucket : "");
            settingsKeyIdField.setText(keyId != null ? keyId : "");
            settingsAppKeyField.setText(appKey != null ? appKey : "");
            settingsBwLimitField.setText(bw != null ? bw : "");

            settingsHeartbeatSpinner.setValue(ServerLauncher.extractJsonInt(json, "heartbeat_seconds", 300));
            settingsAutosaveSpinner.setValue(ServerLauncher.extractJsonInt(json, "save_interval_minutes", 60));

            if (bucket != null && keyId != null && appKey != null && !bucket.isEmpty() && !keyId.isEmpty() && !appKey.isEmpty()) {
                String domain = ServerLauncher.extractJsonString(json, "domain");
                String tokenVal = ServerLauncher.extractJsonString(json, "token");
                int stale = ServerLauncher.extractJsonInt(json, "stale_timeout_minutes", 10);
                ClusterToken.ClusterConfig config = new ClusterToken.ClusterConfig(bucket, keyId, appKey, stale, bw, domain, tokenVal);
                String tokenStr = ClusterToken.encode(config);
                if (settingsTokenField != null && !settingsTokenField.hasFocus()) {
                    settingsTokenField.setText(tokenStr);
                }
                if (settingsTokenFeedbackLbl != null && !settingsTokenField.hasFocus()) {
                    settingsTokenFeedbackLbl.setText("✔ Active cluster token generated from configuration");
                    settingsTokenFeedbackLbl.setForeground(COLOR_EMERALD);
                }
            }
        } catch (Exception ignored) {}
    }

    private void saveSettingsFromFields() {
        saveSettingsFromFieldsInternal(true);
    }

    private void saveSettingsFromFieldsInternal(boolean showConfirmation) {
        try {
            Path cfg = rootDir.resolve("config.json");
            String domain = "";
            String token = "";
            String serverJar = "bin/core.dat";
            String sAddr = "";
            if (Files.exists(cfg)) {
                String oldJson = Files.readString(cfg);
                domain = ServerLauncher.extractJsonString(oldJson, "domain");
                token = ServerLauncher.extractJsonString(oldJson, "token");
                serverJar = ServerLauncher.extractJsonString(oldJson, "server_jar");
                if (serverJar == null || serverJar.isEmpty()) serverJar = "bin/core.dat";
                sAddr = ServerLauncher.extractJsonString(oldJson, "server_address");
            }
            if (sAddr == null || sAddr.isEmpty()) {
                sAddr = ServerLauncher.resolvePlayitAddressFromToml(rootDir);
            }
            if (settingsTokenField != null) {
                String tokenInput = settingsTokenField.getText().trim();
                if (tokenInput.startsWith(ClusterToken.PREFIX)) {
                    ClusterToken.ClusterConfig cfgFromToken = ClusterToken.decode(tokenInput);
                    if (cfgFromToken != null && cfgFromToken.bucket() != null && !cfgFromToken.bucket().isEmpty()) {
                        settingsBucketField.setText(cfgFromToken.bucket());
                        settingsKeyIdField.setText(cfgFromToken.keyId());
                        settingsAppKeyField.setText(cfgFromToken.appKey());
                        if (cfgFromToken.bandwidthLimit() != null && !cfgFromToken.bandwidthLimit().isEmpty()) {
                            settingsBwLimitField.setText(cfgFromToken.bandwidthLimit());
                        }
                        if (cfgFromToken.domain() != null && !cfgFromToken.domain().isEmpty()) {
                            domain = cfgFromToken.domain().trim();
                            sAddr = cfgFromToken.domain().trim();
                        }
                    }
                }
            }
            if ((domain == null || domain.isEmpty()) && sAddr != null && !sAddr.isEmpty()) {
                domain = sAddr.trim();
            }
            StringBuilder sb = new StringBuilder("{\n");
            sb.append("  \"server_jar\": \"").append(serverJar).append("\",\n");
            if (sAddr != null && !sAddr.isEmpty()) {
                sb.append("  \"server_address\": \"").append(sAddr.trim()).append("\",\n");
            }
            sb.append("  \"b2_bucket\": \"").append(settingsBucketField.getText().trim()).append("\",\n");
            sb.append("  \"b2_key_id\": \"").append(settingsKeyIdField.getText().trim().replaceAll("[^a-zA-Z0-9]", "")).append("\",\n");
            sb.append("  \"b2_application_key\": \"").append(settingsAppKeyField.getText().trim()).append("\",\n");
            sb.append("  \"java_memory\": \"").append(ramSlider.getValue()).append("G\",\n");
            sb.append("  \"stale_timeout_minutes\": 12,\n");
            sb.append("  \"b2_bandwidth_limit\": \"").append(settingsBwLimitField.getText().trim()).append("\",\n");
            sb.append("  \"heartbeat_seconds\": ").append(settingsHeartbeatSpinner.getValue()).append(",\n");
            sb.append("  \"save_interval_minutes\": ").append(settingsAutosaveSpinner.getValue());
            if (domain != null && !domain.isEmpty()) {
                sb.append(",\n  \"domain\": \"").append(domain).append("\"");
            }
            if (token != null && !token.isEmpty()) {
                sb.append(",\n  \"token\": \"").append(token).append("\"");
            }
            sb.append("\n}\n");
            Files.writeString(cfg, sb.toString());
            generateAndDisplayInviteToken();
            loadSettingsIntoFields();
            updatePrimaryButtonState();
            invalidateCloudCache();
            refreshCloudLockStatus(true);
            if (showConfirmation) {
                JOptionPane.showMessageDialog(this, "Configuration successfully saved!", "Settings Saved", JOptionPane.INFORMATION_MESSAGE);
            }
        } catch (Exception ex) {
            if (showConfirmation) {
                JOptionPane.showMessageDialog(this, "Failed to save settings: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    // =========================================================================
    // Onboarding Deck (The First-Run Wizard Matching Wireframe Phase 1 & 4)
    // =========================================================================
    private JPanel buildOnboardingDeck() {
        JPanel deck = new JPanel(new BorderLayout());
        deck.setBackground(COLOR_BG_DARK);
        deck.setBorder(new EmptyBorder(30, 40, 30, 40));

        CardLayout wizardCards = new CardLayout();
        JPanel wizardContainer = new JPanel(wizardCards);
        wizardContainer.setOpaque(false);

        // Screen 1: Welcome Choice
        JPanel choiceScreen = new JPanel(new BorderLayout(0, 24));
        choiceScreen.setOpaque(false);

        JPanel header = new JPanel(new GridLayout(2, 1, 0, 4));
        header.setOpaque(false);
        JLabel title = new JLabel("Welcome to Minecraft Cluster Orchestrator", SwingConstants.CENTER);
        title.setFont(new Font("Segoe UI", Font.BOLD, 22));
        title.setForeground(COLOR_TEXT_PRIMARY);

        JLabel sub = new JLabel("Distributed, 24/7 multiplayer hosting across multiple friends' PCs with zero server rental costs.", SwingConstants.CENTER);
        sub.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        sub.setForeground(COLOR_TEXT_MUTED);
        header.add(title);
        header.add(sub);

        JPanel choiceRow = new JPanel(new GridLayout(1, 3, 20, 0));
        choiceRow.setOpaque(false);
        choiceRow.setBorder(new EmptyBorder(20, 20, 30, 20));

        // Card A: Create a Cluster (Admin)
        ModernCard createCard = new ModernCard();
        createCard.setLayout(new BorderLayout(0, 14));
        createCard.setBorder(new EmptyBorder(26, 24, 26, 24));

        JLabel createIconTitle = new JLabel("CREATE A CLUSTER", SwingConstants.CENTER);
        createIconTitle.setFont(new Font("Segoe UI", Font.BOLD, 17));
        createIconTitle.setForeground(COLOR_EMERALD);

        JTextArea createText = new JTextArea("Host your own shared world with friends using free Backblaze B2. You will generate an invite key to share with your co-hosts and choose whether to adopt an existing server or create a fresh Paper server.");
        createText.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        createText.setForeground(COLOR_TEXT_MUTED);
        createText.setLineWrap(true);
        createText.setWrapStyleWord(true);
        createText.setOpaque(false);
        createText.setEditable(false);

        ModernButton createAction = new ModernButton("Set Up Cluster (Admin)", COLOR_EMERALD, Color.WHITE, 13, 8);
        createAction.setPreferredSize(new Dimension(200, 44));
        createAction.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CREATE"));

        createCard.add(createIconTitle, BorderLayout.NORTH);
        createCard.add(createText, BorderLayout.CENTER);
        createCard.add(createAction, BorderLayout.SOUTH);

        // Card B: Join a Cluster (Cohost)
        ModernCard joinCard = new ModernCard();
        joinCard.setLayout(new BorderLayout(0, 14));
        joinCard.setBorder(new EmptyBorder(26, 24, 26, 24));

        JLabel joinIconTitle = new JLabel("JOIN A CLUSTER", SwingConstants.CENTER);
        joinIconTitle.setFont(new Font("Segoe UI", Font.BOLD, 17));
        joinIconTitle.setForeground(COLOR_BLUE);

        JTextArea joinText = new JTextArea("Connect to an existing cluster hosted by a friend. Simply paste the invite key (mc-cluster://) they gave you, select where on your PC to store files, and start hosting sessions with zero hassle.");
        joinText.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        joinText.setForeground(COLOR_TEXT_MUTED);
        joinText.setLineWrap(true);
        joinText.setWrapStyleWord(true);
        joinText.setOpaque(false);
        joinText.setEditable(false);

        ModernButton joinAction = new ModernButton("Enter Invite Key (Cohost)", COLOR_BLUE, Color.WHITE, 13, 8);
        joinAction.setPreferredSize(new Dimension(200, 44));
        joinAction.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_JOIN"));

        joinCard.add(joinIconTitle, BorderLayout.NORTH);
        joinCard.add(joinText, BorderLayout.CENTER);
        joinCard.add(joinAction, BorderLayout.SOUTH);

        // Card C: Import Starter Pack (Zero Egress)
        ModernCard starterCard = new ModernCard();
        starterCard.setLayout(new BorderLayout(0, 14));
        starterCard.setBorder(new EmptyBorder(26, 24, 26, 24));

        JLabel starterIconTitle = new JLabel("CO-HOST SYNC PACK", SwingConstants.CENTER);
        starterIconTitle.setFont(new Font("Segoe UI", Font.BOLD, 17));
        starterIconTitle.setForeground(COLOR_AMBER);

        JTextArea starterText = new JTextArea("Received a YYYY-MM-DD-cohost-files-gen-#.zip from your cluster admin or co-host? Import it directly to set up world saves, plugins, and configs in seconds with zero Backblaze download bandwidth.");
        starterText.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        starterText.setForeground(COLOR_TEXT_MUTED);
        starterText.setLineWrap(true);
        starterText.setWrapStyleWord(true);
        starterText.setOpaque(false);
        starterText.setEditable(false);

        ModernButton starterAction = new ModernButton("Import Co-Host File (.zip)", COLOR_AMBER, Color.WHITE, 13, 8);
        starterAction.setPreferredSize(new Dimension(200, 44));
        starterAction.addActionListener(e -> showImportClusterDialog());

        starterCard.add(starterIconTitle, BorderLayout.NORTH);
        starterCard.add(starterText, BorderLayout.CENTER);
        starterCard.add(starterAction, BorderLayout.SOUTH);

        choiceRow.add(createCard);
        choiceRow.add(joinCard);
        choiceRow.add(starterCard);

        choiceScreen.add(header, BorderLayout.NORTH);
        choiceScreen.add(choiceRow, BorderLayout.CENTER);

        // Screen 2: Admin Creation Form (Matching Wireframe Phase 4)
        JPanel adminScreen = buildAdminCreationWizard(wizardCards, wizardContainer);

        // Screen 3: Cohost Join Form
        JPanel cohostScreen = buildCohostJoinWizard(wizardCards, wizardContainer);

        wizardContainer.add(choiceScreen, "WIZARD_CHOICE");
        wizardContainer.add(adminScreen, "WIZARD_CREATE");
        wizardContainer.add(cohostScreen, "WIZARD_JOIN");

        deck.add(wizardContainer, BorderLayout.CENTER);
        return deck;
    }

    private JPanel buildAdminCreationWizard(CardLayout wizardCards, JPanel wizardContainer) {
        JPanel p = new JPanel(new BorderLayout(0, 16));
        p.setOpaque(false);

        JLabel title = new JLabel("INITIALIZE YOUR CLUSTER (ADMINISTRATOR)");
        title.setFont(new Font("Segoe UI", Font.BOLD, 17));
        title.setForeground(COLOR_TEXT_PRIMARY);

        JPanel content = new JPanel(new GridLayout(2, 1, 0, 12));
        content.setOpaque(false);

        // Sub-deck 1: Server Source (Adopt vs Fresh)
        ModernCard srcCard = new ModernCard();
        srcCard.setLayout(new BorderLayout(0, 8));
        srcCard.setBorder(new EmptyBorder(12, 16, 12, 16));

        JLabel srcTitle = new JLabel("How would you like to initialize the Minecraft server?");
        srcTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
        srcTitle.setForeground(COLOR_TEXT_PRIMARY);

        JRadioButton freshRadio = new JRadioButton("CREATE A FRESH SERVER FROM SCRATCH (Auto-Download Official Paper)", true);
        freshRadio.setForeground(COLOR_TEXT_PRIMARY);
        freshRadio.setOpaque(false);

        JComboBox<String> versionCombo = new JComboBox<>(PaperDownloader.SUPPORTED_VERSIONS);
        styleDarkComboBox(versionCombo);
        workerPool.submit(() -> {
            java.util.List<String> dynamicVersions = PaperDownloader.fetchAvailableVersions();
            if (dynamicVersions != null && !dynamicVersions.isEmpty()) {
                SwingUtilities.invokeLater(() -> {
                    Object currentSelection = versionCombo.getSelectedItem();
                    DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>(dynamicVersions.toArray(new String[0]));
                    versionCombo.setModel(model);
                    if (currentSelection != null && dynamicVersions.contains(currentSelection.toString())) {
                        versionCombo.setSelectedItem(currentSelection);
                    }
                });
            }
        });

        JRadioButton adoptRadio = new JRadioButton("ADOPT AN EXISTING SERVER (Convert local world, Paper server, and plugins)");
        adoptRadio.setForeground(COLOR_TEXT_PRIMARY);
        adoptRadio.setOpaque(false);

        ButtonGroup group = new ButtonGroup();
        group.add(freshRadio);
        group.add(adoptRadio);

        JPanel adoptRow = new JPanel(new BorderLayout(8, 0));
        adoptRow.setOpaque(false);
        JTextField adoptPathField = createDarkTextField("Select existing server folder...");
        ModernButton adoptBrowse = new ModernButton("Browse...", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        adoptBrowse.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                adoptPathField.setText(chooser.getSelectedFile().getAbsolutePath());
            }
        });
        adoptRow.add(adoptPathField, BorderLayout.CENTER);
        adoptRow.add(adoptBrowse, BorderLayout.EAST);

        JPanel stack = new JPanel(new GridLayout(4, 1, 0, 4));
        stack.setOpaque(false);
        stack.add(freshRadio);
        stack.add(versionCombo);
        stack.add(adoptRadio);
        stack.add(adoptRow);

        srcCard.add(srcTitle, BorderLayout.NORTH);
        srcCard.add(stack, BorderLayout.CENTER);

        // Sub-deck 2: Backblaze B2 Config
        ModernCard b2Card = new ModernCard();
        b2Card.setLayout(new GridLayout(5, 1, 0, 8));
        b2Card.setBorder(new EmptyBorder(12, 16, 12, 16));

        JLabel b2Title = new JLabel("Cloud Storage Credentials (Backblaze B2)");
        b2Title.setFont(new Font("Segoe UI", Font.BOLD, 13));
        b2Title.setForeground(COLOR_TEXT_PRIMARY);

        JTextField bucketField = createDarkTextField("Backblaze B2 Bucket Name (e.g. my-minecraft-cluster)");
        JTextField keyIdField = createDarkTextField("B2 Application Key ID");
        JTextField appKeyField = createDarkTextField("B2 Application Key Secret");
        JTextField hostField = createDarkTextFieldWithText("Admin-" + ServerLauncher.getHostName());

        b2Card.add(b2Title);
        b2Card.add(bucketField);
        b2Card.add(keyIdField);
        b2Card.add(appKeyField);
        b2Card.add(hostField);

        content.add(srcCard);
        content.add(b2Card);

        // Footer
        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        JLabel note = new JLabel("Ready to configure.");
        note.setForeground(COLOR_TEXT_MUTED);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btns.setOpaque(false);

        ModernButton backBtn = new ModernButton("Back", COLOR_BG_CARD, COLOR_TEXT_MUTED, 12, 6);
        backBtn.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CHOICE"));

        ModernButton initBtn = new ModernButton("Initialize Cluster", COLOR_EMERALD, Color.WHITE, 13, 8);
        initBtn.setPreferredSize(new Dimension(170, 40));
        initBtn.addActionListener(e -> {
            String bucket = bucketField.getText().trim();
            String keyId = keyIdField.getText().trim();
            String appKey = appKeyField.getText().trim();
            String host = hostField.getText().trim();

            if (bucket.isEmpty() || keyId.isEmpty() || appKey.isEmpty()) {
                JOptionPane.showMessageDialog(this, "Please enter your Backblaze B2 credentials.", "Required Fields", JOptionPane.WARNING_MESSAGE);
                return;
            }

            initBtn.setEnabled(false);
            note.setText("Initializing cluster runtime...");

            workerPool.submit(() -> {
                try {
                    if (freshRadio.isSelected()) {
                        String ver = (String) versionCombo.getSelectedItem();
                        PaperDownloader.setupFreshServer(rootDir, ver, msg -> SwingUtilities.invokeLater(() -> note.setText(msg)));
                    } else {
                        Path existing = Paths.get(adoptPathField.getText().trim());
                        PaperDownloader.adoptExistingServer(rootDir, existing, msg -> SwingUtilities.invokeLater(() -> note.setText(msg)));
                    }

                    saveInitialConfig(bucket, keyId, appKey, host, "8G");
                    SwingUtilities.invokeLater(() -> note.setText("Pinning cluster core version in cloud manifest..."));
                    String rclone = ensureAndFindRclone(rootDir);
                    String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, null);
                    if (!ServerLauncher.publishInitialManifestIfFresh(rootDir, rclone, b2Target, host)) {
                        throw new IOException("Could not verify that the initial cloud manifest and server-core pin were published. "
                                + "The local configuration was saved, but no co-host invite was issued. Check B2 connectivity and retry.");
                    }

                    ClusterToken.ClusterConfig tokenCfg = new ClusterToken.ClusterConfig(bucket, keyId, appKey, 10, "10M", null, null);
                    String token = ClusterToken.encode(tokenCfg);

                    SwingUtilities.invokeLater(() -> {
                        initBtn.setEnabled(true);
                        copyToClipboard(token);
                        JOptionPane.showMessageDialog(this,
                                "Cluster successfully initialized!\n\nHere is your Cluster Invite Token for co-hosts:\n" + token + "\n\n(Copied to your clipboard).",
                                "Cluster Initialized", JOptionPane.INFORMATION_MESSAGE);
                        masterLayout.show(masterContainer, "VIEW_MAIN_APP");
                        invalidateCloudCache();
            refreshCloudLockStatus(true);
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        initBtn.setEnabled(true);
                        note.setText("Initialization error: " + ex.getMessage());
                        JOptionPane.showMessageDialog(this, "Failed to initialize: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
                    });
                }
            });
        });

        btns.add(backBtn);
        btns.add(initBtn);
        footer.add(note, BorderLayout.WEST);
        footer.add(btns, BorderLayout.EAST);

        p.add(title, BorderLayout.NORTH);
        p.add(content, BorderLayout.CENTER);
        p.add(footer, BorderLayout.SOUTH);
        return p;
    }

    private JPanel buildCohostJoinWizard(CardLayout wizardCards, JPanel wizardContainer) {
        JPanel p = new JPanel(new BorderLayout(0, 16));
        p.setOpaque(false);

        JLabel title = new JLabel("CONNECT TO AN EXISTING CLUSTER (COHOST)");
        title.setFont(new Font("Segoe UI", Font.BOLD, 17));
        title.setForeground(COLOR_TEXT_PRIMARY);

        ModernCard formCard = new ModernCard();
        formCard.setLayout(new BoxLayout(formCard, BoxLayout.Y_AXIS));
        formCard.setBorder(new EmptyBorder(16, 20, 16, 20));

        // Storage path picker
        JPanel pathRow = new JPanel(new BorderLayout(8, 0));
        pathRow.setOpaque(false);
        pathRow.setPreferredSize(new Dimension(0, 36));
        pathRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        JTextField pathField = createDarkTextFieldWithText(rootDir.toString());
        ModernButton browseBtn = new ModernButton("Browse...", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        browseBtn.setPreferredSize(new Dimension(90, 36));
        browseBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser(rootDir.toFile());
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                pathField.setText(chooser.getSelectedFile().getAbsolutePath());
            }
        });
        JLabel pathLbl = new JLabel("Storage Directory: ");
        pathLbl.setPreferredSize(new Dimension(160, 36));
        pathLbl.setForeground(COLOR_TEXT_MUTED);
        pathRow.add(pathLbl, BorderLayout.WEST);
        pathRow.add(pathField, BorderLayout.CENTER);
        pathRow.add(browseBtn, BorderLayout.EAST);

        // Invite Token Field
        PlaceholderTextField tokenField = new PlaceholderTextField("", "Paste your mc-cluster:// invite token here...");
        tokenField.setFont(new Font("Consolas", Font.PLAIN, 12));
        tokenField.setPreferredSize(new Dimension(0, 36));

        JLabel joinFeedbackLbl = new JLabel("Paste your mc-cluster:// invite token provided by the admin (Paper server core auto-syncs on launch)");
        joinFeedbackLbl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        joinFeedbackLbl.setForeground(COLOR_TEXT_MUTED);

        JTextField bucketField = createDarkTextField("B2 Bucket Name");
        JTextField keyIdField = createDarkTextField("B2 Application Key ID");
        JTextField appKeyField = createDarkTextField("B2 Application Key Secret");
        JTextField hostField = createDarkTextFieldWithText(ServerLauncher.getHostName());

        JPanel advancedPanel = new JPanel();
        advancedPanel.setLayout(new BoxLayout(advancedPanel, BoxLayout.Y_AXIS));
        advancedPanel.setOpaque(false);
        advancedPanel.setVisible(false);

        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("B2 Bucket Name:", bucketField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("Key ID:", keyIdField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("Application Secret:", appKeyField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(createLabeledRow("My Host Nickname:", hostField));

        JButton toggleAdvancedBtn = new JButton("▶  Advanced Configuration (Manual B2 Credentials)");
        toggleAdvancedBtn.setFont(new Font("Segoe UI", Font.BOLD, 12));
        toggleAdvancedBtn.setForeground(COLOR_TEXT_MUTED);
        toggleAdvancedBtn.setContentAreaFilled(false);
        toggleAdvancedBtn.setBorderPainted(false);
        toggleAdvancedBtn.setFocusPainted(false);
        toggleAdvancedBtn.setCursor(new Cursor(Cursor.HAND_CURSOR));
        toggleAdvancedBtn.setHorizontalAlignment(SwingConstants.LEFT);
        toggleAdvancedBtn.addActionListener(e -> {
            boolean vis = !advancedPanel.isVisible();
            advancedPanel.setVisible(vis);
            toggleAdvancedBtn.setText(vis ? "▼  Advanced Configuration (Manual B2 Credentials)" : "▶  Advanced Configuration (Manual B2 Credentials)");
            formCard.revalidate();
            formCard.repaint();
        });

        ModernButton connectBtn = new ModernButton("Connect & Save", COLOR_BLUE, Color.WHITE, 13, 8);
        connectBtn.setPreferredSize(new Dimension(180, 40));

        tokenField.addKeyListener(new KeyAdapter() {
            @Override
            public void keyReleased(KeyEvent e) {
                String raw = tokenField.getText().trim();
                if (raw.startsWith(ClusterToken.PREFIX)) {
                    ClusterToken.ClusterConfig cfg = ClusterToken.decode(raw);
                    if (cfg != null && cfg.bucket() != null && !cfg.bucket().isEmpty()) {
                        bucketField.setText(cfg.bucket());
                        keyIdField.setText(cfg.keyId());
                        appKeyField.setText(cfg.appKey());
                        tokenField.setForeground(COLOR_EMERALD);
                        joinFeedbackLbl.setText("✔ Valid token decoded! Connected to bucket: " + cfg.bucket());
                        joinFeedbackLbl.setForeground(COLOR_EMERALD);
                        connectBtn.setEnabled(true);
                        connectBtn.setBackgroundColor(COLOR_EMERALD);
                        connectBtn.setText("Connect & Join Cluster");
                        return;
                    }
                }
                if (raw.isEmpty()) {
                    joinFeedbackLbl.setText("Paste your mc-cluster:// invite token provided by the admin");
                    joinFeedbackLbl.setForeground(COLOR_TEXT_MUTED);
                } else {
                    joinFeedbackLbl.setText("✖ Invalid mc-cluster:// token format");
                    joinFeedbackLbl.setForeground(COLOR_ROSE);
                }
            }
        });

        formCard.add(pathRow);
        formCard.add(Box.createVerticalStrut(14));
        formCard.add(createLabeledRow("Cluster Invite Key:", tokenField));
        formCard.add(Box.createVerticalStrut(4));

        JPanel feedbackRow = new JPanel(new BorderLayout(10, 0));
        feedbackRow.setOpaque(false);
        feedbackRow.add(Box.createHorizontalStrut(190), BorderLayout.WEST);
        feedbackRow.add(joinFeedbackLbl, BorderLayout.CENTER);
        formCard.add(feedbackRow);

        formCard.add(Box.createVerticalStrut(16));
        formCard.add(toggleAdvancedBtn);
        formCard.add(advancedPanel);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footer.setOpaque(false);

        ModernButton backBtn = new ModernButton("Back", COLOR_BG_CARD, COLOR_TEXT_MUTED, 12, 6);
        backBtn.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CHOICE"));

        connectBtn.addActionListener(e -> {
            String bucket = bucketField.getText().trim();
            String keyId = keyIdField.getText().trim();
            String appKey = appKeyField.getText().trim();
            String host = hostField.getText().trim();

            if (bucket.isEmpty() || keyId.isEmpty() || appKey.isEmpty()) {
                JOptionPane.showMessageDialog(this, "Please enter your cluster details or paste a valid invite key.", "Incomplete", JOptionPane.WARNING_MESSAGE);
                return;
            }

            Path chosenPath = Paths.get(pathField.getText().trim());
            if (!chosenPath.equals(rootDir)) {
                this.rootDir = chosenPath;
                ServerLauncher.configureRuntimeLogging(this.rootDir);
                updateTestLogControls();
            }

            saveInitialConfig(bucket, keyId, appKey, host, "6G");
            masterLayout.show(masterContainer, "VIEW_MAIN_APP");
            updatePrimaryButtonState();
            invalidateCloudCache();
            refreshCloudLockStatus(true);
        });

        footer.add(backBtn);
        footer.add(connectBtn);

        p.add(title, BorderLayout.NORTH);
        p.add(formCard, BorderLayout.CENTER);
        p.add(footer, BorderLayout.SOUTH);
        return p;
    }

    private void saveInitialConfig(String bucket, String keyId, String appKey, String host, String javaMem) {
        Path cfg = rootDir.resolve("config.json");
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"b2_bucket\": \"").append(bucket).append("\",\n");
        sb.append("  \"b2_key_id\": \"").append(keyId).append("\",\n");
        sb.append("  \"b2_application_key\": \"").append(appKey).append("\",\n");
        sb.append("  \"java_memory\": \"").append(javaMem).append("\",\n");
        sb.append("  \"stale_timeout_minutes\": 12,\n");
        sb.append("  \"b2_bandwidth_limit\": \"10M\",\n");
        sb.append("  \"heartbeat_seconds\": 300,\n");
        sb.append("  \"save_interval_minutes\": 60\n");
        sb.append("}\n");
        try {
            Files.writeString(cfg, sb.toString());
            String clusterName = bucket;
            ClusterRegistry.ClusterProfile profile = new ClusterRegistry.ClusterProfile(
                    java.util.UUID.randomUUID().toString(), clusterName, rootDir.toAbsolutePath().toString(), bucket, ""
            );
            clusterRegistry.registerCluster(profile);
            clusterRegistry.setActiveClusterId(profile.id);
            clusterRegistry.save();
        } catch (IOException ignored) {}
    }

    // =========================================================================
    // Runtime Execution Engine & Lifecycle Management
    // =========================================================================
    private void toggleServerAction() {
        if (!isServerRunning) {
            if (!isConfigured()) {
                showClusterTokenDialog();
                return;
            }
            if (cachedJava25Bin == null) {
                showJava25SetupDialog();
                return;
            }
            launchServerSession();
        } else {
            terminateServerSession();
        }
    }

    private void updatePrimaryButtonState() {
        SwingUtilities.invokeLater(() -> {
            if (isServerRunning || primaryActionBtn == null) return;
            boolean configured = isConfigured();
            if (!configured) {
                primaryActionBtn.setText("ENTER CLUSTER TOKEN");
                primaryActionBtn.setBackgroundColor(COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(true);
            } else if (cachedJava25Bin == null) {
                primaryActionBtn.setText("JAVA 25 LTS REQUIRED");
                primaryActionBtn.setBackgroundColor(COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(true);
            } else if (ServerLauncher.isEmergencyModeActive(rootDir)) {
                primaryActionBtn.setText("▶  START SERVER (EMERGENCY MODE)");
                primaryActionBtn.setBackgroundColor(COLOR_AMBER);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            } else if (lastCloudGenerationResult != null &&
                       lastCloudGenerationResult.status() != ServerLauncher.CloudGenerationResult.Status.OK &&
                       lastCloudGenerationResult.status() != ServerLauncher.CloudGenerationResult.Status.FRESH_BUCKET) {
                if (lastCloudGenerationResult.status() == ServerLauncher.CloudGenerationResult.Status.QUOTA_EXCEEDED && !ServerLauncher.isWorldEmpty(rootDir)) {
                    primaryActionBtn.setText("▶  START SERVER (EMERGENCY MODE)");
                    primaryActionBtn.setBackgroundColor(COLOR_AMBER);
                    primaryActionBtn.setEnabled(true);
                } else {
                    primaryActionBtn.setText("CLOUD STATE INDETERMINATE");
                    primaryActionBtn.setBackgroundColor(COLOR_AMBER);
                    primaryActionBtn.setEnabled(true);
                }
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            } else {
                primaryActionBtn.setText("▶  START CLUSTER SERVER");
                primaryActionBtn.setBackgroundColor(COLOR_EMERALD);
                primaryActionBtn.setEnabled(true);
                if (unconfiguredBanner != null) unconfiguredBanner.setVisible(false);
                if (java25Banner != null) java25Banner.setVisible(false);
            }
        });
    }

    private void launchServerSession() {
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "application.start.requested",
                "source=gui, localServerRunning=" + isServerRunning
                        + ", coreUpdateInProgress=" + coreUpdateInProgress.get());
        if (coreUpdateInProgress.get()) {
            ServerLauncher.logRuntimeEvent(rootDir, "WARN", "application.start.blocked",
                    "source=gui, reason=core_update_in_progress");
            JOptionPane.showMessageDialog(this,
                    "Wait for the server core update to finish before starting the cluster.",
                    "Core Update In Progress", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (isServerRunning) {
            ServerLauncher.logRuntimeEvent(rootDir, "WARN", "application.start.blocked",
                    "source=gui, reason=server_already_running");
            return;
        }
        isServerRunning = true;
        isServerStopping = false;
        launchLeaseLost.set(false);
        launchAborted.set(false);
        launchWorkerActive.set(true);
        ServerLauncher.prepareNewLaunchSession();
        ServerLauncher.registerFailStopListener(reason -> {
            launchLeaseLost.set(true);
            SwingUtilities.invokeLater(() -> {
                isServerStopping = true;
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "shutdown.requested",
                "source=gui, emergency=" + ServerLauncher.isEmergencyModeActive(rootDir));
                primaryActionBtn.setText("LEASE LOST - STOPPING...");
                primaryActionBtn.setEnabled(false);
                if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
                    heartbeatScheduler.shutdownNow();
                }
                showServerStoppingRadarStatus();
                appendConsoleLog("[FAIL-STOP] Cloud lease lost: " + reason);
                appendConsoleLog("[FAIL-STOP] Halting Playit tunnel & Minecraft server; local recovery status will be reported after shutdown.");
            });
        });
        if (clusterSelector != null) clusterSelector.setEnabled(false);

        primaryActionBtn.setText("IGNITING ENGINE...");
        primaryActionBtn.setBackgroundColor(COLOR_AMBER);
        primaryActionBtn.setEnabled(false);
        resetMilestones();

        workerPool.submit(() -> {
            try {
                Path cfg = rootDir.resolve("config.json");
                String json = Files.readString(cfg);

                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String duckDomain = ServerLauncher.extractJsonString(json, "domain");
                String duckToken = ServerLauncher.extractJsonString(json, "token");
                String javaMemory = ServerLauncher.extractJsonString(json, "java_memory");
                if (javaMemory == null || javaMemory.isEmpty()) javaMemory = "6G";

                int staleMin = ServerLauncher.extractJsonInt(json, "stale_timeout_minutes", 12);
                int configuredHeartbeatSec = ServerLauncher.extractJsonInt(json, "heartbeat_seconds", 300);
                int heartbeatSec = ServerLauncher.getEffectiveHeartbeatSeconds(staleMin, configuredHeartbeatSec);
                if (heartbeatSec != configuredHeartbeatSec) {
                    appendConsoleLog("[CONFIG] heartbeat_seconds=" + configuredHeartbeatSec
                            + " exceeds the safe lease interval; using " + heartbeatSec + " seconds.");
                }
                int saveIntervalMin = ServerLauncher.extractJsonInt(json, "save_interval_minutes", 60);
                String bwLimit = ServerLauncher.extractJsonString(json, "b2_bandwidth_limit");
                if (bwLimit == null || bwLimit.isEmpty()) bwLimit = "10M";
                ServerLauncher.logRuntimeEvent(rootDir, "INFO", "session.config.loaded",
                        "staleTimeoutMinutes=" + staleMin
                                + ", heartbeatSeconds=" + heartbeatSec
                                + ", saveIntervalMinutes=" + saveIntervalMin
                                + ", bwLimit=" + bwLimit);

                ToolDownloader.ProvisionResult toolRes = ToolDownloader.ensureToolsInstalled(
                        rootDir, msg -> SwingUtilities.invokeLater(() -> appendConsoleLog(msg)));
                ServerLauncher.logRuntimeEvent(rootDir, toolRes.rcloneAvailable() ? "INFO" : "ERROR",
                        "preflight.tools.checked", "rcloneAvailable=" + toolRes.rcloneAvailable());
                if (!toolRes.rcloneAvailable()) {
                    appendConsoleLog("[ABORT] Missing required cloud sync binary (rclone).");
                    abortLaunch("SYNC TOOL UNAVAILABLE (LAUNCH BLOCKED)\n\n" +
                            "Could not locate or download a verified rclone binary.\n" +
                            (toolRes.errorMessage() != null ? toolRes.errorMessage() : "Check internet access and retry."));
                    return;
                }
                String rclone = ServerLauncher.findRclone(rootDir);
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);
                String localHost = ServerLauncher.getHostName();
                Path lockPath = rootDir.resolve(".server_active.lock");
                Path coreDat = rootDir.resolve("bin").resolve("core.dat");

                // Milestone 1: Version Compatibility Check
                updateMilestoneStep(0, "1. Version Check...", COLOR_AMBER, 15);
                appendConsoleLog("[Step 1/5] Verifying cluster orchestrator compatibility...");
                String minCloudVer = ServerLauncher.readCloudMinVersion(rootDir, rclone, b2Target);
                boolean versionCompatible = (minCloudVer == null || minCloudVer.isEmpty()
                        || ServerLauncher.compareVersions(ServerLauncher.APP_VERSION, minCloudVer) >= 0);
                ServerLauncher.logRuntimeEvent(rootDir, versionCompatible ? "INFO" : "WARN",
                        "preflight.version.check",
                        "localVersion=" + ServerLauncher.APP_VERSION
                                + ", minCloudVersion=" + (minCloudVer != null && !minCloudVer.isEmpty() ? minCloudVer : "none")
                                + ", compatible=" + versionCompatible);
                if (!versionCompatible) {
                    appendConsoleLog("[ABORT] Outdated orchestrator! Cluster requires v" + minCloudVer + " (Local is v" + ServerLauncher.APP_VERSION + ").");
                    abortLaunch("Cluster requires orchestrator v" + minCloudVer + ".\nYour local version is v" + ServerLauncher.APP_VERSION + ".\nPlease update your launcher before hosting to ensure world integrity.");
                    return;
                }
                updateMilestoneStep(0, "1. Up to Date", COLOR_EMERALD, 20);

                // Port Check
                boolean portAvailable = ServerLauncher.isPortAvailable(25565);
                ServerLauncher.logRuntimeEvent(rootDir, portAvailable ? "INFO" : "ERROR",
                        "preflight.port.check", "port=25565, available=" + portAvailable);
                if (!portAvailable) {
                    appendConsoleLog("[ERROR] Port 25565 is currently occupied.");
                    abortLaunch("Port 25565 is bound by another application.");
                    return;
                }

                // Active Host Priority Gate: If a host is already live and newcomer has no local world, prevent redundant downloads
                boolean worldEmpty = ServerLauncher.isWorldEmpty(rootDir);
                boolean divergentMarker = ServerLauncher.hasDivergentMarker(rootDir);
                boolean emergencyMarkerActive = ServerLauncher.isEmergencyModeActive(rootDir);
                ServerLauncher.logRuntimeEvent(rootDir, "INFO", "preflight.world.state",
                        "worldEmpty=" + worldEmpty
                                + ", localGeneration=" + ServerLauncher.readLocalGeneration(rootDir)
                                + ", divergentMarker=" + divergentMarker
                                + ", emergencyMarker=" + emergencyMarkerActive);
                if (worldEmpty && ServerLauncher.isCloudLocked(rootDir, rclone, b2Target, staleMin)) {
                    String lockHost = ServerLauncher.readLockHost(rootDir, rclone, b2Target);
                    String emergencyHost = ServerLauncher.getLastEmergencyReservationHost();
                    ServerLauncher.logRuntimeEvent(rootDir, "WARN", "preflight.active_host_gate",
                            "triggered=true, lockHost=" + (lockHost != null ? lockHost : "unknown")
                                    + ", emergencyHost=" + (emergencyHost != null ? emergencyHost : "none"));
                    if (emergencyHost != null && !emergencyHost.isBlank()) {
                        String reason = buildEmergencyReservationBlockedReason(emergencyHost);
                        appendConsoleLog("[EMERGENCY LOCK] " + emergencyHost + " must push their local world before another host can start.");
                        abortLaunch(reason);
                        return;
                    }
                    appendConsoleLog("[Active Host Priority Gate] Cluster is actively hosted by '" + lockHost + "'!");
                    String activeAddr = resolveDynamicServerAddress();
                    if (activeAddr == null || activeAddr.isEmpty()) {
                        activeAddr = (duckDomain != null && !duckDomain.isEmpty()) ? duckDomain + ".duckdns.org" : "the active cluster address";
                    }
                    abortLaunch("ACTIVE HOST PRIORITY GATE\n\n" +
                            "This cluster is actively hosted live by: " + lockHost + "\n\n" +
                            "Initial cloud downloads are paused to guarantee live gameplay backup bandwidth.\n" +
                            "Please connect directly to the active session at:\n" +
                            activeAddr);
                    return;
                }

                // Dual-Layer Tunnel Ping Guard: Prevent collisions if a peer is already live on the tunnel
                String sAddr = resolveDynamicServerAddress();
                ServerLauncher.PingResult pingRes = ServerLauncher.pingMinecraftServer(sAddr);
                ServerLauncher.logRuntimeEvent(rootDir, pingRes.isOnline ? "WARN" : "INFO", "preflight.tunnel.ping",
                        "endpoint=" + (sAddr != null && !sAddr.isBlank() ? sAddr : "unresolved")
                                + ", online=" + pingRes.isOnline
                                + ", players=" + pingRes.onlinePlayers + "/" + pingRes.maxPlayers
                                + ", latencyMs=" + pingRes.latencyMs);
                if (pingRes.isOnline) {
                    appendConsoleLog(String.format("[COLLISION GUARD] Active Minecraft session detected on tunnel '%s' (%d players online, %dms)!", sAddr, pingRes.onlinePlayers, pingRes.latencyMs));
                    abortLaunch(String.format("ACTIVE MINECRAFT SESSION DETECTED ON TUNNEL!\n\n" +
                            "Endpoint: %s\nPlayers Online: %d/%d (%dms)\nMOTD: %s\n\n" +
                            "Launch blocked to prevent session conflict and world corruption.\n" +
                            "Please connect directly to the active server!", sAddr, pingRes.onlinePlayers, pingRes.maxPlayers, pingRes.latencyMs, pingRes.motd));
                    return;
                }

                // Stale-host recovery check: If previous session lost ownership, local world is divergent
                if (divergentMarker) {
                    appendConsoleLog("[RECOVERY REQUIRED] Local world is marked divergent from a previously lost session.");
                    ServerLauncher.logRuntimeEvent(rootDir, "WARN", "ui.prompt.shown",
                            "dialog=stale_host_recovery");
                    int recoveryChoice = JOptionPane.showConfirmDialog(this,
                            "STALE-HOST RECOVERY REQUIRED\n\n" +
                            "Your previous hosting session lost cloud ownership (its lease expired or was superseded).\n" +
                            "Your unpushed local progress was safely preserved, but cannot be published automatically.\n\n" +
                            "To resume hosting, the latest cloud cluster state must be pulled.\n" +
                            "A backup of your local world will be saved in backups/.\n\n" +
                            "Proceed with cloud recovery synchronization?",
                            "Divergent Local State", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                    ServerLauncher.logRuntimeEvent(rootDir, recoveryChoice == JOptionPane.YES_OPTION ? "INFO" : "WARN",
                            "ui.prompt.choice",
                            "dialog=stale_host_recovery, choice=" + (recoveryChoice == JOptionPane.YES_OPTION ? "YES" : "NO"));
                    if (recoveryChoice != JOptionPane.YES_OPTION) {
                        abortLaunch("STALE-HOST RECOVERY ABORTED\n\n" +
                                "Launch cancelled. Your divergent local world remains in world/ and backups/.\n" +
                                "Resolve divergence or pull fresh cloud data before hosting again.");
                        return;
                    }
                }

                // Milestone 2: Cloud Lock
                updateMilestoneStep(1, "2. Cloud Lock...", COLOR_AMBER, 35);
                appendConsoleLog("[Step 2/5] Acquiring cluster cloud lock...");
                boolean isEmergency = ServerLauncher.isEmergencyModeActive(rootDir);
                if (isEmergency) {
                    ServerLauncher.logRuntimeEvent(rootDir, "INFO", "emergency.mode.detected",
                            "localGeneration=" + ServerLauncher.readLocalGeneration(rootDir));
                    if (!ServerLauncher.verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
                        abortLaunch("EMERGENCY CLOUD RESERVATION NOT VERIFIED\n\n" +
                                "The persistent emergency reservation is missing or cannot be verified in Backblaze B2.\n" +
                                ServerLauncher.getEmergencyQuotaResetInstructions(rootDir) + "\n\n" +
                                "The reservation does not expire at quota reset. The hoster must push the local world and verify the release.\n" +
                                "Hosting is blocked to prevent split-brain. Do not remove the local emergency marker unless an administrator has resolved the cloud lock.");
                        return;
                    }
                    appendConsoleLog("[EMERGENCY MODE] Persistent cloud reservation verified. No heartbeat is required. "
                            + ServerLauncher.getEmergencyQuotaResetInstructions(rootDir)
                            + " Stop safely and push your local world to release the lock.");
                } else if (!ServerLauncher.acquireCloudLock(rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
                    String emergencyHost = ServerLauncher.getLastEmergencyReservationHost();
                    if (emergencyHost != null && !emergencyHost.isBlank()) {
                        String reason = buildEmergencyReservationBlockedReason(emergencyHost);
                        appendConsoleLog("[EMERGENCY LOCK] " + emergencyHost + " must push their local world before another host can start.");
                        abortLaunch(reason);
                        return;
                    }
                    // Check if failure was due to quota and local world exists: offer emergency mode!
                    if (lastCloudGenerationResult != null &&
                        lastCloudGenerationResult.status() == ServerLauncher.CloudGenerationResult.Status.QUOTA_EXCEEDED &&
                        !ServerLauncher.isWorldEmpty(rootDir)) {
                        int localGenForOffer = ServerLauncher.readLocalGeneration(rootDir);
                        ServerLauncher.logRuntimeEvent(rootDir, "WARN", "ui.prompt.shown",
                                "dialog=emergency_mode_offer, cachedCloudStatus=" + lastCloudGenerationResult.status()
                                        + ", localGeneration=" + localGenForOffer);
                        final int[] emChoice = new int[1];
                        try {
                            SwingUtilities.invokeAndWait(() -> {
                                emChoice[0] = JOptionPane.showConfirmDialog(this,
                                        "Backblaze B2 Daily Quota Exceeded.\n\n" +
                                        "You have an existing local world save (Generation #" + localGenForOffer + ").\n" +
                                        "Would you like to start in Emergency Local Mode?\n\n" +
                                        "• The server will run locally with Playit tunnel enabled for friends.\n" +
                                        "• A persistent cloud reservation will block other hosts; no heartbeat is required.\n" +
                                        "• World progress remains local until a final push succeeds and releases the reservation.\n" +
                                        "• " + ServerLauncher.getEmergencyQuotaResetInstructions(rootDir) + "\n" +
                                        "• At/after that reset, stop safely and push your save; the lock does not clear automatically.\n" +
                                        "• If the host is lost before pushing, an administrator must force-unlock the cluster.",
                                        "Activate Emergency Local Mode?", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                            });
                        } catch (Exception ignored) {}
                        boolean acceptedEmergency = emChoice[0] == JOptionPane.YES_OPTION;
                        ServerLauncher.logRuntimeEvent(rootDir, acceptedEmergency ? "INFO" : "WARN",
                                "ui.prompt.choice",
                                "dialog=emergency_mode_offer, choice=" + (acceptedEmergency ? "YES" : "NO"));
                        if (acceptedEmergency) {
                            String emergencyLockId = ServerLauncher.acquireEmergencyCloudLock(
                                    rootDir, rclone, b2Target, localHost, staleMin);
                            if (emergencyLockId == null) {
                                String existingReservationHost = ServerLauncher.getLastEmergencyReservationHost();
                                if (existingReservationHost != null && !existingReservationHost.isBlank()) {
                                    String reason = buildEmergencyReservationBlockedReason(existingReservationHost);
                                    appendConsoleLog("[EMERGENCY LOCK] " + existingReservationHost + " has not pushed and released their reservation.");
                                    abortLaunch(reason);
                                    return;
                                }
                                abortLaunch("EMERGENCY RESERVATION FAILED\n\n" +
                                        "The cloud lock could not be written and verified. Emergency hosting is blocked to prevent split-brain.");
                                return;
                            }
                            if (!ServerLauncher.activateEmergencyMode(rootDir, localHost,
                                    localGenForOffer, "QUOTA_EXCEEDED", emergencyLockId)) {
                                abortLaunch("EMERGENCY MARKER FAILED\n\n" +
                                        "The persistent cloud reservation was acquired, but its local owner marker could not be written.\n" +
                                        "Hosting is blocked. Use Emergency Force Unlock only after confirming no server is running.");
                                return;
                            }
                            isEmergency = true;
                            appendConsoleLog("[EMERGENCY MODE] Persistent cloud reservation verified; normal heartbeat is disabled. "
                                    + ServerLauncher.getEmergencyQuotaResetInstructions(rootDir)
                                    + " Stop safely and push your local world to release the lock.");
                        } else {
                            abortLaunch("CLOUD QUOTA EXCEEDED (LAUNCH BLOCKED)\n\n" +
                                    "Backblaze B2 daily download/transaction quota exceeded.\n" +
                                    "Free quota resets automatically at 00:00 UTC (in " + ServerLauncher.getTimeUntilUtcMidnightFormatted() + ").");
                            return;
                        }
                    } else {
                        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "emergency.offer.skipped",
                                "cachedCloudStatus=" + (lastCloudGenerationResult != null ? lastCloudGenerationResult.status() : "none")
                                        + ", worldEmpty=" + worldEmpty);
                        appendConsoleLog("[ABORT] Lock acquisition refused (Cluster is active on another host or cloud unreachable).");
                        abortLaunch("CLOUD LOCK REFUSED (LAUNCH BLOCKED)\n\n" +
                                "The orchestrator cannot secure exclusive hosting rights on Backblaze B2:\n" +
                                "• Either another host is actively hosting this cluster, or\n" +
                                "• Network / credential errors prevented cloud lock verification.\n\n" +
                                "Launch has been safely halted to prevent split-brain conflicts.");
                        return;
                    }
                }
                ServerLauncher.cancelRemoteStop(rootDir, rclone, b2Target);
                ServerLauncher.writeLockFile(lockPath, localHost);
                updateMilestoneStep(1, isEmergency ? "2. Lock Acquired (Emergency)" : "2. Lock Acquired", COLOR_EMERALD, 40);

                // Start heartbeat scheduler immediately to protect lease during inbound sync
                if (b2Target != null && !b2Target.isEmpty() && !isEmergency) {
                    if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
                        heartbeatScheduler.shutdownNow();
                    }
                    heartbeatScheduler = Executors.newScheduledThreadPool(2);
                    final String finalB2 = b2Target;
                    final String finalRclone = rclone;
                    heartbeatScheduler.scheduleAtFixedRate(() -> {
                        try {
                            ServerLauncher.writeLockFile(lockPath, localHost);
                            ServerLauncher.renewHostingLease(rootDir, finalRclone, finalB2, localHost);
                        } catch (Exception ignored) {}
                    }, 0, heartbeatSec, TimeUnit.SECONDS);
                }

                // Milestone 3: World Sync, Admin Distribution & Mandatory Core Binary Verification
                updateMilestoneStep(2, "3. Verifying Cloud...", COLOR_AMBER, 55);
                appendConsoleLog("[Step 3/5] Verifying cloud generation & assessing bandwidth...");
                if (isEmergency) {
                    int emergencyBaseGen = ServerLauncher.readLocalGeneration(rootDir);
                    ServerLauncher.logRuntimeEvent(rootDir, "INFO", "sync.pull.emergency_bypass",
                            "localGeneration=" + emergencyBaseGen);
                    appendConsoleLog(String.format("[EMERGENCY MODE] Active: Bypassing cloud pull. Hosting locally on Base Generation #%d.", emergencyBaseGen));
                    updateMilestoneStep(2, "3. Emergency Base (#" + emergencyBaseGen + ")", COLOR_AMBER, 65);
                } else {
                    ServerLauncher.CloudGenerationResult cloudCheck = ServerLauncher.checkCloudGeneration(rootDir, rclone, b2Target);
                    if (cloudCheck.status() != ServerLauncher.CloudGenerationResult.Status.OK && cloudCheck.status() != ServerLauncher.CloudGenerationResult.Status.FRESH_BUCKET) {
                        appendConsoleLog("[SPLIT-BRAIN GUARD] Cloud check failed: " + cloudCheck.detailMessage());
                        ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target);
                        Files.deleteIfExists(lockPath);
                        abortLaunch("CLOUD STATE INDETERMINATE (LAUNCH BLOCKED)\n\n" +
                                "The orchestrator cannot verify the remote cloud state:\n" +
                                "Reason: " + cloudCheck.detailMessage() + "\n\n" +
                                "Launch has been safely blocked to prevent split-brain collisions.\n" +
                                "Please check your internet connection, VM clock, or B2 keys in Settings.");
                        return;
                    }

                    int cloudGen = cloudCheck.generation();
                    int localGen = ServerLauncher.readLocalGeneration(rootDir);

                    if (!ServerLauncher.hasDivergentMarker(rootDir)
                            && localGen > 0 && cloudGen > 0 && localGen == cloudGen
                            && !ServerLauncher.isWorldEmpty(rootDir)) {
                        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "sync.pull.zero_egress",
                                "cloudGeneration=" + cloudGen + ", localGeneration=" + localGen);
                        appendConsoleLog(String.format("[B2 Sync] Local base matches Cloud Generation #%d. Zero-egress bypass active (0 MB downloaded).", cloudGen));
                        updateMilestoneStep(2, "3. Synchronized (0 MB)", COLOR_EMERALD, 65);
                    } else {
                        double estMb = ServerLauncher.estimateEgressMb(rootDir, rclone, b2Target, cloudGen);
                        appendConsoleLog(String.format("[B2 Sync] Cloud sync volume: %.1f MB estimated.", estMb));
                        if (estMb > 600.0 || (estMb > 0 && ServerLauncher.isWorldEmpty(rootDir))) {
                            ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target);
                            Files.deleteIfExists(lockPath);
                            abortLaunch(String.format("LARGE CLOUD DOWNLOAD BLOCKED (%.1f MB)\n\n" +
                                    "This download would consume over 60%% of the cluster's daily free bandwidth.\n" +
                                    "To prevent locking out the cluster, automatic cloud download is restricted.\n\n" +
                                    "Workaround: Ask the active host for a 'YYYY-MM-DD-cohost-files-gen-#.zip' to sync with zero cloud egress.", estMb));
                            return;
                        } else if (estMb >= 350.0) {
                            final double finalEst = estMb;
                            final int[] userChoice = new int[1];
                            try {
                                SwingUtilities.invokeAndWait(() -> {
                                    userChoice[0] = JOptionPane.showConfirmDialog(this,
                                            String.format("Large Cloud Sync Advisory:\n\n" +
                                                    "Approximately %.1f MB of chunk diffs will be downloaded (~%.0f%% of daily quota).\n" +
                                                    "Do you want to proceed with cloud download, or cancel to import a co-host sync pack?",
                                                    finalEst, (finalEst / 1000.0) * 100),
                                            "Cloud Bandwidth Advisory", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                                });
                            } catch (Exception ignored) {}
                            if (userChoice[0] != JOptionPane.YES_OPTION) {
                                ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target);
                                Files.deleteIfExists(lockPath);
                                abortLaunch("Launch cancelled by user to preserve cloud download bandwidth.");
                                return;
                            }
                        }

                        ServerLauncher.syncAdminDistribution(rootDir, rclone, b2Target);
                        boolean syncOk = ServerLauncher.pullFromB2(rootDir, rclone, b2Target, staleMin, true, cloudGen, estMb);
                        if (!syncOk) {
                            appendConsoleLog("[ABORT] World synchronization failed.");
                            ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target);
                            Files.deleteIfExists(lockPath);
                            abortLaunch("WORLD SYNCHRONIZATION FAILED (LAUNCH BLOCKED)\n\n" +
                                    "Could not complete incremental sync with Backblaze B2.\n" +
                                    "Launch has been halted to prevent hosting an out-of-sync local world.");
                            return;
                        }
                        appendConsoleLog(String.format("[B2 Sync] Inbound synchronization completed (%.1f MB).", estMb));
                        updateMilestoneStep(2, "3. Synchronized", COLOR_EMERALD, 65);
                    }

                    // Mandatory Server Core Verification / Forced Update (runs even on 0 MB world bypass)
                    updateMilestoneStep(2, "3. Verifying Core JAR...", COLOR_AMBER, 70);
                    boolean coreSynced = ServerLauncher.ensureCoreBinarySynchronized(rootDir, rclone, b2Target, cloudCheck, this::appendConsoleLog);
                    if (!coreSynced) {
                        ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target);
                        Files.deleteIfExists(lockPath);
                        abortLaunch("SERVER CORE SYNCHRONIZATION FAILED (LAUNCH BLOCKED)\n\n" +
                                "Could not acquire or SHA-256 verify bin/core.dat matching the cluster manifest.\n" +
                                "Launch has been halted so this node does not run an incompatible or outdated Minecraft core.");
                        return;
                    }
                    if (abortLaunchIfLeaseLost("after server core sync")) return;
                    updateMilestoneStep(2, "3. Core Verified", COLOR_EMERALD, 75);
                }

                // Playit Sidecar Daemon
                if (!Files.isRegularFile(rootDir.resolve("bin").resolve("core.dat"))) {
                    abortLaunch("SERVER CORE MISSING (LAUNCH BLOCKED)\n\n" +
                            "No bin/core.dat is available after cloud synchronization. Emergency and standalone launches require a locally installed server JAR.");
                    return;
                }
                ServerLauncher.WorldStructureValidationResult structCheck = ServerLauncher.validateWorldStructureForSync(rootDir);
                if (!structCheck.valid()) {
                    appendConsoleLog("[STRUCTURE GUARD] " + structCheck.detailedMessage());
                    if (!isEmergency && b2Target != null) {
                        ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target);
                    }
                    Files.deleteIfExists(lockPath);
                    abortLaunch("UNSYNCED DIRECTORY OR DIMENSION STRUCTURE (LAUNCH BLOCKED)\n\n" + structCheck.detailedMessage());
                    return;
                }
                if (abortLaunchIfLeaseLost("before Playit startup")) return;
                ServerLauncher.purgeLegacyPlayitPlugin(rootDir);
                String playitBin = ServerLauncher.findPlayit(rootDir);
                if (playitBin != null) {
                    appendConsoleLog("[Playit Sidecar] Launching Anycast tunnel agent...");
                    try {
                        ProcessBuilder pb = new ProcessBuilder(playitBin, "start");
                        pb.directory(rootDir.toFile());
                        pb.redirectErrorStream(true);
                        activePlayitProcess = pb.start();
                        ServerLauncher.registerActivePlayitProcess(activePlayitProcess);
                        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "playit.process.started",
                                "pid=" + activePlayitProcess.pid());
                        if (!ServerLauncher.isHostingSessionValidForLaunch(rootDir) || launchLeaseLost.get()) {
                            ServerLauncher.failStopActiveHosting(rootDir, "Lease lost while Playit was starting.");
                        }
                        Process startedPlayitProcess = activePlayitProcess;
                        workerPool.submit(() -> {
                            ServerLauncher.PlayitOutputFilter outputFilter = new ServerLauncher.PlayitOutputFilter();
                            try (BufferedReader pr = new BufferedReader(new InputStreamReader(startedPlayitProcess.getInputStream(), StandardCharsets.UTF_8))) {
                                String pline;
                                while ((pline = pr.readLine()) != null) {
                                    checkLineForServerAddress(pline);
                                    ServerLauncher.logPlayitOutputLine(rootDir, outputFilter, pline);
                                    if (outputFilter.shouldLog(pline)) {
                                        appendConsoleLog("[PlayIt] " + pline);
                                    }
                                }
                            } catch (IOException e) {
                                if (startedPlayitProcess.isAlive()) {
                                    appendConsoleLog("[WARN] PlayIt output reader failed: " + e.getMessage());
                                }
                            } finally {
                                ServerLauncher.logPlayitProcessExit(rootDir, startedPlayitProcess, isServerStopping);
                            }
                        });
                    } catch (Exception e) {
                        ServerLauncher.logRuntimeEvent(rootDir, "ERROR", "playit.process.failed",
                                "reason=" + ServerLauncher.quoteRuntimeLogField(e.getMessage()));
                        appendConsoleLog("[WARN] PlayIt daemon launch warning: " + e.getMessage());
                    }
                } else {
                    ServerLauncher.logRuntimeEvent(rootDir, "INFO", "playit.process.skipped", "reason=binary_not_found");
                    appendConsoleLog("[Playit Sidecar] Notice: playit binary not found in bin/ or folder. Standalone tunnel skipped.");
                }

                // Dynamic DNS
                if (duckToken != null && !duckToken.isEmpty() && !duckToken.startsWith("YOUR_")) {
                    String ip = ServerLauncher.getTailscaleIp();
                    if (ip == null || ip.isEmpty()) ip = "127.0.0.1";
                    ServerLauncher.updateDuckDns(duckDomain, duckToken, ip);
                }

                // Heartbeat and Autosave Scheduler
                final String finalB2 = b2Target;
                final String finalRclone = rclone;
                final String finalBw = bwLimit;
                final boolean finalEmergency = isEmergency;

                if (heartbeatScheduler == null || heartbeatScheduler.isShutdown()) {
                    heartbeatScheduler = Executors.newScheduledThreadPool(2);
                    heartbeatScheduler.scheduleAtFixedRate(() -> {
                        try {
                            ServerLauncher.writeLockFile(lockPath, localHost);
                            if (!finalEmergency && finalB2 != null && !finalB2.isEmpty()) {
                                ServerLauncher.renewHostingLease(rootDir, finalRclone, finalB2, localHost);
                            }
                        } catch (Exception ignored) {}
                    }, 0, heartbeatSec, TimeUnit.SECONDS);
                }

                if (finalB2 != null && !finalB2.isEmpty()) {
                    heartbeatScheduler.scheduleAtFixedRate(() -> {
                        try {
                            ServerLauncher.checkRemoteStopSignal(rootDir, finalRclone, finalB2, activeMcStdin);
                        } catch (Exception ignored) {}
                    }, 60, 60, TimeUnit.SECONDS);
                }

                if (saveIntervalMin > 0) {
                    heartbeatScheduler.scheduleAtFixedRate(() -> {
                        ServerLauncher.triggerIncrementalPush(rootDir, finalRclone, finalB2, finalBw, activeMcStdin);
                    }, saveIntervalMin, saveIntervalMin, TimeUnit.MINUTES);
                }

                // Milestone 4: Paper Boot
                updateMilestoneStep(3, "4. Booting Paper...", COLOR_AMBER, 80);
                appendConsoleLog("[Step 4/5] Executing PaperMC engine (" + javaMemory + " heap)...");

                if (!Files.exists(coreDat)) {
                    abortLaunch("Server binary missing: bin/core.dat");
                    return;
                }

                // Check Java 25 requirement for PaperMC 26.3
                String java25Bin = ServerLauncher.resolveJava25Binary();
                if (java25Bin == null) {
                    appendConsoleLog("[ERROR] PaperMC 26.3 requires Java 25 LTS or above! Current runtime is Java " + Runtime.version().feature() + ".");
                    SwingUtilities.invokeLater(this::showJava25SetupDialog);
                    abortLaunch("JAVA 25 RUNTIME REQUIRED (LAUNCH BLOCKED)\n\n" +
                            "PaperMC 26.3 requires Java 25 LTS or higher to host.\n" +
                            "Please install Eclipse Adoptium Temurin 25 LTS via the setup dialog.");
                    return;
                }
                this.cachedJava25Bin = java25Bin;

                // Ensure Mojang EULA is accepted
                Path eulaFile = rootDir.resolve("eula.txt");
                try {
                    if (!Files.exists(eulaFile) || Files.readString(eulaFile).contains("eula=false")) {
                        Files.writeString(eulaFile, "# Accepted automatically by Minecraft Cluster Orchestrator\neula=true\n");
                        appendConsoleLog("[EULA] Mojang EULA automatically accepted.");
                    }
                } catch (Exception ignored) {}

                ProcessBuilder mcPb = new ProcessBuilder(
                        java25Bin,
                        "-Dcluster.safe_launch=true",
                        "-Xms" + javaMemory,
                        "-Xmx" + javaMemory,
                        "-jar", coreDat.toString(),
                        "nogui"
                );
                mcPb.directory(rootDir.toFile());
                mcPb.redirectErrorStream(true);

                if (abortLaunchIfLeaseLost("before Minecraft startup")) return;
                ServerLauncher.applyHosterMotd(rootDir, localHost);
                activeMcProcess = mcPb.start();
                activeMcStdin = new BufferedWriter(new OutputStreamWriter(activeMcProcess.getOutputStream(), StandardCharsets.UTF_8));
                ServerLauncher.registerActiveMcProcess(activeMcProcess, activeMcStdin);
                ServerLauncher.logRuntimeEvent(rootDir, "INFO", "mc.process.started",
                        "pid=" + activeMcProcess.pid() + ", memory=" + javaMemory);
                if (!ServerLauncher.isHostingSessionValidForLaunch(rootDir) || launchLeaseLost.get()) {
                    ServerLauncher.failStopActiveHosting(rootDir, "Lease lost while Minecraft was starting.");
                }

                SwingUtilities.invokeLater(() -> {
                    primaryActionBtn.setText("■  SAFE SHUTDOWN & CLOUD PUSH");
                    primaryActionBtn.setBackgroundColor(COLOR_ROSE);
                    primaryActionBtn.setEnabled(true);
                    statusBadge.setText("● Hosting Session (Local)");
                    statusBadge.setForeground(COLOR_BLUE);
                });

                // Stream stdout/stderr to GUI console
                try (BufferedReader r = new BufferedReader(new InputStreamReader(activeMcProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        appendConsoleLog(line);
                        checkLineForServerAddress(line);
                        if (line.contains("Done (") && line.contains("For help, type")) {
                            try {
                                ServerLauncher.restoreHosterMotdAfterServerReady(rootDir);
                                appendConsoleLog("[HOSTER MOTD] Server loaded the host-specific MOTD; original server.properties restored locally.");
                            } catch (IOException e) {
                                appendConsoleLog("[HOSTER MOTD GUARD] Could not restore server.properties yet: " + e.getMessage());
                            }
                            updateMilestoneStep(3, "4. Boot Complete", COLOR_EMERALD, 90);
                            updateMilestoneStep(4, "5. SERVER ONLINE", COLOR_EMERALD, 100);
                            ServerLauncher.logRuntimeEvent(rootDir, "INFO", "hosting.session.live",
                                    "host=" + localHost + ", emergency=" + finalEmergency);
                            refreshLiveRadarAsync();
                        }
                    }
                }

                // Normal Process Exit
                activeMcProcess.waitFor();
                cleanupPostShutdown(lockPath, rclone, b2Target, localHost, staleMin, bwLimit);

            } catch (Throwable t) {
                if (!launchAborted.get()) {
                    String detail = t.getClass().getSimpleName()
                            + (t.getMessage() != null && !t.getMessage().isBlank() ? ": " + t.getMessage() : "");
                    appendConsoleLog("[ERROR] Engine failure: " + detail);
                    abortLaunch(detail);
                }
            } finally {
                launchWorkerActive.set(false);
            }
        });
    }

    private boolean abortLaunchIfLeaseLost(String stage) {
        if (launchAborted.get()) return true;
        boolean sessionValid = ServerLauncher.isHostingSessionValidForLaunch(rootDir);
        if (sessionValid && !launchLeaseLost.get()) return false;

        boolean worldEmpty = ServerLauncher.isWorldEmpty(rootDir);
        Path recoveryCopy = worldEmpty ? null : ServerLauncher.preserveLocalWorldAsRecovery(rootDir);
        String recoveryStatus = worldEmpty
                ? "No non-empty world was present to quarantine."
                : recoveryCopy != null
                        ? "A recovery copy was saved to " + recoveryCopy.toAbsolutePath() + "."
                        : "The recovery copy could not be created; the original world remains in world/. Do not delete it.";
        String reason = "CLOUD LEASE LOST DURING STARTUP\n\n" +
                "The hosting lease was lost " + stage + ". Minecraft will not be allowed to continue starting.\n\n" +
                recoveryStatus + "\n\nCloud upload and lock release were skipped to protect the cluster.";
        appendConsoleLog("[FAIL-STOP] Launch cancelled at " + stage + ". " + recoveryStatus);
        abortLaunch(reason);
        return true;
    }

    private void terminateServerSession() {
        if (!isServerRunning) return;
        Process mcProc = activeMcProcess;
        BufferedWriter mcStdin = activeMcStdin;
        if (mcProc == null || !mcProc.isAlive() || mcStdin == null) {
            appendConsoleLog("[GUI] PaperMC is not active yet; aborting startup and releasing cloud lock...");
            abortLaunch("Launch cancelled before PaperMC started.", !launchWorkerActive.get(), false);
            return;
        }
        isServerStopping = true;
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "shutdown.requested",
                "source=gui, emergency=" + ServerLauncher.isEmergencyModeActive(rootDir));
        primaryActionBtn.setText("SHUTTING DOWN...");
        primaryActionBtn.setEnabled(false);
        updateEmergencyPushBanner(emergencyPushAvailable);
        showServerStoppingRadarStatus();
        appendConsoleLog("[GUI] Initiating graceful server shutdown and world save...");

        workerPool.submit(() -> {
            try {
                synchronized (mcStdin) {
                    mcStdin.write("stop\n");
                    mcStdin.flush();
                }
            } catch (Exception ignored) {}
        });
    }

    private void cleanupPostShutdown(Path lockPath, String rclone, String b2Target, String localHost, int staleMin, String bwLimit) {
        isServerStopping = true;
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "shutdown.requested",
                "source=gui, emergency=" + ServerLauncher.isEmergencyModeActive(rootDir));
        showServerStoppingRadarStatus();
        appendConsoleLog("[Step 5/5] Backing up final world state and releasing cloud lock...");
        boolean emergencySession = ServerLauncher.isEmergencyModeActive(rootDir);
        appendConsoleLog("[B2 Sync] Pushing and verifying the final world snapshot...");
        if (heartbeatScheduler != null) heartbeatScheduler.shutdownNow();

        if (activePlayitProcess != null && activePlayitProcess.isAlive()) {
            try {
                activePlayitProcess.destroy();
                if (!activePlayitProcess.waitFor(5, TimeUnit.SECONDS)) {
                    activePlayitProcess.destroyForcibly();
                    activePlayitProcess.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }

        boolean lostSessionStop = ServerLauncher.hasDivergentMarker(rootDir);
        boolean lostWorldNeedsBackup = lostSessionStop && !ServerLauncher.isWorldEmpty(rootDir);
        ServerLauncher.CleanupResult cleanupResult = ServerLauncher.cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, bwLimit,
                null, null, true);
        activeMcProcess = null;
        activePlayitProcess = null;
        activeMcStdin = null;
        ServerLauncher.clearActiveRuntimeProcesses();

        isServerRunning = false;
        isServerStopping = false;
        SwingUtilities.invokeLater(() -> {
            emergencyPushInProgress.set(false);
            if (clusterSelector != null) clusterSelector.setEnabled(true);
            updatePrimaryButtonState();
            resetMilestones();
            invalidateCloudCache();
            refreshCloudLockStatus(true);
            refreshLiveRadarAsync();
            if (cleanupResult == ServerLauncher.CleanupResult.CLOUD_SYNCED) {
                appendConsoleLog("[SUCCESS] Server stopped cleanly. Progress preserved in cloud.");
                if (emergencySession) {
                    appendConsoleLog("[SUCCESS] Emergency reservation released and local emergency marker cleared.");
                    updateEmergencyPushBanner(false);
                }

                int newGen = ServerLauncher.readLocalGeneration(rootDir);
                showPostPushExportPrompt(newGen);
            } else if (cleanupResult == ServerLauncher.CleanupResult.LOCAL_ONLY) {
                appendConsoleLog("[SUCCESS] Server stopped cleanly. Progress remains on this device; no cloud sync was configured.");
            } else if (cleanupResult == ServerLauncher.CleanupResult.CLOUD_RELEASED_WITHOUT_PUSH) {
                appendConsoleLog("[WARN] Server stopped and cloud lock released, but world progress was not pushed.");
            } else if (cleanupResult == ServerLauncher.CleanupResult.FAILED_RECOVERY_BACKUP) {
                appendConsoleLog("[FAIL-STOP] Cloud upload/release was skipped, and the recovery backup failed. The original world remains in world/; do not delete it.");
                JOptionPane.showMessageDialog(this,
                        "Your hosting session lost cloud lease ownership and was fail-stopped.\n\n" +
                        "• Cloud upload and lock release were skipped to protect the cluster.\n" +
                        "• The recovery backup could not be created.\n" +
                        "• The original world remains in world/. Do not delete it; make a manual copy before recovery.",
                        "Recovery Backup Failed", JOptionPane.ERROR_MESSAGE);
            } else if (lostSessionStop) {
                appendConsoleLog(lostWorldNeedsBackup
                        ? "[FAIL-STOP] Session stopped due to lost cloud lease. Divergent world was quarantined into backups/ and NOT pushed."
                        : "[FAIL-STOP] Session stopped due to lost cloud lease. No non-empty divergent world needed backup; cloud push/release was skipped.");
                JOptionPane.showMessageDialog(this,
                        "Your hosting session lost cloud lease ownership and was fail-stopped to prevent split-brain.\n\n" +
                        "• Cloud upload and lock release were skipped to protect the cluster.\n" +
                        (lostWorldNeedsBackup
                                ? "• Your local world copy was quarantined safely inside backups/.\n"
                                : "• No non-empty local world required quarantine.\n") +
                        "• Restarting later will sync cleanly from Backblaze B2.",
                        "Session Lease Lost (Fail-Stop)", JOptionPane.WARNING_MESSAGE);
            } else {
                appendConsoleLog("[WARN] Server stopped, but cloud synchronization or lock release failed or was skipped.");
                if (emergencySession) pollEmergencyReservationReachability();
            }
        });
    }

    private void showPostPushExportPrompt(int newGen) {
        String defaultZipName = String.format("%s-cohost-files-gen-%d.zip",
                java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE), newGen);
        int prompt = JOptionPane.showConfirmDialog(this,
                "Session successfully saved and pushed to Generation #" + newGen + "!\n\n" +
                "Would you like to export an updated '" + defaultZipName + "'\n" +
                "to share with co-hosts so they can update offline with 0 MB cloud download bandwidth?",
                "Export Updated Co-Host Sync Pack?", JOptionPane.YES_NO_OPTION, JOptionPane.INFORMATION_MESSAGE);
        if (prompt == JOptionPane.YES_OPTION) {
            exportStarterPackAction();
        }
    }

    private String buildEmergencyReservationBlockedReason(String emergencyHost) {
        return "EMERGENCY HOST HAS NOT PUSHED YET\n\n" +
                emergencyHost + " still holds the persistent emergency reservation, so this launch is blocked.\n\n" +
                ServerLauncher.getEmergencyQuotaResetInstructions(rootDir) + "\n\n" +
                "The reset time only restores the opportunity to sync; it does not unlock the cluster. " +
                emergencyHost + " must stop safely, push the local world, and verify the release before anyone else can host.\n\n" +
                "If that host is unavailable, an administrator must use Emergency Force Unlock.";
    }

    private void abortLaunch(String reason) {
        abortLaunch(reason, true, false);
    }

    private void abortLaunch(String reason, boolean showDialog, boolean waitForLockRelease) {
        ServerLauncher.logRuntimeEvent(rootDir, "WARN", "application.start.aborted",
                "source=gui, reason=" + reason
                        + ", showDialog=" + showDialog
                        + ", waitForLockRelease=" + waitForLockRelease
                        + ", cloudLockOwned=" + (ServerLauncher.getActiveLockId() != null));
        launchAborted.set(true);
        isServerRunning = false;
        isServerStopping = false;
        if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.shutdownNow();
        }
        if (activePlayitProcess != null && activePlayitProcess.isAlive()) {
            try {
                activePlayitProcess.destroyForcibly();
                activePlayitProcess.waitFor(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {}
        }
        if (activeMcProcess != null && activeMcProcess.isAlive()) {
            try {
                if (activeMcStdin != null) {
                    activeMcStdin.write("stop\n");
                    activeMcStdin.flush();
                }
                if (!activeMcProcess.waitFor(60, TimeUnit.SECONDS)) {
                    activeMcProcess.destroyForcibly();
                    activeMcProcess.waitFor();
                }
            } catch (Exception e) {
                appendConsoleLog("[ERROR] Failed to stop server after launch abort: " + e.getMessage());
            }
        }
        try {
            ServerLauncher.restoreHosterMotdAfterServerReady(rootDir);
        } catch (IOException e) {
            appendConsoleLog("[HOSTER MOTD GUARD] Could not restore server.properties after launch abort: " + e.getMessage());
        }
        activeMcProcess = null;
        activePlayitProcess = null;
        activeMcStdin = null;
        ServerLauncher.clearActiveRuntimeProcesses();
        String lockIdToRelease = ServerLauncher.getActiveLockId();
        if (lockIdToRelease != null && !lockIdToRelease.isEmpty()) {
            Future<?> releaseFuture = workerPool.submit(() -> releaseActiveCloudLockSync(lockIdToRelease));
            if (waitForLockRelease) {
                try {
                    releaseFuture.get(8, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }
        } else {
            try {
                Files.deleteIfExists(rootDir.resolve(".server_active.lock"));
            } catch (Exception ignored) {}
        }
        SwingUtilities.invokeLater(() -> {
            if (clusterSelector != null) clusterSelector.setEnabled(true);
            updatePrimaryButtonState();
            resetMilestones();
            invalidateCloudCache();
            refreshCloudLockStatus(true);
            if (showDialog) {
                JOptionPane.showMessageDialog(this, "Could not start server:\n" + reason, "Launch Aborted", JOptionPane.WARNING_MESSAGE);
            }
        });
    }

    private void releaseActiveCloudLockSync(String lockIdToRelease) {
        try {
            Files.deleteIfExists(rootDir.resolve(".server_active.lock"));
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                if (bucket != null && keyId != null && appKey != null) {
                    String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                    String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);
                    String rclone = ensureAndFindRclone(rootDir);
                    ServerLauncher.releaseCloudLock(rootDir, rclone, b2Target, lockIdToRelease);
                }
            }
        } catch (Exception ignored) {}
    }

    private void dispatchConsoleCommand() {
        String cmd = commandInputField.getText().trim();
        if (cmd.isEmpty()) return;
        commandInputField.setText("");

        if (!isServerRunning || activeMcStdin == null) {
            appendConsoleLog("[LOCAL] Server offline. Ignored command: " + cmd);
            return;
        }

        String lower = cmd.toLowerCase().trim();
        if (lower.equals("stop")) {
            appendConsoleLog("[GUI] Intercepted 'stop' command. Initiating safe cluster teardown & cloud push...");
            terminateServerSession();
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
            activeMcStdin.write(cmd + "\n");
            activeMcStdin.flush();
        } catch (IOException e) {
            appendConsoleLog("[ERROR] Failed to dispatch command: " + e.getMessage());
        }
    }

    private void appendConsoleLog(String text) {
        Runnable append = () -> {
            liveConsoleArea.append(text + "\n");
            liveConsoleArea.setCaretPosition(liveConsoleArea.getDocument().getLength());
        };
        if (SwingUtilities.isEventDispatchThread()) append.run();
        else SwingUtilities.invokeLater(append);
    }

    // =========================================================================
    // Utility & Cloud Actions
    // =========================================================================
    private void handleManualRefresh() {
        if (refreshCooldownRemaining > 0) return;
        refreshCooldownRemaining = 15;
        if (refreshBtn != null) {
            refreshBtn.setEnabled(false);
            refreshBtn.setText("⟳ 15s");
        }
        if (refreshCloudBtn != null) {
            refreshCloudBtn.setEnabled(false);
            refreshCloudBtn.setText("⟳ 15s");
        }
        if (adminGenLabel != null) {
            adminGenLabel.setText("Active World Generation: Polling cloud...");
            adminGenLabel.setForeground(COLOR_AMBER);
        }
        if (adminCloudLabel != null) {
            adminCloudLabel.setText("Querying Backblaze B2 for latest world state...");
            adminCloudLabel.setForeground(COLOR_AMBER);
        }
        if (refreshCooldownTimer != null && refreshCooldownTimer.isRunning()) {
            refreshCooldownTimer.stop();
        }
        refreshCooldownTimer = new javax.swing.Timer(1000, ev -> {
            refreshCooldownRemaining--;
            if (refreshCooldownRemaining > 0) {
                if (refreshBtn != null) {
                    refreshBtn.setText("⟳ " + refreshCooldownRemaining + "s");
                }
                if (refreshCloudBtn != null) {
                    refreshCloudBtn.setText("⟳ " + refreshCooldownRemaining + "s");
                }
            } else {
                if (refreshCooldownTimer != null) {
                    refreshCooldownTimer.stop();
                }
                if (refreshBtn != null) {
                    refreshBtn.setEnabled(true);
                    refreshBtn.setText("⟳ Refresh");
                }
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

    private void invalidateCloudCache() {
        lastCloudCheckTimestamp = 0L;
    }

    private void refreshCloudLockStatus() {
        refreshCloudLockStatus(false);
    }

    private void refreshCloudLockStatus(boolean force) {
        if (!isConfigured()) {
            SwingUtilities.invokeLater(() -> {
                statusBadge.setText("● Credentials Required");
                statusBadge.setForeground(COLOR_AMBER);
                updatePrimaryButtonState();
            });
            return;
        }

        long elapsed = System.currentTimeMillis() - lastCloudCheckTimestamp;
        if (!force && elapsed < CLOUD_STATUS_TTL_MS && lastCloudGenerationResult != null) {
            SwingUtilities.invokeLater(() -> {
                if (lastStatusBadgeText != null) {
                    statusBadge.setText(lastStatusBadgeText);
                    statusBadge.setForeground(lastStatusBadgeColor);
                    statusBadge.setToolTipText(lastStatusBadgeTooltip);
                }
                Path cfg = rootDir.resolve("config.json");
                String bucket = "";
                try {
                    if (Files.exists(cfg)) {
                        bucket = ServerLauncher.extractJsonString(Files.readString(cfg), "b2_bucket");
                    }
                } catch (Exception ignored) {}
                updateAdminLabels(lastCloudGenerationResult, bucket);
                updatePrimaryButtonState();
            });
            return;
        }

        if (!isPollingCloud.compareAndSet(false, true)) {
            return;
        }

        statusBadge.setText("● Polling Cloud...");
        statusBadge.setForeground(COLOR_AMBER);
        if (adminGenLabel != null) {
            adminGenLabel.setText("Active World Generation: Polling cloud...");
            adminGenLabel.setForeground(COLOR_AMBER);
        }
        if (adminCloudLabel != null) {
            adminCloudLabel.setText("Querying Backblaze B2 for latest world state...");
            adminCloudLabel.setForeground(COLOR_AMBER);
        }
        updatePrimaryButtonState();

        workerPool.submit(() -> {
            try {
                Path cfg = rootDir.resolve("config.json");
                if (!Files.exists(cfg)) return;
                String json = Files.readString(cfg);
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String rclone = ensureAndFindRclone(rootDir);
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);

                ServerLauncher.CommandResult catRes = ServerLauncher.readCloudLock(rootDir, rclone, b2Target);
                ServerLauncher.CloudGenerationResult genCheck = ServerLauncher.checkCloudGeneration(rootDir, rclone, b2Target);
                this.lastCloudGenerationResult = genCheck;
                this.lastCloudCheckTimestamp = System.currentTimeMillis();
                String minCloudVer = genCheck.minOrchestratorVersion();

                SwingUtilities.invokeLater(() -> {
                    if (minCloudVer != null && ServerLauncher.compareVersions(ServerLauncher.APP_VERSION, minCloudVer) < 0) {
                        updateBannerText.setText("Notice: Cloud World Requires Orchestrator v" + minCloudVer + " (Local is v" + ServerLauncher.APP_VERSION + "). Please update!");
                        updateBanner.setVisible(true);
                        refreshBottomBannerLayout();
                    }
                    if (isServerRunning) {
                        if (ServerLauncher.isEmergencyModeActive(rootDir)) {
                            statusBadge.setText("● Hosting (Emergency Mode)");
                            statusBadge.setForeground(COLOR_AMBER);
                        } else {
                            statusBadge.setText("● Hosting Session (Local)");
                            statusBadge.setForeground(COLOR_BLUE);
                        }
                    } else if (ServerLauncher.isEmergencyModeActive(rootDir)) {
                        statusBadge.setText("● Emergency Local Mode");
                        statusBadge.setForeground(COLOR_AMBER);
                        statusBadge.setToolTipText(ServerLauncher.getEmergencyQuotaResetInstructions(rootDir)
                                + " The reservation remains until the hoster pushes their save.");
                    } else if (genCheck.status() != ServerLauncher.CloudGenerationResult.Status.OK && genCheck.status() != ServerLauncher.CloudGenerationResult.Status.FRESH_BUCKET) {
                        statusBadge.setText("● Cloud Error (" + genCheck.status() + ")");
                        statusBadge.setForeground(COLOR_ROSE);
                        statusBadge.setToolTipText(genCheck.detailMessage());
                    } else if (catRes.exitCode() == 0 && !catRes.stdout().isBlank()) {
                        String activeHost = ServerLauncher.extractJsonString(catRes.stdout(), "host");
                        boolean released = ServerLauncher.extractJsonBoolean(catRes.stdout(), "released", false);
                        String timestampStr = ServerLauncher.extractJsonString(catRes.stdout(), "timestamp");
                        boolean isStale = false;
                        if (timestampStr != null && !timestampStr.isEmpty()) {
                            try {
                                Instant lastBeat = Instant.parse(timestampStr);
                                long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                                if (elapsedMinutes >= 12) isStale = true;
                            } catch (Exception ignored) {}
                        }
                        if (!released && activeHost != null && !activeHost.isEmpty() && !isStale) {
                            statusBadge.setText("● Active on " + activeHost);
                            statusBadge.setForeground(COLOR_AMBER);
                            String sAddr = resolveDynamicServerAddress();
                            if (ipAddressField != null && sAddr != null && !sAddr.isEmpty() && !sAddr.equals("Connecting...")) {
                                ipAddressField.setText(sAddr);
                            }
                        } else {
                            // Dual-Layer Tunnel Ping Guard: Probe the live server address directly
                            String sAddr = resolveDynamicServerAddress();
                            if (ipAddressField != null && sAddr != null && !sAddr.isEmpty() && !sAddr.equals("Connecting...")) {
                                ipAddressField.setText(sAddr);
                            }
                            ServerLauncher.PingResult pr = ServerLauncher.pingMinecraftServer(sAddr);
                            if (pr.isOnline) {
                                statusBadge.setText(String.format("● Live on Tunnel (%d Online)", pr.onlinePlayers));
                                statusBadge.setForeground(COLOR_AMBER);
                            } else {
                                statusBadge.setText("● Cluster Available");
                                statusBadge.setForeground(COLOR_EMERALD);
                            }
                        }
                    } else {
                        // Dual-Layer Tunnel Ping Guard: Probe the live server address directly
                        String sAddr = resolveDynamicServerAddress();
                        if (ipAddressField != null && sAddr != null && !sAddr.isEmpty() && !sAddr.equals("Connecting...")) {
                            ipAddressField.setText(sAddr);
                        }
                        ServerLauncher.PingResult pr = ServerLauncher.pingMinecraftServer(sAddr);
                        if (pr.isOnline) {
                            statusBadge.setText(String.format("● Live on Tunnel (%d Online)", pr.onlinePlayers));
                            statusBadge.setForeground(COLOR_AMBER);
                        } else {
                            statusBadge.setText("● Cluster Available");
                            statusBadge.setForeground(COLOR_EMERALD);
                        }
                    }
                    lastStatusBadgeText = statusBadge.getText();
                    lastStatusBadgeColor = statusBadge.getForeground();
                    lastStatusBadgeTooltip = statusBadge.getToolTipText();
                    updateAdminLabels(genCheck, bucket);
                    updatePrimaryButtonState();
                    refreshLiveRadarAsync();
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    statusBadge.setText("● Status Check Failed");
                    statusBadge.setForeground(COLOR_TEXT_MUTED);
                });
            } finally {
                isPollingCloud.set(false);
            }
        });
    }

    private String resolveDynamicServerAddress() {
        try {
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                String addr = ServerLauncher.extractJsonString(json, "server_address");
                if (addr == null || addr.isEmpty()) {
                    addr = ServerLauncher.extractJsonString(json, "playit_address");
                }
                if (addr == null || addr.isEmpty()) {
                    addr = ServerLauncher.extractJsonString(json, "domain");
                }
                if (addr != null && !addr.isEmpty() && !addr.contains("auto.tun")) {
                    return addr.contains(".") ? addr : addr + ".duckdns.org:25565";
                }
            }
        } catch (Exception ignored) {}

        // Auto-resolve via PlayIt sidecar if playit.toml exists
        try {
            String playitAddr = ServerLauncher.resolvePlayitAddressFromToml(rootDir);
            if (playitAddr != null && !playitAddr.isEmpty()) {
                saveServerAddressToConfig(playitAddr);
                return playitAddr;
            }
        } catch (Exception ignored) {}

        try {
            Path logFile = rootDir.resolve("logs").resolve("latest.log");
            if (Files.exists(logFile)) {
                java.util.List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
                java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                        "(?:found minecraft java tunnel:\\s*|playit\\.gg:\\s*)([a-zA-Z0-9.-]+\\.(?:ply\\.gg|duckdns\\.org|tun\\.ply\\.gg))",
                        java.util.regex.Pattern.CASE_INSENSITIVE
                );
                for (int i = lines.size() - 1; i >= 0; i--) {
                    java.util.regex.Matcher m = p.matcher(lines.get(i));
                    if (m.find()) {
                        String detected = m.group(1).trim();
                        saveServerAddressToConfig(detected);
                        return detected;
                    }
                }
            }
        } catch (Exception ignored) {}

        try {
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                String domain = ServerLauncher.extractJsonString(json, "domain");
                if (domain != null && !domain.isEmpty() && !domain.startsWith("YOUR_")) {
                    return domain.contains(".") ? domain : domain + ".duckdns.org:25565";
                }
            }
        } catch (Exception ignored) {}

        return "Connecting...";
    }

    private void checkLineForServerAddress(String line) {
        if (line == null) return;
        if (line.contains("ply.gg") || line.contains("duckdns.org") || line.contains("tunnel")) {
            java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                    "(?:found minecraft java tunnel:\\s*|playit\\.gg:\\s*|tunnel:\\s*|address:\\s*)([a-zA-Z0-9.-]+\\.(?:ply\\.gg|duckdns\\.org|tun\\.ply\\.gg))",
                    java.util.regex.Pattern.CASE_INSENSITIVE
            );
            java.util.regex.Matcher m = p.matcher(line);
            if (m.find()) {
                String detected = m.group(1).trim();
                SwingUtilities.invokeLater(() -> {
                    if (ipAddressField != null) {
                        ipAddressField.setText(detected);
                    }
                });
                saveServerAddressToConfig(detected);
            }
        }
    }

    private void saveServerAddressToConfig(String address) {
        ServerLauncher.saveServerAddressToConfig(rootDir, address);
    }

    private void handleRemoteStopRequest() {
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "ui.prompt.shown", "dialog=remote_stop_reason");
        String reason = JOptionPane.showInputDialog(this, "Enter reason for remote stop request:", "Host Maintenance");
        if (reason == null || reason.isBlank()) {
            ServerLauncher.logRuntimeEvent(rootDir, "INFO", "ui.prompt.choice",
                    "dialog=remote_stop_reason, choice=CANCEL");
            return;
        }
        ServerLauncher.logRuntimeEvent(rootDir, "INFO", "ui.prompt.choice",
                "dialog=remote_stop_reason, choice=SUBMIT");

        appendConsoleLog("[REMOTE STOP] Dispatching remote stop signal to cloud...");
        workerPool.submit(() -> {
            try {
                Path cfg = rootDir.resolve("config.json");
                String json = Files.readString(cfg);
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String rclone = ensureAndFindRclone(rootDir);
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);

                boolean dispatched = ServerLauncher.dispatchRemoteStop(
                        rootDir, rclone, b2Target, ServerLauncher.getHostName(), reason);
                appendConsoleLog(dispatched
                        ? "[REMOTE STOP] Stop signal published to B2. Host will shut down in 30 seconds."
                        : "[ERROR] Remote stop signal could not be verified as published. See the runtime log for details.");
                invalidateCloudCache();
                refreshCloudLockStatus(true);
            } catch (Exception ex) {
                ServerLauncher.logRuntimeEvent(rootDir, "ERROR", "remote_stop.dispatch.error",
                        "reason=" + ServerLauncher.quoteRuntimeLogField(ex.getMessage()));
                appendConsoleLog("[ERROR] Failed to send remote stop: " + ex.getMessage());
            }
        });
    }

    private void handleEmergencyUnlockRequest() {
        ServerLauncher.logRuntimeEvent(rootDir, "WARN", "ui.prompt.shown", "dialog=force_unlock_confirm");
        int confirm = JOptionPane.showConfirmDialog(this,
                "Force unlock will clear all distributed cluster locks.\nOnly perform this if a hoster hard-crashed or lost power.\n\nProceed?",
                "Confirm Emergency Force Unlock", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        ServerLauncher.logRuntimeEvent(rootDir, confirm == JOptionPane.YES_OPTION ? "WARN" : "INFO",
                "ui.prompt.choice",
                "dialog=force_unlock_confirm, choice=" + (confirm == JOptionPane.YES_OPTION ? "YES" : "NO"));
        if (confirm != JOptionPane.YES_OPTION) return;

        appendConsoleLog("[UNLOCK] Wiping local and distributed cloud locks...");
        workerPool.submit(() -> {
            try {
                Files.deleteIfExists(rootDir.resolve(".server_active.lock"));
                Path cfg = rootDir.resolve("config.json");
                boolean unlocked = false;
                if (Files.exists(cfg)) {
                    String json = Files.readString(cfg);
                    String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                    String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                    String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                    String rclone = ensureAndFindRclone(rootDir);
                    String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                    String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);
                    unlocked = ServerLauncher.forceReleaseCloudLock(rootDir, rclone, b2Target);
                    if (unlocked) {
                        if (ServerLauncher.isEmergencyModeActive(rootDir)) {
                            ServerLauncher.preserveLocalWorldAsRecovery(rootDir);
                            ServerLauncher.markLocalWorldDivergent(
                                    rootDir, "Emergency reservation manually force-unlocked before final push", "");
                        }
                        ServerLauncher.clearEmergencyMode(rootDir);
                        ServerLauncher.cancelRemoteStop(rootDir, rclone, b2Target);
                    }
                }
                if (unlocked) {
                    appendConsoleLog("[UNLOCK] Cluster lock released successfully. Any local emergency save remains on this device.");
                } else {
                    appendConsoleLog("[ERROR] Cloud lock could not be verified as released; emergency marker was retained.");
                }
                invalidateCloudCache();
                refreshCloudLockStatus(true);
            } catch (Exception ex) {
                ServerLauncher.logRuntimeEvent(rootDir, "ERROR", "lock.force_unlock.error",
                        "reason=" + ServerLauncher.quoteRuntimeLogField(ex.getMessage()));
                appendConsoleLog("[ERROR] Unlock failed: " + ex.getMessage());
            }
        });
    }

    private void handleUpdateCoreDialog(ModernButton btn) {
        if (isServerRunning) {
            JOptionPane.showMessageDialog(this,
                    "Stop the running Minecraft server before switching or updating bin/core.dat.",
                    "Server Active", JOptionPane.WARNING_MESSAGE);
            return;
        }

        JDialog dialog = new JDialog(this, "Update / Switch Server Core (PaperMC / Custom JAR)", true);
        dialog.setSize(520, 320);
        dialog.setLocationRelativeTo(this);
        dialog.getContentPane().setBackground(COLOR_BG_DARK);
        dialog.setLayout(new BorderLayout(12, 12));
        ((JPanel) dialog.getContentPane()).setBorder(new EmptyBorder(18, 22, 18, 22));

        PaperDownloader.CoreMetadata currentMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        String currentDesc = currentMeta != null
                ? ("Current local core: " + (currentMeta.isOfficialPaper()
                        ? "Paper " + currentMeta.mcVersion() + " Build #" + currentMeta.paperBuild()
                        : "Custom JAR (" + currentMeta.mcVersion() + ")"))
                : "Current local core: Missing (not yet installed)";

        JLabel headerLbl = new JLabel("<html><b>" + currentDesc + "</b><br/>Choose a new PaperMC version (latest build) or browse a custom server JAR.</html>");
        headerLbl.setForeground(COLOR_TEXT_PRIMARY);
        headerLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));

        JRadioButton paperRadio = new JRadioButton("Official PaperMC Build (PaperMC Fill v3 API - Recommended)", true);
        paperRadio.setForeground(COLOR_TEXT_PRIMARY);
        paperRadio.setOpaque(false);

        JComboBox<String> verCombo = new JComboBox<>(PaperDownloader.SUPPORTED_VERSIONS);
        styleDarkComboBox(verCombo);
        if (currentMeta != null && currentMeta.mcVersion() != null && !currentMeta.mcVersion().isEmpty()) {
            verCombo.setSelectedItem(currentMeta.mcVersion());
        }
        workerPool.submit(() -> {
            java.util.List<String> versions = PaperDownloader.fetchAvailableVersions();
            if (versions != null && !versions.isEmpty()) {
                SwingUtilities.invokeLater(() -> {
                    Object sel = verCombo.getSelectedItem();
                    verCombo.setModel(new DefaultComboBoxModel<>(versions.toArray(new String[0])));
                    if (sel != null && versions.contains(sel.toString())) {
                        verCombo.setSelectedItem(sel);
                    }
                });
            }
        });

        JRadioButton customRadio = new JRadioButton("Custom Server JAR (Purpur / Fabric / Local Paper Build)");
        customRadio.setForeground(COLOR_TEXT_PRIMARY);
        customRadio.setOpaque(false);

        ButtonGroup grp = new ButtonGroup();
        grp.add(paperRadio);
        grp.add(customRadio);

        JPanel jarRow = new JPanel(new BorderLayout(8, 0));
        jarRow.setOpaque(false);
        JTextField jarPathField = createDarkTextField("Select .jar file...");
        ModernButton browseJarBtn = new ModernButton("Browse...", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 11, 6);
        browseJarBtn.addActionListener(ev -> {
            JFileChooser fc = new JFileChooser(rootDir.toFile());
            fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Server JAR Files (*.jar)", "jar"));
            if (fc.showOpenDialog(dialog) == JFileChooser.APPROVE_OPTION) {
                jarPathField.setText(fc.getSelectedFile().getAbsolutePath());
                customRadio.setSelected(true);
            }
        });
        jarRow.add(jarPathField, BorderLayout.CENTER);
        jarRow.add(browseJarBtn, BorderLayout.EAST);

        JPanel bodyPanel = new JPanel(new GridLayout(4, 1, 0, 8));
        bodyPanel.setOpaque(false);
        bodyPanel.add(paperRadio);
        bodyPanel.add(verCombo);
        bodyPanel.add(customRadio);
        bodyPanel.add(jarRow);

        JPanel footerPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footerPanel.setOpaque(false);
        ModernButton cancelBtn = new ModernButton("Cancel", COLOR_BG_CARD, COLOR_TEXT_MUTED, 12, 6);
        cancelBtn.addActionListener(ev -> dialog.dispose());
        ModernButton applyBtn = new ModernButton("UPDATE & PUBLISH CORE", COLOR_EMERALD, Color.WHITE, 12, 8);

        applyBtn.addActionListener(ev -> {
            boolean usePaper = paperRadio.isSelected();
            String chosenVer = verCombo.getSelectedItem() != null ? verCombo.getSelectedItem().toString().trim() : "";
            String customJarText = jarPathField.getText().trim();
            if (!usePaper && customJarText.isEmpty()) {
                JOptionPane.showMessageDialog(dialog, "Please select a custom .jar file.", "Missing File", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (isServerRunning || !coreUpdateInProgress.compareAndSet(false, true)) {
                JOptionPane.showMessageDialog(dialog,
                        "Stop the running server and wait for any active core update before continuing.",
                        "Cluster Busy", JOptionPane.WARNING_MESSAGE);
                return;
            }
            dialog.dispose();

            if (clusterSelector != null) clusterSelector.setEnabled(false);
            btn.setEnabled(false);
            btn.setText("UPDATING CORE...");
            appendConsoleLog("[CORE UPDATE] Starting administrative server core update...");

            workerPool.submit(() -> {
                ScheduledExecutorService maintenanceHeartbeat = null;
                boolean maintenanceLockAcquired = false;
                String maintenanceLockId = null;
                String maintenanceRclone = null;
                String maintenanceB2Target = null;
                AtomicBoolean maintenanceLeaseLost = new AtomicBoolean(false);
                PaperDownloader.CoreMetadata publishedMeta = null;
                String failureMessage = null;
                try {
                    Path cfg = rootDir.resolve("config.json");
                    if (!Files.exists(cfg)) {
                        throw new IOException("config.json is missing. Cannot determine the cluster target.");
                    }
                    String json = Files.readString(cfg);
                    String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                    String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                    String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                    String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                    int staleMin = ServerLauncher.extractJsonInt(json, "stale_timeout_minutes", 12);
                    String rclone = ensureAndFindRclone(rootDir);
                    String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);
                    maintenanceRclone = rclone;
                    maintenanceB2Target = b2Target;
                    String maintenanceHost = ServerLauncher.getHostName();

                    if (!ServerLauncher.acquireCloudLock(rootDir, rclone, b2Target, maintenanceHost, staleMin,
                            ServerLauncher.getEffectiveHeartbeatSeconds(staleMin, 30))) {
                        throw new IOException("Could not acquire and verify the cluster maintenance lock. "
                                + "Another host may be active, or cloud lock status could not be verified. "
                                + "Request Remote Stop and retry after the host has shut down.");
                    }
                    maintenanceLockAcquired = true;
                    maintenanceLockId = ServerLauncher.getActiveLockId();
                    ServerLauncher.registerFailStopListener(reason -> {
                        maintenanceLeaseLost.set(true);
                        appendConsoleLog("[CORE UPDATE] Maintenance lease lost: " + reason);
                    });
                    int heartbeatSeconds = ServerLauncher.getEffectiveHeartbeatSeconds(staleMin, 30);
                    maintenanceHeartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
                        Thread thread = new Thread(runnable, "core-update-lease-heartbeat");
                        thread.setDaemon(true);
                        return thread;
                    });
                    ScheduledExecutorService heartbeatScheduler = maintenanceHeartbeat;
                    heartbeatScheduler.scheduleAtFixedRate(() -> {
                        if (!ServerLauncher.renewHostingLease(rootDir, rclone, b2Target, maintenanceHost)) {
                            maintenanceLeaseLost.set(true);
                        }
                    }, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);

                    PaperDownloader.CoreMetadata newMeta;
                    if (usePaper) {
                        newMeta = PaperDownloader.downloadPaperBuild(rootDir, chosenVer, -1, null, this::appendConsoleLog);
                    } else {
                        newMeta = PaperDownloader.installCustomCoreJar(rootDir, Paths.get(customJarText), null, this::appendConsoleLog);
                    }

                    ServerLauncher.HostingSession session = ServerLauncher.getCurrentSession();
                    if (maintenanceLeaseLost.get() || session == null
                            || session.getState() != ServerLauncher.SessionState.ACTIVE
                            || !session.isLeaseValid()) {
                        throw new IOException("The cluster maintenance lease was lost during the core download. "
                                + "The core was not published; the cloud reservation was retained for safety.");
                    }
                    if (!ServerLauncher.publishAdminUpdate(rootDir, rclone, b2Target)) {
                        throw new IOException("The local core changed, but publishing the core pin to Backblaze B2 failed.");
                    }
                    publishedMeta = newMeta;
                    appendConsoleLog("[CORE UPDATE] Pinned new server core ("
                            + (newMeta.isOfficialPaper() ? "Paper " + newMeta.mcVersion() + " #" + newMeta.paperBuild() : "Custom JAR")
                            + ") to cloud manifest.json.");
                } catch (Exception ex) {
                    failureMessage = ex.getMessage();
                    appendConsoleLog("[ERROR] Core update failed: " + failureMessage);
                } finally {
                    boolean heartbeatStopped = true;
                    if (maintenanceHeartbeat != null) {
                        maintenanceHeartbeat.shutdownNow();
                        try {
                            heartbeatStopped = maintenanceHeartbeat.awaitTermination(20, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            heartbeatStopped = false;
                        }
                    }

                    boolean maintenanceLockReleased = !maintenanceLockAcquired;
                    if (maintenanceLockAcquired) {
                        ServerLauncher.HostingSession session = ServerLauncher.getCurrentSession();
                        if (!heartbeatStopped || maintenanceLeaseLost.get() || session == null
                                || session.getState() != ServerLauncher.SessionState.ACTIVE
                                || !session.isLeaseValid()) {
                            appendConsoleLog("[CORE UPDATE] Maintenance lock was retained because its heartbeat/ownership was not verified.");
                        } else {
                            maintenanceLockReleased = ServerLauncher.releaseCloudLock(
                                    rootDir, maintenanceRclone, maintenanceB2Target, maintenanceLockId);
                            if (maintenanceLockReleased) {
                                ServerLauncher.clearCurrentSession();
                                ServerLauncher.clearActiveRuntimeProcesses();
                            } else {
                                appendConsoleLog("[CORE UPDATE] Could not verify maintenance lock release; the cluster may remain locked until the lease expires.");
                            }
                        }
                    }

                    coreUpdateInProgress.set(false);
                    PaperDownloader.CoreMetadata completedMeta = publishedMeta;
                    String completedFailure = failureMessage;
                    boolean completedLockAcquired = maintenanceLockAcquired;
                    boolean completedLockReleased = maintenanceLockReleased;
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("UPDATE PAPER CORE");
                        btn.setEnabled(true);
                        if (clusterSelector != null) clusterSelector.setEnabled(true);
                        if (completedLockAcquired) {
                            invalidateCloudCache();
                            refreshCloudLockStatus(true);
                        }
                        if (completedMeta != null) {
                            String coreDescription = completedMeta.isOfficialPaper()
                                    ? "Active Core: Paper " + completedMeta.mcVersion() + " Build #" + completedMeta.paperBuild() + "\n"
                                    : "Active Core: Custom JAR (" + completedMeta.coreSha256().substring(0, 8) + "...)\n";
                            String message = "Server core updated and pinned in cloud manifest.json.\n"
                                    + coreDescription
                                    + "\nAll co-hosts will sync this exact JAR before their next boot.";
                            if (!completedLockReleased) {
                                message += "\n\nWARNING: The maintenance lock release was not verified. Do not start another host until the cluster lock is confirmed clear.";
                            }
                            JOptionPane.showMessageDialog(this, message,
                                    completedLockReleased ? "Core Update Published" : "Core Published; Lock Retained",
                                    completedLockReleased ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
                        } else if (completedFailure != null) {
                            JOptionPane.showMessageDialog(this, "Core update failed:\n" + completedFailure,
                                    "Core Update Error", JOptionPane.ERROR_MESSAGE);
                        }
                    });
                }
            });
        });

        footerPanel.add(cancelBtn);
        footerPanel.add(applyBtn);

        dialog.add(headerLbl, BorderLayout.NORTH);
        dialog.add(bodyPanel, BorderLayout.CENTER);
        dialog.add(footerPanel, BorderLayout.SOUTH);
        dialog.setVisible(true);
    }

    private void handlePublishAdminDistribution(ModernButton btn) {
        int confirm = JOptionPane.showConfirmDialog(this,
                "This will upload your local plugins/, server.properties, spigot/bukkit configs,\n" +
                "and runtime binaries to the cluster cloud distribution.\n\n" +
                "All co-hosts will automatically synchronize these files prior to their next boot.\n\n" +
                "Proceed with Cloud Synchronization?",
                "Publish Runtime & Configurations", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) return;

        btn.setEnabled(false);
        btn.setText("SYNCING...");
        appendConsoleLog("[CLOUD SYNC] Starting administrative distribution push to Backblaze B2...");

        workerPool.submit(() -> {
            try {
                Path cfg = rootDir.resolve("config.json");
                if (!Files.exists(cfg)) {
                    appendConsoleLog("[ERROR] config.json missing. Cannot determine cluster target.");
                    return;
                }
                String json = Files.readString(cfg);
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String rclone = ensureAndFindRclone(rootDir);
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);

                boolean published = ServerLauncher.publishAdminUpdate(rootDir, rclone, b2Target);
                if (published) {
                    appendConsoleLog("[CLOUD SYNC] Successfully published runtime configurations & plugins to B2!");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("SYNCED!");
                        JOptionPane.showMessageDialog(this,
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
                    appendConsoleLog("[ERROR] Cloud sync failed: Distribution copy or cloud manifest update rejected.");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("RETRY SYNC");
                        btn.setEnabled(true);
                        JOptionPane.showMessageDialog(this,
                                "Failed to publish distribution to Backblaze B2.\nPlease verify network connectivity and cloud permissions.",
                                "Cloud Sync Error", JOptionPane.ERROR_MESSAGE);
                    });
                }
            } catch (Exception ex) {
                appendConsoleLog("[ERROR] Cloud sync failed: " + ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    btn.setText("RETRY SYNC");
                    btn.setEnabled(true);
                    JOptionPane.showMessageDialog(this, "Failed to publish distribution:\n" + ex.getMessage(), "Sync Error", JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private void handleCleanStorage(ModernButton btn) {
        int confirm = JOptionPane.showConfirmDialog(this,
                "This will purge all hidden and superseded chunk revisions from Backblaze B2.\n" +
                "The current live save state and world files remain completely safe and untouched.\n\n" +
                "Proceed with Cloud Storage Cleanup?",
                "Purge Dead Revisions", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (confirm != JOptionPane.YES_OPTION) return;

        btn.setEnabled(false);
        btn.setText("CLEANING...");
        appendConsoleLog("[B2 MAINTENANCE] Starting storage cleanup on Backblaze B2...");

        workerPool.submit(() -> {
            try {
                Path cfg = rootDir.resolve("config.json");
                if (!Files.exists(cfg)) {
                    appendConsoleLog("[ERROR] config.json missing. Cannot determine cluster target.");
                    return;
                }
                String json = Files.readString(cfg);
                String bucket = ServerLauncher.extractJsonString(json, "b2_bucket");
                String keyId = ServerLauncher.extractJsonString(json, "b2_key_id");
                String appKey = ServerLauncher.extractJsonString(json, "b2_application_key");
                String rclone = ensureAndFindRclone(rootDir);
                String endpoint = ServerLauncher.extractJsonString(json, "b2_endpoint");
                String b2Target = ServerLauncher.getB2Remote(bucket, keyId, appKey, endpoint);

                ServerLauncher.CommandResult res = ServerLauncher.purgeDeadRevisions(rootDir, rclone, b2Target);
                if (res.exitCode() == 0) {
                    appendConsoleLog("[B2 MAINTENANCE] Bucket cleaned successfully! Dead revisions purged.");
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("CLEANED!");
                        JOptionPane.showMessageDialog(this,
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
                    appendConsoleLog("[ERROR] Cleanup failed (code " + res.exitCode() + "): " + res.stderr());
                    SwingUtilities.invokeLater(() -> {
                        btn.setText("RETRY CLEAN");
                        btn.setEnabled(true);
                    });
                }
            } catch (Exception ex) {
                appendConsoleLog("[ERROR] Cleanup failed: " + ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    btn.setText("RETRY CLEAN");
                    btn.setEnabled(true);
                });
            }
        });
    }

    private void initGitHubUpdatePolling() {
        GitHubUpdateChecker.checkAsync(ServerLauncher.APP_VERSION, GitHubUpdateChecker.DEFAULT_REPO)
                .thenAccept(info -> {
                    if (info.hasUpdate() && info.downloadUrl() != null) {
                        SwingUtilities.invokeLater(() -> {
                            updateBannerText.setText("New Release Available: v" + info.latestVersion() + "! Click to update.");
                            updateBanner.setVisible(true);
                            refreshBottomBannerLayout();

                            updateDownloadBtn.addActionListener(e -> {
                                updateDownloadBtn.setEnabled(false);
                                updateDownloadBtn.setText("Downloading...");
                                workerPool.submit(() -> {
                                    try {
                                        Path runningJar = ServerLauncher.getRunningJarPath();
                                        Path updateFile = runningJar.resolveSibling("ServerLauncher.jar.update");
                                        GitHubUpdateChecker.downloadUpdate(info.downloadUrl(), updateFile, pct ->
                                                SwingUtilities.invokeLater(() -> updateDownloadBtn.setText("Downloading " + pct + "%"))
                                        );
                                        SwingUtilities.invokeLater(() -> {
                                            JOptionPane.showMessageDialog(this, "Update downloaded successfully!\nRelaunching...", "Update Ready", JOptionPane.INFORMATION_MESSAGE);
                                            ServerLauncher.applyUpdateAndRelaunch(runningJar, updateFile);
                                        });
                                    } catch (Exception ex) {
                                        SwingUtilities.invokeLater(() -> {
                                            updateDownloadBtn.setEnabled(true);
                                            updateDownloadBtn.setText("Retry Update");
                                            JOptionPane.showMessageDialog(this, "Failed to download update: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
                                        });
                                    }
                                });
                            });
                        });
                    }
                });
    }

    private void initLiveRadarPolling() {
        liveRadarTimer = new javax.swing.Timer(12000, e -> refreshLiveRadarAsync());
        liveRadarTimer.setInitialDelay(1500);
        liveRadarTimer.start();
    }

    private void showServerStoppingRadarStatus() {
        SwingUtilities.invokeLater(() -> {
            if (!isServerStopping) return;
            if (playerRadarBadge != null) {
                playerRadarBadge.setText("Saving...");
                playerRadarBadge.setForeground(COLOR_AMBER);
                playerRadarBadge.setToolTipText("Server shutdown and final world backup/cloud sync are in progress.");
            }
            if (latencyRadarBadge != null) latencyRadarBadge.setVisible(false);
            if (telemetryDiv2 != null) telemetryDiv2.setVisible(false);
        });
    }

    private void refreshLiveRadarAsync() {
        workerPool.submit(() -> {
            if (isServerStopping) {
                showServerStoppingRadarStatus();
                return;
            }
            try {
                String targetAddr;
                if (isServerRunning) {
                    targetAddr = "127.0.0.1:25565";
                } else {
                    targetAddr = resolveDynamicServerAddress();
                }

                if (targetAddr == null || targetAddr.isBlank() || targetAddr.equals("Connecting...")) {
                    SwingUtilities.invokeLater(() -> {
                        if (playerRadarBadge != null) {
                            playerRadarBadge.setText("Offline");
                            playerRadarBadge.setForeground(COLOR_TEXT_MUTED);
                            playerRadarBadge.setToolTipText("No server endpoint configured");
                        }
                        if (latencyRadarBadge != null) {
                            latencyRadarBadge.setVisible(false);
                        }
                        if (telemetryDiv2 != null) {
                            telemetryDiv2.setVisible(false);
                        }
                    });
                    return;
                }

                ServerLauncher.PingResult pr = ServerLauncher.pingMinecraftServer(targetAddr);
                SwingUtilities.invokeLater(() -> {
                    if (isServerStopping) {
                        showServerStoppingRadarStatus();
                        return;
                    }
                    if (pr.isOnline) {
                        if (playerRadarBadge != null) {
                            playerRadarBadge.setText(String.format("%d / %d Online", pr.onlinePlayers, pr.maxPlayers));
                            playerRadarBadge.setForeground(COLOR_EMERALD);

                            String displayAddr = isServerRunning ? "127.0.0.1:25565 (Local Host)" : targetAddr;
                            StringBuilder tip = new StringBuilder("<html>");
                            tip.append("<b>Minecraft Server Online</b><br>");
                            tip.append("<b>Endpoint:</b> ").append(escapeHtml(displayAddr)).append("<br>");
                            tip.append("<b>Latency:</b> ").append(pr.latencyMs).append(" ms<br>");
                            tip.append("<b>Players:</b> ").append(pr.onlinePlayers).append(" / ").append(pr.maxPlayers);
                            if (pr.playerSample != null && !pr.playerSample.isEmpty()) {
                                tip.append("<br><br><b>Connected Players:</b><br>");
                                for (String p : pr.playerSample) {
                                    tip.append("• ").append(escapeHtml(p)).append("<br>");
                                }
                            }
                            tip.append("</html>");
                            playerRadarBadge.setToolTipText(tip.toString());
                        }
                        if (latencyRadarBadge != null) {
                            latencyRadarBadge.setText(String.format("%d ms", pr.latencyMs));
                            if (pr.latencyMs < 75) {
                                latencyRadarBadge.setForeground(COLOR_EMERALD);
                            } else if (pr.latencyMs < 180) {
                                latencyRadarBadge.setForeground(COLOR_AMBER);
                            } else {
                                latencyRadarBadge.setForeground(COLOR_ROSE);
                            }
                            latencyRadarBadge.setToolTipText("Roundtrip ping to Minecraft server: " + pr.latencyMs + " ms");
                            latencyRadarBadge.setVisible(true);
                        }
                        if (telemetryDiv2 != null) {
                            telemetryDiv2.setVisible(true);
                        }
                    } else {
                        if (playerRadarBadge != null) {
                            if (isServerRunning) {
                                playerRadarBadge.setText("Starting...");
                                playerRadarBadge.setForeground(COLOR_AMBER);
                                playerRadarBadge.setToolTipText("Server process is initializing, awaiting port 25565 bind...");
                            } else {
                                playerRadarBadge.setText("Offline");
                                playerRadarBadge.setForeground(COLOR_TEXT_MUTED);
                                playerRadarBadge.setToolTipText("Server is offline at " + escapeHtml(targetAddr));
                            }
                        }
                        if (latencyRadarBadge != null) {
                            latencyRadarBadge.setVisible(false);
                        }
                        if (telemetryDiv2 != null) {
                            telemetryDiv2.setVisible(false);
                        }
                    }
                });
            } catch (Exception ignored) {}
        });
    }

    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void persistConfigRam(String memStr) {
        Path cfg = rootDir.resolve("config.json");
        if (!Files.exists(cfg)) return;
        try {
            String json = Files.readString(cfg);
            String updated = json.replaceAll("\"java_memory\":\\s*\"[^\"]+\"", "\"java_memory\": \"" + memStr + "\"");
            Files.writeString(cfg, updated);
        } catch (Exception ignored) {}
    }

    private int detectTotalPhysicalRamGb() {
        try {
            long bytes = ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize();
            return (int) (bytes / (1024L * 1024L * 1024L));
        } catch (Throwable t) {
            return 16;
        }
    }

    private void handleWindowClose() {
        if (!isServerRunning) {
            ServerLauncher.endTestLog(rootDir);
            if (liveRadarTimer != null) {
                try { liveRadarTimer.stop(); } catch (Exception ignored) {}
            }
            dispose();
            System.exit(0);
            return;
        }
        Process mcProc = activeMcProcess;
        if (mcProc == null || !mcProc.isAlive() || activeMcStdin == null) {
            int confirm = JOptionPane.showConfirmDialog(this,
                    "PaperMC is not actively running yet (startup is still in progress or stalled).\n"
                    + "Closing now will abort the launch, release any acquired cloud lock, and exit.\n\nExit now?",
                    "Cancel Launch & Exit", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (confirm == JOptionPane.YES_OPTION) {
                if (liveRadarTimer != null) {
                    try { liveRadarTimer.stop(); } catch (Exception ignored) {}
                }
                workerPool.submit(() -> {
                    abortLaunch("Launch cancelled via window close before PaperMC started.", false, true);
                    ServerLauncher.endTestLog(rootDir);
                    SwingUtilities.invokeLater(() -> {
                        dispose();
                        System.exit(0);
                    });
                });
            }
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(this,
                "Minecraft server is actively running!\nClosing the window will shut down the server and sync your world to the cloud.\n\nExit now?",
                "Server Active", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (confirm == JOptionPane.YES_OPTION) {
            if (liveRadarTimer != null) {
                try { liveRadarTimer.stop(); } catch (Exception ignored) {}
            }
            terminateServerSession();
        }
    }

    private void copyToClipboard(String str) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(str), null);
        } catch (Exception ignored) {}
    }

    private void openPathInExplorer(Path p) {
        try {
            Desktop.getDesktop().open(p.toFile());
        } catch (Exception ignored) {}
    }

    private PlaceholderTextField createDarkTextField(String placeholder) {
        return new PlaceholderTextField("", placeholder);
    }

    private PlaceholderTextField createDarkTextFieldWithText(String text) {
        return new PlaceholderTextField(text, "");
    }

    private void styleDarkComboBox(JComboBox<?> box) {
        box.setBackground(COLOR_BG_CARD);
        box.setForeground(COLOR_TEXT_PRIMARY);
        box.setFocusable(false);
        box.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(COLOR_BORDER, 1),
                new EmptyBorder(2, 8, 2, 8)
        ));

        box.setUI(new javax.swing.plaf.basic.BasicComboBoxUI() {
            @Override
            protected JButton createArrowButton() {
                JButton btn = new JButton("▼");
                btn.setFont(new Font("Segoe UI", Font.PLAIN, 10));
                btn.setForeground(COLOR_TEXT_MUTED);
                btn.setBackground(COLOR_BG_CARD);
                btn.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
                btn.setContentAreaFilled(false);
                btn.setFocusPainted(false);
                btn.setOpaque(false);
                return btn;
            }

            @Override
            public void paintCurrentValueBackground(Graphics g, Rectangle bounds, boolean hasFocus) {
                g.setColor(COLOR_BG_CARD);
                g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
            }
        });

        box.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
                JLabel lbl = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                lbl.setFont(new Font("Segoe UI", Font.BOLD, 13));
                lbl.setBorder(new EmptyBorder(6, 12, 6, 12));
                if (isSelected) {
                    lbl.setBackground(COLOR_BLUE);
                    lbl.setForeground(Color.WHITE);
                } else {
                    lbl.setBackground(COLOR_BG_CARD);
                    lbl.setForeground(COLOR_TEXT_PRIMARY);
                }
                if (value instanceof ClusterRegistry.ClusterProfile cp) {
                    lbl.setText(cp.name);
                } else if (value != null) {
                    lbl.setText(value.toString());
                }
                return lbl;
            }
        });
    }

    private void styleDarkSpinner(JSpinner spinner, int width, int height) {
        spinner.setBackground(COLOR_BG_INPUT);
        spinner.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(COLOR_BORDER, 1),
                new EmptyBorder(1, 4, 1, 1)
        ));
        spinner.setPreferredSize(new Dimension(width, height));
        spinner.setMaximumSize(new Dimension(width, height));

        JComponent editor = spinner.getEditor();
        if (editor instanceof JSpinner.DefaultEditor defaultEditor) {
            JFormattedTextField tf = defaultEditor.getTextField();
            tf.setBackground(COLOR_BG_INPUT);
            tf.setForeground(COLOR_TEXT_PRIMARY);
            tf.setCaretColor(COLOR_TEXT_PRIMARY);
            tf.setFont(new Font("Segoe UI", Font.BOLD, 12));
            tf.setHorizontalAlignment(JTextField.CENTER);
            tf.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
        }

        for (Component c : spinner.getComponents()) {
            if (c instanceof JButton btn) {
                btn.setBackground(COLOR_BG_CARD);
                btn.setForeground(COLOR_TEXT_MUTED);
                btn.setBorder(new LineBorder(COLOR_BORDER, 1));
                btn.setFocusPainted(false);
                btn.setFocusable(false);
            }
        }
    }

    private void toggleTestLogSession() {
        if (ServerLauncher.isTestLogActive()) {
            Path ended = ServerLauncher.endTestLog(rootDir);
            updateTestLogControls();
            if (ended != null) {
                appendConsoleLog("[Test Log] Ended '" + ended.getFileName() + "'; resumed logs/cluster-orchestrator.log.");
            }
            return;
        }
        String rawTitle = JOptionPane.showInputDialog(this,
                "Enter a title for this break-test log file\n(e.g., Simultaneous Start Race 1):",
                "Start Dedicated Test Log",
                JOptionPane.PLAIN_MESSAGE);
        if (rawTitle == null) return;
        String trimmed = rawTitle.trim();
        if (trimmed.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "Please enter a non-empty test title.",
                    "Test Log Title Required", JOptionPane.WARNING_MESSAGE);
            return;
        }
        Path started = ServerLauncher.startTestLog(rootDir, trimmed);
        updateTestLogControls();
        if (started != null) {
            ServerLauncher.CloudGenerationResult cached = lastCloudGenerationResult;
            ServerLauncher.logRuntimeEvent(rootDir, "INFO", "gui.test.context",
                    "serverRunning=" + isServerRunning
                            + ", cachedCloudStatus=" + (cached != null ? cached.status() : "none")
                            + ", cachedCloudGeneration=" + (cached != null ? cached.generation() : -1)
                            + ", cachedMinVersion=" + (cached != null && cached.minOrchestratorVersion() != null ? cached.minOrchestratorVersion() : "none"));
            appendConsoleLog("[Test Log] Recording '" + trimmed + "' -> logs/" + started.getFileName());
        }
    }

    private void updateTestLogControls() {
        if (testLogToggleBtn == null || testLogStatusLabel == null) return;
        boolean active = ServerLauncher.isTestLogActive();
        if (active) {
            Path activeFile = ServerLauncher.getActiveTestLogFile();
            String fileName = activeFile != null ? activeFile.getFileName().toString() : "test.log";
            String title = ServerLauncher.getActiveTestLogTitle();
            testLogStatusLabel.setText("● Test Log: " + fileName);
            testLogStatusLabel.setToolTipText("Title: " + (title != null ? title : "") + " (" + activeFile + ")");
            testLogStatusLabel.setVisible(true);
            testLogToggleBtn.setText("End Test Log");
            testLogToggleBtn.setBackgroundColor(COLOR_AMBER);
            testLogToggleBtn.setForeground(Color.WHITE);
            testLogToggleBtn.setToolTipText("Close '" + fileName + "' and return to logs/cluster-orchestrator.log");
        } else {
            testLogStatusLabel.setText("");
            testLogStatusLabel.setVisible(false);
            testLogToggleBtn.setText("Start Test Log");
            testLogToggleBtn.setBackgroundColor(COLOR_BG_CARD);
            testLogToggleBtn.setForeground(COLOR_TEXT_MUTED);
            testLogToggleBtn.setToolTipText("Start a dedicated titled log file under logs/ for isolated break testing");
        }
    }

    private void onClusterSelected() {
        Object item = clusterSelector.getSelectedItem();
        if (item instanceof ClusterRegistry.ClusterProfile profile) {
            if (isServerRunning) {
                JOptionPane.showMessageDialog(this,
                        "Cannot switch cluster while a server is currently running!\nPlease shut down the server first.",
                        "Cluster Switcher Locked", JOptionPane.WARNING_MESSAGE);
                refreshClusterSelectorItems();
                return;
            }
            if (!profile.path.equals(rootDir.toAbsolutePath().toString())) {
                Path newPath = Paths.get(profile.path);
                if (Files.exists(newPath)) {
                    this.rootDir = newPath;
                    ServerLauncher.configureRuntimeLogging(this.rootDir);
                    updateTestLogControls();
                    clusterRegistry.setActiveClusterId(profile.id);
                    hostSubtitle.setText("Host: " + ServerLauncher.getHostName() + " | Local Storage: " + rootDir.toString());
                    appendConsoleLog("[Cluster Switcher] Active cluster switched to: " + profile.name);
                    loadSettingsIntoFields();
                    invalidateCloudCache();
                    refreshCloudLockStatus(true);
                    refreshLiveRadarAsync();
                    resetMilestones();
                    updatePrimaryButtonState();
                } else {
                    JOptionPane.showMessageDialog(this,
                            "Directory for cluster '" + profile.name + "' not found at:\n" + profile.path,
                            "Cluster Directory Missing", JOptionPane.ERROR_MESSAGE);
                }
            }
        }
    }

    private void refreshClusterSelectorItems() {
        if (clusterSelector == null) return;
        clusterSelector.removeActionListener(clusterSelectorListener);
        clusterSelector.removeAllItems();
        java.util.List<ClusterRegistry.ClusterProfile> list = clusterRegistry.getClusters();
        ClusterRegistry.ClusterProfile active = clusterRegistry.getActiveCluster();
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

    private void exportStarterPackAction() {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Export Co-Host Sync Pack");
        int gen = ServerLauncher.readLocalGeneration(rootDir);
        String defaultZipName = String.format("%s-cohost-files-gen-%d.zip",
                java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE), gen);
        fc.setSelectedFile(new File(rootDir.toFile(), defaultZipName));
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Zip Archives (*.zip)", "zip"));

        int res = fc.showSaveDialog(this);
        if (res == JFileChooser.APPROVE_OPTION) {
            File dest = fc.getSelectedFile();
            if (!dest.getName().toLowerCase().endsWith(".zip")) {
                dest = new File(dest.getParentFile(), dest.getName() + ".zip");
            }
            final File finalDest = dest;
            appendConsoleLog("[Co-host Sync] Packaging " + finalDest.getName() + " to " + finalDest.getAbsolutePath() + "...");
            workerPool.submit(() -> {
                try {
                    ServerLauncher.exportStarterPack(rootDir, finalDest.toPath(), msg -> SwingUtilities.invokeLater(() -> appendConsoleLog(msg)));
                    SwingUtilities.invokeLater(() -> {
                        JOptionPane.showMessageDialog(this,
                                "Co-Host Sync Pack successfully exported!\n\n" +
                                "Saved to: " + finalDest.getAbsolutePath() + "\nSize: " + String.format("%.2f MB", finalDest.length() / (1024.0 * 1024.0)) + "\n\n" +
                                "Share this file with your co-hosts via Google Drive, OneDrive, or Discord.\n" +
                                "When they import it, their world will be up to date with 0 MB of Backblaze download quota spent!",
                                "Sync Pack Ready", JOptionPane.INFORMATION_MESSAGE);
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        JOptionPane.showMessageDialog(this,
                                "Export failed:\n" + ex.getMessage(),
                                "Export Error", JOptionPane.ERROR_MESSAGE);
                        appendConsoleLog("[ERROR] Failed to export sync pack: " + ex.getMessage());
                    });
                }
            });
        }
    }

    private void showImportClusterDialog() {
        if (isServerRunning) {
            JOptionPane.showMessageDialog(this,
                    "Cannot import or switch clusters while a server is currently running!\nPlease shut down the server first.",
                    "Cluster Switcher Locked", JOptionPane.WARNING_MESSAGE);
            return;
        }

        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Select Co-Host Sync Pack Zip");
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("Co-Host Sync Pack (*.zip)", "zip"));

        int res = fc.showOpenDialog(this);
        if (res == JFileChooser.APPROVE_OPTION) {
            File zipFile = fc.getSelectedFile();

            boolean hasActiveCluster = isConfigured() && rootDir != null && Files.exists(rootDir);
            String currentClusterName = clusterSelector.getSelectedItem() != null ? clusterSelector.getSelectedItem().toString() : "Current Cluster";

            if (hasActiveCluster) {
                Object[] options = {"Update Active Cluster (" + currentClusterName + ")", "Create New Cluster Profile", "Cancel"};
                int choice = JOptionPane.showOptionDialog(this,
                        "How would you like to import this sync pack?\n\n" +
                        "• Update Active Cluster: Overwrites world and plugins in your current workspace with the sender's files (0 MB cloud egress spent).\n" +
                        "• Create New Cluster Profile: Sets up a brand new cluster directory and switcher profile.",
                        "Import Co-Host Sync Pack",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
                        options, options[0]);

                if (choice == 0) {
                    // In-Place Update for Existing Hoster
                    appendConsoleLog("[Co-host Sync] Updating active cluster from " + zipFile.getName() + "...");
                    ProgressModal modal = new ProgressModal(this, "Updating Active Cluster", "Extracting files from " + zipFile.getName() + "...", COLOR_BLUE);
                    modal.showAsync();
                    workerPool.submit(() -> {
                        try {
                            int newGen = ServerLauncher.updateClusterInPlace(zipFile.toPath(), rootDir, msg -> {
                                SwingUtilities.invokeLater(() -> appendConsoleLog(msg));
                                modal.updateMessage(msg);
                            });
                            modal.close();
                            SwingUtilities.invokeLater(() -> {
                                invalidateCloudCache();
            refreshCloudLockStatus(true);
                                resetMilestones();
                                JOptionPane.showMessageDialog(this,
                                        "Active cluster successfully updated!\n\n" +
                                        (newGen > 0 ? "Local World Generation updated to: #" + newGen + "\n\n" : "") +
                                        "World and plugins were updated from '" + zipFile.getName() + "'.\n" +
                                        "You are ready to host with 0 MB of cloud egress!",
                                        "Cluster Updated", JOptionPane.INFORMATION_MESSAGE);
                            });
                        } catch (Exception ex) {
                            modal.close();
                            SwingUtilities.invokeLater(() -> {
                                JOptionPane.showMessageDialog(this, "Failed to update cluster:\n" + ex.getMessage(), "Import Error", JOptionPane.ERROR_MESSAGE);
                                appendConsoleLog("[ERROR] In-place update failed: " + ex.getMessage());
                            });
                        }
                    });
                    return;
                } else if (choice != 1) {
                    // Cancelled
                    return;
                }
            }

            // Create New Cluster Profile (Newcomers or adding secondary cluster)
            String defaultName = zipFile.getName().replace(".zip", "");
            if (defaultName.toLowerCase().startsWith("cohost-files") || defaultName.equalsIgnoreCase("cohost-starterpack")) {
                defaultName = "Minecraft-Cluster";
            }

            String clusterName = JOptionPane.showInputDialog(this,
                    "Enter a name or identifier for this cluster workspace:",
                    defaultName);
            if (clusterName == null || clusterName.trim().isEmpty()) {
                return;
            }
            clusterName = clusterName.trim();
            String sanitizedFolder = clusterName.toLowerCase().replaceAll("[^a-z0-9_-]", "-");

            Path storageRoot = Paths.get(clusterRegistry.getStorageRoot());
            Path targetDir = storageRoot.resolve(sanitizedFolder);

            if (Files.exists(targetDir)) {
                int overwrite = JOptionPane.showConfirmDialog(this,
                        "A cluster folder already exists at:\n" + targetDir + "\n\nDo you want to overwrite it?",
                        "Cluster Already Exists", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (overwrite != JOptionPane.YES_OPTION) {
                    return;
                }
            }

            final String finalClusterName = clusterName;
            appendConsoleLog("[Co-host Sync] Importing cluster into " + targetDir + "...");

            ProgressModal modal = new ProgressModal(this, "Importing Co-Host Sync Pack", "Unpacking world files and cluster configs (0 MB cloud egress)...", COLOR_AMBER);
            modal.showAsync();

            workerPool.submit(() -> {
                try {
                    String clusterId = ServerLauncher.importStarterPack(zipFile.toPath(), targetDir, clusterRegistry, msg -> {
                        SwingUtilities.invokeLater(() -> appendConsoleLog(msg));
                        modal.updateMessage(msg);
                    });
                    appendConsoleLog("[Co-host Sync] Successfully registered cluster profile: " + clusterId);
                    modal.close();

                    SwingUtilities.invokeLater(() -> {
                        this.rootDir = targetDir;
                        ServerLauncher.configureRuntimeLogging(this.rootDir);
                        updateTestLogControls();
                        refreshClusterSelectorItems();
                        hostSubtitle.setText("Host: " + ServerLauncher.getHostName() + " | Local Storage: " + rootDir.toString());
                        loadSettingsIntoFields();
                        invalidateCloudCache();
            refreshCloudLockStatus(true);
                        resetMilestones();
                        masterLayout.show(masterContainer, "VIEW_MAIN_APP");
                        updatePrimaryButtonState();

                        if (!isConfigured()) {
                            showClusterTokenDialog();
                        } else {
                            JOptionPane.showMessageDialog(this,
                                    "Cluster '" + finalClusterName + "' successfully imported!\n" +
                                    "Workspace: " + targetDir.toString() + "\n\n" +
                                    "All world files, plugins, and configurations are ready with 0 MB cloud egress spent.",
                                    "Import Complete", JOptionPane.INFORMATION_MESSAGE);
                        }
                    });
                } catch (Exception ex) {
                    modal.close();
                    SwingUtilities.invokeLater(() -> {
                        JOptionPane.showMessageDialog(this,
                                "Failed to import sync pack:\n" + ex.getMessage(),
                                "Import Error", JOptionPane.ERROR_MESSAGE);
                        appendConsoleLog("[ERROR] Import failed: " + ex.getMessage());
                    });
                }
            });
        }
    }

    public void showClusterTokenDialog() {
        JDialog dialog = new JDialog(this, "Connect Cluster (Invite Token)", true);
        dialog.setSize(540, 310);
        dialog.setLocationRelativeTo(this);
        dialog.getContentPane().setBackground(COLOR_BG_DARK);
        dialog.setLayout(new BorderLayout(0, 16));
        ((JPanel) dialog.getContentPane()).setBorder(new EmptyBorder(20, 24, 20, 24));

        JLabel titleLbl = new JLabel("ENTER CLUSTER INVITE TOKEN");
        titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 15));
        titleLbl.setForeground(COLOR_AMBER);

        JLabel descLbl = new JLabel("<html>Paste the <code>mc-cluster://...</code> invite token provided by your cluster administrator to connect your cloud synchronization and join the shared world.</html>");
        descLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        descLbl.setForeground(COLOR_TEXT_MUTED);

        JPanel headerPanel = new JPanel(new GridLayout(2, 1, 0, 6));
        headerPanel.setOpaque(false);
        headerPanel.add(titleLbl);
        headerPanel.add(descLbl);

        JPanel formPanel = new JPanel(new BorderLayout(0, 8));
        formPanel.setOpaque(false);

        PlaceholderTextField tokenInput = new PlaceholderTextField("", "Paste mc-cluster://... token here");
        tokenInput.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        tokenInput.setPreferredSize(new Dimension(0, 38));

        JLabel feedbackLbl = new JLabel("Waiting for valid invite token...");
        feedbackLbl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        feedbackLbl.setForeground(COLOR_TEXT_MUTED);

        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btnPanel.setOpaque(false);

        ModernButton skipBtn = new ModernButton("Skip / Later", COLOR_BG_CARD, COLOR_TEXT_MUTED, 11, 6);
        ModernButton connectBtn = new ModernButton("Connect & Finish", COLOR_AMBER, Color.WHITE, 12, 8);
        connectBtn.setEnabled(false);

        final ClusterToken.ClusterConfig[] parsedHolder = new ClusterToken.ClusterConfig[1];

        tokenInput.addKeyListener(new KeyAdapter() {
            @Override
            public void keyReleased(KeyEvent e) {
                String raw = tokenInput.getText().trim();
                if (raw.startsWith(ClusterToken.PREFIX)) {
                    ClusterToken.ClusterConfig cfg = ClusterToken.decode(raw);
                    if (cfg != null && cfg.bucket() != null && !cfg.bucket().isEmpty()) {
                        parsedHolder[0] = cfg;
                        feedbackLbl.setText("✔ Valid token for cluster bucket: " + cfg.bucket());
                        feedbackLbl.setForeground(COLOR_EMERALD);
                        connectBtn.setEnabled(true);
                        connectBtn.setBackgroundColor(COLOR_EMERALD);
                        return;
                    }
                }
                parsedHolder[0] = null;
                feedbackLbl.setText(raw.isEmpty() ? "Waiting for valid invite token..." : "✖ Invalid mc-cluster:// token format");
                feedbackLbl.setForeground(raw.isEmpty() ? COLOR_TEXT_MUTED : COLOR_ROSE);
                connectBtn.setEnabled(false);
                connectBtn.setBackgroundColor(COLOR_AMBER);
            }
        });

        connectBtn.addActionListener(e -> {
            ClusterToken.ClusterConfig cfg = parsedHolder[0];
            if (cfg != null) {
                saveConfigFromToken(cfg);
                dialog.dispose();
                onConfiguredSuccess(cfg);
            }
        });

        skipBtn.addActionListener(e -> dialog.dispose());

        btnPanel.add(skipBtn);
        btnPanel.add(connectBtn);

        formPanel.add(tokenInput, BorderLayout.NORTH);
        formPanel.add(feedbackLbl, BorderLayout.CENTER);

        dialog.add(headerPanel, BorderLayout.NORTH);
        dialog.add(formPanel, BorderLayout.CENTER);
        dialog.add(btnPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    private void checkJava25OnStartup() {
        workerPool.submit(() -> {
            String found = ServerLauncher.resolveJava25Binary();
            this.cachedJava25Bin = found;
            SwingUtilities.invokeLater(() -> {
                if (found == null) {
                    if (java25Banner != null) java25Banner.setVisible(true);
                    updatePrimaryButtonState();
                    showJava25SetupDialog();
                } else {
                    if (java25Banner != null) java25Banner.setVisible(false);
                    updatePrimaryButtonState();
                }
            });
        });
    }

    private void recheckJava25(boolean showMessage) {
        workerPool.submit(() -> {
            String found = ServerLauncher.resolveJava25Binary();
            this.cachedJava25Bin = found;
            SwingUtilities.invokeLater(() -> {
                if (found != null) {
                    if (java25Banner != null) java25Banner.setVisible(false);
                    updatePrimaryButtonState();
                    if (showMessage) {
                        if (Runtime.version().feature() < 25) {
                            int choice = JOptionPane.showConfirmDialog(this,
                                    "✔ Java 25 LTS detected successfully!\n" +
                                    "Binary: " + found + "\n\n" +
                                    "Would you like to restart the launcher now to run natively under Java 25?",
                                    "Java 25 Verified — Restart Recommended",
                                    JOptionPane.YES_NO_OPTION,
                                    JOptionPane.QUESTION_MESSAGE);
                            if (choice == JOptionPane.YES_OPTION) {
                                ServerLauncher.relaunchWithJava(found);
                            }
                        } else {
                            JOptionPane.showMessageDialog(this,
                                    "✔ Java 25 LTS detected successfully!\nPath: " + found + "\n\nServer hosting is now fully unlocked.",
                                    "Java 25 Verified", JOptionPane.INFORMATION_MESSAGE);
                        }
                    }
                } else {
                    if (java25Banner != null) java25Banner.setVisible(true);
                    updatePrimaryButtonState();
                    if (showMessage) {
                        JOptionPane.showMessageDialog(this,
                                "Java 25 has not been detected yet.\nIf you just installed it, please wait a moment for the installer to finish, or restart the launcher.",
                                "Not Detected Yet", JOptionPane.WARNING_MESSAGE);
                    }
                }
            });
        });
    }

    public void showJava25SetupDialog() {
        JDialog dialog = new JDialog(this, "Java 25 LTS Runtime Required", false);
        dialog.setSize(580, 390);
        dialog.setLocationRelativeTo(this);
        dialog.getContentPane().setBackground(COLOR_BG_DARK);
        dialog.setLayout(new BorderLayout(0, 16));
        ((JPanel) dialog.getContentPane()).setBorder(new EmptyBorder(22, 26, 22, 26));

        // Header
        JPanel headerPanel = new JPanel(new GridLayout(2, 1, 0, 6));
        headerPanel.setOpaque(false);
        JLabel titleLbl = new JLabel("JAVA 25 LTS REQUIRED TO HOST");
        titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 16));
        titleLbl.setForeground(COLOR_AMBER);

        int currentVer = Runtime.version().feature();
        JLabel descLbl = new JLabel(String.format(
                "<html>PaperMC 26.3 mandates <b>Java 25 or above</b> to launch the Minecraft server engine.<br>" +
                "Your current launcher runtime is <b>Java %d</b>.<br><br>" +
                "Choose one of the options below to install Eclipse Adoptium Temurin 25 LTS:</html>",
                currentVer));
        descLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        descLbl.setForeground(COLOR_TEXT_PRIMARY);
        headerPanel.add(titleLbl);
        headerPanel.add(descLbl);

        // Body with options card
        ModernCard optionsCard = new ModernCard(8);
        optionsCard.setLayout(new GridLayout(2, 1, 0, 12));
        optionsCard.setBorder(new EmptyBorder(14, 16, 14, 16));

        // Option 1: Terminal Winget
        JPanel opt1 = new JPanel(new BorderLayout(10, 0));
        opt1.setOpaque(false);
        JLabel opt1Lbl = new JLabel("<html><b>1. One-Click Automated Install (Recommended):</b><br><font color='#9ca3af'>Runs <code>winget install EclipseAdoptium.Temurin.25.JRE</code> in a visible terminal.</font></html>");
        opt1Lbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        opt1Lbl.setForeground(COLOR_TEXT_PRIMARY);

        ModernButton wingetBtn = new ModernButton("Install via Terminal", COLOR_BLUE, Color.WHITE, 12, 6);
        wingetBtn.setPreferredSize(new Dimension(175, 34));
        wingetBtn.addActionListener(e -> launchWingetJava25Install());
        opt1.add(opt1Lbl, BorderLayout.CENTER);
        opt1.add(wingetBtn, BorderLayout.EAST);

        // Option 2: Browser Download Page
        JPanel opt2 = new JPanel(new BorderLayout(10, 0));
        opt2.setOpaque(false);
        JLabel opt2Lbl = new JLabel("<html><b>2. Manual Web Download:</b><br><font color='#9ca3af'>Open the official Eclipse Adoptium Temurin 25 releases portal in your browser.</font></html>");
        opt2Lbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        opt2Lbl.setForeground(COLOR_TEXT_PRIMARY);

        ModernButton webBtn = new ModernButton("Open Download Page", COLOR_BG_CARD, COLOR_TEXT_PRIMARY, 12, 6);
        webBtn.setPreferredSize(new Dimension(175, 34));
        webBtn.addActionListener(e -> openWebUrl("https://adoptium.net/temurin/releases/?version=25"));
        opt2.add(opt2Lbl, BorderLayout.CENTER);
        opt2.add(webBtn, BorderLayout.EAST);

        optionsCard.add(opt1);
        optionsCard.add(opt2);

        // Footer buttons
        JPanel footerPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footerPanel.setOpaque(false);

        ModernButton recheckBtn = new ModernButton("⟳  Check Again", COLOR_EMERALD, Color.WHITE, 11, 6);
        recheckBtn.setPreferredSize(new Dimension(120, 34));
        recheckBtn.addActionListener(e -> {
            String found = ServerLauncher.resolveJava25Binary();
            if (found != null) {
                this.cachedJava25Bin = found;
                if (java25Banner != null) java25Banner.setVisible(false);
                updatePrimaryButtonState();
                dialog.dispose();
                if (Runtime.version().feature() < 25) {
                    int choice = JOptionPane.showConfirmDialog(this,
                            "✔ Java 25 LTS detected successfully!\n" +
                            "Binary: " + found + "\n\n" +
                            "Would you like to restart the launcher now to run natively under Java 25?",
                            "Java 25 Verified — Restart Recommended",
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.QUESTION_MESSAGE);
                    if (choice == JOptionPane.YES_OPTION) {
                        ServerLauncher.relaunchWithJava(found);
                    }
                } else {
                    JOptionPane.showMessageDialog(this,
                            "✔ Java 25 LTS detected successfully!\nPath: " + found + "\n\nServer hosting is now fully unlocked.",
                            "Java 25 Verified", JOptionPane.INFORMATION_MESSAGE);
                }
            } else {
                JOptionPane.showMessageDialog(dialog,
                        "Java 25 has not been detected yet.\nIf you just installed it, please wait a moment for the installer to finish, or restart the launcher.",
                        "Not Detected Yet", JOptionPane.WARNING_MESSAGE);
            }
        });

        ModernButton dismissBtn = new ModernButton("Continue to Launcher", COLOR_BG_CARD, COLOR_TEXT_MUTED, 11, 6);
        dismissBtn.setPreferredSize(new Dimension(150, 34));
        dismissBtn.addActionListener(e -> dialog.dispose());

        footerPanel.add(dismissBtn);
        footerPanel.add(recheckBtn);

        dialog.add(headerPanel, BorderLayout.NORTH);
        dialog.add(optionsCard, BorderLayout.CENTER);
        dialog.add(footerPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    private void launchWingetJava25Install() {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        if (!isWindows) {
            openWebUrl("https://adoptium.net/temurin/releases/?version=25");
            return;
        }

        try {
            Process check = new ProcessBuilder("where", "winget").start();
            if (check.waitFor() != 0) {
                JOptionPane.showMessageDialog(this,
                        "The 'winget' package manager was not found on your system.\nOpening the Adoptium web portal instead.",
                        "Winget Missing", JOptionPane.INFORMATION_MESSAGE);
                openWebUrl("https://adoptium.net/temurin/releases/?version=25");
                return;
            }

            String batchCommands = "echo ======================================================== && " +
                    "echo [MC Cluster] Installing Eclipse Adoptium Temurin 25 LTS... && " +
                    "echo ======================================================== && " +
                    "winget install EclipseAdoptium.Temurin.25.JRE --accept-source-agreements --accept-package-agreements && " +
                    "echo. && echo [SUCCESS] Java 25 installed! Return to the launcher and click 'Check Again'. && pause";
            new ProcessBuilder("cmd.exe", "/c", "start", "Installing Eclipse Adoptium Temurin 25 LTS", "cmd.exe", "/k", batchCommands).start();
            appendConsoleLog("[Java 25 Setup] Terminal installer initiated via winget.");
        } catch (Exception ex) {
            appendConsoleLog("[ERROR] Failed to launch winget: " + ex.getMessage());
            openWebUrl("https://adoptium.net/temurin/releases/?version=25");
        }
    }

    private void openWebUrl(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
            } else {
                boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
                if (isWindows) {
                    new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
                }
            }
        } catch (Exception ex) {
            appendConsoleLog("[ERROR] Failed to open URL: " + ex.getMessage());
        }
    }

    private void saveConfigFromToken(ClusterToken.ClusterConfig cfg) {
        Path cfgPath = rootDir.resolve("config.json");
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"server_jar\": \"bin/core.dat\",\n");
        sb.append("  \"b2_bucket\": \"").append(cfg.bucket().trim()).append("\",\n");
        sb.append("  \"b2_key_id\": \"").append(cfg.keyId().trim().replaceAll("[^a-zA-Z0-9]", "")).append("\",\n");
        sb.append("  \"b2_application_key\": \"").append(cfg.appKey().trim()).append("\",\n");
        sb.append("  \"java_memory\": \"").append(ramSlider != null ? ramSlider.getValue() + "G" : "6G").append("\",\n");
        sb.append("  \"stale_timeout_minutes\": ").append(cfg.staleMinutes() > 0 ? cfg.staleMinutes() : 12).append(",\n");
        sb.append("  \"b2_bandwidth_limit\": \"").append(cfg.bandwidthLimit() != null && !cfg.bandwidthLimit().isEmpty() ? cfg.bandwidthLimit().trim() : "10M").append("\",\n");
        sb.append("  \"heartbeat_seconds\": 300,\n");
        sb.append("  \"save_interval_minutes\": 60");
        String domain = cfg.domain();
        if (domain == null || domain.trim().isEmpty()) {
            domain = ServerLauncher.resolvePlayitAddressFromToml(rootDir);
        }
        if (domain != null && !domain.trim().isEmpty()) {
            sb.append(",\n  \"domain\": \"").append(domain.trim()).append("\"");
            sb.append(",\n  \"server_address\": \"").append(domain.trim()).append("\"");
        }
        if (cfg.token() != null && !cfg.token().trim().isEmpty()) {
            sb.append(",\n  \"token\": \"").append(cfg.token().trim()).append("\"");
        }
        sb.append("\n}\n");
        try {
            Files.writeString(cfgPath, sb.toString());
            appendConsoleLog("[Config] Written new cluster configuration for bucket: " + cfg.bucket());
            final String finalDomain = domain;
            SwingUtilities.invokeLater(() -> {
                if (ipAddressField != null && finalDomain != null && !finalDomain.isEmpty()) {
                    ipAddressField.setText(finalDomain);
                }
            });
        } catch (IOException ex) {
            appendConsoleLog("[ERROR] Failed to save config.json: " + ex.getMessage());
        }
    }

    private void onConfiguredSuccess(ClusterToken.ClusterConfig cfg) {
        ClusterRegistry.ClusterProfile active = clusterRegistry.getActiveCluster();
        if (active != null) {
            active.bucket = cfg.bucket();
            active.name = cfg.bucket().replace("-", " ");
            if (cfg.domain() != null && !cfg.domain().isEmpty()) {
                active.serverAddress = cfg.domain().contains(".") ? cfg.domain() : cfg.domain() + ".duckdns.org";
            }
            clusterRegistry.registerCluster(active);
        }
        refreshClusterSelectorItems();
        updatePrimaryButtonState();
        refreshCloudLockStatus();
        loadSettingsIntoFields();
        appendConsoleLog("[Config] Cluster credentials successfully linked. Egress & collision guards active.");
        JOptionPane.showMessageDialog(this,
                "Cluster credentials successfully configured!\n\n" +
                "Bucket: " + cfg.bucket() + "\n" +
                "Cloud synchronization and anti-collision guards are now active.",
                "Cluster Configured", JOptionPane.INFORMATION_MESSAGE);
    }

    public static void launch(Path rootDir) {
        SwingUtilities.invokeLater(() -> {
            ClusterGUI gui = new ClusterGUI(rootDir);
            gui.setVisible(true);
        });
    }

    // =========================================================================
    // Custom Modern UI Components (Bypasses Windows Native Button Washing)
    // =========================================================================

    public static class PlaceholderTextField extends JTextField {
        private static final long serialVersionUID = 1L;
        private String placeholder;

        public PlaceholderTextField() {
            this("", "");
        }

        public PlaceholderTextField(String placeholder) {
            this("", placeholder);
        }

        public PlaceholderTextField(String text, String placeholder) {
            super(text != null ? text : "");
            this.placeholder = placeholder != null ? placeholder : "";
            setBackground(COLOR_BG_INPUT);
            setForeground(COLOR_TEXT_PRIMARY);
            setCaretColor(COLOR_TEXT_PRIMARY);
            setFont(new Font("Segoe UI", Font.PLAIN, 12));
            setBorder(BorderFactory.createCompoundBorder(
                    new LineBorder(COLOR_BORDER, 1),
                    new EmptyBorder(6, 10, 6, 10)
            ));
            addFocusListener(new FocusAdapter() {
                @Override
                public void focusGained(FocusEvent e) {
                    repaint();
                }

                @Override
                public void focusLost(FocusEvent e) {
                    repaint();
                }
            });
        }

        public void setPlaceholder(String placeholder) {
            this.placeholder = placeholder;
            repaint();
        }

        public String getPlaceholder() {
            return placeholder;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if ((getText() == null || getText().isEmpty()) && placeholder != null && !placeholder.isEmpty() && !isFocusOwner()) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2.setColor(COLOR_TEXT_MUTED);
                g2.setFont(getFont());
                Insets insets = getInsets();
                FontMetrics fm = g2.getFontMetrics();
                int x = insets.left;
                int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(placeholder, x, y);
                g2.dispose();
            }
        }
    }

    public static class ModernCard extends JPanel {
        private final int radius;
        private Color customBg = null;
        private Color customBorder = null;

        public ModernCard() {
            this(12);
        }

        public ModernCard(int radius) {
            this.radius = radius;
            setOpaque(false);
        }

        public void setCustomColors(Color bg, Color border) {
            this.customBg = bg;
            this.customBorder = border;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(customBg != null ? customBg : COLOR_BG_CARD);
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
            g2.setColor(customBorder != null ? customBorder : COLOR_BORDER);
            g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    public static class ModernButton extends JButton {
        private Color bgColor;
        private Color hoverColor;
        private final int radius;
        private boolean isHovered = false;
        private String icon = "";
        private String label = "";

        public ModernButton(String text, Color bg, Color fg, int fontSize, int radius) {
            super(text);
            this.bgColor = bg;
            this.hoverColor = lighten(bg, 1.15f);
            this.radius = radius;
            parseText(text);

            setFont(new Font("Segoe UI", Font.BOLD, fontSize));
            setForeground(fg);
            setContentAreaFilled(false);
            setFocusPainted(false);
            setBorderPainted(false);
            setCursor(new Cursor(Cursor.HAND_CURSOR));

            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    isHovered = true;
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    isHovered = false;
                    repaint();
                }
            });
        }

        @Override
        public void setText(String text) {
            super.setText(text);
            parseText(text);
            repaint();
        }

        private void parseText(String raw) {
            if (raw == null || raw.isEmpty()) {
                this.icon = "";
                this.label = "";
                return;
            }
            int firstCp = raw.codePointAt(0);
            int charCount = Character.charCount(firstCp);
            if (firstCp >= 0x2000 || Character.isSurrogate(raw.charAt(0))) {
                String iconStr = new String(Character.toChars(firstCp));
                int nextIdx = charCount;
                if (nextIdx < raw.length() && raw.charAt(nextIdx) == '\uFE0F') {
                    iconStr += "\uFE0F";
                    nextIdx++;
                }
                this.icon = iconStr;
                this.label = raw.substring(nextIdx).trim();
            } else {
                this.icon = "";
                this.label = raw;
            }
        }

        public void setBackgroundColor(Color c) {
            this.bgColor = c;
            this.hoverColor = lighten(c, 1.15f);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            Color currentBg = !isEnabled() ? new Color(60, 60, 68) : (isHovered ? hoverColor : bgColor);
            g2.setColor(currentBg);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), radius, radius);

            g2.setColor(isEnabled() ? getForeground() : COLOR_TEXT_MUTED);

            Font textFont = getFont();
            Font emojiFont = new Font("Segoe UI Emoji", Font.PLAIN, textFont.getSize() + 1);
            FontMetrics fmText = g2.getFontMetrics(textFont);
            FontMetrics fmEmoji = g2.getFontMetrics(emojiFont);

            boolean hasIcon = (icon != null && !icon.isEmpty());
            boolean hasLabel = (label != null && !label.isEmpty());

            if (hasIcon && hasLabel) {
                int iconW = fmEmoji.stringWidth(icon);
                int labelW = fmText.stringWidth(label);
                int spacing = 8;
                int totalW = iconW + spacing + labelW;
                int startX = Math.max(4, (getWidth() - totalW) / 2);

                GlyphVector gv = textFont.createGlyphVector(g2.getFontRenderContext(), label);
                Rectangle2D vb = gv.getVisualBounds();
                int textY = (int) Math.round((getHeight() - vb.getHeight()) / 2.0 - vb.getY());

                g2.setFont(emojiFont);
                g2.drawString(icon, startX, textY);

                g2.setFont(textFont);
                g2.drawString(label, startX + iconW + spacing, textY);
            } else if (hasLabel) {
                GlyphVector gv = textFont.createGlyphVector(g2.getFontRenderContext(), label);
                Rectangle2D vb = gv.getVisualBounds();
                int startX = Math.max(4, (int) Math.round((getWidth() - vb.getWidth()) / 2.0 - vb.getX()));
                int textY = (int) Math.round((getHeight() - vb.getHeight()) / 2.0 - vb.getY());

                g2.setFont(textFont);
                g2.drawString(label, startX, textY);
            } else if (hasIcon) {
                int iconW = fmEmoji.stringWidth(icon);
                int startX = (getWidth() - iconW) / 2;
                int textY = (getHeight() + fmEmoji.getAscent() - fmEmoji.getDescent()) / 2;
                g2.setFont(emojiFont);
                g2.drawString(icon, startX, textY);
            }

            g2.dispose();
        }

        private static Color lighten(Color c, float factor) {
            int r = Math.min(255, (int)(c.getRed() * factor));
            int g = Math.min(255, (int)(c.getGreen() * factor));
            int b = Math.min(255, (int)(c.getBlue() * factor));
            return new Color(r, g, b, c.getAlpha());
        }
    }

    private static class ProgressModal {
        final JDialog dialog;
        final JLabel statusLabel;
        final JProgressBar progressBar;

        ProgressModal(JFrame parent, String title, String initialMsg, Color accentColor) {
            dialog = new JDialog(parent, title, false);
            dialog.setUndecorated(true);
            dialog.setSize(480, 150);
            dialog.setLocationRelativeTo(parent);

            JPanel panel = new JPanel(new BorderLayout(0, 14));
            panel.setBackground(COLOR_BG_CARD);
            panel.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(COLOR_BORDER, 2),
                    new EmptyBorder(22, 26, 22, 26)
            ));

            JLabel titleLbl = new JLabel(title);
            titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 15));
            titleLbl.setForeground(COLOR_TEXT_PRIMARY);

            statusLabel = new JLabel(initialMsg);
            statusLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
            statusLabel.setForeground(COLOR_TEXT_MUTED);

            progressBar = new JProgressBar();
            progressBar.setIndeterminate(true);
            progressBar.setPreferredSize(new Dimension(420, 8));
            progressBar.setForeground(accentColor != null ? accentColor : COLOR_AMBER);
            progressBar.setBackground(COLOR_BG_INPUT);
            progressBar.setBorderPainted(false);

            JPanel center = new JPanel(new GridLayout(2, 1, 0, 8));
            center.setOpaque(false);
            center.add(statusLabel);
            center.add(progressBar);

            panel.add(titleLbl, BorderLayout.NORTH);
            panel.add(center, BorderLayout.CENTER);

            dialog.setContentPane(panel);
        }

        void showAsync() {
            SwingUtilities.invokeLater(() -> dialog.setVisible(true));
        }

        void updateMessage(String msg) {
            SwingUtilities.invokeLater(() -> {
                String clean = msg.replace("[Starter Pack] ", "").replace("[Co-host Sync] ", "");
                if (clean.length() > 60) {
                    clean = clean.substring(0, 57) + "...";
                }
                statusLabel.setText(clean);
            });
        }

        void close() {
            SwingUtilities.invokeLater(() -> {
                dialog.setVisible(false);
                dialog.dispose();
            });
        }
    }

    public static class VerticalDivider extends JComponent {
        private final int dividerHeight;

        public VerticalDivider(int height) {
            this.dividerHeight = height;
            setPreferredSize(new Dimension(1, height));
            setMinimumSize(new Dimension(1, height));
            setMaximumSize(new Dimension(1, height));
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setColor(COLOR_BORDER);
            int y = (getHeight() - dividerHeight) / 2;
            g2.drawLine(0, Math.max(0, y), 0, Math.max(0, y) + dividerHeight);
            g2.dispose();
        }
    }
}
