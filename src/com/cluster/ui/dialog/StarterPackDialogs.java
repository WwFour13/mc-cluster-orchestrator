package com.cluster.ui.dialog;

import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cluster.StarterPackArchive;
import com.cluster.ui.GuiContext;
import com.cluster.ui.component.ClusterTheme;
import com.cluster.ui.component.ProgressModal;
import com.cluster.util.RuntimeLogger;

import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * UI workflows for exporting and importing zero-egress co-host sync packs.
 */
public final class StarterPackDialogs {

    private StarterPackDialogs() {}

    public static void showPostPushExportPrompt(GuiContext ctx, int newGen) {
        String defaultZipName = String.format("%s-cohost-files-gen-%d.zip",
                LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE), newGen);
        int prompt = JOptionPane.showConfirmDialog(ctx.frame,
                "Session successfully saved and pushed to Generation #" + newGen + "!\n\n" +
                "Would you like to export an updated '" + defaultZipName + "'\n" +
                "to share with co-hosts so they can update offline with 0 MB cloud download bandwidth?",
                "Export Updated Co-Host Sync Pack?", JOptionPane.YES_NO_OPTION, JOptionPane.INFORMATION_MESSAGE);
        if (prompt == JOptionPane.YES_OPTION) {
            exportStarterPackAction(ctx);
        }
    }

    public static void exportStarterPackAction(GuiContext ctx) {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Export Co-Host Sync Pack");
        int gen = ClusterManifest.readLocalGeneration(ctx.rootDir);
        String defaultZipName = String.format("%s-cohost-files-gen-%d.zip",
                LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE), gen);
        fc.setSelectedFile(new File(ctx.rootDir.toFile(), defaultZipName));
        fc.setFileFilter(new FileNameExtensionFilter("Zip Archives (*.zip)", "zip"));

        int res = fc.showSaveDialog(ctx.frame);
        if (res == JFileChooser.APPROVE_OPTION) {
            File dest = fc.getSelectedFile();
            if (!dest.getName().toLowerCase().endsWith(".zip")) {
                dest = new File(dest.getParentFile(), dest.getName() + ".zip");
            }
            final File finalDest = dest;
            ctx.appendConsoleLog("[Co-host Sync] Packaging " + finalDest.getName() + " to " + finalDest.getAbsolutePath() + "...");
            ctx.workerPool.submit(() -> {
                try {
                    StarterPackArchive.exportStarterPack(ctx.rootDir, finalDest.toPath(),
                            msg -> SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg)));
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(ctx.frame,
                            "Co-Host Sync Pack successfully exported!\n\n" +
                            "Saved to: " + finalDest.getAbsolutePath() + "\nSize: " + String.format("%.2f MB", finalDest.length() / (1024.0 * 1024.0)) + "\n\n" +
                            "Share this file with your co-hosts via Google Drive, OneDrive, or Discord.\n" +
                            "When they import it, their world will be up to date with 0 MB of Backblaze download quota spent!",
                            "Sync Pack Ready", JOptionPane.INFORMATION_MESSAGE));
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Export failed:\n" + ex.getMessage(),
                                "Export Error", JOptionPane.ERROR_MESSAGE);
                        ctx.appendConsoleLog("[ERROR] Failed to export sync pack: " + ex.getMessage());
                    });
                }
            });
        }
    }

    public static void showImportClusterDialog(GuiContext ctx) {
        if (ctx.isServerRunning) {
            JOptionPane.showMessageDialog(ctx.frame,
                    "Cannot import or switch clusters while a server is currently running!\nPlease shut down the server first.",
                    "Cluster Switcher Locked", JOptionPane.WARNING_MESSAGE);
            return;
        }

        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Select Co-Host Sync Pack Zip");
        fc.setFileFilter(new FileNameExtensionFilter("Co-Host Sync Pack (*.zip)", "zip"));

        int res = fc.showOpenDialog(ctx.frame);
        if (res == JFileChooser.APPROVE_OPTION) {
            File zipFile = fc.getSelectedFile();

            boolean hasActiveCluster = ctx.isConfigured() && ctx.rootDir != null && Files.exists(ctx.rootDir);
            String currentClusterName = ctx.selectedClusterNameSupplier.get();

            if (hasActiveCluster) {
                Object[] options = {"Update Active Cluster (" + currentClusterName + ")", "Create New Cluster Profile", "Cancel"};
                int choice = JOptionPane.showOptionDialog(ctx.frame,
                        "How would you like to import this sync pack?\n\n" +
                        "• Update Active Cluster: Overwrites world and plugins in your current workspace with the sender's files (0 MB cloud egress spent).\n" +
                        "• Create New Cluster Profile: Sets up a brand new cluster directory and switcher profile.",
                        "Import Co-Host Sync Pack",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
                        options, options[0]);

                if (choice == 0) {
                    ctx.appendConsoleLog("[Co-host Sync] Updating active cluster from " + zipFile.getName() + "...");
                    ProgressModal modal = new ProgressModal(ctx.frame, "Updating Active Cluster",
                            "Extracting files from " + zipFile.getName() + "...", ClusterTheme.COLOR_BLUE);
                    modal.showAsync();
                    ctx.workerPool.submit(() -> {
                        try {
                            int newGen = StarterPackArchive.updateClusterInPlace(zipFile.toPath(), ctx.rootDir, msg -> {
                                SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg));
                                modal.updateMessage(msg);
                            });
                            modal.close();
                            SwingUtilities.invokeLater(() -> {
                                ctx.invalidateCloudCache();
                                ctx.refreshCloudLockStatus(true);
                                ctx.resetMilestones();
                                JOptionPane.showMessageDialog(ctx.frame,
                                        "Active cluster successfully updated!\n\n" +
                                        (newGen > 0 ? "Local World Generation updated to: #" + newGen + "\n\n" : "") +
                                        "World and plugins were updated from '" + zipFile.getName() + "'.\n" +
                                        "You are ready to host with 0 MB of cloud egress!",
                                        "Cluster Updated", JOptionPane.INFORMATION_MESSAGE);
                            });
                        } catch (Exception ex) {
                            modal.close();
                            SwingUtilities.invokeLater(() -> {
                                JOptionPane.showMessageDialog(ctx.frame, "Failed to update cluster:\n" + ex.getMessage(),
                                        "Import Error", JOptionPane.ERROR_MESSAGE);
                                ctx.appendConsoleLog("[ERROR] In-place update failed: " + ex.getMessage());
                            });
                        }
                    });
                    return;
                } else if (choice != 1) {
                    return;
                }
            }

            // Create New Cluster Profile (Newcomers or adding secondary cluster)
            String defaultName = zipFile.getName().replace(".zip", "");
            if (defaultName.toLowerCase().startsWith("cohost-files") || defaultName.equalsIgnoreCase("cohost-starterpack")) {
                defaultName = "Minecraft-Cluster";
            }

            String clusterName = JOptionPane.showInputDialog(ctx.frame,
                    "Enter a name or identifier for this cluster workspace:",
                    defaultName);
            if (clusterName == null || clusterName.trim().isEmpty()) {
                return;
            }
            clusterName = clusterName.trim();
            String sanitizedFolder = clusterName.toLowerCase().replaceAll("[^a-z0-9_-]", "-");

            Path storageRoot = Paths.get(ctx.clusterRegistry.getStorageRoot());
            Path targetDir = storageRoot.resolve(sanitizedFolder);

            if (Files.exists(targetDir)) {
                int overwrite = JOptionPane.showConfirmDialog(ctx.frame,
                        "A cluster folder already exists at:\n" + targetDir + "\n\nDo you want to overwrite it?",
                        "Cluster Already Exists", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (overwrite != JOptionPane.YES_OPTION) {
                    return;
                }
            }

            final String finalClusterName = clusterName;
            ctx.appendConsoleLog("[Co-host Sync] Importing cluster into " + targetDir + "...");

            ProgressModal modal = new ProgressModal(ctx.frame, "Importing Co-Host Sync Pack",
                    "Unpacking world files and cluster configs (0 MB cloud egress)...", ClusterTheme.COLOR_AMBER);
            modal.showAsync();

            ctx.workerPool.submit(() -> {
                try {
                    String clusterId = StarterPackArchive.importStarterPack(zipFile.toPath(), targetDir, ctx.clusterRegistry, msg -> {
                        SwingUtilities.invokeLater(() -> ctx.appendConsoleLog(msg));
                        modal.updateMessage(msg);
                    });
                    ctx.appendConsoleLog("[Co-host Sync] Successfully registered cluster profile: " + clusterId);
                    modal.close();

                    SwingUtilities.invokeLater(() -> {
                        ctx.rootDir = targetDir;
                        RuntimeLogger.configureRuntimeLogging(ctx.rootDir);
                        ctx.updateTestLogControls();
                        ctx.refreshClusterSelectorItems();
                        ctx.hostSubtitleUpdater.run();
                        ctx.loadSettingsIntoFields();
                        ctx.invalidateCloudCache();
                        ctx.refreshCloudLockStatus(true);
                        ctx.resetMilestones();
                        ctx.showMainAppView();
                        ctx.updatePrimaryButtonState();

                        if (!ctx.isConfigured()) {
                            ctx.showClusterTokenDialog();
                        } else {
                            JOptionPane.showMessageDialog(ctx.frame,
                                    "Cluster '" + finalClusterName + "' successfully imported!\n" +
                                    "Workspace: " + targetDir.toString() + "\n\n" +
                                    "All world files, plugins, and configurations are ready with 0 MB cloud egress spent.",
                                    "Import Complete", JOptionPane.INFORMATION_MESSAGE);
                        }
                    });
                } catch (Exception ex) {
                    modal.close();
                    SwingUtilities.invokeLater(() -> {
                        JOptionPane.showMessageDialog(ctx.frame,
                                "Failed to import sync pack:\n" + ex.getMessage(),
                                "Import Error", JOptionPane.ERROR_MESSAGE);
                        ctx.appendConsoleLog("[ERROR] Import failed: " + ex.getMessage());
                    });
                }
            });
        }
    }
}
