import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.cluster.StarterPackArchive;
import com.cluster.server.HostMotd;
import com.cluster.server.PaperDownloader;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * Unit Test: TestStarterPackLifecycle
 *
 * Verifies the complete offline export and import lifecycle of starter packs:
 * 1. Exports server directory to a zip archive.
 * 2. Asserts security scrubbing: sensitive credentials (config.json) are strictly EXCLUDED.
 * 3. Asserts essential game assets (world, plugins, core.dat, playit.toml, manifest) are INCLUDED.
 * 4. Imports the package into a clean target directory and validates byte-level fidelity,
 *    EULA acceptance, and generation session alignment.
 *
 * Runs 100% locally in ephemeral temporary sandboxes without touching production assets.
 */
public class TestStarterPackLifecycle {

    public static void main(String[] args) {
        System.out.println("Running TestStarterPackLifecycle...");
        Path tempSrc = null;
        Path tempZip = null;
        Path tempDest = null;
        Path updateZip = null;

        try {
            tempSrc = Files.createTempDirectory("test-starterpack-src");
            tempZip = Files.createTempFile("test-starterpack-export", ".zip");
            tempDest = Files.createTempDirectory("test-starterpack-dest");

            // 1. Populate source directory with mock server files
            Path worldDir = tempSrc.resolve("world");
            Path regionDir = worldDir.resolve("region");
            Files.createDirectories(regionDir);
            Files.writeString(worldDir.resolve("level.dat"), "MOCK_LEVEL_DAT_CONTENT", StandardCharsets.UTF_8);
            Files.writeString(regionDir.resolve("r.0.0.mca"), "MOCK_CHUNK_DATA", StandardCharsets.UTF_8);
            Path serverProperties = tempSrc.resolve("server.properties");
            Files.writeString(serverProperties, "# test properties\r\nmotd=Cluster Test Server\r\nserver-port=25565\r\n",
                    StandardCharsets.UTF_8);
            byte[] originalServerProperties = Files.readAllBytes(serverProperties);
            try {
                HostMotd.applyHosterMotd(tempSrc, "HostAlpha");
                Properties runtimeProperties = new Properties();
                try (Reader reader = Files.newBufferedReader(serverProperties, StandardCharsets.UTF_8)) {
                    runtimeProperties.load(reader);
                }
                assertEquals(runtimeProperties.getProperty("motd"),
                        "Cluster Test Server\nCurrently hosted by: HostAlpha",
                        "Hoster MOTD must be encoded as a second line in Java server.properties");

                boolean exportBlockedDuringOverride = false;
                try {
                    StarterPackArchive.exportStarterPack(tempSrc, tempZip, msg -> {});
                } catch (IOException expected) {
                    exportBlockedDuringOverride = expected.getMessage().contains("temporary hoster MOTD");
                }
                assertTrue(exportBlockedDuringOverride,
                        "Co-host export must not package server.properties while the temporary hoster MOTD is active");
                HostMotd.restoreHosterMotdAfterServerReady(tempSrc);
                assertTrue(Arrays.equals(originalServerProperties, Files.readAllBytes(serverProperties)),
                        "Successful startup must restore the exact original server.properties bytes");
            } finally {
                HostMotd.restoreHosterMotdAfterServerReady(tempSrc);
            }

            Properties staleProperties = new Properties();
            staleProperties.setProperty("motd", "Cluster Test Server\nCurrently hosted by: PreviousHost");
            StringWriter staleWriter = new StringWriter();
            staleProperties.store(staleWriter, null);
            Files.writeString(serverProperties, staleWriter.toString(), StandardCharsets.UTF_8);
            try {
                HostMotd.applyHosterMotd(tempSrc, "HostBeta");
                Properties recoveredProperties = new Properties();
                try (Reader reader = Files.newBufferedReader(serverProperties, StandardCharsets.UTF_8)) {
                    recoveredProperties.load(reader);
                }
                assertEquals(recoveredProperties.getProperty("motd"),
                        "Cluster Test Server\nCurrently hosted by: HostBeta",
                        "A leftover hoster line must be replaced rather than stacked after an interrupted prior run");
            } finally {
                HostMotd.restoreHosterMotdAfterServerReady(tempSrc);
            }

            Path emptyPropertiesRoot = tempSrc.resolve("without-server-properties");
            Files.createDirectories(emptyPropertiesRoot);
            try {
                HostMotd.applyHosterMotd(emptyPropertiesRoot, "HostGamma");
                Path generatedProperties = emptyPropertiesRoot.resolve("server.properties");
                Properties generated = new Properties();
                try (Reader reader = Files.newBufferedReader(generatedProperties, StandardCharsets.UTF_8)) {
                    generated.load(reader);
                }
                assertEquals(generated.getProperty("motd"),
                        "A Minecraft Server\nCurrently hosted by: HostGamma",
                        "Missing server.properties must receive a temporary default MOTD");
                HostMotd.restoreHosterMotdAfterServerReady(emptyPropertiesRoot);
                assertTrue(!Files.exists(generatedProperties),
                        "Restoring a generated properties file must remove it when none originally existed");
            } finally {
                HostMotd.restoreHosterMotdAfterServerReady(emptyPropertiesRoot);
            }

            Path binDir = tempSrc.resolve("bin");
            Files.createDirectories(binDir);
            byte[] mockPaperBytes = "MOCK_PAPER_CORE_BINARY".getBytes(StandardCharsets.UTF_8);
            Files.write(binDir.resolve("core.dat"), mockPaperBytes);
            String mockPaperSha = PaperDownloader.sha256Hex(binDir.resolve("core.dat"));
            PaperDownloader.writeCoreState(tempSrc, new PaperDownloader.CoreMetadata(
                    "paper", "26.3", 237, mockPaperSha, "2026-11-29T00:00:00Z"));
            Files.writeString(binDir.resolve("rclone.exe"), "MOCK_RCLONE_EXE", StandardCharsets.UTF_8);
            Files.writeString(binDir.resolve("playit.exe"), "MOCK_PLAYIT_EXE", StandardCharsets.UTF_8);
            Files.writeString(binDir.resolve("icon.ico"), "MOCK_ICON", StandardCharsets.UTF_8);
            Files.createDirectories(tempSrc.resolve("tools"));
            Files.writeString(tempSrc.resolve("tools").resolve("setup_shortcut.ps1"), "# shortcut\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("MinecraftCluster.exe"), "MOCK_EXE", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("MinecraftCluster.jar"), "MOCK_NEW_JAR", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("ServerLauncher.jar"), "MOCK_JAR", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("LAUNCH_ORCHESTRATOR.bat"), "@echo off\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("START_SERVER.bat"), "@echo off\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("Setup_Desktop_Shortcut.bat"), "@echo off\n", StandardCharsets.UTF_8);

            // Multi-dimension worlds + Paper /config + root YAML configs + legacy PlayIt plugin (should be scrubbed)
            Path netherRegion = tempSrc.resolve("world_nether").resolve("DIM-1").resolve("region");
            Path endRegion = tempSrc.resolve("world_the_end").resolve("DIM1").resolve("region");
            Files.createDirectories(netherRegion);
            Files.createDirectories(endRegion);
            Files.writeString(netherRegion.resolve("r.0.0.mca"), "NETHER_CHUNK", StandardCharsets.UTF_8);
            Files.writeString(endRegion.resolve("r.0.0.mca"), "END_CHUNK", StandardCharsets.UTF_8);

            Path configDir = tempSrc.resolve("config");
            Files.createDirectories(configDir);
            Files.writeString(configDir.resolve("paper-global.yml"), "version: 29\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("permissions.yml"), "groups: {}\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("usercache.json"), "[]\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("START_SERVER.command"), "#!/bin/sh\n", StandardCharsets.UTF_8);

            Path pluginsDir = tempSrc.resolve("plugins");
            Files.createDirectories(pluginsDir.resolve("playit-gg"));
            Files.writeString(pluginsDir.resolve("ClusterGuard.jar"), "MOCK_CLUSTER_GUARD_JAR", StandardCharsets.UTF_8);
            Files.writeString(pluginsDir.resolve("ClusterGuard-2.1.16.jar"), "MOCK_VERSIONED_GUARD_JAR", StandardCharsets.UTF_8);
            Files.writeString(pluginsDir.resolve("ThirdPartyPlugin.jar"), "MOCK_THIRD_PARTY_PLUGIN", StandardCharsets.UTF_8);
            Files.writeString(binDir.resolve(".cluster_guard_state.json"),
                    "{\"release_version\":\"2.1.16\",\"sha256\":\"abc\",\"asset_url\":\"local-install-fallback\"}\n",
                    StandardCharsets.UTF_8);
            Files.writeString(pluginsDir.resolve("playit-gg").resolve("config.yml"), "legacy-secret\n", StandardCharsets.UTF_8);
            Files.writeString(pluginsDir.resolve("playit-legacy.jar"), "LEGACY_JAR\n", StandardCharsets.UTF_8);

            Files.writeString(tempSrc.resolve("playit.toml"), "secret_key = \"test_secret_12345\"\n", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("eula.txt"), "eula=false\n", StandardCharsets.UTF_8);

            // Manifest & Session at Generation #28
            Files.writeString(tempSrc.resolve(".cluster_session"), "28", StandardCharsets.UTF_8);
            Files.writeString(tempSrc.resolve("manifest.json"),
                    "{\"generation\":28,\"last_host\":\"TestHostNode\",\"timestamp\":\"2026-11-18T21:24:00Z\",\"orchestrator_version\":\"2.1.11\"}",
                    StandardCharsets.UTF_8);

            // Sensitive cloud configuration that MUST NOT be exported
            Files.writeString(tempSrc.resolve("config.json"),
                    "{\"b2_bucket\":\"secret-bucket\",\"b2_key_id\":\"K123\",\"b2_application_key\":\"SUPER_SECRET_KEY\"}",
                    StandardCharsets.UTF_8);

            // 2. Execute exportStarterPack
            StarterPackArchive.exportStarterPack(tempSrc, tempZip, msg -> {});
            assertTrue(Files.exists(tempZip), "Exported zip archive must exist");
            assertTrue(Files.size(tempZip) > 0, "Exported zip must not be empty");

            // 3. Inspect Zip Archive Entries
            Set<String> zipEntries = new HashSet<>();
            try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(tempZip))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    zipEntries.add(entry.getName());
                    zis.closeEntry();
                }
            }

            // Security, legacy scrub, and lean-pack exclusions (app installers already ship binaries & scripts)
            assertFalse(zipEntries.contains("config.json"), "SECURITY LEAK: config.json must NEVER be included in starter pack!");
            assertFalse(zipEntries.contains("plugins/playit-gg/config.yml"), "Legacy plugins/playit-gg must be skipped during export");
            assertFalse(zipEntries.contains("plugins/playit-legacy.jar"), "Legacy playit plugin JAR must be skipped during export");
            assertFalse(zipEntries.contains("bin/core.dat"), "Official Paper core.dat must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("bin/rclone.exe"), "bin/rclone.exe must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("bin/playit.exe"), "bin/playit.exe must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("bin/icon.ico"), "bin/icon.ico must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("MinecraftCluster.exe"), "MinecraftCluster.exe must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("MinecraftCluster.jar"), "MinecraftCluster.jar must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("ServerLauncher.jar"), "ServerLauncher.jar must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("LAUNCH_ORCHESTRATOR.bat"), "LAUNCH_ORCHESTRATOR.bat must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("START_SERVER.bat"), "START_SERVER.bat must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("START_SERVER.command"), "START_SERVER.command must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("Setup_Desktop_Shortcut.bat"), "Setup_Desktop_Shortcut.bat must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains("tools/setup_shortcut.ps1"), "tools/ scripts must be omitted from lean co-host pack");
            assertFalse(zipEntries.contains(".cluster_session"), "Redundant .cluster_session must be omitted from lean co-host pack");

            // Essential cluster data inclusions
            assertTrue(zipEntries.contains("world/level.dat"), "world/level.dat must be included");
            assertTrue(zipEntries.contains("world/region/r.0.0.mca"), "world region files must be included");
            assertTrue(zipEntries.contains("world_nether/DIM-1/region/r.0.0.mca"), "world_nether region files must be included");
            assertTrue(zipEntries.contains("world_the_end/DIM1/region/r.0.0.mca"), "world_the_end region files must be included");
            assertTrue(zipEntries.contains("config/paper-global.yml"), "config/paper-global.yml must be included");
            assertTrue(zipEntries.contains("bin/.core_state.json"), "bin/.core_state.json metadata must be included");
            assertFalse(zipEntries.contains("bin/.cluster_guard_state.json"), "bin/.cluster_guard_state.json must be excluded from co-host packs");
            assertFalse(zipEntries.contains("plugins/ClusterGuard.jar"), "plugins/ClusterGuard.jar must be excluded from co-host packs (distributed via GitHub Releases)");
            assertFalse(zipEntries.contains("plugins/ClusterGuard-2.1.16.jar"), "Versioned ClusterGuard JARs must be excluded from co-host packs");
            assertTrue(zipEntries.contains("plugins/ThirdPartyPlugin.jar"), "Third-party plugin JARs must still be included");
            assertTrue(zipEntries.contains("server.properties"), "server.properties must be included");
            assertTrue(zipEntries.contains("permissions.yml"), "permissions.yml must be included");
            assertTrue(zipEntries.contains("usercache.json"), "usercache.json must be included");
            assertTrue(zipEntries.contains("playit.toml"), "playit.toml must be included");
            assertTrue(zipEntries.contains("manifest.json"), "manifest.json must be included");
            assertTrue(zipEntries.contains("eula.txt"), "eula.txt must be included");

            // Custom core fallback: non-Paper core.dat MUST still be bundled when core_source != paper
            Path customSrc = Files.createTempDirectory("test-starterpack-custom");
            Path customZip = Files.createTempFile("test-starterpack-custom", ".zip");
            try {
                Files.createDirectories(customSrc.resolve("world"));
                Files.writeString(customSrc.resolve("world").resolve("level.dat"), "CUSTOM_LEVEL", StandardCharsets.UTF_8);
                Files.createDirectories(customSrc.resolve("bin"));
                Files.writeString(customSrc.resolve("bin").resolve("core.dat"), "CUSTOM_PURPUR_JAR", StandardCharsets.UTF_8);
                Files.writeString(customSrc.resolve("bin").resolve("rclone.exe"), "MOCK_RCLONE_EXE", StandardCharsets.UTF_8);
                StarterPackArchive.exportStarterPack(customSrc, customZip, msg -> {});
                Set<String> customEntries = new HashSet<>();
                try (ZipInputStream czis = new ZipInputStream(Files.newInputStream(customZip))) {
                    ZipEntry ce;
                    while ((ce = czis.getNextEntry()) != null) {
                        customEntries.add(ce.getName());
                        czis.closeEntry();
                    }
                }
                assertTrue(customEntries.contains("bin/core.dat"), "Custom non-Paper bin/core.dat must still be packaged");
                assertFalse(customEntries.contains("bin/rclone.exe"), "Custom core export must still omit bin/rclone.exe");
            } finally {
                Files.deleteIfExists(customZip);
                safeDeleteDir(customSrc);
            }

            // 4. Execute importStarterPack into clean destination (app binaries remain solely in Installed App folder)
            String clusterId = StarterPackArchive.importStarterPack(tempZip, tempDest, null, msg -> {});
            assertNotNull(clusterId, "Import must return a valid cluster ID");

            // Verify unpacked destination files & onboarding readiness (no config.json until co-host enters mc-cluster:// invite key)
            assertFalse(Files.exists(tempDest.resolve("config.json")),
                    "Imported GUI cohost pack must leave config.json unset so new co-host onboards with their mc-cluster:// invite key");
            assertFalse(Files.exists(tempDest.resolve("bin/core.dat")),
                    "Official Paper core.dat must stay absent after lean import until PaperMC API auto-fetch on boot");
            assertTrue(Files.exists(tempDest.resolve("world/level.dat")), "Imported world/level.dat must exist");
            assertTrue(Files.exists(tempDest.resolve("world_nether/DIM-1/region/r.0.0.mca")), "Imported world_nether must exist");
            assertTrue(Files.exists(tempDest.resolve("world_the_end/DIM1/region/r.0.0.mca")), "Imported world_the_end must exist");
            assertTrue(Files.exists(tempDest.resolve("config/paper-global.yml")), "Imported config/paper-global.yml must exist");
            assertEquals(Files.readString(tempDest.resolve("world/level.dat"), StandardCharsets.UTF_8),
                    "MOCK_LEVEL_DAT_CONTENT", "world/level.dat content must match");

            assertTrue(Files.exists(tempDest.resolve("world/region/r.0.0.mca")), "Imported region file must exist");
            assertTrue(Files.exists(tempDest.resolve("bin/.core_state.json")), "Imported bin/.core_state.json must exist");
            assertFalse(Files.exists(tempDest.resolve("bin/rclone.exe")), "App binary bin/rclone.exe must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("bin/playit.exe")), "App binary bin/playit.exe must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("MinecraftCluster.exe")), "App binary MinecraftCluster.exe must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("MinecraftCluster.jar")), "App binary MinecraftCluster.jar must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("ServerLauncher.jar")), "App binary ServerLauncher.jar must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("LAUNCH_ORCHESTRATOR.bat")), "Legacy LAUNCH_ORCHESTRATOR.bat must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("START_SERVER.bat")), "Legacy START_SERVER.bat must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("Setup_Desktop_Shortcut.bat")), "Legacy Setup_Desktop_Shortcut.bat must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("tools/setup_shortcut.ps1")), "Legacy tools/ scripts must not be copied into cluster workspace");
            assertFalse(Files.exists(tempDest.resolve("plugins/ClusterGuard.jar")),
                    "Managed ClusterGuard.jar must stay omitted during starter-pack import");
            assertFalse(Files.exists(tempDest.resolve("plugins/ClusterGuard-2.1.16.jar")),
                    "Versioned ClusterGuard JARs must stay omitted during starter-pack import");
            assertFalse(Files.exists(tempDest.resolve("bin/.cluster_guard_state.json")),
                    "Managed .cluster_guard_state.json must stay omitted during starter-pack import");
            assertTrue(Files.exists(tempDest.resolve("plugins/ThirdPartyPlugin.jar")),
                    "Third-party plugin JARs must be extracted during starter-pack import");
            assertTrue(Files.exists(tempDest.resolve("playit.toml")), "Imported playit.toml must exist");

            // EULA auto-acceptance assertion
            Path importedEula = tempDest.resolve("eula.txt");
            assertTrue(Files.exists(importedEula), "eula.txt must exist");
            assertTrue(Files.readString(importedEula).contains("eula=true"), "eula.txt must be automatically set to true");

            // Generation alignment assertion
            int importedGen = ClusterManifest.readLocalGeneration(tempDest);
            assertEquals(importedGen, 28, "Imported cluster session must be aligned to Generation #28 from manifest");

            // In-place update assertion: running Windows launcher executables must never be overwritten
            Files.writeString(tempDest.resolve("MinecraftCluster.exe"), "RUNNING_EXE", StandardCharsets.UTF_8);
            Files.writeString(tempDest.resolve("MinecraftCluster.jar"), "RUNNING_JAR", StandardCharsets.UTF_8);
            Files.writeString(tempDest.resolve("ServerLauncher.jar"), "RUNNING_LEGACY_JAR", StandardCharsets.UTF_8);
            updateZip = Files.createTempFile("test-starterpack-inplace", ".zip");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(updateZip,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING))) {
                ZipEntry exeEntry = new ZipEntry("MinecraftCluster.exe");
                zos.putNextEntry(exeEntry);
                zos.write("PACKAGED_EXE".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry jarEntry = new ZipEntry("MinecraftCluster.jar");
                zos.putNextEntry(jarEntry);
                zos.write("PACKAGED_JAR".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry legacyJarEntry = new ZipEntry("ServerLauncher.jar");
                zos.putNextEntry(legacyJarEntry);
                zos.write("PACKAGED_LEGACY_JAR".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry legacyGuardEntry = new ZipEntry("plugins/ClusterGuard.jar");
                zos.putNextEntry(legacyGuardEntry);
                zos.write("LEGACY_PACKAGED_CLUSTERGUARD".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry manifestEntry = new ZipEntry("manifest.json");
                zos.putNextEntry(manifestEntry);
                zos.write("{\"generation\":29}".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }

            int updatedGen = StarterPackArchive.updateClusterInPlace(updateZip, tempDest, msg -> {});
            assertEquals(updatedGen, 29, "In-place update must apply the sync pack generation");
            assertFalse(Files.exists(tempDest.resolve("plugins/ClusterGuard.jar")),
                    "In-place starter-pack update must ignore legacy ClusterGuard.jar entries");
            assertEquals(Files.readString(tempDest.resolve("MinecraftCluster.exe"), StandardCharsets.UTF_8),
                    "RUNNING_EXE", "Running MinecraftCluster.exe must not be overwritten in-place");
            assertEquals(Files.readString(tempDest.resolve("MinecraftCluster.jar"), StandardCharsets.UTF_8),
                    "RUNNING_JAR", "Running MinecraftCluster.jar must not be overwritten in-place");
            assertEquals(Files.readString(tempDest.resolve("ServerLauncher.jar"), StandardCharsets.UTF_8),
                    "RUNNING_LEGACY_JAR", "Legacy ServerLauncher.jar must not be overwritten in-place");
            assertTrue(Files.exists(tempDest.resolve("MinecraftCluster.jar.update")),
                    "MinecraftCluster.jar update must be staged for next restart");
            assertEquals(Files.readString(tempDest.resolve("MinecraftCluster.jar.update"), StandardCharsets.UTF_8),
                    "PACKAGED_JAR", "Staged JAR must contain the packaged MinecraftCluster launcher");
            assertTrue(Files.exists(tempDest.resolve("ServerLauncher.jar.update")),
                    "Legacy ServerLauncher.jar update must remain supported during transition");
            assertEquals(Files.readString(tempDest.resolve("ServerLauncher.jar.update"), StandardCharsets.UTF_8),
                    "PACKAGED_LEGACY_JAR", "Staged legacy JAR must contain packaged bytes");
            Files.deleteIfExists(updateZip);

            // Nested package-root regression: arbitrary wrapper folders must be flattened.
            Path nestedZip = Files.createTempFile("test-starterpack-nested", ".zip");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(nestedZip,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING))) {
                ZipEntry worldEntry = new ZipEntry("download/cohost-pack/world/level.dat");
                zos.putNextEntry(worldEntry);
                zos.write("NESTED_LEVEL_DAT".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry pluginEntry = new ZipEntry("download/cohost-pack/plugins/Example.jar");
                zos.putNextEntry(pluginEntry);
                zos.write("NESTED_PLUGIN".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry manifestEntry = new ZipEntry("download/cohost-pack/manifest.json");
                zos.putNextEntry(manifestEntry);
                zos.write("{\"generation\":30}".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                ZipEntry propertiesEntry = new ZipEntry("download/cohost-pack/server.properties");
                zos.putNextEntry(propertiesEntry);
                zos.write("motd=Nested Pack".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }

            Path nestedDest = Files.createTempDirectory("test-starterpack-nested-dest");
            try {
                StarterPackArchive.importStarterPack(nestedZip, nestedDest, null, msg -> {});
                assertTrue(Files.exists(nestedDest.resolve("world/level.dat")),
                        "Nested package root must flatten world/ to the target root");
                assertTrue(Files.exists(nestedDest.resolve("plugins/Example.jar")),
                        "Nested package root must flatten plugins/ to the target root");
                assertTrue(Files.exists(nestedDest.resolve("manifest.json")),
                        "Nested package root must flatten manifest.json to the target root");
                assertTrue(Files.exists(nestedDest.resolve("server.properties")),
                        "Nested package root must flatten server.properties to the target root");
                assertEquals(Files.readString(nestedDest.resolve("world/level.dat"), StandardCharsets.UTF_8),
                        "NESTED_LEVEL_DAT", "Nested world contents must remain intact");

                Files.writeString(nestedDest.resolve("world/level.dat"), "OLD_LEVEL_DAT", StandardCharsets.UTF_8);
                int nestedUpdateGen = StarterPackArchive.updateClusterInPlace(nestedZip, nestedDest, msg -> {});
                assertEquals(nestedUpdateGen, 30, "In-place nested update must read the nested manifest generation");
                assertEquals(Files.readString(nestedDest.resolve("world/level.dat"), StandardCharsets.UTF_8),
                        "NESTED_LEVEL_DAT", "In-place nested update must flatten and overwrite world data");
            } finally {
                Files.deleteIfExists(nestedZip);
                safeDeleteDir(nestedDest);
            }

            // Security regression: importStarterPack must strip local secrets, locks, scripts, binaries, and ClusterGuard.jar
            Path poisonedZip = Files.createTempFile("test-starterpack-poisoned", ".zip");
            Path poisonedDest = Files.createTempDirectory("test-starterpack-poisoned-dest");
            try {
                try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(poisonedZip,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING))) {
                    for (String[] entry : new String[][] {
                            {"world/level.dat", "CLEAN_WORLD"},
                            {"manifest.json", "{\"generation\":42}"},
                            {"server.properties", "motd=SafePack"},
                            {"plugins/Example.jar", "SAFE_PLUGIN"},
                            {"config.json", "{\"b2_key_id\":\"LEAK\"}"},
                            {".cluster_session", "{\"active_lock_id\":\"FORGED\"}"},
                            {"cluster.lock", "{\"released\":false}"},
                            {"MinecraftCluster.jar", "EVIL_JAR"},
                            {"bin/rclone.exe", "EVIL_RCLONE"},
                            {"plugins/ClusterGuard.jar", "EVIL_GUARD"},
                            {"LAUNCH_ORCHESTRATOR.bat", "@echo evil"}
                    }) {
                        zos.putNextEntry(new ZipEntry(entry[0]));
                        zos.write(entry[1].getBytes(StandardCharsets.UTF_8));
                        zos.closeEntry();
                    }
                }
                StarterPackArchive.importStarterPack(poisonedZip, poisonedDest, null, msg -> {});
                assertTrue(Files.exists(poisonedDest.resolve("world/level.dat")), "World file must import from sanitized pack");
                assertTrue(Files.exists(poisonedDest.resolve("plugins/Example.jar")), "Third-party plugin must import");
                assertFalse(Files.exists(poisonedDest.resolve("config.json")), "config.json must never be imported from starter pack");
                String importedSessionText = Files.readString(poisonedDest.resolve(".cluster_session"), StandardCharsets.UTF_8);
                assertFalse(importedSessionText.contains("FORGED"), "Poisoned .cluster_session entry must never be extracted from starter pack");
                ClusterSessionState.RecoveryInspection sanitizedSession = ClusterSessionState.inspect(poisonedDest);
                assertEquals(sanitizedSession.session().baseGeneration(), 42, "Sanitized .cluster_session must initialize from manifest.json");
                assertEquals(sanitizedSession.session().activeLockId(), "", "Sanitized .cluster_session must have empty active_lock_id");
                assertFalse(sanitizedSession.session().unpushedChanges(), "Sanitized .cluster_session must not inherit dirty state");
                assertFalse(sanitizedSession.session().supersededByForceUnlock(), "Sanitized .cluster_session must not inherit superseded state");
                assertFalse(Files.exists(poisonedDest.resolve("cluster.lock")), "cluster.lock must never be imported from starter pack");
                assertFalse(Files.exists(poisonedDest.resolve("MinecraftCluster.jar")), "MinecraftCluster.jar must never be imported from starter pack");
                assertFalse(Files.exists(poisonedDest.resolve("bin/rclone.exe")), "bin/rclone.exe must never be imported from starter pack");
                assertFalse(Files.exists(poisonedDest.resolve("plugins/ClusterGuard.jar")), "ClusterGuard.jar must never be imported from starter pack");
                assertFalse(Files.exists(poisonedDest.resolve("LAUNCH_ORCHESTRATOR.bat")), "Launcher scripts must never be imported from starter pack");
            } finally {
                Files.deleteIfExists(poisonedZip);
                safeDeleteDir(poisonedDest);
            }

            Path emptyZip = Files.createTempFile("test-starterpack-empty", ".zip");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(emptyZip,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING))) {
                zos.putNextEntry(new ZipEntry("just-a-folder/"));
                zos.closeEntry();
            }
            boolean emptyRejected = false;
            try {
                StarterPackArchive.importStarterPack(emptyZip,
                        Files.createTempDirectory("test-starterpack-empty-dest"), null, msg -> {});
            } catch (IOException ex) {
                emptyRejected = ex.getMessage() != null && ex.getMessage().contains("contains no files");
            } finally {
                Files.deleteIfExists(emptyZip);
            }
            assertTrue(emptyRejected, "ZIP archives containing only an empty folder must be rejected");

            // Windows-only proof: a running executable is locked, reproducing the legacy direct-write failure.
            if (System.getProperty("os.name").toLowerCase().contains("win")) {
                String windir = System.getenv("WINDIR");
                Path systemExe = windir != null
                        ? Paths.get(windir, "System32", "cmd.exe")
                        : Paths.get("C:\\Windows\\System32\\cmd.exe");
                if (Files.exists(systemExe)) {
                    Process runningExe = null;
                    try {
                        Path runningExePath = tempDest.resolve("LegacyRunningLauncher.exe");
                        Files.copy(systemExe, runningExePath,
                                StandardCopyOption.REPLACE_EXISTING);
                        runningExe = new ProcessBuilder(runningExePath.toString(), "/c",
                                "ping", "127.0.0.1", "-n", "5", "-w", "1000").start();
                        Thread.sleep(500);

                        boolean legacyWriteFailed = false;
                        try {
                            Files.write(runningExePath, "LEGACY_REPLACEMENT".getBytes(StandardCharsets.UTF_8),
                                    StandardOpenOption.TRUNCATE_EXISTING);
                        } catch (IOException ex) {
                            legacyWriteFailed = true;
                        }

                        assertTrue(legacyWriteFailed,
                                "Legacy direct-write reproduction: running Windows executables must reject replacement");
                        System.out.println("  ✓ PASS: Legacy direct write hit the running executable file lock");
                    } finally {
                        if (runningExe != null) {
                            runningExe.destroyForcibly();
                        }
                    }
                } else {
                    System.out.println("  ↷ SKIP: Windows system executable not available for legacy lock reproduction");
                }
            } else {
                System.out.println("  ↷ SKIP: Running-executable lock reproduction requires Windows");
            }

            System.out.println("TestStarterPackLifecycle: ALL ASSERTIONS PASSED (100% SUCCESS)");

        } catch (Throwable t) {
            System.err.println("TestStarterPackLifecycle FAILED: " + t.getMessage());
            t.printStackTrace();
            System.exit(1);
        } finally {
            // Clean up temporary sandboxes
            safeDeleteDir(tempSrc);
            safeDeleteDir(tempDest);
            if (tempZip != null) {
                try { Files.deleteIfExists(tempZip); } catch (Exception ignored) {}
            }
            if (updateZip != null) {
                try { Files.deleteIfExists(updateZip); } catch (Exception ignored) {}
            }
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError("Assertion Failed: " + message);
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) throw new AssertionError("Assertion Failed: " + message);
    }

    private static void assertEquals(Object actual, Object expected, String message) {
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError(String.format("Assertion Failed: %s [Expected: %s, Actual: %s]", message, expected, actual));
        }
    }

    private static void assertNotNull(Object obj, String message) {
        if (obj == null) throw new AssertionError("Assertion Failed: " + message);
    }

    private static void safeDeleteDir(Path p) {
        if (p == null || !Files.exists(p)) return;
        try {
            try (var stream = Files.walk(p)) {
                stream.sorted(Comparator.reverseOrder())
                      .map(Path::toFile)
                      .forEach(File::delete);
            }
        } catch (Exception ignored) {}
    }
}
