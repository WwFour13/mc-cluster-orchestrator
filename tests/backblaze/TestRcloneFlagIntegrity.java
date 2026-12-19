import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.SyncFilterValidator;
import com.cluster.cloud.sync.WorldStructureValidationResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class TestRcloneFlagIntegrity {

    public static void main(String[] args) throws IOException {
        System.out.println("================================================================================");
        System.out.println("  [UNIT TEST 2/7] Rclone Command Construction & Flag Integrity                  ");
        System.out.println("================================================================================");

        Path srcFile = Paths.get("src", "com", "cluster", "cloud", "sync", "CloudSyncService.java");
        if (!Files.exists(srcFile)) {
            System.err.println("  ✗ FAIL: src/com/cluster/cloud/sync/CloudSyncService.java not found.");
            System.exit(1);
        }

        String code = Files.readString(srcFile, StandardCharsets.UTF_8);
        int failures = 0;

        String hardcodedExclusions = extractMethodBody(code, "private static void appendHardcodedSyncExclusions(List<String> cmd)");
        if (hardcodedExclusions != null
                && hardcodedExclusions.contains("\"--exclude\"")
                && hardcodedExclusions.contains("\"/config.json\"")
                && hardcodedExclusions.contains("\"*.zip\"")
                && hardcodedExclusions.contains("\"*.tar*\"")
                && hardcodedExclusions.contains("\"*.7z\"")
                && hardcodedExclusions.contains("\"*.rar\"")
                && hardcodedExclusions.contains("\"cluster.lock\"")
                && hardcodedExclusions.contains("\"remote_stop.signal\"")
                && hardcodedExclusions.contains("\"MinecraftCluster.jar\"")
                && hardcodedExclusions.contains("\"/logs/**\"")
                && hardcodedExclusions.contains("\"/tools/**\"")
                && hardcodedExclusions.contains("\"*.bat\"")
                && hardcodedExclusions.contains("\"*.sh\"")
                && hardcodedExclusions.contains("\"*.command\"")
                && hardcodedExclusions.contains("\"*.ps1\"")) {
            System.out.println("  ✓ PASS: appendHardcodedSyncExclusions defines all hardcoded secret, lock, script, log & archive excludes");
        } else {
            System.err.println("  ✗ FAIL: appendHardcodedSyncExclusions is missing required hardcoded CLI exclusions!");
            failures++;
        }

        // 1. Inspect pullFromB2 block
        String pullMethod = extractMethodBody(code, "public static boolean pullFromB2(Path rootDir, String rclone, String b2Target, int staleMin, boolean force, int knownCloudGen, double knownEstMb)");
        String pullImplementation = extractMethodBody(code, "private static boolean pullFromB2Locked");
        if (pullMethod != null && pullImplementation != null) {
            pullMethod += pullImplementation;
        }
        if (pullMethod != null) {
            if (!pullMethod.contains("\"--update\"")) {
                System.out.println("  ✓ PASS: pullFromB2 strictly excludes '--update' (Authoritative cloud sync)");
            } else {
                System.err.println("  ✗ FAIL: pullFromB2 contains '--update', which risks retaining stale local files!");
                failures++;
            }
            if (pullMethod.contains("\"--fast-list\"") && pullMethod.contains("\"--use-server-modtime\"")) {
                System.out.println("  ✓ PASS: pullFromB2 includes '--fast-list' and '--use-server-modtime'");
            } else {
                System.err.println("  ✗ FAIL: pullFromB2 missing fast-list or use-server-modtime optimizations.");
                failures++;
            }
            if (pullMethod.contains("appendHardcodedSyncExclusions(cmd)")) {
                System.out.println("  ✓ PASS: pullFromB2 enforces shared appendHardcodedSyncExclusions(cmd) CLI guard");
            } else {
                System.err.println("  ✗ FAIL: pullFromB2 does not invoke appendHardcodedSyncExclusions(cmd)!");
                failures++;
            }
        } else {
            System.err.println("  ✗ FAIL: Could not locate pullFromB2 method in CloudSyncService.java");
            failures++;
        }

        // 2. Inspect syncAdminDistribution & publishAdminUpdate blocks
        String syncAdminMethod = extractMethodBody(code, "public static void syncAdminDistribution");
        String syncAdminImplementation = extractMethodBody(code, "private static void syncAdminDistributionLocked");
        if (syncAdminMethod != null && syncAdminImplementation != null) {
            syncAdminMethod += syncAdminImplementation;
        }
        if (syncAdminMethod != null) {
            if (!syncAdminMethod.contains("\"--update\"")) {
                System.out.println("  ✓ PASS: syncAdminDistribution strictly excludes '--update' (Authoritative admin sync)");
            } else {
                System.err.println("  ✗ FAIL: syncAdminDistribution contains '--update'!");
                failures++;
            }
            if (syncAdminMethod.contains("appendHardcodedSyncExclusions(cmd)")) {
                System.out.println("  ✓ PASS: syncAdminDistribution enforces appendHardcodedSyncExclusions(cmd)");
            } else {
                System.err.println("  ✗ FAIL: syncAdminDistribution missing appendHardcodedSyncExclusions(cmd)!");
                failures++;
            }
        } else {
            System.err.println("  ✗ FAIL: Could not locate syncAdminDistribution method.");
            failures++;
        }

        String publishAdminMethod = extractMethodBody(code, "public static boolean publishAdminUpdate");
        String publishAdminImpl = extractMethodBody(code, "private static boolean publishAdminUpdateLocked");
        if (publishAdminMethod != null && publishAdminImpl != null) {
            publishAdminMethod += publishAdminImpl;
        }
        if (publishAdminMethod != null && publishAdminMethod.contains("appendHardcodedSyncExclusions(cmd)")) {
            System.out.println("  ✓ PASS: publishAdminUpdate enforces appendHardcodedSyncExclusions(cmd)");
        } else {
            System.err.println("  ✗ FAIL: publishAdminUpdate missing appendHardcodedSyncExclusions(cmd)!");
            failures++;
        }

        String incPushMethod = extractMethodBody(code, "public static void triggerIncrementalPush(\n");
        if (incPushMethod == null) {
            incPushMethod = extractMethodBody(code, "public static void triggerIncrementalPush(");
            // Locate 7-arg implementation body if overloaded wrapper matched first
            int secondIdx = code.indexOf("public static void triggerIncrementalPush(", code.indexOf("public static void triggerIncrementalPush(") + 40);
            if (secondIdx != -1) {
                incPushMethod = code.substring(secondIdx, Math.min(code.length(), secondIdx + 12000));
            }
        }
        if (incPushMethod != null && incPushMethod.contains("appendHardcodedSyncExclusions(cmd)")) {
            System.out.println("  ✓ PASS: triggerIncrementalPush enforces appendHardcodedSyncExclusions(cmd)");
        } else {
            System.err.println("  ✗ FAIL: triggerIncrementalPush missing appendHardcodedSyncExclusions(cmd)!");
            failures++;
        }

        // 3. Inspect estimateEgressMb block
        String estimateMethod = extractMethodBody(code, "public static double estimateEgressMb(Path rootDir, String rclone, String b2Target, int knownCloudGen, int knownCloudIncGen)");
        if (estimateMethod != null) {
            if (!estimateMethod.contains("\"--update\"")) {
                System.out.println("  ✓ PASS: estimateEgressMb strictly excludes '--update'");
            } else {
                System.err.println("  ✗ FAIL: estimateEgressMb contains '--update'!");
                failures++;
            }
            if (estimateMethod.contains("\"--dry-run\"")) {
                System.out.println("  ✓ PASS: estimateEgressMb retains '--dry-run' safety guard");
            } else {
                System.err.println("  ✗ FAIL: estimateEgressMb missing '--dry-run'!");
                failures++;
            }
            if (estimateMethod.contains("appendHardcodedSyncExclusions(cmd)")) {
                System.out.println("  ✓ PASS: estimateEgressMb enforces appendHardcodedSyncExclusions(cmd) CLI guard");
            } else {
                System.err.println("  ✗ FAIL: estimateEgressMb missing appendHardcodedSyncExclusions(cmd) CLI guard!");
                failures++;
            }
        } else {
            System.err.println("  ✗ FAIL: Could not locate estimateEgressMb method.");
            failures++;
        }

        // 4. Inspect pushToB2 block
        String pushMethod = extractMethodBody(code, "public static boolean pushToB2");
        String pushImplementation = extractMethodBody(code, "private static boolean pushToB2Locked");
        if (pushMethod != null && pushImplementation != null) {
            pushMethod += pushImplementation;
        }
        if (pushMethod != null) {
            if (pushMethod.contains("\"--update\"")) {
                System.out.println("  ✓ PASS: pushToB2 retains '--update' to skip unchanged local chunks");
            } else {
                System.err.println("  ✗ FAIL: pushToB2 is missing '--update'!");
                failures++;
            }
            if (pushMethod.contains("\"--s3-no-head\"") && pushMethod.contains("\"--s3-no-head-object\"")) {
                System.out.println("  ✓ PASS: pushToB2 retains '--s3-no-head' and '--s3-no-head-object' (Zero Class B)");
            } else {
                System.err.println("  ✗ FAIL: pushToB2 missing s3-no-head or s3-no-head-object flags!");
                failures++;
            }
            if (pushMethod.contains("\"--fast-list\"")) {
                System.out.println("  ✓ PASS: pushToB2 retains '--fast-list' (Single batch Class C listing)");
            } else {
                System.err.println("  ✗ FAIL: pushToB2 missing fast-list!");
                failures++;
            }
            if (pushMethod.contains("appendHardcodedSyncExclusions(cmd)")) {
                System.out.println("  ✓ PASS: pushToB2 enforces shared appendHardcodedSyncExclusions(cmd) CLI guard");
            } else {
                System.err.println("  ✗ FAIL: pushToB2 missing appendHardcodedSyncExclusions(cmd) CLI guard!");
                failures++;
            }
            if (pushMethod.contains("if (!isNormalTeardown)") && pushMethod.contains("\"--bwlimit\"")) {
                System.out.println("  ✓ PASS: pushToB2 restricts '--bwlimit' strictly to non-teardown transfers");
            } else {
                System.err.println("  ✗ FAIL: pushToB2 does not limit '--bwlimit' to non-teardown transfers!");
                failures++;
            }
        } else {
            System.err.println("  ✗ FAIL: Could not locate pushToB2 method.");
            failures++;
        }

        // 5. Strict Allow-List rclone-filter.txt Verification
        Path filterTemplate = Paths.get("templates", "rclone-filter.txt");
        if (Files.exists(filterTemplate)) {
            String filterText = Files.readString(filterTemplate, StandardCharsets.UTF_8);
            if (!filterText.contains("+ /**") && filterText.contains("- *") && filterText.contains("+ /world*/**")) {
                System.out.println("  ✓ PASS: templates/rclone-filter.txt enforces strict default-deny allow-list ('- *')");
            } else {
                System.err.println("  ✗ FAIL: templates/rclone-filter.txt is still using permissive '+ /**' or missing '- *'!");
                failures++;
            }
        } else {
            System.err.println("  ✗ FAIL: Could not locate templates/rclone-filter.txt.");
            failures++;
        }

        // 6. Real File-Tree Inclusion, Parity vs Legacy (a201be2), and Default-Deny Stray Exclusion Verification
        failures += verifyFilterBehavioralInclusionParity();

        // 7. Admin Distribution Filter & Startup Directory Structure Validation Verification
        failures += verifyAdminDistFilter();
        failures += verifyWorldStructureValidation();

        System.out.println("--------------------------------------------------------------------------------");
        if (failures == 0) {
            System.out.println("[RESULT] ALL FLAG & FILTER PARITY ASSERTIONS PASSED.\n");
            System.exit(0);
        } else {
            System.err.printf("[RESULT] %d ASSERTIONS FAILED.\n\n", failures);
            System.exit(1);
        }
    }

    private static int verifyFilterBehavioralInclusionParity() {
        int failures = 0;
        Path tempRoot = null;
        try {
            tempRoot = Files.createTempDirectory("mc-filter-parity-");
            Path serverDir = Files.createDirectories(tempRoot.resolve("server"));
            Path freshGuardDir = Files.createDirectories(tempRoot.resolve("fresh-guard"));
            Path migratedGuardDir = Files.createDirectories(tempRoot.resolve("migrated-guard"));

            java.util.List<String> requiredFiles = java.util.List.of(
                "manifest.json",
                "rclone-filter.txt",
                "admin-dist-filter.txt",
                "server.properties",
                "bukkit.yml",
                "spigot.yml",
                "commands.yml",
                "permissions.yml",
                "help.yml",
                "paper.yml",
                "wepif.yml",
                "ops.json",
                "whitelist.json",
                "banned-players.json",
                "banned-ips.json",
                "usercache.json",
                "eula.txt",
                "server-icon.png",
                "config/paper-global.yml",
                "config/paper-world-defaults.yml",
                "config/nested/custom.yml",
                "world/level.dat",
                "world/region/r.0.0.mca",
                "world/playerdata/player1.dat",
                "world/datapacks/custom_pack/pack.mcmeta",
                "world_nether/DIM-1/level.dat",
                "world_nether/DIM-1/region/r.0.0.mca",
                "world_the_end/DIM1/level.dat",
                "world_the_end/DIM1/region/r.0.0.mca",
                "world_creative/level.dat",
                "world_creative/data/raids.dat",
                "plugins/bStats/config.yml",
                "plugins/spark/config.json",
                "plugins/Vault/config.yml",
                "plugins/Essentials/userdata/u1.yml",
                "plugins/CustomPlugin/data/items.db"
            );

            java.util.List<String> forbiddenFiles = java.util.List.of(
                // Secrets, local state & locks
                "config.json",
                "[template]config.json",
                "custom.template.json",
                "playit.toml",
                "plugins/SomePlugin/settings.toml",
                ".cluster_session",
                ".emergency_host.json",
                ".lost_host_recovery.json",
                ".server_active.lock",
                "cluster.lock",
                "session.lock",
                "world/session.lock",
                "world_nether/session.lock",
                "remote_stop.signal",
                // Scripts, JARs (world sync leaves plugin JARs to /dist), updates, logs, executables & archives
                "START_SERVER.bat",
                "START_SERVER.command",
                "LAUNCH_ORCHESTRATOR.bat",
                "LAUNCH_ORCHESTRATOR.command",
                "LAUNCH_ORCHESTRATOR.sh",
                "Setup_Desktop_Shortcut.bat",
                "Setup_Mac_App.command",
                "Install_Minecraft_Cluster.bat",
                "Install_Minecraft_Cluster.command",
                "setup.sh",
                "helper.ps1",
                "MinecraftCluster.jar",
                "MinecraftCluster.jar.update",
                "ServerLauncher.jar",
                "ServerLauncher.jar.update",
                "stray.jar",
                "plugins/ClusterGuard.jar",
                "plugins/Essentials.jar",
                "patch.update",
                "world/temp.tmp",
                "crash.log",
                "backup-manual.zip",
                "world-export.tar.gz",
                "pack.7z",
                "old.rar",
                "cohost-files-2026.zip",
                "my-cohost-files.zip",
                "ServerLauncher.class",
                "MinecraftCluster.exe",
                "Minecraft Server.lnk",
                // Excluded directories & legacy PlayIt plugins
                "backups/world-old.dat",
                "bin/rclone.exe",
                "bin/playit.exe",
                "bin/core.dat",
                "cache/mojang_1.21.jar",
                "logs/latest.log",
                "crash-reports/crash-1.txt",
                ".paper/remapped.dat",
                "libraries/org/lib.jar",
                "versions/1.21/1.21.json",
                "tools/helper.txt",
                "windows/build.bat",
                "mac-linux/build.sh",
                "plugins/playit-proxy.jar",
                "plugins/playit-gg/config.yml",
                // Stray junk dropped in server root or unapproved folders (blocked specifically by default-deny '- *')
                ".env",
                "secrets.txt",
                "notes.txt",
                ".stfolder/marker",
                ".stversions/world.bak",
                "dist/plugins/ClusterGuard.jar",
                "mystery_dir/unknown.dat"
            );

            for (String rel : requiredFiles) {
                Path p = serverDir.resolve(rel);
                Files.createDirectories(p.getParent());
                Files.writeString(p, "sample:" + rel, StandardCharsets.UTF_8);
            }
            for (String rel : forbiddenFiles) {
                Path p = serverDir.resolve(rel);
                Files.createDirectories(p.getParent());
                Files.writeString(p, "forbidden:" + rel, StandardCharsets.UTF_8);
            }

            // Legacy a201be2 baseline filter (+ /**) to assert parity on all selected/necessary files
            String legacyBaselineFilter = """
                - /backups/**
                - /bin/**
                - /cache/**
                - /logs/**
                - /.paper/**
                - /libraries/**
                - /versions/**
                + /START_SERVER.bat
                + /START_SERVER.command
                + /rclone-filter.txt
                - config.json
                - [template]config.json
                - *.template.json
                - .server_active.lock
                - .cluster_session
                - cluster.lock
                - session.lock
                - **/session.lock
                - remote_stop.signal
                - ServerLauncher.jar.update
                - *.update
                - *.bat
                - *.sh
                - *.command
                - *.ps1
                - *.jar
                - *.zip
                - *.class
                - *.exe
                - *.lnk
                - /tools/**
                - /windows/**
                - /mac-linux/**
                - rclone-filter.txt
                - /plugins/*playit*
                - /plugins/playit-gg/**
                + /**
                """;
            Path legacyFilterPath = tempRoot.resolve("legacy-a201be2-filter.txt");
            Files.writeString(legacyFilterPath, legacyBaselineFilter, StandardCharsets.UTF_8);

            // Generate runtime filters via SyncFilterValidator.ensureFilterIntegrity()
            boolean freshFilterReady = SyncFilterValidator.ensureFilterIntegrity(freshGuardDir);
            Path freshFilterPath = freshGuardDir.resolve("rclone-filter.txt");

            Path migratedFilterPath = migratedGuardDir.resolve("rclone-filter.txt");
            Files.writeString(migratedFilterPath, legacyBaselineFilter, StandardCharsets.UTF_8);
            boolean migratedFilterReady = SyncFilterValidator.ensureFilterIntegrity(migratedGuardDir);
            if (freshFilterReady && migratedFilterReady) {
                System.out.println("  ✓ PASS: Fresh filter creation and legacy permissive-filter migration were verified");
            } else {
                System.err.println("  ✗ FAIL: Fresh or legacy filter was not safely established (fresh="
                    + freshFilterReady + ", migrated=" + migratedFilterReady + ")");
                failures++;
            }

            Path templateFilterPath = Paths.get("templates", "rclone-filter.txt");
            java.util.List<Path> strictFilters = java.util.List.of(templateFilterPath, freshFilterPath, migratedFilterPath);
            java.util.List<String> strictLabels = java.util.List.of(
                "templates/rclone-filter.txt",
                "SyncFilterValidator.ensureFilterIntegrity (fresh)",
                "SyncFilterValidator.ensureFilterIntegrity (migrated a201be2)"
            );

            Path localRclone = findLocalRcloneBinary();
            java.util.Set<String> legacyIncluded = evaluateFilterSet(legacyFilterPath, serverDir, localRclone);
            java.util.Set<String> expectedSet = new java.util.TreeSet<>(requiredFiles);

            java.util.Set<String> legacyExpectedSet = new java.util.TreeSet<>(expectedSet);
            legacyExpectedSet.remove("plugins/spark/config.json"); // legacy used unanchored '- config.json'

            if (!legacyIncluded.containsAll(legacyExpectedSet)) {
                java.util.Set<String> missingFromLegacy = new java.util.TreeSet<>(legacyExpectedSet);
                missingFromLegacy.removeAll(legacyIncluded);
                System.err.println("  ✗ FAIL: Legacy baseline expectation mismatch: " + missingFromLegacy);
                failures++;
            } else {
                System.out.println("  ✓ PASS: Legacy (a201be2) baseline verified across all expected legacy files");
            }

            // Confirm legacy '+ /**' leaked stray files & '[template]config.json' while over-blocking 'plugins/spark/config.json'
            if (!legacyIncluded.contains(".env")
                    || !legacyIncluded.contains("mystery_dir/unknown.dat")
                    || !legacyIncluded.contains("[template]config.json")
                    || legacyIncluded.contains("plugins/spark/config.json")) {
                System.err.println("  ✗ FAIL: Legacy '+ /**' baseline checks did not match expected legacy quirks: spark="
                    + legacyIncluded.contains("plugins/spark/config.json"));
                failures++;
            } else {
                System.out.println("  ✓ PASS: Confirmed legacy filter leaked stray/'[template]config.json' & over-blocked 'plugins/spark/config.json'");
            }

            for (int i = 0; i < strictFilters.size(); i++) {
                Path fPath = strictFilters.get(i);
                String label = strictLabels.get(i);
                java.util.Set<String> included = evaluateFilterSet(fPath, serverDir, localRclone);

                java.util.Set<String> missing = new java.util.TreeSet<>(expectedSet);
                missing.removeAll(included);

                java.util.Set<String> unexpected = new java.util.TreeSet<>(included);
                unexpected.removeAll(expectedSet);

                if (missing.isEmpty() && unexpected.isEmpty()) {
                    System.out.println("  ✓ PASS: " + label + " includes all " + expectedSet.size()
                        + " required files (incl. plugins/spark/config.json) & blocks all " + forbiddenFiles.size()
                        + " forbidden/stray files" + (localRclone != null ? " (verified with real rclone)" : ""));
                } else {
                    System.err.println("  ✗ FAIL: " + label + " parity/exclusion mismatch!"
                        + (missing.isEmpty() ? "" : " Missing=" + missing)
                        + (unexpected.isEmpty() ? "" : " Unexpected=" + unexpected));
                    failures++;
                }

                // Compare directly against legacy included valid files + the fixed plugins/spark/config.json
                java.util.Set<String> legacyValidFixed = new java.util.TreeSet<>(legacyIncluded);
                legacyValidFixed.removeAll(forbiddenFiles);
                legacyValidFixed.add("plugins/spark/config.json");
                if (!included.equals(legacyValidFixed)) {
                    System.err.println("  ✗ FAIL: " + label + " diverges from expected legacy valid file set: diff="
                        + symmetricDiff(included, legacyValidFixed));
                    failures++;
                } else {
                    System.out.println("  ✓ PASS: " + label + " matches legacy valid-file set + fixes plugin config.json handling");
                }
            }

            // Double-Layer CLI Defense Verification: combine templates/rclone-filter.txt with CloudSyncService hardcoded --exclude flags
            if (localRclone != null) {
                java.util.Set<String> combinedCliEval = runRealRcloneLsf(templateFilterPath, serverDir, localRclone, java.util.List.of(
                    "--exclude", "/config.json",
                    "--exclude", "/\\[template\\]config.json",
                    "--exclude", "/[template]config.json",
                    "--exclude", "/*.template.json",
                    "--exclude", "playit.toml",
                    "--exclude", "*.toml",
                    "--exclude", ".cluster_session",
                    "--exclude", ".emergency_host.json",
                    "--exclude", ".lost_host_recovery.json",
                    "--exclude", ".server_active.lock",
                    "--exclude", "*.zip",
                    "--exclude", "*.tar*",
                    "--exclude", "*.7z",
                    "--exclude", "*.rar",
                    "--exclude", "cohost-files*",
                    "--exclude", "*-cohost-files*",
                    "--exclude", "/backups/**"
                ));
                if (!combinedCliEval.equals(expectedSet)) {
                    System.err.println("  ✗ FAIL: Combined (--filter-from + CloudSyncService CLI --exclude) drifted: diff="
                        + symmetricDiff(combinedCliEval, expectedSet));
                    failures++;
                } else {
                    System.out.println("  ✓ PASS: Double-layer CLI (--filter-from + --exclude) preserves all "
                        + expectedSet.size() + " required files & blocks all secrets/strays (real rclone)");
                }
            }

            Path unsafeFilterDir = Files.createDirectories(tempRoot.resolve("unsafe-filter"));
            Files.writeString(unsafeFilterDir.resolve("rclone-filter.txt"),
                    "+ /private/**\n- *\n", StandardCharsets.UTF_8);
            if (!SyncFilterValidator.ensureFilterIntegrity(unsafeFilterDir)) {
                System.out.println("  ✓ PASS: Unexpected custom include rule failed closed");
            } else {
                System.err.println("  ✗ FAIL: Unexpected custom include rule was accepted");
                failures++;
            }

            // Retired wrapper migration: prior strict filters with + /START_SERVER.* auto-migrate cleanly
            Path retiredWrapperDir = Files.createDirectories(tempRoot.resolve("retired-wrapper-filter"));
            String priorTemplateWithStartServer = Files.readString(templateFilterPath, StandardCharsets.UTF_8)
                    .replace("+ /rclone-filter.txt", "+ /START_SERVER.bat\n+ /START_SERVER.command\n+ /rclone-filter.txt");
            Files.writeString(retiredWrapperDir.resolve("rclone-filter.txt"), priorTemplateWithStartServer, StandardCharsets.UTF_8);
            boolean retiredMigrated = SyncFilterValidator.ensureFilterIntegrity(retiredWrapperDir);
            String migratedContent = Files.readString(retiredWrapperDir.resolve("rclone-filter.txt"), StandardCharsets.UTF_8);
            if (retiredMigrated && !migratedContent.contains("START_SERVER.bat") && !migratedContent.contains("START_SERVER.command")) {
                System.out.println("  ✓ PASS: Retired + /START_SERVER.* rules auto-migrated out of strict allow-list");
            } else {
                System.err.println("  ✗ FAIL: Retired + /START_SERVER.* filter did not migrate cleanly");
                failures++;
            }

            // Tampered filter with BOTH retired + /START_SERVER.bat and foreign + /private/** must still fail closed
            Path tamperedRetiredDir = Files.createDirectories(tempRoot.resolve("tampered-retired-filter"));
            Files.writeString(tamperedRetiredDir.resolve("rclone-filter.txt"),
                    priorTemplateWithStartServer.replace("- *", "+ /private/**\n- *"), StandardCharsets.UTF_8);
            if (!SyncFilterValidator.ensureFilterIntegrity(tamperedRetiredDir)) {
                System.out.println("  ✓ PASS: Tampered filter carrying retired rules still failed closed");
            } else {
                System.err.println("  ✗ FAIL: Tampered filter carrying retired rules was accepted");
                failures++;
            }

            // Pre-rename strict filter migration: v2.1.16 filter lacking MinecraftCluster.jar* excludes auto-upgrades cleanly
            Path preRenameDir = Files.createDirectories(tempRoot.resolve("pre-rename-filter"));
            String preRenameFilter = Files.readString(templateFilterPath, StandardCharsets.UTF_8)
                    .replace("- MinecraftCluster.jar\r\n", "")
                    .replace("- MinecraftCluster.jar\n", "")
                    .replace("- MinecraftCluster.jar.update\r\n", "")
                    .replace("- MinecraftCluster.jar.update\n", "");
            Files.writeString(preRenameDir.resolve("rclone-filter.txt"), preRenameFilter, StandardCharsets.UTF_8);
            boolean preRenameUpgraded = SyncFilterValidator.ensureFilterIntegrity(preRenameDir);
            String upgradedContent = Files.readString(preRenameDir.resolve("rclone-filter.txt"), StandardCharsets.UTF_8);
            if (preRenameUpgraded && upgradedContent.contains("- MinecraftCluster.jar")
                    && upgradedContent.contains("- MinecraftCluster.jar.update")) {
                System.out.println("  ✓ PASS: Pre-rename v2.1.16 strict filter auto-upgraded to exclude MinecraftCluster.jar*");
            } else {
                System.err.println("  ✗ FAIL: Pre-rename strict filter did not auto-upgrade cleanly");
                failures++;
            }

            // Tampered pre-rename filter missing /config.json exclusion must still fail closed
            Path tamperedPreRenameDir = Files.createDirectories(tempRoot.resolve("tampered-pre-rename-filter"));
            Files.writeString(tamperedPreRenameDir.resolve("rclone-filter.txt"),
                    preRenameFilter.replace("- /config.json", ""), StandardCharsets.UTF_8);
            if (!SyncFilterValidator.ensureFilterIntegrity(tamperedPreRenameDir)) {
                System.out.println("  ✓ PASS: Pre-rename filter missing /config.json exclusion failed closed");
            } else {
                System.err.println("  ✗ FAIL: Pre-rename filter missing /config.json exclusion was accepted");
                failures++;
            }

            Path writeFailureRoot = Files.createTempFile(tempRoot, "filter-write-failure-", ".tmp");
            boolean writeFailureRejected = !SyncFilterValidator.ensureFilterIntegrity(writeFailureRoot);
            MockRcloneHarness.reset();
            CloudSyncService.pushToB2(writeFailureRoot, MockRcloneHarness.getMockRclonePath(),
                    "CLUSTER:unit-test-bucket/server", "FilterTestHost", 12, "10M", false);
            boolean cloudCopyBlocked = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(invocation -> invocation.startsWith("copy"));
            if (writeFailureRejected && cloudCopyBlocked) {
                System.out.println("  ✓ PASS: Filter creation write failure blocked cloud upload");
            } else {
                System.err.println("  ✗ FAIL: Filter write failure did not block cloud upload (rejected="
                    + writeFailureRejected + ", copyBlocked=" + cloudCopyBlocked + ")");
                failures++;
            }
        } catch (Exception e) {
            System.err.println("  ✗ FAIL: Behavioral filter parity test threw exception: " + e.getMessage());
            e.printStackTrace(System.err);
            failures++;
        } finally {
            if (tempRoot != null) {
                try (java.util.stream.Stream<Path> walk = Files.walk(tempRoot)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
                } catch (Exception ignored) {}
            }
        }
        return failures;
    }

    private static Path findLocalRcloneBinary() {
        boolean isWin = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
        String binName = isWin ? "rclone.exe" : "rclone";
        for (Path candidate : java.util.List.of(
                Paths.get("dist", "bin", binName),
                Paths.get("minecraft-server", "bin", binName))) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath();
            }
        }
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            Path registryFile = Paths.get(userHome, ".minecraft-cluster", "clusters.json");
            if (Files.isRegularFile(registryFile)) {
                try {
                    String json = Files.readString(registryFile, StandardCharsets.UTF_8);
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
                    while (m.find()) {
                        String raw = m.group(1).replace("\\\\", "\\");
                        Path p = Paths.get(raw, "bin", binName);
                        if (Files.isRegularFile(p)) {
                            return p.toAbsolutePath();
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private static java.util.Set<String> evaluateFilterSet(Path filterFile, Path serverDir, Path localRclone) throws Exception {
        java.util.Set<String> javaEval = evaluateRcloneFilterJava(filterFile, serverDir);
        if (localRclone == null) {
            return javaEval;
        }
        java.util.Set<String> realEval = runRealRcloneLsf(filterFile, serverDir, localRclone, java.util.List.of());
        if (!realEval.equals(javaEval)) {
            throw new IllegalStateException("Pure-Java filter engine diverged from real rclone on "
                + filterFile.getFileName() + ": diff=" + symmetricDiff(realEval, javaEval));
        }
        return realEval;
    }

    private static java.util.Set<String> runRealRcloneLsf(Path filterFile, Path serverDir, Path localRclone, java.util.List<String> extraFlags) throws Exception {
        boolean isWin = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
        java.util.Set<String> realEval = new java.util.TreeSet<>();
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(localRclone.toString());
        cmd.add("lsf");
        cmd.add("--recursive");
        cmd.add("--files-only");
        cmd.add("--quiet");
        cmd.add("--config");
        cmd.add(isWin ? "NUL" : "/dev/null");
        cmd.add("--filter-from");
        cmd.add(filterFile.toAbsolutePath().toString());
        cmd.addAll(extraFlags);
        cmd.add(".");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(serverDir.toFile());
        pb.redirectErrorStream(false);
        Process p = pb.start();
        java.util.concurrent.CompletableFuture<String> stderrDrain = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try (java.io.InputStream es = p.getErrorStream()) {
                return new String(es.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                return "";
            }
        });
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim().replace('\\', '/');
                if (!trimmed.isEmpty()) {
                    realEval.add(trimmed);
                }
            }
        }
        int code = p.waitFor();
        String stderrText = stderrDrain.get();
        if (code != 0) {
            throw new IllegalStateException("Local rclone lsf exited with code " + code + " for " + filterFile + ": " + stderrText);
        }
        return realEval;
    }

    private static java.util.Set<String> evaluateRcloneFilterJava(Path filterFile, Path serverDir) throws Exception {
        java.util.List<String> rules = SyncFilterValidator.parseRcloneFilterRules(filterFile);
        java.util.Set<String> included = new java.util.TreeSet<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(serverDir)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String rel = serverDir.relativize(file).toString().replace('\\', '/');
                if (SyncFilterValidator.matchesRcloneRules(rel, rules)) {
                    included.add(rel);
                }
            });
        }
        return included;
    }

    private static int verifyAdminDistFilter() {
        int failures = 0;
        Path tempRoot = null;
        try {
            Path distFilter = Paths.get("templates", "admin-dist-filter.txt");
            if (!Files.exists(distFilter)) {
                System.err.println("  ✗ FAIL: templates/admin-dist-filter.txt not found.");
                return 1;
            }
            tempRoot = Files.createTempDirectory("mc-admin-dist-filter-");
            java.util.List<String> mustInclude = java.util.List.of(
                "plugins/Essentials/config.yml",
                "server.properties",
                "bukkit.yml",
                "spigot.yml",
                "commands.yml",
                "permissions.yml",
                "help.yml",
                "paper.yml",
                "wepif.yml",
                "config/paper-global.yml",
                "rclone-filter.txt",
                "admin-dist-filter.txt"
            );
            java.util.List<String> mustExclude = java.util.List.of(
                "config.json",
                "[template]config.json",
                "custom.template.json",
                "playit.toml",
                "plugins/ClusterGuard.jar",
                "plugins/ClusterGuard-2.1.16.jar",
                "plugins/SomePlugin/settings.toml",
                "plugins/playit-gg/config.yml",
                "plugins/playit-proxy.jar",
                "world/level.dat",
                "world_nether/DIM-1/level.dat",
                "MinecraftCluster.jar",
                "ServerLauncher.jar",
                "MinecraftCluster.exe",
                "START_SERVER.bat",
                "START_SERVER.command",
                "LAUNCH_ORCHESTRATOR.bat",
                "LAUNCH_ORCHESTRATOR.command",
                "LAUNCH_ORCHESTRATOR.sh",
                "Setup_Desktop_Shortcut.bat",
                "Setup_Mac_App.command",
                "tools/helper.txt",
                "mods/some-mod.jar",
                ".env"
            );
            for (String rel : mustInclude) {
                Path p = tempRoot.resolve(rel);
                Files.createDirectories(p.getParent());
                Files.writeString(p, "dist:" + rel, StandardCharsets.UTF_8);
            }
            for (String rel : mustExclude) {
                Path p = tempRoot.resolve(rel);
                Files.createDirectories(p.getParent());
                Files.writeString(p, "excl:" + rel, StandardCharsets.UTF_8);
            }
            java.util.Set<String> included = evaluateFilterSet(distFilter, tempRoot, findLocalRcloneBinary());
            java.util.Set<String> expected = new java.util.TreeSet<>(mustInclude);
            if (!included.equals(expected)) {
                System.err.println("  ✗ FAIL: templates/admin-dist-filter.txt drifted: diff=" + symmetricDiff(included, expected));
                failures++;
            } else {
                System.out.println("  ✓ PASS: templates/admin-dist-filter.txt includes all " + mustInclude.size()
                    + " admin dist assets & blocks secrets/worlds/mods");
            }

            // Verify SyncFilterValidator.ensureAdminFilterIntegrity initializes missing filter and rejects tampered filters lacking critical excludes
            Path adminGuardDir = Files.createDirectories(tempRoot.resolve("admin-filter-guard"));
            boolean createdAdmin = SyncFilterValidator.ensureAdminFilterIntegrity(adminGuardDir);
            String createdAdminContent = Files.exists(adminGuardDir.resolve("admin-dist-filter.txt"))
                    ? Files.readString(adminGuardDir.resolve("admin-dist-filter.txt"), StandardCharsets.UTF_8) : "";
            Files.writeString(adminGuardDir.resolve("admin-dist-filter.txt"), "+ /plugins/**\n- *\n", StandardCharsets.UTF_8);
            boolean healedAdmin = SyncFilterValidator.ensureAdminFilterIntegrity(adminGuardDir);
            String healedAdminContent = Files.readString(adminGuardDir.resolve("admin-dist-filter.txt"), StandardCharsets.UTF_8);
            if (createdAdmin && healedAdmin
                    && createdAdminContent.contains("- cluster.lock")
                    && healedAdminContent.contains("- /plugins/ClusterGuard.jar")
                    && healedAdminContent.contains("- *.bat")
                    && healedAdminContent.contains("- /logs/**")
                    && healedAdminContent.contains("- /tools/**")) {
                System.out.println("  ✓ PASS: SyncFilterValidator.ensureAdminFilterIntegrity auto-initializes & heals missing admin excludes");
            } else {
                System.err.println("  ✗ FAIL: ensureAdminFilterIntegrity failed to initialize or heal tampered admin-dist-filter.txt");
                failures++;
            }
        } catch (Exception e) {
            System.err.println("  ✗ FAIL: Admin dist filter test threw exception: " + e.getMessage());
            failures++;
        } finally {
            deleteRecursively(tempRoot);
        }
        return failures;
    }

    private static int verifyWorldStructureValidation() {
        int failures = 0;
        Path tempRoot = null;
        try {
            tempRoot = Files.createTempDirectory("mc-world-structure-");
            Path localRclone = findLocalRcloneBinary();
            Path filterTemplate = Paths.get("templates", "rclone-filter.txt");

            // Case 1: Normal Paper + Vanilla + Fabric/Forge internal dimensions + standard multiverse 'world_*' -> MUST PASS
            Path normalDir = Files.createDirectories(tempRoot.resolve("normal-paper-and-mod-dims"));
            Files.copy(filterTemplate, normalDir.resolve("rclone-filter.txt"));
            writeSampleFile(normalDir.resolve("server.properties"), "level-name=world\nmotd=Valid Cluster\n");
            writeSampleFile(normalDir.resolve("world/level.dat"), "overworld");
            writeSampleFile(normalDir.resolve("world/region/r.0.0.mca"), "chunk");
            writeSampleFile(normalDir.resolve("world/DIM-1/region/r.0.0.mca"), "vanilla-nether");
            writeSampleFile(normalDir.resolve("world/DIM1/region/r.0.0.mca"), "vanilla-end");
            writeSampleFile(normalDir.resolve("world/dimensions/custom_mod/void_realm/region/r.0.0.mca"), "datapack-dim");
            writeSampleFile(normalDir.resolve("world_nether/DIM-1/region/r.0.0.mca"), "paper-nether");
            writeSampleFile(normalDir.resolve("world_the_end/DIM1/region/r.0.0.mca"), "paper-end");
            writeSampleFile(normalDir.resolve("world_creative/level.dat"), "multiverse-world-prefixed");
            writeSampleFile(normalDir.resolve("plugins/Essentials/config.yml"), "plugin");
            writeSampleFile(normalDir.resolve("config/paper-global.yml"), "paper-cfg");
            writeSampleFile(normalDir.resolve("bin/core.dat"), "jar");
            writeSampleFile(normalDir.resolve("logs/latest.log"), "log");

            WorldStructureValidationResult validRes = CloudSyncService.validateWorldStructureForSync(normalDir);
            if (!validRes.valid() || !validRes.issues().isEmpty()) {
                System.err.println("  ✗ FAIL: Standard Paper + Vanilla/Modded internal world structure flagged false error: " + validRes.issues());
                failures++;
            } else {
                System.out.println("  ✓ PASS: Normal world/world_nether/world_the_end/world_* & internal DIM*/dimensions pass structure check");
            }

            // Case 2: Plugin creates custom root dimensions not starting with 'world' (Multiverse skyblock/, lobby/, the_aether/)
            Path customDimDir = Files.createDirectories(tempRoot.resolve("plugin-custom-dimensions"));
            Files.copy(filterTemplate, customDimDir.resolve("rclone-filter.txt"));
            writeSampleFile(customDimDir.resolve("server.properties"), "level-name=world\n");
            writeSampleFile(customDimDir.resolve("world/level.dat"), "overworld");
            writeSampleFile(customDimDir.resolve("skyblock/level.dat"), "uncovered-skyblock");
            writeSampleFile(customDimDir.resolve("lobby/region/r.0.0.mca"), "uncovered-lobby");
            writeSampleFile(customDimDir.resolve("the_aether/DIM1/region/r.0.0.mca"), "uncovered-aether");

            WorldStructureValidationResult customRes = CloudSyncService.validateWorldStructureForSync(customDimDir);
            String joinedCustom = String.join(" | ", customRes.issues());
            if (customRes.valid()
                    || !joinedCustom.contains("skyblock/")
                    || !joinedCustom.contains("lobby/")
                    || !joinedCustom.contains("the_aether/")
                    || !customRes.detailedMessage().contains("Contact your cluster Admin")) {
                System.err.println("  ✗ FAIL: Uncovered plugin dimension directories were not properly rejected: " + customRes.issues());
                failures++;
            } else {
                System.out.println("  ✓ PASS: Blocked custom plugin dimensions ('skyblock/', 'lobby/', 'the_aether/') with Admin guidance");
            }
            if (localRclone != null) {
                java.util.Set<String> rcloneOut = runRealRcloneLsf(filterTemplate, customDimDir, localRclone, java.util.List.of());
                if (rcloneOut.contains("skyblock/level.dat") || rcloneOut.contains("lobby/region/r.0.0.mca")) {
                    System.err.println("  ✗ FAIL: Expected real rclone to exclude uncovered plugin dims under default-deny.");
                    failures++;
                }
            }

            // Case 3: Modified server.properties level-name ('smp_realm') + Paper 'smp_realm_nether/'
            Path renamedLevelDir = Files.createDirectories(tempRoot.resolve("renamed-level-name"));
            Files.copy(filterTemplate, renamedLevelDir.resolve("rclone-filter.txt"));
            writeSampleFile(renamedLevelDir.resolve("server.properties"), "level-name=smp_realm\n");
            writeSampleFile(renamedLevelDir.resolve("smp_realm/level.dat"), "custom-level");
            writeSampleFile(renamedLevelDir.resolve("smp_realm_nether/DIM-1/region/r.0.0.mca"), "custom-nether");

            WorldStructureValidationResult renamedRes = CloudSyncService.validateWorldStructureForSync(renamedLevelDir);
            String joinedRenamed = String.join(" | ", renamedRes.issues());
            if (renamedRes.valid() || !joinedRenamed.contains("level-name=smp_realm") || !joinedRenamed.contains("smp_realm_nether/")) {
                System.err.println("  ✗ FAIL: Custom server.properties level-name='smp_realm' was not caught: " + renamedRes.issues());
                failures++;
            } else {
                System.out.println("  ✓ PASS: Blocked custom 'level-name=smp_realm' and 'smp_realm_nether/'");
            }

            // Case 4: Modded Forge / Fabric / NeoForge directory layout (mods/, kubejs/, defaultconfigs/, root datapacks/)
            Path moddedDir = Files.createDirectories(tempRoot.resolve("modded-server-layout"));
            Files.copy(filterTemplate, moddedDir.resolve("rclone-filter.txt"));
            writeSampleFile(moddedDir.resolve("server.properties"), "level-name=world\n");
            writeSampleFile(moddedDir.resolve("world/level.dat"), "overworld");
            writeSampleFile(moddedDir.resolve("mods/create-mc1.21.jar"), "mod-jar");
            writeSampleFile(moddedDir.resolve("kubejs/server_scripts/recipes.js"), "kjs");
            writeSampleFile(moddedDir.resolve("defaultconfigs/mod-server.toml"), "cfg");
            writeSampleFile(moddedDir.resolve("datapacks/global_pack/pack.mcmeta"), "dp");

            WorldStructureValidationResult moddedRes = CloudSyncService.validateWorldStructureForSync(moddedDir);
            String joinedModded = String.join(" | ", moddedRes.issues());
            if (moddedRes.valid()
                    || !joinedModded.contains("mods/")
                    || !joinedModded.contains("kubejs/")
                    || !joinedModded.contains("defaultconfigs/")
                    || !joinedModded.contains("datapacks/")) {
                System.err.println("  ✗ FAIL: Modded server directories were not caught: " + moddedRes.issues());
                failures++;
            } else {
                System.out.println("  ✓ PASS: Blocked unsupported modded directories ('mods/', 'kubejs/', 'defaultconfigs/', root 'datapacks/')");
            }

            // Case 5: World backup unpacked one directory too high (level.dat, region/, DIM-1/ directly in root)
            Path rootUnpackedDir = Files.createDirectories(tempRoot.resolve("unpacked-in-root"));
            Files.copy(filterTemplate, rootUnpackedDir.resolve("rclone-filter.txt"));
            writeSampleFile(rootUnpackedDir.resolve("server.properties"), "level-name=world\n");
            writeSampleFile(rootUnpackedDir.resolve("level.dat"), "stray-root-level");
            writeSampleFile(rootUnpackedDir.resolve("region/r.0.0.mca"), "stray-root-region");
            writeSampleFile(rootUnpackedDir.resolve("DIM-1/region/r.0.0.mca"), "stray-root-dim");

            WorldStructureValidationResult rootUnpackedRes = CloudSyncService.validateWorldStructureForSync(rootUnpackedDir);
            String joinedUnpacked = String.join(" | ", rootUnpackedRes.issues());
            if (rootUnpackedRes.valid() || !joinedUnpacked.contains("Unpacked world data in server root")) {
                System.err.println("  ✗ FAIL: World unpacked into server root was not caught: " + rootUnpackedRes.issues());
                failures++;
            } else {
                System.out.println("  ✓ PASS: Blocked world data unpacked directly into server root");
            }
        } catch (Exception e) {
            System.err.println("  ✗ FAIL: Startup world structure validation test threw exception: " + e.getMessage());
            e.printStackTrace(System.err);
            failures++;
        } finally {
            deleteRecursively(tempRoot);
        }
        return failures;
    }

    private static void writeSampleFile(Path path, String content) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private static java.util.Set<String> symmetricDiff(java.util.Set<String> a, java.util.Set<String> b) {
        java.util.Set<String> diff = new java.util.TreeSet<>(a);
        diff.addAll(b);
        java.util.Set<String> common = new java.util.TreeSet<>(a);
        common.retainAll(b);
        diff.removeAll(common);
        return diff;
    }

    private static String extractMethodBody(String source, String methodSignature) {
        int idx = source.indexOf(methodSignature);
        if (idx == -1) return null;
        int startBrace = source.indexOf("{", idx);
        if (startBrace == -1) return null;

        int depth = 1;
        for (int i = startBrace + 1; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(startBrace, i + 1);
                }
            }
        }
        return null;
    }
}
