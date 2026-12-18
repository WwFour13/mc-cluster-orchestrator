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

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * First-run and "+" Add Cluster onboarding deck providing Admin cluster creation,
 * Cohost invite-key join, and offline Co-host sync-pack import flows without mutating
 * the currently active cluster until creation or join succeeds.
 */
public final class OnboardingPanel {

    private final GuiContext ctx;
    private final CardLayout wizardCards = new CardLayout();
    private final JPanel wizardContainer = new JPanel(wizardCards);
    private final AtomicBoolean initInFlight = new AtomicBoolean(false);
    private final JPanel rootPanel;

    private JPanel topNavBar;
    private ModernButton backToDashboardBtn;

    // Admin creation form controls (reset via prepareForDisplay)
    private JRadioButton freshRadio;
    private JTextField adoptPathField;
    private JTextField adminWorkspaceField;
    private JTextField adminBucketField;
    private JTextField adminKeyIdField;
    private JTextField adminAppKeyField;
    private JTextField adminHostField;
    private JLabel adminNoteLabel;
    private ModernButton adminBackBtn;
    private ModernButton adminInitBtn;
    private boolean adminWorkspaceCustomized = false;
    private boolean updatingWorkspaceFieldProgrammatically = false;

    // Cohost join form controls (reset via prepareForDisplay)
    private JTextField cohostWorkspaceField;
    private PlaceholderTextField cohostTokenField;
    private JLabel cohostFeedbackLabel;
    private JTextField cohostBucketField;
    private JTextField cohostKeyIdField;
    private JTextField cohostAppKeyField;
    private JTextField cohostHostField;
    private JPanel cohostAdvancedPanel;
    private JButton cohostToggleAdvancedBtn;
    private ModernButton cohostConnectBtn;
    private boolean cohostWorkspaceCustomized = false;

    public OnboardingPanel(GuiContext ctx) {
        this.ctx = ctx;
        this.rootPanel = buildOnboardingDeck();
        prepareForDisplay();
    }

    public JPanel getPanel() {
        return rootPanel;
    }

    /**
     * Resets wizard inputs, refreshes non-clobbering default folder suggestions,
     * and reveals the return-to-dashboard control when an existing cluster is present.
     */
    public void prepareForDisplay() {
        wizardCards.show(wizardContainer, "WIZARD_CHOICE");

        boolean canReturn = canReturnToDashboard();
        if (topNavBar != null) {
            topNavBar.setVisible(canReturn);
        }

        adminWorkspaceCustomized = false;
        cohostWorkspaceCustomized = false;

        if (freshRadio != null) freshRadio.setSelected(true);
        if (adoptPathField != null) adoptPathField.setText("");
        if (adminBucketField != null) adminBucketField.setText("");
        if (adminKeyIdField != null) adminKeyIdField.setText("");
        if (adminAppKeyField != null) adminAppKeyField.setText("");
        if (adminHostField != null) adminHostField.setText("Admin-" + ClusterUtils.getHostName());
        if (adminNoteLabel != null) adminNoteLabel.setText("Ready to configure.");
        if (adminWorkspaceField != null) {
            setTextProgrammatically(adminWorkspaceField, suggestNewWorkspacePath("new-cluster").toString());
        }
        setCreationControlsEnabled(true);

        if (cohostTokenField != null) cohostTokenField.setText("");
        if (cohostBucketField != null) cohostBucketField.setText("");
        if (cohostKeyIdField != null) cohostKeyIdField.setText("");
        if (cohostAppKeyField != null) cohostAppKeyField.setText("");
        if (cohostHostField != null) cohostHostField.setText(ClusterUtils.getHostName());
        if (cohostWorkspaceField != null) {
            setTextProgrammatically(cohostWorkspaceField, suggestNewWorkspacePath("joined-cluster").toString());
        }
        if (cohostFeedbackLabel != null) {
            cohostFeedbackLabel.setText("Paste your mc-cluster:// invite token provided by the admin (Paper server core auto-syncs on launch)");
            cohostFeedbackLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        }
        if (cohostConnectBtn != null) {
            cohostConnectBtn.setBackgroundColor(ClusterTheme.COLOR_BLUE);
            cohostConnectBtn.setText("Connect & Save");
            cohostConnectBtn.setEnabled(true);
        }
        if (cohostAdvancedPanel != null && cohostToggleAdvancedBtn != null) {
            cohostAdvancedPanel.setVisible(false);
            cohostToggleAdvancedBtn.setText("▶  Advanced Configuration (Manual B2 Credentials)");
        }
    }

    private boolean canReturnToDashboard() {
        return !ctx.clusterRegistry.getClusters().isEmpty() || ctx.isConfigured();
    }

    private void cancelToDashboardIfSafe() {
        if (!canReturnToDashboard() || initInFlight.get()) {
            return;
        }
        prepareForDisplay();
        ctx.showMainAppView();
    }

    private void setCreationControlsEnabled(boolean enabled) {
        if (adminInitBtn != null) adminInitBtn.setEnabled(enabled);
        if (adminBackBtn != null) adminBackBtn.setEnabled(enabled);
        if (backToDashboardBtn != null) backToDashboardBtn.setEnabled(enabled);
    }

    private void setTextProgrammatically(JTextField field, String value) {
        updatingWorkspaceFieldProgrammatically = true;
        try {
            field.setText(value);
        } finally {
            updatingWorkspaceFieldProgrammatically = false;
        }
    }

    private JPanel buildOnboardingDeck() {
        JPanel deck = new JPanel(new BorderLayout(0, 12));
        deck.setBackground(ClusterTheme.COLOR_BG_DARK);
        deck.setBorder(new EmptyBorder(24, 40, 28, 40));

        topNavBar = new JPanel(new BorderLayout());
        topNavBar.setOpaque(false);
        backToDashboardBtn = new ModernButton("← Back to Dashboard", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 12, 8);
        backToDashboardBtn.setPreferredSize(new Dimension(175, 34));
        backToDashboardBtn.setToolTipText("Return to your active cluster without creating a new one (Esc)");
        backToDashboardBtn.addActionListener(e -> cancelToDashboardIfSafe());
        topNavBar.add(backToDashboardBtn, BorderLayout.WEST);
        topNavBar.setVisible(canReturnToDashboard());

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

        JPanel adminScreen = buildAdminCreationWizard();
        JPanel cohostScreen = buildCohostJoinWizard();

        wizardContainer.add(choiceScreen, "WIZARD_CHOICE");
        wizardContainer.add(adminScreen, "WIZARD_CREATE");
        wizardContainer.add(cohostScreen, "WIZARD_JOIN");

        deck.add(topNavBar, BorderLayout.NORTH);
        deck.add(wizardContainer, BorderLayout.CENTER);

        deck.registerKeyboardAction(
                e -> cancelToDashboardIfSafe(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT
        );

        return deck;
    }

    private JPanel buildAdminCreationWizard() {
        JPanel p = new JPanel(new BorderLayout(0, 12));
        p.setOpaque(false);

        JLabel title = new JLabel("INITIALIZE YOUR CLUSTER (ADMINISTRATOR)");
        title.setFont(new Font("Segoe UI", Font.BOLD, 17));
        title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JPanel content = new JPanel(new BorderLayout(0, 12));
        content.setOpaque(false);

        ModernCard srcCard = new ModernCard();
        srcCard.setLayout(new BorderLayout(0, 8));
        srcCard.setBorder(new EmptyBorder(12, 16, 12, 16));

        JLabel srcTitle = new JLabel("How would you like to initialize the Minecraft server?");
        srcTitle.setFont(new Font("Segoe UI", Font.BOLD, 13));
        srcTitle.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        freshRadio = new JRadioButton("CREATE A FRESH SERVER FROM SCRATCH (Auto-Download Official Paper)", true);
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
        adoptPathField = ClusterTheme.createDarkTextField("Select existing server folder...");
        ModernButton adoptBrowse = new ModernButton("Browse...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        adoptBrowse.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(ctx.frame) == JFileChooser.APPROVE_OPTION) {
                adoptPathField.setText(chooser.getSelectedFile().getAbsolutePath());
                adoptRadio.setSelected(true);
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
        b2Card.setLayout(new GridLayout(6, 1, 0, 8));
        b2Card.setBorder(new EmptyBorder(12, 16, 12, 16));

        JLabel b2Title = new JLabel("Cluster Storage & Backblaze B2 Credentials");
        b2Title.setFont(new Font("Segoe UI", Font.BOLD, 13));
        b2Title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        JPanel workspaceRow = new JPanel(new BorderLayout(8, 0));
        workspaceRow.setOpaque(false);
        adminWorkspaceField = ClusterTheme.createDarkTextField("Cluster Workspace Folder");
        adminWorkspaceField.getDocument().addDocumentListener(new DocumentListener() {
            private void markEdited() {
                if (!updatingWorkspaceFieldProgrammatically) {
                    adminWorkspaceCustomized = true;
                }
            }
            @Override public void insertUpdate(DocumentEvent e) { markEdited(); }
            @Override public void removeUpdate(DocumentEvent e) { markEdited(); }
            @Override public void changedUpdate(DocumentEvent e) { markEdited(); }
        });
        ModernButton workspaceBrowseBtn = new ModernButton("Folder...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        workspaceBrowseBtn.setPreferredSize(new Dimension(90, 32));
        workspaceBrowseBtn.addActionListener(e -> {
            Path initialDir = resolveStorageRootBase();
            JFileChooser chooser = new JFileChooser(Files.exists(initialDir) ? initialDir.toFile() : null);
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            chooser.setDialogTitle("Select Folder for New Cluster");
            if (chooser.showOpenDialog(ctx.frame) == JFileChooser.APPROVE_OPTION) {
                adminWorkspaceCustomized = true;
                setTextProgrammatically(adminWorkspaceField, chooser.getSelectedFile().getAbsolutePath());
            }
        });
        JLabel workspaceLbl = new JLabel("Workspace Folder: ");
        workspaceLbl.setPreferredSize(new Dimension(135, 32));
        workspaceLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        workspaceRow.add(workspaceLbl, BorderLayout.WEST);
        workspaceRow.add(adminWorkspaceField, BorderLayout.CENTER);
        workspaceRow.add(workspaceBrowseBtn, BorderLayout.EAST);

        adminBucketField = ClusterTheme.createDarkTextField("Backblaze B2 Bucket Name (e.g. my-minecraft-cluster)");
        adminBucketField.getDocument().addDocumentListener(new DocumentListener() {
            private void syncFolderSuggestion() {
                if (!adminWorkspaceCustomized) {
                    String typed = adminBucketField.getText().trim();
                    String baseName = typed.isEmpty() ? "new-cluster" : typed;
                    setTextProgrammatically(adminWorkspaceField, suggestNewWorkspacePath(baseName).toString());
                }
            }
            @Override public void insertUpdate(DocumentEvent e) { syncFolderSuggestion(); }
            @Override public void removeUpdate(DocumentEvent e) { syncFolderSuggestion(); }
            @Override public void changedUpdate(DocumentEvent e) { syncFolderSuggestion(); }
        });
        adminKeyIdField = ClusterTheme.createDarkTextField("B2 Application Key ID");
        adminAppKeyField = ClusterTheme.createDarkTextField("B2 Application Key Secret");
        adminHostField = ClusterTheme.createDarkTextFieldWithText("Admin-" + ClusterUtils.getHostName());

        b2Card.add(b2Title);
        b2Card.add(workspaceRow);
        b2Card.add(adminBucketField);
        b2Card.add(adminKeyIdField);
        b2Card.add(adminAppKeyField);
        b2Card.add(adminHostField);

        content.add(srcCard, BorderLayout.NORTH);
        content.add(b2Card, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        adminNoteLabel = new JLabel("Ready to configure.");
        adminNoteLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btns.setOpaque(false);

        adminBackBtn = new ModernButton("Back", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 6);
        adminBackBtn.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CHOICE"));

        adminInitBtn = new ModernButton("Initialize Cluster", ClusterTheme.COLOR_EMERALD, Color.WHITE, 13, 8);
        adminInitBtn.setPreferredSize(new Dimension(170, 40));
        adminInitBtn.addActionListener(e -> {
            String bucket = adminBucketField.getText().trim();
            String keyId = adminKeyIdField.getText().trim();
            String appKey = adminAppKeyField.getText().trim();
            String host = adminHostField.getText().trim();
            String workspaceText = adminWorkspaceField.getText().trim();

            if (bucket.isEmpty() || keyId.isEmpty() || appKey.isEmpty() || workspaceText.isEmpty()) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Please enter a workspace folder and your Backblaze B2 credentials.",
                        "Required Fields", JOptionPane.WARNING_MESSAGE);
                return;
            }

            Path targetRoot;
            try {
                targetRoot = Paths.get(workspaceText).toAbsolutePath().normalize();
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Invalid workspace directory path:\n" + ex.getMessage(),
                        "Invalid Path", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!confirmTargetDirectorySafe(targetRoot)) {
                return;
            }

            boolean isFresh = freshRadio.isSelected();
            String ver = (String) versionCombo.getSelectedItem();
            Path existingSource = null;
            if (!isFresh) {
                String existingRaw = adoptPathField.getText().trim();
                if (existingRaw.isEmpty()) {
                    JOptionPane.showMessageDialog(ctx.frame,
                            "Please select the existing server folder to adopt.",
                            "Required Fields", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                existingSource = Paths.get(existingRaw).toAbsolutePath().normalize();
                if (!Files.isDirectory(existingSource)) {
                    JOptionPane.showMessageDialog(ctx.frame,
                            "Selected existing server folder does not exist:\n" + existingSource,
                            "Folder Not Found", JOptionPane.WARNING_MESSAGE);
                    return;
                }
            }
            final Path finalExistingSource = existingSource;

            initInFlight.set(true);
            setCreationControlsEnabled(false);
            adminNoteLabel.setText("Initializing cluster runtime...");

            ctx.workerPool.submit(() -> {
                try {
                    Files.createDirectories(targetRoot);
                    if (isFresh) {
                        PaperDownloader.setupFreshServer(targetRoot, ver,
                                msg -> SwingUtilities.invokeLater(() -> adminNoteLabel.setText(msg)));
                    } else {
                        PaperDownloader.adoptExistingServer(targetRoot, finalExistingSource,
                                msg -> SwingUtilities.invokeLater(() -> adminNoteLabel.setText(msg)));
                    }

                    SwingUtilities.invokeLater(() -> adminNoteLabel.setText("Pinning cluster core version in cloud manifest..."));
                    String rclone = ctx.ensureAndFindRclone(targetRoot);
                    String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, null);
                    if (!ClusterManifest.publishInitialManifestIfFresh(targetRoot, rclone, b2Target, host)) {
                        throw new IOException("Could not verify that the initial cloud manifest and server-core pin were published. "
                                + "Your existing active cluster was not modified, and no new cluster profile was saved. Check B2 connectivity/bucket state and retry.");
                    }

                    saveInitialConfig(targetRoot, bucket, keyId, appKey, "8G", host, 12, "10M", null, null);

                    ClusterToken.ClusterConfig tokenCfg = new ClusterToken.ClusterConfig(bucket, keyId, appKey, 12, "10M", null, null);
                    String token = ClusterToken.encode(tokenCfg);

                    SwingUtilities.invokeLater(() -> {
                        initInFlight.set(false);
                        setCreationControlsEnabled(true);
                        ctx.activateClusterWorkspace(targetRoot, true);
                        ClusterTheme.copyToClipboard(token);
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Cluster successfully initialized!\n\nWorkspace: " + targetRoot + "\n\nHere is your Cluster Invite Token for co-hosts:\n" + token + "\n\n(Copied to your clipboard).",
                                "Cluster Initialized", JOptionPane.INFORMATION_MESSAGE);
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        initInFlight.set(false);
                        setCreationControlsEnabled(true);
                        adminNoteLabel.setText("Initialization error: " + ex.getMessage());
                        JOptionPane.showMessageDialog(ctx.frame, "Failed to initialize: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
                    });
                }
            });
        });

        btns.add(adminBackBtn);
        btns.add(adminInitBtn);
        footer.add(adminNoteLabel, BorderLayout.WEST);
        footer.add(btns, BorderLayout.EAST);

        p.add(title, BorderLayout.NORTH);
        p.add(content, BorderLayout.CENTER);
        p.add(footer, BorderLayout.SOUTH);
        return p;
    }

    private JPanel buildCohostJoinWizard() {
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

        cohostWorkspaceField = ClusterTheme.createDarkTextField("Cluster Storage Directory");
        cohostWorkspaceField.getDocument().addDocumentListener(new DocumentListener() {
            private void markEdited() {
                if (!updatingWorkspaceFieldProgrammatically) {
                    cohostWorkspaceCustomized = true;
                }
            }
            @Override public void insertUpdate(DocumentEvent e) { markEdited(); }
            @Override public void removeUpdate(DocumentEvent e) { markEdited(); }
            @Override public void changedUpdate(DocumentEvent e) { markEdited(); }
        });
        ModernButton browseBtn = new ModernButton("Browse...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        browseBtn.setPreferredSize(new Dimension(90, 36));
        browseBtn.addActionListener(e -> {
            Path initialDir = resolveStorageRootBase();
            JFileChooser chooser = new JFileChooser(Files.exists(initialDir) ? initialDir.toFile() : null);
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(ctx.frame) == JFileChooser.APPROVE_OPTION) {
                cohostWorkspaceCustomized = true;
                setTextProgrammatically(cohostWorkspaceField, chooser.getSelectedFile().getAbsolutePath());
            }
        });
        JLabel pathLbl = new JLabel("Storage Directory: ");
        pathLbl.setPreferredSize(new Dimension(160, 36));
        pathLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        pathRow.add(pathLbl, BorderLayout.WEST);
        pathRow.add(cohostWorkspaceField, BorderLayout.CENTER);
        pathRow.add(browseBtn, BorderLayout.EAST);

        cohostTokenField = new PlaceholderTextField("", "Paste your mc-cluster:// invite token here...");
        cohostTokenField.setFont(new Font("Consolas", Font.PLAIN, 12));
        cohostTokenField.setPreferredSize(new Dimension(0, 36));

        cohostFeedbackLabel = new JLabel("Paste your mc-cluster:// invite token provided by the admin (Paper server core auto-syncs on launch)");
        cohostFeedbackLabel.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        cohostFeedbackLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        cohostBucketField = ClusterTheme.createDarkTextField("B2 Bucket Name");
        cohostKeyIdField = ClusterTheme.createDarkTextField("B2 Application Key ID");
        cohostAppKeyField = ClusterTheme.createDarkTextField("B2 Application Key Secret");
        cohostHostField = ClusterTheme.createDarkTextFieldWithText(ClusterUtils.getHostName());

        cohostAdvancedPanel = new JPanel();
        cohostAdvancedPanel.setLayout(new BoxLayout(cohostAdvancedPanel, BoxLayout.Y_AXIS));
        cohostAdvancedPanel.setOpaque(false);
        cohostAdvancedPanel.setVisible(false);

        cohostAdvancedPanel.add(Box.createVerticalStrut(10));
        cohostAdvancedPanel.add(ClusterTheme.createLabeledRow("B2 Bucket Name:", cohostBucketField));
        cohostAdvancedPanel.add(Box.createVerticalStrut(10));
        cohostAdvancedPanel.add(ClusterTheme.createLabeledRow("Key ID:", cohostKeyIdField));
        cohostAdvancedPanel.add(Box.createVerticalStrut(10));
        cohostAdvancedPanel.add(ClusterTheme.createLabeledRow("Application Secret:", cohostAppKeyField));
        cohostAdvancedPanel.add(Box.createVerticalStrut(10));
        cohostAdvancedPanel.add(ClusterTheme.createLabeledRow("My Host Nickname:", cohostHostField));

        cohostToggleAdvancedBtn = new JButton("▶  Advanced Configuration (Manual B2 Credentials)");
        cohostToggleAdvancedBtn.setFont(new Font("Segoe UI", Font.BOLD, 12));
        cohostToggleAdvancedBtn.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        cohostToggleAdvancedBtn.setContentAreaFilled(false);
        cohostToggleAdvancedBtn.setBorderPainted(false);
        cohostToggleAdvancedBtn.setFocusPainted(false);
        cohostToggleAdvancedBtn.setCursor(new Cursor(Cursor.HAND_CURSOR));
        cohostToggleAdvancedBtn.setHorizontalAlignment(SwingConstants.LEFT);
        cohostToggleAdvancedBtn.addActionListener(e -> {
            boolean vis = !cohostAdvancedPanel.isVisible();
            cohostAdvancedPanel.setVisible(vis);
            cohostToggleAdvancedBtn.setText(vis ? "▼  Advanced Configuration (Manual B2 Credentials)" : "▶  Advanced Configuration (Manual B2 Credentials)");
            formCard.revalidate();
            formCard.repaint();
        });

        cohostConnectBtn = new ModernButton("Connect & Save", ClusterTheme.COLOR_BLUE, Color.WHITE, 13, 8);
        cohostConnectBtn.setPreferredSize(new Dimension(180, 40));

        ClusterTheme.addSimpleDocumentListener(cohostTokenField, () -> {
            String raw = cohostTokenField.getText().trim();
            if (raw.startsWith(ClusterToken.PREFIX)) {
                ClusterToken.ClusterConfig cfg = ClusterToken.decode(raw);
                if (cfg != null && cfg.bucket() != null && !cfg.bucket().isEmpty()) {
                    cohostBucketField.setText(cfg.bucket());
                    cohostKeyIdField.setText(cfg.keyId());
                    cohostAppKeyField.setText(cfg.appKey());
                    if (!cohostWorkspaceCustomized) {
                        setTextProgrammatically(cohostWorkspaceField, suggestNewWorkspacePath(cfg.bucket()).toString());
                    }
                    cohostTokenField.setForeground(ClusterTheme.COLOR_EMERALD);
                    cohostFeedbackLabel.setText("✔ Valid token decoded! Connected to bucket: " + cfg.bucket());
                    cohostFeedbackLabel.setForeground(ClusterTheme.COLOR_EMERALD);
                    cohostConnectBtn.setEnabled(true);
                    cohostConnectBtn.setBackgroundColor(ClusterTheme.COLOR_EMERALD);
                    cohostConnectBtn.setText("Connect & Join Cluster");
                    return;
                }
            }
            if (raw.isEmpty()) {
                cohostTokenField.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
                cohostFeedbackLabel.setText("Paste your mc-cluster:// invite token provided by the admin");
                cohostFeedbackLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
                cohostConnectBtn.setBackgroundColor(ClusterTheme.COLOR_BLUE);
                cohostConnectBtn.setText("Connect & Save");
            } else {
                cohostTokenField.setForeground(ClusterTheme.COLOR_ROSE);
                cohostFeedbackLabel.setText("✖ Invalid mc-cluster:// token format");
                cohostFeedbackLabel.setForeground(ClusterTheme.COLOR_ROSE);
                cohostConnectBtn.setBackgroundColor(ClusterTheme.COLOR_BLUE);
                cohostConnectBtn.setText("Connect & Save");
            }
        });

        formCard.add(pathRow);
        formCard.add(Box.createVerticalStrut(14));
        formCard.add(ClusterTheme.createLabeledRow("Cluster Invite Key:", cohostTokenField));
        formCard.add(Box.createVerticalStrut(4));

        JPanel feedbackRow = new JPanel(new BorderLayout(10, 0));
        feedbackRow.setOpaque(false);
        feedbackRow.add(Box.createHorizontalStrut(190), BorderLayout.WEST);
        feedbackRow.add(cohostFeedbackLabel, BorderLayout.CENTER);
        formCard.add(feedbackRow);

        formCard.add(Box.createVerticalStrut(16));
        formCard.add(cohostToggleAdvancedBtn);
        formCard.add(cohostAdvancedPanel);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footer.setOpaque(false);

        ModernButton backBtn = new ModernButton("Back", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 6);
        backBtn.addActionListener(e -> wizardCards.show(wizardContainer, "WIZARD_CHOICE"));

        cohostConnectBtn.addActionListener(e -> {
            String bucket = cohostBucketField.getText().trim();
            String keyId = cohostKeyIdField.getText().trim();
            String appKey = cohostAppKeyField.getText().trim();
            String hostName = cohostHostField != null ? cohostHostField.getText().trim() : "";
            String workspaceText = cohostWorkspaceField.getText().trim();

            if (bucket.isEmpty() || keyId.isEmpty() || appKey.isEmpty() || workspaceText.isEmpty()) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Please select a storage directory and enter your cluster details or paste a valid invite key.",
                        "Incomplete", JOptionPane.WARNING_MESSAGE);
                return;
            }

            Path targetRoot;
            try {
                targetRoot = Paths.get(workspaceText).toAbsolutePath().normalize();
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Invalid storage directory path:\n" + ex.getMessage(),
                        "Invalid Path", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!confirmTargetDirectorySafe(targetRoot)) {
                return;
            }

            int staleMinutes = 12;
            String bwLimit = "10M";
            String domain = null;
            String tokenVal = null;
            String rawToken = cohostTokenField != null ? cohostTokenField.getText().trim() : "";
            if (rawToken.startsWith(ClusterToken.PREFIX)) {
                ClusterToken.ClusterConfig decoded = ClusterToken.decode(rawToken);
                if (decoded != null && decoded.bucket() != null && !decoded.bucket().isEmpty()) {
                    if (decoded.staleMinutes() > 0) staleMinutes = decoded.staleMinutes();
                    if (decoded.bandwidthLimit() != null && !decoded.bandwidthLimit().isEmpty()) bwLimit = decoded.bandwidthLimit().trim();
                    if (decoded.domain() != null && !decoded.domain().isEmpty()) domain = decoded.domain().trim();
                    if (decoded.token() != null && !decoded.token().isEmpty()) tokenVal = decoded.token().trim();
                }
            }

            try {
                Files.createDirectories(targetRoot);
                saveInitialConfig(targetRoot, bucket, keyId, appKey, "6G", hostName, staleMinutes, bwLimit, domain, tokenVal);
                ctx.activateClusterWorkspace(targetRoot, true);
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Failed to save cluster configuration:\n" + ex.getMessage(),
                        "Save Error", JOptionPane.ERROR_MESSAGE);
            }
        });

        footer.add(backBtn);
        footer.add(cohostConnectBtn);

        p.add(title, BorderLayout.NORTH);
        p.add(formCard, BorderLayout.CENTER);
        p.add(footer, BorderLayout.SOUTH);
        return p;
    }

    private Path resolveStorageRootBase() {
        String storageRoot = ctx.clusterRegistry.getStorageRoot();
        if (storageRoot != null && !storageRoot.isBlank()) {
            return Paths.get(storageRoot).toAbsolutePath().normalize();
        }
        if (ctx.rootDir != null && isAppBinaryDirectory(ctx.rootDir) && ctx.rootDir.getParent() != null) {
            return ctx.rootDir.getParent().resolve("MinecraftClusters").toAbsolutePath().normalize();
        }
        return Paths.get(System.getProperty("user.home", "."), "MinecraftClusters").toAbsolutePath().normalize();
    }

    private Path suggestNewWorkspacePath(String preferredName) {
        Path base = resolveStorageRootBase();
        String slug = (preferredName == null ? "" : preferredName)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) {
            slug = "new-cluster";
        }
        Path candidate = base.resolve(slug);
        int suffix = 2;
        while (isWorkspaceOccupied(candidate)) {
            candidate = base.resolve(slug + "-" + suffix);
            suffix++;
        }
        return candidate;
    }

    private boolean isWorkspaceOccupied(Path dir) {
        if (dir == null) return false;
        Path normalized = dir.toAbsolutePath().normalize();
        for (ClusterRegistry.ClusterProfile cp : ctx.clusterRegistry.getClusters()) {
            if (cp.path != null && !cp.path.isBlank()
                    && Paths.get(cp.path).toAbsolutePath().normalize().equals(normalized)) {
                return true;
            }
        }
        return Files.exists(normalized.resolve("config.json")) || !ClusterUtils.isWorldEmpty(normalized);
    }

    private static boolean isAppBinaryDirectory(Path dir) {
        if (dir == null) return false;
        return Files.exists(dir.resolve("MinecraftCluster.jar"))
                || Files.exists(dir.resolve("ServerLauncher.jar"))
                || Files.exists(dir.resolve("MinecraftCluster.exe"));
    }

    private boolean confirmTargetDirectorySafe(Path targetRoot) {
        if (isAppBinaryDirectory(targetRoot)) {
            JOptionPane.showMessageDialog(ctx.frame,
                    "Cannot store cluster world files inside the application binary directory:\n" + targetRoot
                            + "\n\nPlease choose a dedicated cluster folder (for example inside " + resolveStorageRootBase() + ").",
                    "Unsafe Cluster Directory", JOptionPane.WARNING_MESSAGE);
            return false;
        }
        if (isWorkspaceOccupied(targetRoot)) {
            int choice = JOptionPane.showConfirmDialog(ctx.frame,
                    "An existing cluster or world directory already exists at:\n" + targetRoot
                            + "\n\nContinuing here may overwrite its configuration or server files. Continue anyway?",
                    "Existing Cluster Detected", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            return choice == JOptionPane.YES_OPTION;
        }
        return true;
    }

    private void saveInitialConfig(
            Path targetRoot,
            String bucket,
            String keyId,
            String appKey,
            String javaMem,
            String hostName,
            int staleMinutes,
            String bwLimit,
            String domain,
            String duckToken
    ) throws IOException {
        Path normalizedRoot = targetRoot.toAbsolutePath().normalize();
        String sanitizedKeyId = keyId != null ? keyId.trim().replaceAll("[^a-zA-Z0-9]", "") : "";
        String cleanBw = (bwLimit != null && !bwLimit.isBlank()) ? bwLimit.trim() : "10M";
        int effectiveStale = staleMinutes > 0 ? staleMinutes : 12;

        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"b2_bucket\": \"").append(ClusterUtils.escapeJsonString(bucket)).append("\",\n");
        sb.append("  \"b2_key_id\": \"").append(ClusterUtils.escapeJsonString(sanitizedKeyId)).append("\",\n");
        sb.append("  \"b2_application_key\": \"").append(ClusterUtils.escapeJsonString(appKey)).append("\",\n");
        if (hostName != null && !hostName.isBlank()) {
            sb.append("  \"host_name\": \"").append(ClusterUtils.escapeJsonString(hostName.trim())).append("\",\n");
        }
        sb.append("  \"java_memory\": \"").append(ClusterUtils.escapeJsonString(javaMem)).append("\",\n");
        sb.append("  \"stale_timeout_minutes\": ").append(effectiveStale).append(",\n");
        sb.append("  \"b2_bandwidth_limit\": \"").append(ClusterUtils.escapeJsonString(cleanBw)).append("\",\n");
        sb.append("  \"heartbeat_seconds\": 300,\n");
        sb.append("  \"save_interval_minutes\": 60");
        if (domain != null && !domain.isBlank()) {
            String cleanDomain = ClusterUtils.escapeJsonString(domain.trim());
            sb.append(",\n  \"domain\": \"").append(cleanDomain).append("\"");
            sb.append(",\n  \"server_address\": \"").append(cleanDomain).append("\"");
        }
        if (duckToken != null && !duckToken.isBlank()) {
            sb.append(",\n  \"token\": \"").append(ClusterUtils.escapeJsonString(duckToken.trim())).append("\"");
        }
        sb.append("\n}\n");
        ClusterUtils.writeConfigJsonAtomically(normalizedRoot, sb.toString());

        String existingId = null;
        for (ClusterRegistry.ClusterProfile cp : ctx.clusterRegistry.getClusters()) {
            if (cp.path != null && !cp.path.isBlank()
                    && Paths.get(cp.path).toAbsolutePath().normalize().equals(normalizedRoot)) {
                existingId = cp.id;
                break;
            }
        }
        String clusterId = existingId != null ? existingId : UUID.randomUUID().toString();
        ClusterRegistry.ClusterProfile profile = new ClusterRegistry.ClusterProfile(
                clusterId, bucket, normalizedRoot.toString(), bucket, domain != null ? domain.trim() : ""
        );
        ctx.clusterRegistry.registerCluster(profile);
        ctx.clusterRegistry.setActiveClusterId(profile.id);
        ctx.clusterRegistry.save();
    }
}
