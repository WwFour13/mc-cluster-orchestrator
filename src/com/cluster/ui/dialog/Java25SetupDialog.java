package com.cluster.ui.dialog;

import com.cluster.app.LauncherApp;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.ui.component.ModernCard;
import com.cluster.util.ClusterUtils;

import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;

/**
 * Checks for a Java 25+ runtime and guides users through Temurin 25 LTS installation or relaunch.
 */
public final class Java25SetupDialog {

    private Java25SetupDialog() {}

    public static void checkJava25OnStartup(GuiContext ctx) {
        ctx.workerPool.submit(() -> {
            String found = ClusterUtils.resolveJava25Binary();
            ctx.cachedJava25Bin = found;
            SwingUtilities.invokeLater(() -> {
                if (found == null) {
                    ctx.setJava25BannerVisible(true);
                    ctx.updatePrimaryButtonState();
                    show(ctx);
                } else {
                    ctx.setJava25BannerVisible(false);
                    ctx.updatePrimaryButtonState();
                }
            });
        });
    }

    public static void recheckJava25(GuiContext ctx, boolean showMessage) {
        ctx.workerPool.submit(() -> {
            String found = ClusterUtils.resolveJava25Binary();
            ctx.cachedJava25Bin = found;
            SwingUtilities.invokeLater(() -> {
                if (found != null) {
                    ctx.setJava25BannerVisible(false);
                    ctx.updatePrimaryButtonState();
                    if (showMessage) {
                        if (Runtime.version().feature() < 25) {
                            int choice = JOptionPane.showConfirmDialog(ctx.frame,
                                    "✔ Java 25 LTS detected successfully!\n" +
                                    "Binary: " + found + "\n\n" +
                                    "Would you like to restart the launcher now to run natively under Java 25?",
                                    "Java 25 Verified — Restart Recommended",
                                    JOptionPane.YES_NO_OPTION,
                                    JOptionPane.QUESTION_MESSAGE);
                            if (choice == JOptionPane.YES_OPTION) {
                                LauncherApp.relaunchWithJava(found);
                            }
                        } else {
                            JOptionPane.showMessageDialog(ctx.frame,
                                    "✔ Java 25 LTS detected successfully!\nPath: " + found + "\n\nServer hosting is now fully unlocked.",
                                    "Java 25 Verified", JOptionPane.INFORMATION_MESSAGE);
                        }
                    }
                } else {
                    ctx.setJava25BannerVisible(true);
                    ctx.updatePrimaryButtonState();
                    if (showMessage) {
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Java 25 has not been detected yet.\nIf you just installed it, please wait a moment for the installer to finish, or restart the launcher.",
                                "Not Detected Yet", JOptionPane.WARNING_MESSAGE);
                    }
                }
            });
        });
    }

    public static void show(GuiContext ctx) {
        JDialog dialog = new JDialog(ctx.frame, "Java 25 LTS Runtime Required", false);
        dialog.setSize(580, 390);
        dialog.setLocationRelativeTo(ctx.frame);
        dialog.getContentPane().setBackground(ClusterTheme.COLOR_BG_DARK);
        dialog.setLayout(new BorderLayout(0, 16));
        ((JPanel) dialog.getContentPane()).setBorder(new EmptyBorder(22, 26, 22, 26));

        // Header
        JPanel headerPanel = new JPanel(new GridLayout(2, 1, 0, 6));
        headerPanel.setOpaque(false);
        JLabel titleLbl = new JLabel("JAVA 25 LTS REQUIRED TO HOST");
        titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 16));
        titleLbl.setForeground(ClusterTheme.COLOR_AMBER);

        int currentVer = Runtime.version().feature();
        JLabel descLbl = new JLabel(String.format(
                "<html>PaperMC 26.3 mandates <b>Java 25 or above</b> to launch the Minecraft server engine.<br>" +
                "Your current launcher runtime is <b>Java %d</b>.<br><br>" +
                "Choose one of the options below to install Eclipse Adoptium Temurin 25 LTS:</html>",
                currentVer));
        descLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        descLbl.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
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
        opt1Lbl.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        ModernButton wingetBtn = new ModernButton("Install via Terminal", ClusterTheme.COLOR_BLUE, Color.WHITE, 12, 6);
        wingetBtn.setPreferredSize(new Dimension(175, 34));
        wingetBtn.addActionListener(e -> launchWingetJava25Install(ctx));
        opt1.add(opt1Lbl, BorderLayout.CENTER);
        opt1.add(wingetBtn, BorderLayout.EAST);

        // Option 2: Browser Download Page
        JPanel opt2 = new JPanel(new BorderLayout(10, 0));
        opt2.setOpaque(false);
        JLabel opt2Lbl = new JLabel("<html><b>2. Manual Web Download:</b><br><font color='#9ca3af'>Open the official Eclipse Adoptium Temurin 25 releases portal in your browser.</font></html>");
        opt2Lbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        opt2Lbl.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);

        ModernButton webBtn = new ModernButton("Open Download Page", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 12, 6);
        webBtn.setPreferredSize(new Dimension(175, 34));
        webBtn.addActionListener(e -> ClusterTheme.openWebUrl("https://adoptium.net/temurin/releases/?version=25", ctx::appendConsoleLog));
        opt2.add(opt2Lbl, BorderLayout.CENTER);
        opt2.add(webBtn, BorderLayout.EAST);

        optionsCard.add(opt1);
        optionsCard.add(opt2);

        // Footer buttons
        JPanel footerPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footerPanel.setOpaque(false);

        ModernButton recheckBtn = new ModernButton("⟳  Check Again", ClusterTheme.COLOR_EMERALD, Color.WHITE, 11, 6);
        recheckBtn.setPreferredSize(new Dimension(120, 34));
        recheckBtn.addActionListener(e -> {
            String found = ClusterUtils.resolveJava25Binary();
            if (found != null) {
                ctx.cachedJava25Bin = found;
                ctx.setJava25BannerVisible(false);
                ctx.updatePrimaryButtonState();
                dialog.dispose();
                if (Runtime.version().feature() < 25) {
                    int choice = JOptionPane.showConfirmDialog(ctx.frame,
                            "✔ Java 25 LTS detected successfully!\n" +
                            "Binary: " + found + "\n\n" +
                            "Would you like to restart the launcher now to run natively under Java 25?",
                            "Java 25 Verified — Restart Recommended",
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.QUESTION_MESSAGE);
                    if (choice == JOptionPane.YES_OPTION) {
                        LauncherApp.relaunchWithJava(found);
                    }
                } else {
                    JOptionPane.showMessageDialog(ctx.frame,
                            "✔ Java 25 LTS detected successfully!\nPath: " + found + "\n\nServer hosting is now fully unlocked.",
                            "Java 25 Verified", JOptionPane.INFORMATION_MESSAGE);
                }
            } else {
                JOptionPane.showMessageDialog(dialog,
                        "Java 25 has not been detected yet.\nIf you just installed it, please wait a moment for the installer to finish, or restart the launcher.",
                        "Not Detected Yet", JOptionPane.WARNING_MESSAGE);
            }
        });

        ModernButton dismissBtn = new ModernButton("Continue to Launcher", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 11, 6);
        dismissBtn.setPreferredSize(new Dimension(150, 34));
        dismissBtn.addActionListener(e -> dialog.dispose());

        footerPanel.add(dismissBtn);
        footerPanel.add(recheckBtn);

        dialog.add(headerPanel, BorderLayout.NORTH);
        dialog.add(optionsCard, BorderLayout.CENTER);
        dialog.add(footerPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    private static void launchWingetJava25Install(GuiContext ctx) {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        if (!isWindows) {
            ClusterTheme.openWebUrl("https://adoptium.net/temurin/releases/?version=25", ctx::appendConsoleLog);
            return;
        }

        try {
            Process check = new ProcessBuilder("where", "winget").start();
            if (check.waitFor() != 0) {
                JOptionPane.showMessageDialog(ctx.frame,
                        "The 'winget' package manager was not found on your system.\nOpening the Adoptium web portal instead.",
                        "Winget Missing", JOptionPane.INFORMATION_MESSAGE);
                ClusterTheme.openWebUrl("https://adoptium.net/temurin/releases/?version=25", ctx::appendConsoleLog);
                return;
            }

            String batchCommands = "echo ======================================================== && " +
                    "echo [MC Cluster] Installing Eclipse Adoptium Temurin 25 LTS... && " +
                    "echo ======================================================== && " +
                    "winget install EclipseAdoptium.Temurin.25.JRE --accept-source-agreements --accept-package-agreements && " +
                    "echo. && echo [SUCCESS] Java 25 installed! Return to the launcher and click 'Check Again'. && pause";
            new ProcessBuilder("cmd.exe", "/c", "start", "Installing Eclipse Adoptium Temurin 25 LTS", "cmd.exe", "/k", batchCommands).start();
            ctx.appendConsoleLog("[Java 25 Setup] Terminal installer initiated via winget.");
        } catch (Exception ex) {
            ctx.appendConsoleLog("[ERROR] Failed to launch winget: " + ex.getMessage());
            ClusterTheme.openWebUrl("https://adoptium.net/temurin/releases/?version=25", ctx::appendConsoleLog);
        }
    }
}
