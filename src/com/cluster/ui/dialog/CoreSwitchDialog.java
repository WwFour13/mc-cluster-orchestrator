package com.cluster.ui.dialog;

import com.cluster.app.ServerKiller;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.server.PaperDownloader;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ModernButton;
import com.cluster.util.ClusterUtils;

import javax.swing.ButtonGroup;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Administrative modal dialog for switching or upgrading the pinned Minecraft server core
 * (official PaperMC Fill v3 build or custom JAR) under a verified maintenance cloud lock.
 */
public final class CoreSwitchDialog {

    private CoreSwitchDialog() {}

    public static void show(GuiContext ctx, ModernButton triggerBtn) {
        if (ctx.isServerRunning) {
            JOptionPane.showMessageDialog(ctx.frame,
                    "Stop the running Minecraft server before switching or updating bin/core.dat.",
                    "Server Active", JOptionPane.WARNING_MESSAGE);
            return;
        }

        JDialog dialog = new JDialog(ctx.frame, "Update / Switch Server Core (PaperMC / Custom JAR)", true);
        dialog.setSize(520, 320);
        dialog.setLocationRelativeTo(ctx.frame);
        dialog.getContentPane().setBackground(ClusterTheme.COLOR_BG_DARK);
        dialog.setLayout(new BorderLayout(12, 12));
        ((JPanel) dialog.getContentPane()).setBorder(new EmptyBorder(18, 22, 18, 22));

        PaperDownloader.CoreMetadata currentMeta = PaperDownloader.resolveEffectiveCoreMetadata(ctx.rootDir);
        String currentDesc = currentMeta != null
                ? ("Current local core: " + (currentMeta.isOfficialPaper()
                        ? "Paper " + currentMeta.mcVersion() + " Build #" + currentMeta.paperBuild()
                        : "Custom JAR (" + currentMeta.mcVersion() + ")"))
                : "Current local core: Missing (not yet installed)";

        JLabel headerLbl = new JLabel("<html><b>" + currentDesc + "</b><br/>Choose a new PaperMC version (latest build) or browse a custom server JAR.</html>");
        headerLbl.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        headerLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));

        JRadioButton paperRadio = new JRadioButton("Official PaperMC Build (PaperMC Fill v3 API - Recommended)", true);
        paperRadio.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        paperRadio.setOpaque(false);

        JComboBox<String> verCombo = new JComboBox<>(PaperDownloader.SUPPORTED_VERSIONS);
        ClusterTheme.styleDarkComboBox(verCombo);
        if (currentMeta != null && currentMeta.mcVersion() != null && !currentMeta.mcVersion().isEmpty()) {
            verCombo.setSelectedItem(currentMeta.mcVersion());
        }
        ctx.workerPool.submit(() -> {
            List<String> versions = PaperDownloader.fetchAvailableVersions();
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
        customRadio.setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        customRadio.setOpaque(false);

        ButtonGroup grp = new ButtonGroup();
        grp.add(paperRadio);
        grp.add(customRadio);

        JPanel jarRow = new JPanel(new BorderLayout(8, 0));
        jarRow.setOpaque(false);
        JTextField jarPathField = ClusterTheme.createDarkTextField("Select .jar file...");
        ModernButton browseJarBtn = new ModernButton("Browse...", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_PRIMARY, 11, 6);
        browseJarBtn.addActionListener(ev -> {
            JFileChooser fc = new JFileChooser(ctx.rootDir.toFile());
            fc.setFileFilter(new FileNameExtensionFilter("Server JAR Files (*.jar)", "jar"));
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
        ModernButton cancelBtn = new ModernButton("Cancel", ClusterTheme.COLOR_BG_CARD, ClusterTheme.COLOR_TEXT_MUTED, 12, 6);
        cancelBtn.addActionListener(ev -> dialog.dispose());
        ModernButton applyBtn = new ModernButton("UPDATE & PUBLISH CORE", ClusterTheme.COLOR_EMERALD, Color.WHITE, 12, 8);

        applyBtn.addActionListener(ev -> {
            boolean usePaper = paperRadio.isSelected();
            String chosenVer = verCombo.getSelectedItem() != null ? verCombo.getSelectedItem().toString().trim() : "";
            String customJarText = jarPathField.getText().trim();
            if (!usePaper && customJarText.isEmpty()) {
                JOptionPane.showMessageDialog(dialog, "Please select a custom .jar file.", "Missing File", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (ctx.isServerRunning || !ctx.coreUpdateInProgress.compareAndSet(false, true)) {
                JOptionPane.showMessageDialog(dialog,
                        "Stop the running server and wait for any active core update before continuing.",
                        "Cluster Busy", JOptionPane.WARNING_MESSAGE);
                return;
            }
            dialog.dispose();

            ctx.clusterSelectorEnableSetter.accept(false);
            triggerBtn.setEnabled(false);
            triggerBtn.setText("UPDATING CORE...");
            ctx.appendConsoleLog("[CORE UPDATE] Starting administrative server core update...");

            ctx.workerPool.submit(() -> {
                AtomicBoolean maintenanceLockAcquired = new AtomicBoolean(false);
                boolean maintenanceLockReleased = true;
                AtomicBoolean maintenanceUiLeaseLost = new AtomicBoolean(false);
                PaperDownloader.CoreMetadata publishedMeta = null;
                String failureMessage = null;
                Path activeRoot = ctx.rootDir;
                try {
                    Path cfg = activeRoot.resolve("config.json");
                    if (!Files.exists(cfg)) {
                        throw new IOException("config.json is missing. Cannot determine the cluster target.");
                    }
                    String json = Files.readString(cfg);
                    String bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
                    String keyId = ClusterUtils.extractJsonString(json, "b2_key_id");
                    String appKey = ClusterUtils.extractJsonString(json, "b2_application_key");
                    String endpoint = ClusterUtils.extractJsonString(json, "b2_endpoint");
                    int staleMin = ClusterUtils.extractJsonInt(json, "stale_timeout_minutes", 12);
                    String rclone = ctx.ensureAndFindRclone(activeRoot);
                    String b2Target = CloudSyncService.getB2Remote(bucket, keyId, appKey, endpoint);
                    String maintenanceHost = ClusterUtils.getHostName();

                    CloudLockManager.MaintenanceResult<PaperDownloader.CoreMetadata> maintenanceResult =
                            CloudLockManager.withMaintenanceLock(
                                    activeRoot,
                                    rclone,
                                    b2Target,
                                    maintenanceHost,
                                    staleMin,
                                    "core-update-lease-heartbeat",
                                    msg -> ctx.appendConsoleLog("[CORE UPDATE] " + msg),
                                    () -> {
                                        maintenanceLockAcquired.set(true);
                                        ServerKiller.registerFailStopListener(reason -> {
                                            maintenanceUiLeaseLost.set(true);
                                            ctx.appendConsoleLog("[CORE UPDATE] Maintenance lease lost: " + reason);
                                        });
                                    },
                                    ServerKiller::clearActiveRuntimeProcesses,
                                    context -> {
                                        PaperDownloader.CoreMetadata newMeta;
                                        if (usePaper) {
                                            newMeta = PaperDownloader.downloadPaperBuild(activeRoot, chosenVer, -1, null, ctx::appendConsoleLog);
                                        } else {
                                            newMeta = PaperDownloader.installCustomCoreJar(activeRoot, Paths.get(customJarText), null, ctx::appendConsoleLog);
                                        }

                                        if (maintenanceUiLeaseLost.get() || !context.isLeaseActive()) {
                                            throw new IOException("The cluster maintenance lease was lost during the core download. "
                                                    + "The core was not published; the cloud reservation was retained for safety.");
                                        }
                                        if (!CloudSyncService.publishAdminUpdate(activeRoot, rclone, b2Target)) {
                                            throw new IOException("The local core changed, but publishing the core pin to Backblaze B2 failed.");
                                        }
                                        ctx.appendConsoleLog("[CORE UPDATE] Pinned new server core ("
                                                + (newMeta.isOfficialPaper() ? "Paper " + newMeta.mcVersion() + " #" + newMeta.paperBuild() : "Custom JAR")
                                                + ") to cloud manifest.json.");
                                        return newMeta;
                                    }
                            );
                    maintenanceLockAcquired.set(maintenanceResult.lockAcquired());
                    maintenanceLockReleased = maintenanceResult.lockReleased();
                    publishedMeta = maintenanceResult.value();
                } catch (Exception ex) {
                    failureMessage = ex.getMessage();
                    ctx.appendConsoleLog("[ERROR] Core update failed: " + failureMessage);
                } finally {
                    ctx.coreUpdateInProgress.set(false);
                    PaperDownloader.CoreMetadata completedMeta = publishedMeta;
                    String completedFailure = failureMessage;
                    boolean completedLockAcquired = maintenanceLockAcquired.get();
                    boolean completedLockReleased = maintenanceLockReleased;
                    SwingUtilities.invokeLater(() -> {
                        triggerBtn.setText("UPDATE PAPER CORE");
                        triggerBtn.setEnabled(true);
                        ctx.clusterSelectorEnableSetter.accept(true);
                        if (completedLockAcquired) {
                            ctx.invalidateCloudCache();
                            ctx.refreshCloudLockStatus(true);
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
                            JOptionPane.showMessageDialog(ctx.frame, message,
                                    completedLockReleased ? "Core Update Published" : "Core Published; Lock Retained",
                                    completedLockReleased ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
                        } else if (completedFailure != null) {
                            JOptionPane.showMessageDialog(ctx.frame, "Core update failed:\n" + completedFailure,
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
}
