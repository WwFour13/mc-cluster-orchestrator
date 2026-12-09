package com.cluster.ui.panel;

import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cluster.ClusterRegistry;
import com.cluster.cluster.ClusterToken;
import com.cluster.server.PaperDownloader;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.component.ModernCard;
import com.cluster.ui.component.PlaceholderTextField;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;

/**
 * First-run onboarding deck providing Admin cluster creation, Cohost invite-key join,
 * and offline Co-host sync-pack import flows.
 */
public final class OnboardingPanel {

    private final GuiContext ctx;
    private final JPanel rootPanel;

    public OnboardingPanel(GuiContext ctx) {
        this.ctx = ctx;
        this.rootPanel = buildOnboardingDeck();
    }

    public JPanel getPanel() {
        return rootPanel;
    }

    private JPanel buildOnboardingDeck() {
        JPanel deck = new JPanel(new BorderLayout());
        deck.setBackground(ClusterTheme.COLOR_BG_DARK);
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
        title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JLabel sub = new JLabel("Distributed, 24/7 multiplayer hosting across multiple friends' PCs with zero server rental costs.", SwingConstants.CENTER);
        sub.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        sub.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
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
        createIconTitle.setForeground(ClusterTheme.COLOR_EMERALD);

        JTextArea createText = new JTextArea("Host your own shared world with friends using free Backblaze B2. You will generate an invite key to share with your co-hosts and choose whether to adopt an existing server or create a fresh Paper server.");
        createText.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        createText.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        createText.setLineWrap(true);
        createText.setWrapStyleWord(true);
        createText.setOpaque(false);
        createText.setEditable(false);

        ModernButton createAction = new ModernButton("Set Up Cluster (Admin)", ClusterTheme.COLOR_EMERALD, Color.WHITE, 13, 8);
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
        joinIconTitle.setForeground(ClusterTheme.COLOR_BLUE);

        JTextArea joinText = new JTextArea("Connect to an existing cluster hosted by a friend. Simply paste the invite key (mc-cluster://) they gave you, select where on your PC to store files, and start hosting sessions with zero hassle.");
        joinText.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        joinText.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        joinText.setLineWrap(true);
        joinText.setWrapStyleWord(true);
        joinText.setOpaque(false);
        joinText.setEditable(false);

        ModernButton joinAction = new ModernButton("Enter Invite Key (Cohost)", ClusterTheme.COLOR_BLUE, Color.WHITE, 13, 8);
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
        starterIconTitle.setForeground(ClusterTheme.COLOR_AMBER);

        JTextArea starterText = new JTextArea("Received a YYYY-MM-DD-cohost-files-gen-#.zip from your cluster admin or co-host? Import it directly to set up world saves, plugins, and configs in seconds with zero Backblaze download bandwidth.");
        starterText.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        starterText.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        starterText.setLineWrap(true);
        starterText.setWrapStyleWord(true);
        starterText.setOpaque(false);
        starterText.setEditable(false);

        ModernButton starterAction = new ModernButton("Import Co-Host File (.zip)", ClusterTheme.COLOR_AMBER, Color.WHITE, 13, 8);
        starterAction.setPreferredSize(new Dimension(200, 44));
        starterAction.addActionListener(e -> ctx.showImportClusterDialog());

        starterCard.add(starterIconTitle, BorderLayout.NORTH);
        starterCard.add(starterText, BorderLayout.CENTER);
        starterCard.add(starterAction, BorderLayout.SOUTH);

        choiceRow.add(createCard);
        choiceRow.add(joinCard);
        choiceRow.add(starterCard);

        choiceScreen.add(header, BorderLayout.NORTH);
        choiceScreen.add(choiceRow, BorderLayout.CENTER);

        JPanel adminScreen = buildAdminCreationWizard(wizardCards, wizardContainer);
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
        title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JPanel content = new JPanel(new GridLayout(2, 1, 0, 12));
        content.setOpaque(false);

        ModernCard srcCard = new ModernCard();
        srcCard.setLayout(new BorderLayout(0, 8));
        srcCard.setBorder(new EmptyBorder(12, 16, 12, 16));

        JLabel srcTitle = new JLabel("How would you like to initialize the Minecraft server?");
        srcTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
        srcTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JRadioButton freshRadio = new JRadioButton("CREATE A FRESH SERVER FROM SCRATCH (Auto-Download Official Paper)", true);
        freshRadio.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        freshRadio.setOpaque(false);

        JComboBox<String> versionCombo = new JComboBox<>(PaperDownloader.SUPPORTED_VERSIONS);
        ClusterTheme.styleDarkComboBox(versionCombo);
        ctx.workerPool.submit(() -> {
            List<String> dynamicVersions = PaperDownloader.fetchAvailableVersions();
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
        adoptRadio.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        adoptRadio.setOpaque(false);

        ButtonGroup group = new ButtonGroup();
        group.add(freshRadio);
        group.add(adoptRadio);

        JPanel adoptRow = new JPanel(new BorderLayout(8, 0));
        adoptRow.setOpaque(false);
        JTextField adoptPathField = ClusterTheme.createDarkTextField("Select existing server folder...");
        ModernButton adoptBrowse = new ModernButton("Browse...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        adoptBrowse.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(ctx.frame) == JFileChooser.APPROVE_OPTION) {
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

        ModernCard b2Card = new ModernCard();
        b2Card.setLayout(new GridLayout(5, 1, 0, 8));
        b2Card.setBorder(new EmptyBorder(12, 16, 12, 16));

        JLabel b2Title = new JLabel("Cloud Storage Credentials (Backblaze B2)");
        b2Title.setFont(new Font("Segoe UI", Font.BOLD, 13));
        b2Title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JTextField bucketField = ClusterTheme.createDarkTextField("Backblaze B2 Bucket Name (e.g. my-minecraft-cluster)");
        JTextField keyIdField = ClusterTheme.createDarkTextField("B2 Application Key ID");
        JTextField appKeyField = ClusterTheme.createDarkTextField("B2 Application Key Secret");
        JTextField hostField = ClusterTheme.createDarkTextFieldWithText("Admin-" + ClusterUtils.getHostName());

        b2Card.add(b2Title);
        b2Card.add(bucketField);
        b2Card.add(keyIdField);
        b2Card.add(appKeyField);
        b2Card.add(hostField);

        content.add(srcCard);
        content.add(b2Card);

        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        JLabel note = new JLabel("Ready to configure.");
        note.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btns.setOpaque(false);

        ModernButton backBtn = new ModernButton("Back", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 6);
        backBtn.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CHOICE"));

        ModernButton initBtn = new ModernButton("Initialize Cluster", ClusterTheme.COLOR_EMERALD, Color.WHITE, 13, 8);
        initBtn.setPreferredSize(new Dimension(170, 40));
        initBtn.addActionListener(e -> {
            String bucket = bucketField.getText().trim();
            String keyId = keyIdField.getText().trim();
            String appKey = appKeyField.getText().trim();
            String host = hostField.getText().trim();

            if (bucket.isEmpty() || keyId.isEmpty() || appKey.isEmpty()) {
                JOptionPane.showMessageDialog(ctx.frame, "Please enter your Backblaze B2 credentials.", "Required Fields", JOptionPane.WARNING_MESSAGE);
                return;
            }

            initBtn.setEnabled(false);
            note.setText("Initializing cluster runtime...");
            Path activeRoot = ctx.rootDir;

            ctx.workerPool.submit(() -> {
                try {
                    if (freshRadio.isSelected()) {
                        String ver = (String) versionCombo.getSelectedItem();
                        PaperDownloader.setupFreshServer(activeRoot, ver, msg -> SwingUtilities.invokeLater(() -> note.setText(msg)));
                    } else {
                        Path existing = Paths.get(adoptPathField.getText().trim());
                        PaperDownloader.adoptExistingServer(activeRoot, existing, msg -> SwingUtilities.invokeLater(() -> note.setText(msg)));
                    }

                    saveInitialConfig(bucket, keyId, appKey, host, "8G");
                    SwingUtilities.invokeLater(() -> note.setText("Pinning cluster core version in cloud manifest..."));
                    String rclone = ctx.ensureAndFindRclone(activeRoot);
                    String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, null);
                    if (!ClusterManifest.publishInitialManifestIfFresh(activeRoot, rclone, b2Target, host)) {
                        throw new IOException("Could not verify that the initial cloud manifest and server-core pin were published. "
                                + "The local configuration was saved, but no co-host invite was issued. Check B2 connectivity and retry.");
                    }

                    ClusterToken.ClusterConfig tokenCfg = new ClusterToken.ClusterConfig(bucket, keyId, appKey, 10, "10M", null, null);
                    String token = ClusterToken.encode(tokenCfg);

                    SwingUtilities.invokeLater(() -> {
                        initBtn.setEnabled(true);
                        ClusterTheme.copyToClipboard(token);
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Cluster successfully initialized!\n\nHere is your Cluster Invite Token for co-hosts:\n" + token + "\n\n(Copied to your clipboard).",
                                "Cluster Initialized", JOptionPane.INFORMATION_MESSAGE);
                        ctx.showMainAppView();
                        ctx.invalidateCloudCache();
                        ctx.refreshCloudLockStatus(true);
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        initBtn.setEnabled(true);
                        note.setText("Initialization error: " + ex.getMessage());
                        JOptionPane.showMessageDialog(ctx.frame, "Failed to initialize: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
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
        title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        ModernCard formCard = new ModernCard();
        formCard.setLayout(new BoxLayout(formCard, BoxLayout.Y_AXIS));
        formCard.setBorder(new EmptyBorder(16, 20, 16, 20));

        JPanel pathRow = new JPanel(new BorderLayout(8, 0));
        pathRow.setOpaque(false);
        pathRow.setPreferredSize(new Dimension(0, 36));
        pathRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        JTextField pathField = ClusterTheme.createDarkTextFieldWithText(ctx.rootDir.toString());
        ModernButton browseBtn = new ModernButton("Browse...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        browseBtn.setPreferredSize(new Dimension(90, 36));
        browseBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser(ctx.rootDir.toFile());
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(ctx.frame) == JFileChooser.APPROVE_OPTION) {
                pathField.setText(chooser.getSelectedFile().getAbsolutePath());
            }
        });
        JLabel pathLbl = new JLabel("Storage Directory: ");
        pathLbl.setPreferredSize(new Dimension(160, 36));
        pathLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        pathRow.add(pathLbl, BorderLayout.WEST);
        pathRow.add(pathField, BorderLayout.CENTER);
        pathRow.add(browseBtn, BorderLayout.EAST);

        PlaceholderTextField tokenField = new PlaceholderTextField("", "Paste your mc-cluster:// invite token here...");
        tokenField.setFont(new Font("Consolas", Font.PLAIN, 12));
        tokenField.setPreferredSize(new Dimension(0, 36));

        JLabel joinFeedbackLbl = new JLabel("Paste your mc-cluster:// invite token provided by the admin (Paper server core auto-syncs on launch)");
        joinFeedbackLbl.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        joinFeedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        JTextField bucketField = ClusterTheme.createDarkTextField("B2 Bucket Name");
        JTextField keyIdField = ClusterTheme.createDarkTextField("B2 Application Key ID");
        JTextField appKeyField = ClusterTheme.createDarkTextField("B2 Application Key Secret");
        JTextField hostField = ClusterTheme.createDarkTextFieldWithText(ClusterUtils.getHostName());

        JPanel advancedPanel = new JPanel();
        advancedPanel.setLayout(new BoxLayout(advancedPanel, BoxLayout.Y_AXIS));
        advancedPanel.setOpaque(false);
        advancedPanel.setVisible(false);

        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("B2 Bucket Name:", bucketField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("Key ID:", keyIdField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("Application Secret:", appKeyField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("My Host Nickname:", hostField));

        JButton toggleAdvancedBtn = new JButton("▶  Advanced Configuration (Manual B2 Credentials)");
        toggleAdvancedBtn.setFont(new Font("Segoe UI", Font.BOLD, 12));
        toggleAdvancedBtn.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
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

        ModernButton connectBtn = new ModernButton("Connect & Save", ClusterTheme.COLOR_BLUE, Color.WHITE, 13, 8);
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
                        tokenField.setForeground(ClusterTheme.COLOR_EMERALD);
                        joinFeedbackLbl.setText("✔ Valid token decoded! Connected to bucket: " + cfg.bucket());
                        joinFeedbackLbl.setForeground(ClusterTheme.COLOR_EMERALD);
                        connectBtn.setEnabled(true);
                        connectBtn.setBackgroundColor(ClusterTheme.COLOR_EMERALD);
                        connectBtn.setText("Connect & Join Cluster");
                        return;
                    }
                }
                if (raw.isEmpty()) {
                    joinFeedbackLbl.setText("Paste your mc-cluster:// invite token provided by the admin");
                    joinFeedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
                } else {
                    joinFeedbackLbl.setText("✖ Invalid mc-cluster:// token format");
                    joinFeedbackLbl.setForeground(ClusterTheme.COLOR_ROSE);
                }
            }
        });

        formCard.add(pathRow);
        formCard.add(Box.createVerticalStrut(14));
        formCard.add(ClusterTheme.createLabeledRow("Cluster Invite Key:", tokenField));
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

        ModernButton backBtn = new ModernButton("Back", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 6);
        backBtn.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CHOICE"));

        connectBtn.addActionListener(e -> {
            String bucket = bucketField.getText().trim();
            String keyId = keyIdField.getText().trim();
            String appKey = appKeyField.getText().trim();
            String host = hostField.getText().trim();

            if (bucket.isEmpty() || keyId.isEmpty() || appKey.isEmpty()) {
                JOptionPane.showMessageDialog(ctx.frame, "Please enter your cluster details or paste a valid invite key.", "Incomplete", JOptionPane.WARNING_MESSAGE);
                return;
            }

            Path chosenPath = Paths.get(pathField.getText().trim());
            if (!chosenPath.equals(ctx.rootDir)) {
                ctx.rootDir = chosenPath;
                RuntimeLogger.configureRuntimeLogging(ctx.rootDir);
                ctx.updateTestLogControls();
            }

            saveInitialConfig(bucket, keyId, appKey, host, "6G");
            ctx.showMainAppView();
            ctx.updatePrimaryButtonState();
            ctx.invalidateCloudCache();
            ctx.refreshCloudLockStatus(true);
        });

        footer.add(backBtn);
        footer.add(connectBtn);

        p.add(title, BorderLayout.NORTH);
        p.add(formCard, BorderLayout.CENTER);
        p.add(footer, BorderLayout.SOUTH);
        return p;
    }

    private void saveInitialConfig(String bucket, String keyId, String appKey, String host, String javaMem) {
        Path cfg = ctx.rootDir.resolve("config.json");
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
            ClusterRegistry.ClusterProfile profile = new ClusterRegistry.ClusterProfile(
                    UUID.randomUUID().toString(), bucket, ctx.rootDir.toAbsolutePath().toString(), bucket, ""
            );
            ctx.clusterRegistry.registerCluster(profile);
            ctx.clusterRegistry.setActiveClusterId(profile.id);
            ctx.clusterRegistry.save();
        } catch (IOException ignored) {}
    }
}
