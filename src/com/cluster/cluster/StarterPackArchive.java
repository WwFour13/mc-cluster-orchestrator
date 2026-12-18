package com.cluster.cluster;

import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.server.HostMotd;
import com.cluster.server.PaperDownloader;
import com.cluster.server.PlayitService;
import com.cluster.util.ClusterUtils;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Exports, imports, and applies offline co-host sync packs with ZIP slip and symlink/junction traversal protection.
 */
public final class StarterPackArchive {

    private StarterPackArchive() {}

    public static void exportStarterPack(Path rootDir, Path destZipPath, Consumer<String> logger) throws IOException {
        boolean safe = HostMotd.withSafeTransferLock(rootDir, "co-host export", () -> {
            exportStarterPackLocked(rootDir, destZipPath, logger);
        });
        if (!safe) {
            throw new IOException("Co-host export blocked because the temporary hoster MOTD is active or could not be restored.");
        }
    }

    private static void exportStarterPackLocked(Path rootDir, Path destZipPath, Consumer<String> logger) throws IOException {
        if (logger == null) logger = System.out::println;
        ClusterSessionState.RecoveryInspection sessionInsp = ClusterSessionState.inspect(rootDir);
        if (sessionInsp.session().unpushedChanges()
                || sessionInsp.session().supersededByForceUnlock()
                || sessionInsp.legacyDivergentMarkerPresent()
                || sessionInsp.session().emergencyMode()) {
            throw new IOException("Co-host export blocked while local world has unpushed, emergency, or unresolved recovery state.");
        }
        logger.accept("[Co-host Sync] Initializing package export from " + rootDir + "...");

        // Ensure eula.txt is set to eula=true
        Path eulaFile = rootDir.resolve("eula.txt");
        if (!Files.exists(eulaFile) || Files.readString(eulaFile).contains("eula=false")) {
            Files.writeString(eulaFile, "# Accepted automatically by Minecraft Cluster Orchestrator\neula=true\n");
        }

        if (destZipPath.getParent() != null && !Files.exists(destZipPath.getParent())) {
            Files.createDirectories(destZipPath.getParent());
        }

        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(destZipPath)))) {
            zos.setLevel(Deflater.DEFAULT_COMPRESSION);

            // 1. Export all world* dimensions (world, world_nether, world_the_end, world_*, etc.)
            try (var stream = Files.list(rootDir)) {
                List<Path> worldDirs = stream
                        .filter(Files::isDirectory)
                        .filter(p -> p.getFileName().toString().startsWith("world"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                for (Path worldDir : worldDirs) {
                    String dimName = worldDir.getFileName().toString();
                    logger.accept("[Co-host Sync] Packaging " + dimName + "/ save data...");
                    addDirectoryToZip(worldDir, dimName, zos, logger);
                }
            }

            // 2. Export Paper /config/ & /plugins/ directories (scrubbing legacy playit plugin artifacts)
            Path configDir = rootDir.resolve("config");
            if (Files.isDirectory(configDir)) {
                logger.accept("[Co-host Sync] Packaging Paper server config/ overrides...");
                addDirectoryToZip(configDir, "config", zos, logger);
            }
            Path pluginsDir = rootDir.resolve("plugins");
            if (Files.exists(pluginsDir)) {
                logger.accept("[Co-host Sync] Packaging plugins and configurations...");
                addDirectoryToZip(pluginsDir, "plugins", zos, logger);
            }

            // 3. Export core state metadata, and bundle bin/core.dat ONLY for custom non-Paper cores.
            // Official Paper cores & runtime helpers (rclone, playit, launchers, scripts) are already
            // installed locally via release packages or auto-fetched from PaperMC API via manifest.json.
            PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
            Path coreState = rootDir.resolve(PaperDownloader.CORE_STATE_RELATIVE_PATH);
            if (Files.exists(coreState)) {
                addFileToZip(coreState, PaperDownloader.CORE_STATE_RELATIVE_PATH, zos);
            }
            Path coreDat = rootDir.resolve("bin").resolve("core.dat");
            boolean officialPaperCore = coreMeta != null && "paper".equalsIgnoreCase(coreMeta.coreSource());
            if (Files.exists(coreDat)) {
                if (officialPaperCore) {
                    logger.accept("[Co-host Sync] Omitting bin/core.dat (official Paper core auto-fetches from PaperMC API via manifest.json).");
                } else {
                    logger.accept("[Co-host Sync] Packaging custom core.dat (non-Paper server runtime)...");
                    addFileToZip(coreDat, "bin/core.dat", zos);
                }
            }

            // 4. Export cluster configuration & world metadata (excluding config.json, launchers, scripts, .cluster_session & native binaries)
            // .cluster_session is derived cleanly from manifest.json on import/in-place update; playit.toml preserves the shared tunnel.
            String[] configFiles = {
                    "server.properties", "server-icon.png", "spigot.yml",
                    "bukkit.yml", "commands.yml", "permissions.yml", "help.yml", "paper.yml", "wepif.yml",
                    "ops.json", "whitelist.json", "banned-players.json", "banned-ips.json", "usercache.json",
                    "eula.txt", "rclone-filter.txt", "admin-dist-filter.txt",
                    "playit.toml"
            };

            for (String fName : configFiles) {
                Path f = rootDir.resolve(fName);
                if (Files.exists(f)) {
                    addFileToZip(f, fName, zos);
                }
            }

            // 5. Ensure manifest.json is embedded with the local generation tuple
            Path manifestPath = rootDir.resolve("manifest.json");
            int localGen = ClusterManifest.readLocalGeneration(rootDir);
            int localInc = ClusterManifest.readLocalIncrementalGen(rootDir);
            if (!Files.exists(manifestPath)) {
                ClusterManifest.writeLocalTupleAndManifest(rootDir, localGen, localInc, "", "");
            } else {
                ClusterSessionState.updateBaseTuplePreservingState(rootDir, localGen, localInc);
            }
            String mJson;
            if (Files.exists(manifestPath)) {
                mJson = Files.readString(manifestPath);
            } else {
                mJson = String.format("{\"generation\":%d,\"last_host\":\"%s\",\"timestamp\":\"%s\",\"orchestrator_version\":\"%s\"}",
                        localGen, ClusterUtils.getHostName(), DateTimeFormatter.ISO_INSTANT.format(Instant.now()), ClusterUtils.APP_VERSION);
            }
            ZipEntry entry = new ZipEntry("manifest.json");
            zos.putNextEntry(entry);
            zos.write(mJson.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            logger.accept("[Co-host Sync] Archive packaging complete: " + destZipPath.getFileName());
        }
    }

    private static void addFileToZip(Path file, String entryName, ZipOutputStream zos) throws IOException {
        ZipEntry entry = new ZipEntry(entryName.replace('\\', '/'));
        entry.setTime(Files.getLastModifiedTime(file).toMillis());
        zos.putNextEntry(entry);
        Files.copy(file, zos);
        zos.closeEntry();
    }

    private static void addDirectoryToZip(Path dir, String baseEntryName, ZipOutputStream zos, Consumer<String> logger) throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.forEach(path -> {
                try {
                    if (Files.isDirectory(path)) return;
                    String rel = dir.relativize(path).toString().replace('\\', '/');
                    String entryName = baseEntryName + "/" + rel;

                    // Skip temp, lock, log, and legacy PlayIt plugin files
                    String lowerEntry = entryName.toLowerCase(Locale.ROOT);
                    String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (entryName.endsWith(".tmp") || entryName.endsWith(".log") || entryName.contains(".rclone-tmp")
                            || "session.lock".equals(fileName)
                            || ("plugins".equals(baseEntryName) && isExcludedManagedPlugin(lowerEntry))) {
                        return;
                    }

                    addFileToZip(path, entryName, zos);
                } catch (Exception e) {
                    if (logger != null) logger.accept("[WARN] Could not package " + path + ": " + e.getMessage());
                }
            });
        }
    }

    private static boolean isExcludedManagedPlugin(String entryPath) {
        if (entryPath == null) return false;
        String lower = entryPath.toLowerCase(Locale.ROOT);
        if (lower.startsWith("plugins/playit-gg/")) return true;
        if (!lower.startsWith("plugins/")) return false;
        String rel = lower.substring("plugins/".length());
        if (rel.contains("/")) return false;
        return rel.contains("playit")
                || "clusterguard.jar".equals(rel)
                || (rel.startsWith("clusterguard-") && rel.endsWith(".jar"));
    }

    private static String normalizeZipEntryName(String entryName) throws IOException {
        if (entryName == null || entryName.isEmpty()) {
            throw new IOException("Sync pack contains an invalid empty entry name.");
        }
        String normalized = entryName.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:[/\\\\].*")) {
            throw new IOException("Sync pack contains an unsafe absolute entry: " + entryName);
        }
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                throw new IOException("Sync pack contains a path traversal entry: " + entryName);
            }
        }
        return normalized;
    }

    private static void validateZipEntryName(String entryName, Path targetRoot) throws IOException {
        String normalized = normalizeZipEntryName(entryName);
        ensureZipDestinationWithinRoot(targetRoot, targetRoot.resolve(normalized));
    }

    public static void ensureZipDestinationWithinRoot(Path targetRoot, Path destination) throws IOException {
        Path normalizedDestination = destination.toAbsolutePath().normalize();
        Path normalizedTarget = targetRoot.toAbsolutePath().normalize();
        if (!normalizedDestination.startsWith(normalizedTarget)) {
            throw new IOException("Sync pack entry resolves outside the target directory: " + destination);
        }

        Path realTargetRoot;
        try {
            realTargetRoot = Files.exists(normalizedTarget) ? normalizedTarget.toRealPath() : normalizedTarget;
        } catch (IOException e) {
            realTargetRoot = normalizedTarget;
        }

        Path current = normalizedDestination;
        while (current != null && !current.equals(normalizedTarget)) {
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Sync pack destination traverses a symbolic link: " + destination);
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Path realCurrent = current.toRealPath();
                    if (!realCurrent.startsWith(realTargetRoot)) {
                        throw new IOException("Sync pack destination resolves outside the target root: " + destination);
                    }
                } catch (IOException e) {
                    throw new IOException("Failed to verify real path for destination: " + destination, e);
                }
            }
            current = current.getParent();
        }
    }

    private static boolean isSyncPackMetadataEntry(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("__macosx/")
                || lower.endsWith("/.ds_store")
                || lower.endsWith("/thumbs.db")
                || lower.equals(".ds_store")
                || lower.equals("thumbs.db");
    }

    private static boolean isSyncPackMarkerPath(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        String[] segments = lower.split("/");
        if (segments.length == 0) return false;

        for (String segment : segments) {
            if ("world".equals(segment)
                    || "plugins".equals(segment)
                    || "bin".equals(segment)
                    || "manifest.json".equals(segment)
                    || ".cluster_session".equals(segment)
                    || "server.properties".equals(segment)
                    || "eula.txt".equals(segment)
                    || "playit.toml".equals(segment)
                    || "rclone-filter.txt".equals(segment)
                    || "admin-dist-filter.txt".equals(segment)
                    || "minecraftcluster.exe".equals(segment)
                    || "minecraftcluster.jar".equals(segment)
                    || "serverlauncher.jar".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static String longestCommonDirectoryPrefix(List<String> names) {
        if (names.isEmpty()) return "";

        List<String[]> splitNames = new ArrayList<>();
        for (String name : names) {
            if (!name.isEmpty()) splitNames.add(name.split("/"));
        }
        if (splitNames.isEmpty()) return "";

        int commonLength = splitNames.get(0).length;
        if (!names.get(0).endsWith("/")) commonLength--;

        for (ListIterator<String[]> it = splitNames.listIterator(1); it.hasNext();) {
            String[] other = it.next();
            int i = 0;
            while (i < commonLength && i < other.length
                    && splitNames.get(0)[i].equalsIgnoreCase(other[i])) {
                i++;
            }
            commonLength = i;
            if (commonLength == 0) break;
        }
        if (commonLength <= 0) return "";
        return String.join("/", Arrays.copyOf(splitNames.get(0), commonLength));
    }

    private static String inferSyncPackRoot(List<String> names) {
        List<String> significant = new ArrayList<>();
        for (String name : names) {
            if (!name.isEmpty() && !isSyncPackMetadataEntry(name)) {
                significant.add(name);
            }
        }
        if (significant.isEmpty()) return "";

        List<String> markerPrefixes = new ArrayList<>();
        for (String name : significant) {
            String[] segments = name.split("/");
            for (int i = 0; i < segments.length; i++) {
                String segment = segments[i].toLowerCase(Locale.ROOT);
                if ("world".equals(segment)
                        || "plugins".equals(segment)
                        || "bin".equals(segment)
                        || "manifest.json".equals(segment)
                        || ".cluster_session".equals(segment)
                        || "server.properties".equals(segment)
                        || "eula.txt".equals(segment)
                        || "playit.toml".equals(segment)
                        || "rclone-filter.txt".equals(segment)
                        || "admin-dist-filter.txt".equals(segment)
                        || "minecraftcluster.exe".equals(segment)
                        || "minecraftcluster.jar".equals(segment)
                        || "serverlauncher.jar".equals(segment)) {
                    String prefix = i == 0 ? "" : String.join("/", Arrays.copyOf(segments, i));
                    markerPrefixes.add(prefix);
                    break;
                }
            }
        }

        if (!markerPrefixes.isEmpty()) {
            String bestPrefix = "";
            int bestCount = -1;
            for (String candidate : new HashSet<>(markerPrefixes)) {
                int count = 0;
                for (String prefix : markerPrefixes) {
                    if (candidate.equalsIgnoreCase(prefix)) count++;
                }
                if (count > bestCount
                        || (count == bestCount && candidate.length() > bestPrefix.length())) {
                    bestPrefix = candidate;
                    bestCount = count;
                }
            }
            if (bestCount * 2 > markerPrefixes.size()) {
                return bestPrefix;
            }
        }

        String commonPrefix = longestCommonDirectoryPrefix(significant);
        if (!commonPrefix.isEmpty()) {
            for (String name : significant) {
                if (!name.regionMatches(true, 0, commonPrefix + "/", 0, commonPrefix.length() + 1)) {
                    return "";
                }
            }
            return commonPrefix;
        }
        return "";
    }

    private static String inspectSyncPackRoot(Path zipPath) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zipPath)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = normalizeZipEntryName(entry.getName());
                if (!entry.isDirectory() && !isSyncPackMetadataEntry(name)) {
                    names.add(name);
                }
                zis.closeEntry();
            }
        }
        if (names.isEmpty()) {
            throw new IOException("The selected ZIP contains no files.");
        }

        String root = inferSyncPackRoot(names);
        List<String> flattenedNames = new ArrayList<>();
        for (String name : names) {
            String flattened = root.isEmpty() ? name : removeSyncPackRoot(name, root);
            if (!flattened.isEmpty()) flattenedNames.add(flattened);
        }

        boolean hasRecognizedContent = false;
        for (String name : flattenedNames) {
            if (isSyncPackMarkerPath(name)) {
                hasRecognizedContent = true;
                break;
            }
        }
        if (!hasRecognizedContent) {
            throw new IOException("The selected ZIP is not recognized as a Minecraft Cluster co-host pack.");
        }
        return root;
    }

    private static String removeSyncPackRoot(String name, String root) {
        if (root == null || root.isEmpty()) return name;
        String prefix = root + "/";
        if (name.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return name.substring(prefix.length());
        }
        return name;
    }

    public static String importStarterPack(
            Path zipPath,
            Path targetDir,
            ClusterRegistry registry,
            Consumer<String> logger
    ) throws IOException {
        if (logger == null) logger = System.out::println;
        logger.accept("[Starter Pack] Unpacking starter pack from " + zipPath + "...");

        if (!Files.exists(targetDir)) {
            Files.createDirectories(targetDir);
        }
        Path targetRoot = targetDir.toAbsolutePath().normalize();
        String packageRoot = inspectSyncPackRoot(zipPath);

        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zipPath)))) {
            ZipEntry entry;
            byte[] buf = new byte[8192];
            int entryCount = 0;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                String entryName = normalizeZipEntryName(entry.getName());
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                if (isSyncPackMetadataEntry(entryName)) {
                    zis.closeEntry();
                    continue;
                }
                entryName = removeSyncPackRoot(entryName, packageRoot);
                if (entryName.isEmpty()
                        || isExcludedManagedPlugin(entryName)
                        || isProtectedLocalStateEntry(entryName)
                        || isDisallowedStarterPackImportEntry(entryName)) {
                    zis.closeEntry();
                    continue;
                }
                validateZipEntryName(entryName, targetRoot);
                if (entryCount % 15 == 0 || entryName.endsWith(".jar") || entryName.endsWith(".mca") || entryName.endsWith(".dat") || entryName.endsWith(".json")) {
                    logger.accept("[Starter Pack] Extracting: " + entryName);
                }
                Path outPath = targetDir.resolve(entryName);
                ensureZipDestinationWithinRoot(targetRoot, outPath);
                if (entry.isDirectory()) {
                    Files.createDirectories(outPath);
                } else {
                    if (outPath.getParent() != null) {
                        Files.createDirectories(outPath.getParent());
                    }
                    try (OutputStream os = Files.newOutputStream(outPath)) {
                        int read;
                        while ((read = zis.read(buf)) != -1) {
                            os.write(buf, 0, read);
                        }
                    }
                    if (entry.getTime() > 0) {
                        try {
                            Files.setLastModifiedTime(outPath, FileTime.fromMillis(entry.getTime()));
                        } catch (Exception ignored) {}
                    }
                }
                zis.closeEntry();
            }
        }

        // Ensure eula.txt is eula=true
        Path eulaFile = targetDir.resolve("eula.txt");
        Files.writeString(eulaFile, "# Accepted automatically by Minecraft Cluster Orchestrator\neula=true\n");

        // Sync local generation session file from unpacked manifest
        Path manifestFile = targetDir.resolve("manifest.json");
        int starterGen = 1;
        int starterInc = 0;
        if (Files.exists(manifestFile)) {
            try {
                String mJson = Files.readString(manifestFile);
                starterGen = ClusterUtils.extractJsonInt(mJson, "generation", 1);
                starterInc = Math.max(0, ClusterUtils.extractJsonInt(mJson, "incremental_gen", 0));
            } catch (Exception ignored) {}
        }
        ClusterSessionState.completeCleanCloudSync(targetDir, starterGen, starterInc);
        logger.accept("[Starter Pack] Initialized local cluster session at Generation #" + starterGen
                + (starterInc > 0 ? "." + starterInc : ""));

        // Read config.json to identify cluster details
        Path cfgFile = targetDir.resolve("config.json");
        String clusterId = "cluster-" + System.currentTimeMillis();
        String clusterName = "Imported Cluster";
        String bucket = "";
        String domain = "";

        if (Files.exists(cfgFile)) {
            String json = Files.readString(cfgFile);
            bucket = ClusterUtils.extractJsonString(json, "b2_bucket");
            domain = ClusterUtils.extractJsonString(json, "domain");
            String sAddr = ClusterUtils.extractJsonString(json, "server_address");
            if (sAddr.isEmpty()) {
                String playitDomain = PlayitService.resolvePlayitAddressFromToml(targetDir);
                if (playitDomain != null && !playitDomain.isEmpty()) {
                    ClusterUtils.saveServerAddressToConfig(targetDir, playitDomain);
                    domain = playitDomain;
                    logger.accept("[Starter Pack] Configured PlayIt endpoint: " + playitDomain);
                }
            }
            if (!bucket.isEmpty()) {
                clusterId = bucket.toLowerCase().replaceAll("[^a-z0-9_-]", "-");
                clusterName = bucket.replace("-", " ");
            }
        }

        if (registry != null) {
            ClusterRegistry.ClusterProfile profile = new ClusterRegistry.ClusterProfile(
                    clusterId, clusterName, targetDir.toAbsolutePath().toString(), bucket, domain
            );
            registry.registerCluster(profile);
            registry.setActiveClusterId(profile.id);
            logger.accept("[Starter Pack] Registered new cluster profile: " + clusterName + " (" + clusterId + ")");
        }

        return clusterId;
    }

    public static int updateClusterInPlace(Path zipPath, Path rootDir, Consumer<String> logger) throws IOException {
        if (logger == null) logger = System.out::println;
        ClusterSessionState.RecoveryInspection insp = ClusterSessionState.inspect(rootDir);
        if (insp.session().unpushedChanges()
                || insp.session().supersededByForceUnlock()
                || insp.legacyDivergentMarkerPresent()
                || insp.session().emergencyMode()) {
            throw new IOException("Cannot apply Co-host Sync Pack over unpushed, emergency, or divergent local world. Resolve or recover it first.");
        }
        logger.accept("[Co-host Sync] Updating active cluster from " + zipPath.getFileName() + "...");

        int newGen = -1;
        int newInc = 0;
        int entryCount = 0;
        Path targetRoot = rootDir.toAbsolutePath().normalize();
        String packageRoot = inspectSyncPackRoot(zipPath);
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zipPath)))) {
            ZipEntry entry;
            byte[] buf = new byte[8192];
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                String name = normalizeZipEntryName(entry.getName());
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                if (isSyncPackMetadataEntry(name)) {
                    zis.closeEntry();
                    continue;
                }
                name = removeSyncPackRoot(name, packageRoot);
                if (name.isEmpty() || isExcludedManagedPlugin(name) || isProtectedLocalStateEntry(name)) {
                    zis.closeEntry();
                    continue;
                }
                validateZipEntryName(name, targetRoot);
                if (entryCount % 15 == 0 || name.endsWith(".jar") || name.endsWith(".mca") || name.endsWith(".dat") || name.endsWith(".json")) {
                    logger.accept("[Co-host Sync] Updating: " + name);
                }
                // Never overwrite existing local config.json or Playit TOML secrets on an already-configured cluster
                if (("config.json".equalsIgnoreCase(name) || name.toLowerCase(Locale.ROOT).endsWith(".toml"))
                        && Files.exists(rootDir.resolve(name))) {
                    zis.closeEntry();
                    continue;
                }

                // A running Windows executable cannot be overwritten in place.
                // Preserve the running launcher and report that the sync pack did not replace it.
                if ("MinecraftCluster.exe".equalsIgnoreCase(name)) {
                    logger.accept("[Co-host Sync] Preserved running MinecraftCluster.exe; launcher executable is updated separately.");
                    zis.closeEntry();
                    continue;
                }

                // Stage a JAR update beside the running JAR. The existing launcher startup
                // applies *.jar.update after the process exits.
                if ("MinecraftCluster.jar".equalsIgnoreCase(name) || "ServerLauncher.jar".equalsIgnoreCase(name)) {
                    String updateFileName = "ServerLauncher.jar".equalsIgnoreCase(name)
                            ? "ServerLauncher.jar.update"
                            : "MinecraftCluster.jar.update";
                    Path stagedJar = rootDir.resolve(updateFileName);
                    ensureZipDestinationWithinRoot(targetRoot, stagedJar);
                    streamZipEntryAtomically(zis, buf, stagedJar, entry.getTime());
                    logger.accept("[Co-host Sync] Staged launcher JAR for next restart: " + updateFileName);
                    zis.closeEntry();
                    continue;
                }

                Path outPath = rootDir.resolve(name);
                ensureZipDestinationWithinRoot(targetRoot, outPath);
                if (entry.isDirectory()) {
                    Files.createDirectories(outPath);
                } else {
                    streamZipEntryAtomically(zis, buf, outPath, entry.getTime());
                    if ("manifest.json".equalsIgnoreCase(name)) {
                        try {
                            String mJson = Files.readString(outPath, StandardCharsets.UTF_8);
                            newGen = ClusterUtils.extractJsonInt(mJson, "generation", -1);
                            newInc = Math.max(0, ClusterUtils.extractJsonInt(mJson, "incremental_gen", 0));
                        } catch (Exception ignored) {}
                    }
                }
                zis.closeEntry();
            }
        }

        if (newGen > 0) {
            ClusterSessionState.completeCleanCloudSync(rootDir, newGen, newInc);
            logger.accept("[Co-host Sync] Local world base updated to Generation #" + newGen
                    + (newInc > 0 ? "." + newInc : ""));
        }
        logger.accept("[Co-host Sync] In-place cluster update complete! 0 MB cloud egress consumed.");
        return newGen;
    }

    private static boolean isProtectedLocalStateEntry(String entryName) {
        String lower = entryName.toLowerCase(Locale.ROOT);
        return ".cluster_session".equals(lower)
                || ".emergency_host.json".equals(lower)
                || ".lost_host_recovery.json".equals(lower)
                || ".server_active.lock".equals(lower)
                || "cluster.lock".equals(lower);
    }

    private static boolean isDisallowedStarterPackImportEntry(String entryName) {
        String lower = entryName.toLowerCase(Locale.ROOT);
        return "config.json".equals(lower)
                || "bin/.cluster_guard_state.json".equals(lower)
                || lower.startsWith("bin/rclone")
                || lower.startsWith("bin/playit")
                || "minecraftcluster.exe".equals(lower)
                || "minecraftcluster.jar".equals(lower)
                || "minecraftcluster.jar.update".equals(lower)
                || "serverlauncher.jar".equals(lower)
                || "serverlauncher.jar.update".equals(lower)
                || lower.startsWith("tools/")
                || lower.endsWith(".bat")
                || lower.endsWith(".sh")
                || lower.endsWith(".command")
                || lower.endsWith(".ps1");
    }

    private static void streamZipEntryAtomically(ZipInputStream zis, byte[] buf, Path outPath, long entryTimeMs) throws IOException {
        Path parent = outPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmpPath = Files.createTempFile(parent != null ? parent : outPath.toAbsolutePath().getParent(),
                ".sync-", ".tmp");
        try {
            try (OutputStream os = Files.newOutputStream(tmpPath)) {
                int read;
                while ((read = zis.read(buf)) != -1) {
                    os.write(buf, 0, read);
                }
            }
            try {
                Files.move(tmpPath, outPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpPath, outPath, StandardCopyOption.REPLACE_EXISTING);
            }
            if (entryTimeMs > 0) {
                try {
                    Files.setLastModifiedTime(outPath, FileTime.fromMillis(entryTimeMs));
                } catch (Exception ignored) {}
            }
        } finally {
            Files.deleteIfExists(tmpPath);
        }
    }
}
