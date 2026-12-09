package com.cluster.ui.component;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;

/** Undecorated indeterminate progress modal dialog used during pack export/import operations. */
public class ProgressModal {
    public final JDialog dialog;
    public final JLabel statusLabel;
    public final JProgressBar progressBar;

    public ProgressModal(JFrame parent, String title, String initialMsg, Color accentColor) {
        dialog = new JDialog(parent, title, false);
        dialog.setUndecorated(true);
        dialog.setSize(480, 150);
        dialog.setLocationRelativeTo(parent);

        JPanel panel = new JPanel(new BorderLayout(0, 14));
        panel.setBackground(ClusterTheme.COLOR_BG_CARD);
        panel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(ClusterTheme.COLOR_BORDER, 2),
                new EmptyBorder(22, 26, 22, 26)
        ));

        JLabel titleLbl = new JLabel(title);
        titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 15));
        titleLbl.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        statusLabel = new JLabel(initialMsg);
        statusLabel.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        statusLabel.setForeground(ClusterTheme.COLOR_TEXT_MUTED);

        progressBar = new JProgressBar();
        progressBar.setIndeterminate(true);
        progressBar.setPreferredSize(new Dimension(420, 8));
        progressBar.setForeground(accentColor != null ? accentColor : ClusterTheme.COLOR_AMBER);
        progressBar.setBackground(ClusterTheme.COLOR_BG_INPUT);
        progressBar.setBorderPainted(false);

        JPanel center = new JPanel(new GridLayout(2, 1, 0, 8));
        center.setOpaque(false);
        center.add(statusLabel);
        center.add(progressBar);

        panel.add(titleLbl, BorderLayout.NORTH);
        panel.add(center, BorderLayout.CENTER);

        dialog.setContentPane(panel);
    }

    public void showAsync() {
        SwingUtilities.invokeLater(() -> dialog.setVisible(true));
    }

    public void updateMessage(String msg) {
        SwingUtilities.invokeLater(() -> {
            String clean = msg.replace("[Starter Pack] ", "").replace("[Co-host Sync] ", "");
            if (clean.length() > 60) {
                clean = clean.substring(0, 57) + "...";
            }
            statusLabel.setText(clean);
        });
    }

    public void close() {
        SwingUtilities.invokeLater(() -> {
            dialog.setVisible(false);
            dialog.dispose();
        });
    }
}
