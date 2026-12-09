package com.cluster.util;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Provisioner for external third-party CLI helpers (rclone and playit-agent).
 * Fetches pinned official upstream releases on demand into the Installed App bin/ directory,
 * verifies SHA-256 digests fail-closed before placement, and skips when binaries are already present.
 */
public class ToolDownloader {

    public static final String RCLONE_VERSION = "v1.75.2";
    public static final String PLAYIT_VERSION = "v0.15.26";
    private static final String PLAYIT_RELEASE_PAGE =
            "https://github.com/playit-cloud/playit-agent/releases/tag/" + PLAYIT_VERSION;

    private static final String RCLONE_GITHUB_BASE = "https://github.com/rclone/rclone/releases/download/" + RCLONE_VERSION;
    private static final String RCLONE_MIRROR_BASE = "https://downloads.rclone.org/" + RCLONE_VERSION;
    private static final String PLAYIT_GITHUB_BASE = "https://github.com/playit-cloud/playit-agent/releases/download/" + PLAYIT_VERSION;
    private static final String USER_AGENT =
            "mc-cluster-orchestrator/" + ClusterUtils.APP_VERSION + " (https://github.com/WwFour13/mc-cluster-orchestrator)";

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final Object PROVISION_LOCK = new Object();

    private static volatile String rcloneBaseUrlOverride = null;
    private static volatile String playitBaseUrlOverride = null;
    private static volatile Map<ToolKind, ToolSpec> specOverridesForTesting = null;

    public enum ToolKind {
        RCLONE("rclone"),
        PLAYIT("playit");

        public final String commandName;

        ToolKind(String commandName) {
            this.commandName = commandName;
        }
    }

    public record ToolSpec(
            ToolKind kind,
            String assetName,
            String targetFileName,
            String expectedSha256,
            boolean zipArchive
    ) {}

    public record ProvisionResult(
            boolean rcloneAvailable,
            boolean playitAvailable,
            boolean downloadedAny,
            String errorMessage
    ) {
        public boolean isCriticalReady() {
            return rcloneAvailable;
        }
    }

    public static void setDownloadBaseUrlsForTesting(String rcloneBaseUrl, String playitBaseUrl) {
        rcloneBaseUrlOverride = sanitizeBaseUrl(rcloneBaseUrl);
        playitBaseUrlOverride = sanitizeBaseUrl(playitBaseUrl);
    }

    public static void setSpecOverridesForTesting(Map<ToolKind, ToolSpec> overrides) {
        specOverridesForTesting = overrides == null ? null : Map.copyOf(overrides);
    }

    private static String sanitizeBaseUrl(String url) {
        return (url == null || url.isBlank()) ? null : url.replaceAll("/+$", "");
    }

    /**
     * Resolves the Installed App bin/ directory where shared external helpers live.
     * Falls back to workspaceRoot/bin when running unpackaged from source classes.
     */
    public static Path resolveInstallBinDir(Path workspaceRoot) {
        try {
            Path jarPath = ClusterUtils.getRunningJarPath();
            if (jarPath != null && Files.isRegularFile(jarPath) && jarPath.getParent() != null) {
                return jarPath.getParent().resolve("bin");
            }
        } catch (Exception ignored) {}
        return workspaceRoot != null ? workspaceRoot.resolve("bin") : Paths.get("bin").toAbsolutePath();
    }

    public static String normalizeOs(String osName) {
        String s = (osName != null ? osName : System.getProperty("os.name", "")).toLowerCase(Locale.ROOT);
        if (s.contains("mac") || s.contains("darwin")) return "macos";
        if (s.contains("win")) return "windows";
        if (s.contains("linux") || s.contains("nix") || s.contains("nux")) return "linux";
        return s.trim();
    }

    public static String normalizeArch(String osArch) {
        String s = (osArch != null ? osArch : System.getProperty("os.arch", "")).toLowerCase(Locale.ROOT);
        if (s.equals("x86_64") || s.equals("amd64") || s.equals("x64")) return "amd64";
        if (s.equals("aarch64") || s.equals("arm64")) return "arm64";
        if (s.equals("x86") || s.equals("i386") || s.equals("i486") || s.equals("i586") || s.equals("i686")) return "x86";
        if (s.startsWith("armv7") || s.equals("arm") || s.equals("armhf")) return "armv7";
        return s.trim();
    }

    public static String getPlayitManualInstructions(String osName, String osArch, Path installBinDir) {
        String os = normalizeOs(osName);
        String osLabel = switch (os) {
            case "macos" -> "macOS";
            case "windows" -> "Windows";
            case "linux" -> "Linux";
            default -> os;
        };
        Path binDir = installBinDir != null ? installBinDir : resolveInstallBinDir(null);
        ToolSpec spec = resolveSpec(ToolKind.PLAYIT, osName, osArch);
        StringBuilder instructions = new StringBuilder()
                .append("[Playit optional] Setup can continue, but the Playit tunnel will be unavailable.\n")
                .append("Official download: ").append(PLAYIT_RELEASE_PAGE).append('\n');

        if (spec == null) {
            instructions.append("There is no prebuilt Playit ").append(PLAYIT_VERSION)
                    .append(" binary for ").append(osLabel).append('/').append(normalizeArch(osArch)).append(".\n")
                    .append("Install a compatible Playit binary and place it on PATH or in ")
                    .append(binDir.toAbsolutePath()).append(" as ")
                    .append("windows".equals(os) ? "playit.exe" : "playit").append('.');
            return instructions.toString();
        }

        Path target = binDir.toAbsolutePath().resolve(spec.targetFileName());
        instructions.append("Download ").append(spec.assetName()).append(" and save it as ")
                .append(target).append('.');
        if (!"windows".equals(os)) {
            instructions.append("\nThen run: chmod +x \"").append(target).append('"');
        }
        return instructions.toString();
    }

    public static ToolSpec resolveSpec(ToolKind kind, String osName, String osArch) {
        Map<ToolKind, ToolSpec> overrides = specOverridesForTesting;
        if (overrides != null) {
            return overrides.get(kind);
        }
        String os = normalizeOs(osName);
        String arch = normalizeArch(osArch);
        if (kind == ToolKind.RCLONE) {
            return switch (os) {
                case "windows" -> switch (arch) {
                    case "amd64" -> new ToolSpec(kind, "rclone-v1.75.2-windows-amd64.zip", "rclone.exe",
                            "8a9db2bad1dc79a65b3348fd857069598e2aab7cf4d118b77b1df23055aff818", true);
                    case "arm64" -> new ToolSpec(kind, "rclone-v1.75.2-windows-arm64.zip", "rclone.exe",
                            "7eb9844c9e5b723b9ef28821891caa17f6d9d1a375c49365cbe04114cec8dcd9", true);
                    case "x86" -> new ToolSpec(kind, "rclone-v1.75.2-windows-386.zip", "rclone.exe",
                            "904876ca77f99f29400dfbb41ff99c132f64f1cdfa50fe7dc7923683b252186d", true);
                    default -> null;
                };
                case "macos" -> switch (arch) {
                    case "arm64" -> new ToolSpec(kind, "rclone-v1.75.2-osx-arm64.zip", "rclone",
                            "610ab7d48615135dfc60b763858b11a426a0d3d1160c1bb76fb0ae6011b02edd", true);
                    case "amd64" -> new ToolSpec(kind, "rclone-v1.75.2-osx-amd64.zip", "rclone",
                            "574e1f31cf1c464e5fb0325cb66fcbdeaf1efa1802bd9b17f13c256fd74b6561", true);
                    default -> null;
                };
                case "linux" -> switch (arch) {
                    case "amd64" -> new ToolSpec(kind, "rclone-v1.75.2-linux-amd64.zip", "rclone",
                            "349ac8fba6ff65d6247043f1750cdcb518ec5d500ef91463a10d37c0ccdf3702", true);
                    case "arm64" -> new ToolSpec(kind, "rclone-v1.75.2-linux-arm64.zip", "rclone",
                            "7e1e8d69654941b7b7df84ee74c5f7fb09cce7d5496947fb7bf16b55ff427d10", true);
                    case "armv7" -> new ToolSpec(kind, "rclone-v1.75.2-linux-arm-v7.zip", "rclone",
                            "757a5b233ad0e8cdc60749a2d451231d81be45c01304a4c04b4514e733275b73", true);
                    default -> null;
                };
                default -> null;
            };
        }
        if (kind == ToolKind.PLAYIT) {
            return switch (os) {
                case "windows" -> switch (arch) {
                    case "amd64", "arm64" -> new ToolSpec(kind, "playit-windows-x86_64-signed.exe", "playit.exe",
                            "dd1acb19e47bca4a935f2f72a68390bd2fc3a8ed608af7c9c247d3a69d7fba0a", false);
                    case "x86" -> new ToolSpec(kind, "playit-windows-x86-signed.exe", "playit.exe",
                            "f7bcf4175af95221a6ec3039dd8157e0bb30f1df62f8707c075e1f549c7bc23b", false);
                    default -> null;
                };
                case "linux" -> switch (arch) {
                    case "amd64" -> new ToolSpec(kind, "playit-linux-amd64", "playit",
                            "db7f02937fbfd8a6b3bf74d3dea730825e24196c6b7dcc028aa410d9ead9865d", false);
                    case "arm64" -> new ToolSpec(kind, "playit-linux-aarch64", "playit",
                            "db07c541695dd1937c40bf7e99a480bc4513f9a97018dcab485f96d52e692a2f", false);
                    case "armv7" -> new ToolSpec(kind, "playit-linux-armv7", "playit",
                            "d0d3c219b8b78b346057cc846d74f32c9964ad39a4f91948509d5a285c3abe7a", false);
                    default -> null;
                };
                // playit-agent v0.15.26 publishes Windows & Linux binaries only (v2.x switched CLI).
                default -> null;
            };
        }
        return null;
    }

    public static List<String> resolveDownloadUrls(ToolSpec spec) {
        if (spec == null) return List.of();
        if (spec.kind() == ToolKind.RCLONE) {
            String override = rcloneBaseUrlOverride;
            if (override != null) {
                return List.of(override + "/" + spec.assetName());
            }
            return List.of(
                    RCLONE_GITHUB_BASE + "/" + spec.assetName(),
                    RCLONE_MIRROR_BASE + "/" + spec.assetName()
            );
        }
        String override = playitBaseUrlOverride;
        String base = override != null ? override : PLAYIT_GITHUB_BASE;
        return List.of(base + "/" + spec.assetName());
    }

    public static boolean ensureRcloneInstalled(Path workspaceRoot, Consumer<String> logger) {
        ProvisionResult res = ensureToolsInternal(
                resolveInstallBinDir(workspaceRoot), workspaceRoot,
                System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                true, false, true, logger);
        return res.rcloneAvailable();
    }

    public static ProvisionResult ensureToolsInstalled(Path workspaceRoot, Consumer<String> logger) {
        return ensureToolsInternal(
                resolveInstallBinDir(workspaceRoot), workspaceRoot,
                System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                true, true, true, logger);
    }

    /**
     * Full parameterized entry point for deterministic offline unit tests and installers.
     */
    public static ProvisionResult ensureTools(
            Path installBinDir,
            Path workspaceRoot,
            String osName,
            String osArch,
            boolean checkSystemPath,
            Consumer<String> logger
    ) {
        return ensureToolsInternal(installBinDir, workspaceRoot, osName, osArch, true, true, checkSystemPath, logger);
    }

    private static ProvisionResult ensureToolsInternal(
            Path installBinDir,
            Path workspaceRoot,
            String osName,
            String osArch,
            boolean needRclone,
            boolean needPlayit,
            boolean checkSystemPath,
            Consumer<String> logger
    ) {
        Consumer<String> log = logger != null ? logger : s -> {};
        synchronized (PROVISION_LOCK) {
            boolean rcloneOk = !needRclone;
            boolean playitOk = !needPlayit;
            boolean downloadedAny = false;
            List<String> errors = new ArrayList<>();

            if (needRclone) {
                ToolResult rRes = ensureSingleTool(ToolKind.RCLONE, installBinDir, workspaceRoot, osName, osArch, checkSystemPath, log);
                rcloneOk = rRes.available();
                downloadedAny |= rRes.downloaded();
                if (!rcloneOk && rRes.error() != null) errors.add(rRes.error());
            }

            if (needPlayit) {
                ToolResult pRes = ensureSingleTool(ToolKind.PLAYIT, installBinDir, workspaceRoot, osName, osArch, checkSystemPath, log);
                playitOk = pRes.available();
                downloadedAny |= pRes.downloaded();
                if (!playitOk) {
                    log.accept(getPlayitManualInstructions(osName, osArch, installBinDir));
                    if (pRes.error() != null && !"macos".equals(normalizeOs(osName))) {
                        errors.add(pRes.error());
                    }
                }
            }

            return new ProvisionResult(rcloneOk, playitOk, downloadedAny, errors.isEmpty() ? null : String.join("; ", errors));
        }
    }

    private record ToolResult(boolean available, boolean downloaded, String error) {}

    private static ToolResult ensureSingleTool(
            ToolKind kind,
            Path installBinDir,
            Path workspaceRoot,
            String osName,
            String osArch,
            boolean checkSystemPath,
            Consumer<String> log
    ) {
        String os = normalizeOs(osName);
        String binaryName = kind.commandName + ("windows".equals(os) ? ".exe" : "");
        if (isAlreadyInstalled(kind, binaryName, installBinDir, workspaceRoot, os, checkSystemPath)) {
            return new ToolResult(true, false, null);
        }

        ToolSpec spec = resolveSpec(kind, osName, osArch);
        if (spec == null) {
            String msg = "No prebuilt " + kind.commandName + " binary mapping for OS=" + os + " arch=" + normalizeArch(osArch);
            return new ToolResult(false, false, msg);
        }

        try {
            downloadAndInstall(spec, installBinDir, os, log);
            return new ToolResult(true, true, null);
        } catch (Exception e) {
            String msg = "Failed to install " + kind.commandName + ": " + e.getMessage();
            log.accept("[Tools ERROR] " + msg);
            return new ToolResult(false, false, msg);
        }
    }

    public static boolean isToolPresent(
            ToolKind kind,
            Path installBinDir,
            Path workspaceRoot,
            String osName,
            boolean checkSystemPath
    ) {
        String os = normalizeOs(osName);
        String binaryName = kind.commandName + ("windows".equals(os) ? ".exe" : "");
        return isAlreadyInstalled(kind, binaryName, installBinDir, workspaceRoot, os, checkSystemPath);
    }

    private static boolean isAlreadyInstalled(
            ToolKind kind,
            String binaryName,
            Path installBinDir,
            Path workspaceRoot,
            String normalizedOs,
            boolean checkSystemPath
    ) {
        if (workspaceRoot != null) {
            if (isUsableBinary(workspaceRoot.resolve("bin").resolve(binaryName), normalizedOs)) return true;
            if (kind == ToolKind.PLAYIT) {
                if (isUsableBinary(workspaceRoot.resolve(binaryName), normalizedOs)) return true;
                if (isUsableBinary(workspaceRoot.resolve("tools").resolve(binaryName), normalizedOs)) return true;
            }
        }
        if (installBinDir != null && isUsableBinary(installBinDir.resolve(binaryName), normalizedOs)) {
            return true;
        }
        return checkSystemPath && isBinaryOnPath(kind.commandName, normalizedOs);
    }

    public static boolean isUsableBinary(Path binaryPath, String osName) {
        return binaryPath != null
                && Files.isRegularFile(binaryPath)
                && ("windows".equals(normalizeOs(osName)) || Files.isExecutable(binaryPath));
    }

    private static boolean isBinaryOnPath(String commandName, String normalizedOs) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) return false;
        boolean win = "windows".equals(normalizedOs);
        String target = win ? commandName + ".exe" : commandName;
        for (String rawDir : pathEnv.split(File.pathSeparator)) {
            if (rawDir == null || rawDir.isBlank()) continue;
            try {
                Path candidate = Paths.get(rawDir.trim()).resolve(target);
                if (Files.isRegularFile(candidate) && (win || Files.isExecutable(candidate))) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static void downloadAndInstall(
            ToolSpec spec,
            Path installBinDir,
            String normalizedOs,
            Consumer<String> log
    ) throws Exception {
        if (installBinDir == null) {
            throw new IOException("Target bin directory cannot be null");
        }
        Files.createDirectories(installBinDir);
        Path targetBinary = installBinDir.resolve(spec.targetFileName());

        List<String> urls = resolveDownloadUrls(spec);
        Exception lastErr = null;
        for (String url : urls) {
            Path tempDownload = installBinDir.resolve("." + spec.targetFileName() + "."
                    + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
            Path tempExtract = null;
            try {
                log.accept("[Tools] Downloading " + spec.assetName() + "...");
                String actualSha = downloadWithSha256(url, tempDownload);
                if (!spec.expectedSha256().equalsIgnoreCase(actualSha)) {
                    throw new IOException("SHA-256 mismatch for " + spec.assetName()
                            + " (expected " + spec.expectedSha256() + ", got " + actualSha + ")");
                }

                Path payloadToCommit;
                if (spec.zipArchive()) {
                    tempExtract = installBinDir.resolve("." + spec.targetFileName() + ".extract."
                            + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
                    extractTargetFromZip(tempDownload, spec.targetFileName(), tempExtract);
                    payloadToCommit = tempExtract;
                } else {
                    payloadToCommit = tempDownload;
                }

                if (!"windows".equals(normalizedOs)) {
                    markExecutable(payloadToCommit);
                }

                atomicReplace(payloadToCommit, targetBinary);
                if (!"windows".equals(normalizedOs)) {
                    markExecutable(targetBinary);
                }
                log.accept("[Tools] Installed " + spec.targetFileName() + " to " + targetBinary + " [SHA-256 verified].");
                return;
            } catch (Exception e) {
                lastErr = e;
            } finally {
                try { Files.deleteIfExists(tempDownload); } catch (Exception ignored) {}
                if (tempExtract != null) {
                    try { Files.deleteIfExists(tempExtract); } catch (Exception ignored) {}
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("Failed to download " + spec.assetName());
    }

    private static String downloadWithSha256(String url, Path destFile) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofMinutes(3))
                .GET()
                .build();
        HttpResponse<InputStream> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            InputStream errorBody = resp.body();
            if (errorBody != null) {
                try {
                    errorBody.close();
                } catch (IOException closeErr) {
                    // Best-effort cleanup before throwing HTTP status error.
                }
            }
            throw new IOException("HTTP " + resp.statusCode() + " from " + url);
        }

        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = resp.body();
             DigestInputStream dis = new DigestInputStream(in, md);
             OutputStream out = Files.newOutputStream(destFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = dis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    private static void extractTargetFromZip(Path zipFile, String targetFileName, Path destFile) throws IOException {
        boolean found = false;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zipFile)))) {
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.startsWith("/") || entryName.contains("..")) {
                    throw new IOException("Unsafe ZIP entry path rejected: " + entry.getName());
                }
                int slash = entryName.lastIndexOf('/');
                String baseName = slash >= 0 ? entryName.substring(slash + 1) : entryName;
                if (baseName.equals(targetFileName)) {
                    try (OutputStream os = Files.newOutputStream(destFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                        int read;
                        while ((read = zis.read(buf)) != -1) {
                            os.write(buf, 0, read);
                        }
                    }
                    found = true;
                    zis.closeEntry();
                    break;
                }
                zis.closeEntry();
            }
        }
        if (!found || !Files.isRegularFile(destFile) || Files.size(destFile) == 0) {
            throw new IOException("Archive did not contain expected non-empty binary: " + targetFileName);
        }
    }

    private static void atomicReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void markExecutable(Path file) throws IOException {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE
            );
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException e) {
            if (!file.toFile().setExecutable(true, false) && !Files.isExecutable(file)) {
                throw new IOException("Could not mark downloaded tool executable: " + file, e);
            }
        } catch (IOException e) {
            if (!file.toFile().setExecutable(true, false) && !Files.isExecutable(file)) {
                throw new IOException("Could not mark downloaded tool executable: " + file, e);
            }
        }
        if (!Files.isExecutable(file)) {
            throw new IOException("Downloaded tool is not executable: " + file);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
