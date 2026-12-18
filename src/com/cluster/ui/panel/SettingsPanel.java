package com.cluster.ui.panel;

import com.cluster.cluster.ClusterToken;
import com.cluster.server.PlayitService;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.component.ModernCard;
import com.cluster.ui.component.PlaceholderTextField;
import com.cluster.util.ClusterUtils;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Settings configuration tab allowing local path, invite token, B2 key, and timing overrides.
 */
public final class SettingsPanel {

    private final GuiContext ctx;
    private final Runnable onSettingsSavedCallback;

    private JTextField settingsStorageField;
    private PlaceholderTextField settingsTokenField;
    private JLabel settingsTokenFeedbackLbl;
    private JTextField settingsBucketField;
    private JTextField settingsKeyIdField;
    private JTextField settingsAppKeyField;
    private JTextField settingsBwLimitField;
    private JSpinner settingsHeartbeatSpinner;
    private JSpinner settingsAutosaveSpinner;
    private boolean updatingFieldsProgrammatically = false;
    private boolean tokenEditedByUser = false;
    private final JPanel rootPanel;

    public SettingsPanel(GuiContext ctx, Runnable onSettingsSavedCallback) {
        this.ctx = ctx;
        this.onSettingsSavedCallback = onSettingsSavedCallback;
        this.rootPanel = buildSettingsTab();
    }

    public JPanel getPanel() {
        return rootPanel;
    }

    public void setDisplayedInviteTokenIfUnfocused(String token) {
        if (settingsTokenField != null && !settingsTokenField.hasFocus()) {
            updatingFieldsProgrammatically = true;
            try {
                settingsTokenField.setText(token);
            } finally {
                updatingFieldsProgrammatically = false;
            }
        }
    }

    private JPanel buildSettingsTab() {
        JPanel panel = new JPanel(new BorderLayout(0, 16));
        panel.setBackground(ClusterTheme.COLOR_BG_DARK);
        panel.setBorder(new EmptyBorder(20, 30, 20, 30));

        JPanel header = new JPanel(new GridLayout(2, 1, 0, 4));
        header.setOpaque(false);
        JLabel title = new JLabel("Cluster Settings & Configuration");
        title.setFont(new Font("Segoe UI", Font.BOLD, 18));
        title.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        JLabel sub = new JLabel("Adjust local storage pathways, Backblaze B2 credentials, and sync throttle limits.");
        sub.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        sub.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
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

        settingsStorageField = ClusterTheme.createDarkTextFieldWithText(ctx.rootDir.toString());
        settingsStorageField.setPreferredSize(new Dimension(0, 36));
        settingsStorageField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        ModernButton browseBtn = new ModernButton("Browse...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        browseBtn.setPreferredSize(new Dimension(90, 36));
        browseBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser(ctx.rootDir.toFile());
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (chooser.showOpenDialog(ctx.frame) == JFileChooser.APPROVE_OPTION) {
                settingsStorageField.setText(chooser.getSelectedFile().getAbsolutePath());
            }
        });

        JLabel pathLbl = new JLabel("Storage Directory:");
        pathLbl.setPreferredSize(new Dimension(180, 36));
        pathLbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        pathLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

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

        ModernButton copyTokenBtn = new ModernButton("Copy", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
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
        settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        ClusterTheme.addSimpleDocumentListener(settingsTokenField, () -> {
            if (updatingFieldsProgrammatically) return;
            tokenEditedByUser = true;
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
                    settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_EMERALD);
                    return;
                }
            }
            if (raw.isEmpty()) {
                settingsTokenFeedbackLbl.setText("Paste an mc-cluster:// invite token to configure cluster credentials");
                settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
            } else {
                settingsTokenFeedbackLbl.setText("✖ Invalid mc-cluster:// token format");
                settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_ROSE);
            }
        });

        settingsBucketField = ClusterTheme.createDarkTextField("e.g. my-minecraft-cluster");
        settingsKeyIdField = ClusterTheme.createDarkTextField("e.g. 004a1b2c3d4e5f00000000001");
        settingsAppKeyField = ClusterTheme.createDarkTextField("e.g. K004xxxxxxxxxxxxxxxxxxxxxxxxx");
        settingsBwLimitField = ClusterTheme.createDarkTextField("e.g. 10M (optional)");

        JPanel timingRow = new JPanel(new GridLayout(1, 2, 20, 0));
        timingRow.setOpaque(false);
        timingRow.setPreferredSize(new Dimension(0, 36));
        timingRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        JPanel hbBlock = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        hbBlock.setOpaque(false);
        JLabel hbLbl = new JLabel("Heartbeat Interval (sec):");
        hbLbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        hbLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        hbBlock.add(hbLbl);
        settingsHeartbeatSpinner = new JSpinner(new SpinnerNumberModel(300, 30, 600, 10));
        ClusterTheme.styleDarkSpinner(settingsHeartbeatSpinner, 85, 32);
        hbBlock.add(settingsHeartbeatSpinner);

        JPanel asBlock = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        asBlock.setOpaque(false);
        JLabel asLbl = new JLabel("Autosave Snapshot (min):");
        asLbl.setFont(new Font("Segoe UI", Font.BOLD, 12));
        asLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
        asBlock.add(asLbl);
        settingsAutosaveSpinner = new JSpinner(new SpinnerNumberModel(15, 5, 120, 5));
        ClusterTheme.styleDarkSpinner(settingsAutosaveSpinner, 85, 32);
        asBlock.add(settingsAutosaveSpinner);

        timingRow.add(hbBlock);
        timingRow.add(asBlock);

        JPanel advancedPanel = new JPanel();
        advancedPanel.setLayout(new BoxLayout(advancedPanel, BoxLayout.Y_AXIS));
        advancedPanel.setOpaque(false);
        advancedPanel.setVisible(false);

        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("Backblaze Bucket:", settingsBucketField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("Application Key ID:", settingsKeyIdField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("Application Key Secret:", settingsAppKeyField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(ClusterTheme.createLabeledRow("Upload Bandwidth Limit:", settingsBwLimitField));
        advancedPanel.add(Box.createVerticalStrut(10));
        advancedPanel.add(timingRow);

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

        formCard.add(pathRow);
        formCard.add(Box.createVerticalStrut(14));
        formCard.add(ClusterTheme.createLabeledRow("Cluster Invite Key:", tokenRow));
        formCard.add(Box.createVerticalStrut(4));

        JPanel feedbackRow = new JPanel(new BorderLayout(10, 0));
        feedbackRow.setOpaque(false);
        feedbackRow.add(Box.createHorizontalStrut(190), BorderLayout.WEST);
        feedbackRow.add(settingsTokenFeedbackLbl, BorderLayout.CENTER);
        formCard.add(feedbackRow);

        formCard.add(Box.createVerticalStrut(16));
        formCard.add(toggleAdvancedBtn);
        formCard.add(advancedPanel);

        loadSettingsIntoFields();

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footer.setOpaque(false);

        ModernButton saveBtn = new ModernButton("Save Configuration", ClusterTheme.COLOR_EMERALD, java.awt.Color.WHITE, 13, 8);
        saveBtn.setPreferredSize(new Dimension(180, 40));
        saveBtn.addActionListener(e -> saveSettingsFromFieldsInternal(true));

        footer.add(saveBtn);

        JPanel contentWrap = new JPanel(new BorderLayout());
        contentWrap.setOpaque(false);
        contentWrap.add(formCard, BorderLayout.NORTH);

        panel.add(header, BorderLayout.NORTH);
        panel.add(contentWrap, BorderLayout.CENTER);
        panel.add(footer, BorderLayout.SOUTH);
        return panel;
    }

    private void clearSettingsFields() {
        updatingFieldsProgrammatically = true;
        try {
            if (settingsBucketField != null) settingsBucketField.setText("");
            if (settingsKeyIdField != null) settingsKeyIdField.setText("");
            if (settingsAppKeyField != null) settingsAppKeyField.setText("");
            if (settingsBwLimitField != null) settingsBwLimitField.setText("");
            if (settingsTokenField != null && !settingsTokenField.hasFocus()) settingsTokenField.setText("");
            if (settingsTokenFeedbackLbl != null) {
                settingsTokenFeedbackLbl.setText("Paste an mc-cluster:// invite token to configure cluster credentials");
                settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
            }
            tokenEditedByUser = false;
        } finally {
            updatingFieldsProgrammatically = false;
        }
    }

    public void loadSettingsIntoFields() {
        updatingFieldsProgrammatically = true;
        try {
            if (settingsStorageField != null && ctx.rootDir != null) {
                settingsStorageField.setText(ctx.rootDir.toString());
            }
            Path cfg = ctx.rootDir.resolve("config.json");
            if (!Files.exists(cfg)) {
                clearSettingsFields();
                return;
            }
            String json = Files.readString(cfg);
            String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
            String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
            String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
            String bw = ClusterUtils.extractJsonString(json, "b2_bandwidth_limit");

            settingsBucketField.setText(bucket != null ? bucket : "");
            settingsKeyIdField.setText(keyId != null ? keyId : "");
            settingsAppKeyField.setText(appKey != null ? appKey : "");
            settingsBwLimitField.setText(bw != null ? bw : "");

            settingsHeartbeatSpinner.setValue(ClusterUtils.extractJsonInt(json, "heartbeat_seconds", 300));
            settingsAutosaveSpinner.setValue(ClusterUtils.extractJsonInt(json, "save_interval_minutes", 60));

            if (bucket != null && keyId != null && appKey != null && !bucket.isEmpty() && !keyId.isEmpty() && !appKey.isEmpty()) {
                String domain = ClusterUtils.extractJsonString(json, "domain");
                String tokenVal = ClusterUtils.extractJsonString(json, "token");
                int stale = ClusterUtils.extractJsonInt(json, "stale_timeout_minutes", 12);
                ClusterToken.ClusterConfig config = new ClusterToken.ClusterConfig(bucket, keyId, appKey, stale, bw, domain, tokenVal);
                String tokenStr = ClusterToken.encode(config);
                if (settingsTokenField != null && !settingsTokenField.hasFocus()) {
                    settingsTokenField.setText(tokenStr);
                }
                if (settingsTokenFeedbackLbl != null && !settingsTokenField.hasFocus()) {
                    settingsTokenFeedbackLbl.setText("✔ Active cluster token generated from configuration");
                    settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_EMERALD);
                }
            } else {
                if (settingsTokenField != null && !settingsTokenField.hasFocus()) {
                    settingsTokenField.setText("");
                }
                if (settingsTokenFeedbackLbl != null) {
                    settingsTokenFeedbackLbl.setText("Paste an mc-cluster:// invite token to configure cluster credentials");
                    settingsTokenFeedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);
                }
            }
            tokenEditedByUser = false;
        } catch (Exception ignored) {
        } finally {
            updatingFieldsProgrammatically = false;
        }
    }

    public void saveSettingsFromFieldsInternal(boolean showConfirmation) {
        if (ctx.isServerRunning || ctx.isServerStopping || ctx.emergencyPushInProgress.get()) {
            if (showConfirmation) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "Cannot modify cluster configuration while a server session or push is active.",
                        "Settings Locked", JOptionPane.WARNING_MESSAGE);
            }
            return;
        }
        try {
            Path targetRoot = ctx.rootDir;
            if (settingsStorageField != null) {
                String enteredDir = settingsStorageField.getText().trim();
                if (!enteredDir.isEmpty()) {
                    Path candidateRoot = java.nio.file.Paths.get(enteredDir).toAbsolutePath().normalize();
                    if (!candidateRoot.equals(ctx.rootDir.toAbsolutePath().normalize())) {
                        if (!Files.isDirectory(candidateRoot)) {
                            if (showConfirmation) {
                                JOptionPane.showMessageDialog(ctx.frame,
                                        "Selected storage directory does not exist:\n" + candidateRoot,
                                        "Invalid Directory", JOptionPane.WARNING_MESSAGE);
                            }
                            return;
                        }
                        targetRoot = candidateRoot;
                    }
                }
            }
            final Path finalRoot = targetRoot;
            Path cfg = finalRoot.resolve("config.json");
            String domain = "";
            String token = "";
            String endpoint = "";
            String hostName = "";
            String serverJar = "bin/core.dat";
            String sAddr = "";
            int staleMinutes = 12;
            if (Files.exists(cfg)) {
                String oldJson = Files.readString(cfg);
                domain = ClusterUtils.extractJsonString(oldJson, "domain");
                token = ClusterUtils.extractJsonString(oldJson, "token");
                endpoint = ClusterUtils.extractJsonString(oldJson, "b2_endpoint");
                hostName = ClusterUtils.extractJsonString(oldJson, "host_name");
                serverJar = ClusterUtils.extractJsonString(oldJson, "server_jar");
                if (serverJar == null || serverJar.isEmpty()) serverJar = "bin/core.dat";
                sAddr = ClusterUtils.extractJsonString(oldJson, "server_address");
                staleMinutes = ClusterUtils.extractJsonInt(oldJson, "stale_timeout_minutes", 12);
            }
            if (tokenEditedByUser && settingsTokenField != null) {
                String tokenInput = settingsTokenField.getText().trim();
                if (tokenInput.startsWith(ClusterToken.PREFIX)) {
                    ClusterToken.ClusterConfig cfgFromToken = ClusterToken.decode(tokenInput);
                    if (cfgFromToken != null && cfgFromToken.bucket() != null && !cfgFromToken.bucket().isEmpty()) {
                        updatingFieldsProgrammatically = true;
                        try {
                            settingsBucketField.setText(cfgFromToken.bucket());
                            settingsKeyIdField.setText(cfgFromToken.keyId());
                            settingsAppKeyField.setText(cfgFromToken.appKey());
                            if (cfgFromToken.bandwidthLimit() != null && !cfgFromToken.bandwidthLimit().isEmpty()) {
                                settingsBwLimitField.setText(cfgFromToken.bandwidthLimit());
                            }
                        } finally {
                            updatingFieldsProgrammatically = false;
                        }
                        if (cfgFromToken.staleMinutes() > 0) {
                            staleMinutes = cfgFromToken.staleMinutes();
                        }
                        if (cfgFromToken.domain() != null && !cfgFromToken.domain().isEmpty()) {
                            domain = cfgFromToken.domain().trim();
                            sAddr = cfgFromToken.domain().trim();
                        }
                        if (cfgFromToken.token() != null && !cfgFromToken.token().isEmpty()) {
                            token = cfgFromToken.token().trim();
                        }
                    }
                }
            }
            if ((domain == null || domain.isEmpty()) && sAddr != null && !sAddr.isEmpty()) {
                domain = sAddr.trim();
            }
            StringBuilder sb = new StringBuilder("{\n");
            sb.append("  \"server_jar\": \"").append(ClusterUtils.escapeJsonString(serverJar)).append("\",\n");
            if (sAddr != null && !sAddr.isEmpty()) {
                sb.append("  \"server_address\": \"").append(ClusterUtils.escapeJsonString(sAddr.trim())).append("\",\n");
            }
            sb.append("  \"b2_bucket\": \"").append(ClusterUtils.escapeJsonString(settingsBucketField.getText().trim())).append("\",\n");
            sb.append("  \"b2_key_id\": \"").append(ClusterUtils.escapeJsonString(settingsKeyIdField.getText().trim().replaceAll("[^a-zA-Z0-9]", ""))).append("\",\n");
            sb.append("  \"b2_application_key\": \"").append(ClusterUtils.escapeJsonString(settingsAppKeyField.getText().trim())).append("\",\n");
            if (endpoint != null && !endpoint.isEmpty()) {
                sb.append("  \"b2_endpoint\": \"").append(ClusterUtils.escapeJsonString(endpoint.trim())).append("\",\n");
            }
            if (hostName != null && !hostName.isEmpty()) {
                sb.append("  \"host_name\": \"").append(ClusterUtils.escapeJsonString(hostName.trim())).append("\",\n");
            }
            sb.append("  \"java_memory\": \"").append(ctx.ramGbSupplier.getAsInt()).append("G\",\n");
            sb.append("  \"stale_timeout_minutes\": ").append(staleMinutes > 0 ? staleMinutes : 12).append(",\n");
            sb.append("  \"b2_bandwidth_limit\": \"").append(ClusterUtils.escapeJsonString(settingsBwLimitField.getText().trim())).append("\",\n");
            sb.append("  \"heartbeat_seconds\": ").append(settingsHeartbeatSpinner.getValue()).append(",\n");
            sb.append("  \"save_interval_minutes\": ").append(settingsAutosaveSpinner.getValue());
            if (domain != null && !domain.isEmpty()) {
                sb.append(",\n  \"domain\": \"").append(ClusterUtils.escapeJsonString(domain)).append("\"");
            }
            if (token != null && !token.isEmpty()) {
                sb.append(",\n  \"token\": \"").append(ClusterUtils.escapeJsonString(token)).append("\"");
            }
            sb.append("\n}\n");
            ClusterUtils.writeConfigJsonAtomically(finalRoot, sb.toString());
            if (sAddr == null || sAddr.isEmpty()) {
                ctx.workerPool.submit(() -> {
                    String resolved = PlayitService.resolvePlayitAddressFromToml(finalRoot);
                    if (resolved != null && !resolved.isBlank()) {
                        ClusterUtils.saveServerAddressToConfig(finalRoot, resolved);
                        if (finalRoot.equals(ctx.rootDir)) {
                            SwingUtilities.invokeLater(() -> ctx.ipAddressSetter.accept(resolved));
                        }
                    }
                });
            }
            tokenEditedByUser = false;
            if (!finalRoot.equals(ctx.rootDir)) {
                ctx.activateClusterWorkspace(finalRoot, true);
            } else {
                loadSettingsIntoFields();
                ctx.updatePrimaryButtonState();
                ctx.invalidateCloudCache();
                ctx.refreshCloudLockStatus(true);
            }
            if (onSettingsSavedCallback != null) {
                onSettingsSavedCallback.run();
            }
            if (showConfirmation) {
                JOptionPane.showMessageDialog(ctx.frame, "Configuration successfully saved!", "Settings Saved", JOptionPane.INFORMATION_MESSAGE);
            }
        } catch (Exception ex) {
            if (showConfirmation) {
                JOptionPane.showMessageDialog(ctx.frame, "Failed to save settings: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
            }
        }
    }
}
