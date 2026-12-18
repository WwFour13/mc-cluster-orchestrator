package com.cluster.ui.dialog;

import com.cluster.cluster.ClusterRegistry;
import com.cluster.cluster.ClusterToken;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.component.PlaceholderTextField;

import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;

/**
 * Modal dialog prompting for and decoding an {@code mc-cluster://} invite token.
 */
public final class ClusterTokenDialog {

    private ClusterTokenDialog() {}

    public static void show(GuiContext ctx, Runnable onConfiguredCallback) {
        JDialog dialog = new JDialog(ctx.frame, "Connect Cluster (Invite Token)", true);
        dialog.setSize(540, 310);
        dialog.setLocationRelativeTo(ctx.frame);
        dialog.getContentPane().setBackground(ClusterTheme.COLOR_BG_DARK);
        dialog.setLayout(new BorderLayout(0, 16));
        ((JPanel) dialog.getContentPane()).setBorder(new EmptyBorder(20, 24, 20, 24));

        JLabel titleLbl = new JLabel("ENTER CLUSTER INVITE TOKEN");
        titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 15));
        titleLbl.setForeground(ClusterTheme.COLOR_AMBER);

        JLabel descLbl = new JLabel("<html>Paste the <code>mc-cluster://...</code> invite token provided by your cluster administrator to connect your cloud synchronization and join the shared world.</html>");
        descLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        descLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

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
        feedbackLbl.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btnPanel.setOpaque(false);

        ModernButton skipBtn = new ModernButton("Skip / Later", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 11, 6);
        ModernButton connectBtn = new ModernButton("Connect & Finish", ClusterTheme.COLOR_AMBER, Color.WHITE, 12, 8);
        connectBtn.setEnabled(false);

        final ClusterToken.ClusterConfig[] parsedHolder = new ClusterToken.ClusterConfig[1];

        ClusterTheme.addSimpleDocumentListener(tokenInput, () -> {
            String raw = tokenInput.getText().trim();
            if (raw.startsWith(ClusterToken.PREFIX)) {
                ClusterToken.ClusterConfig cfg = ClusterToken.decode(raw);
                if (cfg != null && cfg.bucket() != null && !cfg.bucket().isEmpty()) {
                    parsedHolder[0] = cfg;
                    feedbackLbl.setText("✔ Valid token for cluster bucket: " + cfg.bucket());
                    feedbackLbl.setForeground(ClusterTheme.COLOR_EMERALD);
                    connectBtn.setEnabled(true);
                    connectBtn.setBackgroundColor(ClusterTheme.COLOR_EMERALD);
                    return;
                }
            }
            parsedHolder[0] = null;
            feedbackLbl.setText(raw.isEmpty() ? "Waiting for valid invite token..." : "✖ Invalid mc-cluster:// token format");
            feedbackLbl.setForeground(raw.isEmpty() ? ClusterTheme.COLOR_TEXT_MUTED : ClusterTheme.COLOR_ROSE);
            connectBtn.setEnabled(false);
            connectBtn.setBackgroundColor(ClusterTheme.COLOR_AMBER);
        });

        connectBtn.addActionListener(e -> {
            ClusterToken.ClusterConfig cfg = parsedHolder[0];
            if (cfg != null) {
                ctx.saveConfigFromToken(cfg);
                dialog.dispose();
                onConfiguredCallback.run();
                notifyConfigured(ctx, cfg);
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

    public static void notifyConfigured(GuiContext ctx, ClusterToken.ClusterConfig cfg) {
        ClusterRegistry.ClusterProfile active = ctx.clusterRegistry.getActiveCluster();
        String addr = (cfg.domain() != null && !cfg.domain().isEmpty())
                ? (cfg.domain().contains(".") ? cfg.domain() : cfg.domain() + ".duckdns.org")
                : "";
        if (active != null) {
            active.bucket = cfg.bucket();
            active.name = cfg.bucket().replace("-", " ");
            if (!addr.isEmpty()) {
                active.serverAddress = addr;
            }
            ctx.clusterRegistry.registerCluster(active);
        } else if (ctx.rootDir != null) {
            String clusterId = cfg.bucket().toLowerCase().replaceAll("[^a-z0-9_-]", "-");
            if (clusterId.isEmpty()) clusterId = "cluster-" + System.currentTimeMillis();
            ClusterRegistry.ClusterProfile profile = new ClusterRegistry.ClusterProfile(
                    clusterId,
                    cfg.bucket().replace("-", " "),
                    ctx.rootDir.toAbsolutePath().normalize().toString(),
                    cfg.bucket(),
                    addr
            );
            ctx.clusterRegistry.registerCluster(profile);
        }
        ctx.refreshClusterSelectorItems();
        ctx.updatePrimaryButtonState();
        ctx.invalidateCloudCache();
        ctx.refreshCloudLockStatus(true);
        ctx.loadSettingsIntoFields();
        ctx.appendConsoleLog("[Config] Cluster credentials successfully linked. Egress & collision guards active.");
        JOptionPane.showMessageDialog(ctx.frame,
                "Cluster credentials successfully configured!\n\n" +
                "Bucket: " + cfg.bucket() + "\n" +
                "Cloud synchronization and anti-collision guards are now active.",
                "Cluster Configured", JOptionPane.INFORMATION_MESSAGE);
    }
}
