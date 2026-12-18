package com.cluster.server;

import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.cluster.ClusterRegistry;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;
import com.cluster.util.ToolDownloader;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Manages Playit sidecar binary discovery, tunnel address resolution, telemetry filtering, and legacy plugin cleanup. */
public final class PlayitService {

    public enum ReapResult {
        NO_RECORDED_PROCESS,
        PROCESS_NOT_RUNNING,
        REAPED,
        BLOCKED_UNVERIFIED
    }

    public static final Pattern PLAYIT_TUNNEL_ADDRESS_PATTERN =
            Pattern.compile("\\b[a-zA-Z0-9.-]+\\.(?:play\\.gg|playit\\.gg|ply\\.gg|joinmc\\.link|duckdns\\.org)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile("\\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern PLAYIT_CLAIM_URL_PATTERN = Pattern.compile("https://playit\\.gg/claim/[a-zA-Z0-9_-]+");
    private static final Set<String> NON_TUNNEL_PLAYIT_ROOT_DOMAINS = Set.of(
            "playit.gg", "play.gg", "ply.gg", "joinmc.link", "duckdns.org"
    );
    private static final Set<String> NON_TUNNEL_DIRECT_LABELS = Set.of(
            "api", "www", "control", "ping", "auth", "agent", "agents",
            "dns", "app", "dash", "dashboard", "docs", "status", "relay",
            "claim", "claims", "login", "cdn", "static", "metrics", "telemetry"
    );
    private static final Set<String> NON_TUNNEL_INFRA_LABELS = Set.of(
            "api", "control", "ping", "dns", "auth", "agent", "agents", "relay", "metrics", "telemetry"
    );

    private PlayitService() {}

    /**
     * Returns {@code true} if {@code candidate} refers to a Playit infrastructure, API, or bare
     * root domain rather than an assigned Minecraft player tunnel address.
     */
    public static boolean isNonTunnelPlayitHost(String candidate) {
        if (candidate == null) return false;
        String trimmed = candidate.trim();
        if (trimmed.isEmpty()) return false;
        int colon = trimmed.indexOf(':');
        String host = colon >= 0 ? trimmed.substring(0, colon).trim() : trimmed;
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (NON_TUNNEL_PLAYIT_ROOT_DOMAINS.contains(lowerHost)) {
            return true;
        }
        String rootSuffix = null;
        for (String root : List.of(".playit.gg", ".play.gg", ".ply.gg")) {
            if (lowerHost.endsWith(root)) {
                rootSuffix = root;
                break;
            }
        }
        if (rootSuffix == null) {
            return false;
        }
        String prefix = lowerHost.substring(0, lowerHost.length() - rootSuffix.length());
        if (prefix.isEmpty()) return true;
        String[] labels = prefix.split("\\.");
        if (labels.length == 1) {
            return NON_TUNNEL_DIRECT_LABELS.contains(labels[0]);
        }
        for (String label : labels) {
            if (NON_TUNNEL_INFRA_LABELS.contains(label)) {
                return true;
            }
        }
        return false;
    }

    /** Returns {@code true} if {@code candidate} is a syntactically valid non-infrastructure tunnel host[:port]. */
    public static boolean isValidTunnelAddressCandidate(String candidate) {
        if (candidate == null) return false;
        String trimmed = candidate.trim();
        if (trimmed.isEmpty()) return false;
        String host = trimmed;
        int colon = trimmed.indexOf(':');
        if (colon >= 0) {
            if (trimmed.indexOf(':', colon + 1) >= 0) return false;
            String portPart = trimmed.substring(colon + 1);
            if (!portPart.matches("\\d{1,5}")) return false;
            host = trimmed.substring(0, colon).trim();
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty() || host.startsWith(".") || host.contains("..") || !host.contains(".")) {
            return false;
        }
        return !isNonTunnelPlayitHost(host);
    }

    /**
     * Returns {@code null} when a configured address is empty, a placeholder, or a Playit API/control
     * domain mistakenly persisted earlier; otherwise returns the trimmed configured address.
     */
    public static String sanitizeConfiguredServerAddress(String address) {
        if (address == null) return null;
        String trimmed = address.trim();
        if (trimmed.isEmpty() || trimmed.contains("auto.tun") || isNonTunnelPlayitHost(trimmed)) {
            return null;
        }
        return trimmed;
    }

    /** Returns {@code true} when a Playit console line represents DNS lookup, API, or transport errors. */
    public static boolean isTunnelDiagnosticOrErrorLine(String lowerCleaned) {
        if (lowerCleaned == null || lowerCleaned.isEmpty()) return false;
        return lowerCleaned.contains("http://")
                || lowerCleaned.contains("https://")
                || lowerCleaned.startsWith("error")
                || lowerCleaned.startsWith("warn")
                || lowerCleaned.contains(" error ")
                || lowerCleaned.contains(" warn ")
                || lowerCleaned.contains("error:")
                || lowerCleaned.contains("error=")
                || lowerCleaned.contains("failed to ")
                || lowerCleaned.contains("lookup")
                || lowerCleaned.contains("timed out")
                || lowerCleaned.contains("timeout")
                || lowerCleaned.contains("connection refused")
                || lowerCleaned.contains("unreachable")
                || lowerCleaned.contains("sessionnotsetup")
                || lowerCleaned.contains("session not setup")
                || lowerCleaned.contains("unauthenticated");
    }

    public static String stripAnsi(String rawLine) {
        if (rawLine == null) return "";
        return ANSI_ESCAPE_PATTERN.matcher(rawLine).replaceAll("").trim();
    }

    /** Logs high-signal Playit output (tunnel addresses, state changes, conflicts, and errors) without noise. */
    public static void logPlayitOutputLine(Path rootDir, PlayitOutputFilter filter, String rawLine) {
        if (rawLine == null) return;
        String cleaned = stripAnsi(rawLine);
        if (cleaned.isEmpty()) return;
        if (cleaned.codePoints().allMatch(c -> c == ' ' || (c >= 0x2500 && c <= 0x259F))) return;

        String normalized = cleaned.toLowerCase(Locale.ROOT);
        if (PlayitOutputFilter.isBenignTelemetry(normalized)) {
            return;
        }
        boolean sensitiveOutput = normalized.contains("secret")
                || normalized.contains("token")
                || normalized.contains("password")
                || normalized.contains("credential")
                || normalized.contains("authorization")
                || normalized.contains("api key")
                || normalized.contains("apikey")
                || normalized.contains("bearer")
                || normalized.contains("claim");
        String safeDetail = sensitiveOutput ? "[redacted sensitive Playit output]" : cleaned;

        if (!isTunnelDiagnosticOrErrorLine(normalized)) {
            Matcher addressMatcher = PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(normalized);
            while (addressMatcher.find()) {
                String candidate = addressMatcher.group();
                if (isValidTunnelAddressCandidate(candidate)) {
                    if (filter == null || filter.shouldLog(cleaned)) {
                        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "playit.tunnel.address",
                                "address=" + candidate);
                    }
                    return;
                }
            }
        }

        boolean isWarnOrError = PlayitOutputFilter.isPlayitErrorLine(normalized)
                || normalized.contains("expired")
                || normalized.contains("conflict")
                || normalized.contains("sessionnotsetup")
                || normalized.contains("timeout")
                || normalized.contains("reset by peer");
        if (isWarnOrError) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "playit.event",
                    "detail=" + RuntimeLogger.quoteRuntimeLogField(safeDetail));
            return;
        }

        boolean isImportantStatus = normalized.contains("tunnels")
                || normalized.contains("tunnel")
                || normalized.contains("claim")
                || normalized.contains("secret")
                || normalized.contains("connected")
                || normalized.contains("authenticated")
                || normalized.contains("registered")
                || normalized.contains("agent");
        if (isImportantStatus && (filter == null || filter.shouldLog(safeDetail))) {
            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "playit.event",
                    "detail=" + RuntimeLogger.quoteRuntimeLogField(safeDetail));
        }
    }

    /** Records Playit process exit telemetry once stdout closes, briefly awaiting OS teardown if needed. */
    public static void logPlayitProcessExit(Path rootDir, Process process, boolean expectedShutdown) {
        if (process == null) return;
        if (process.isAlive()) {
            try {
                process.waitFor(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!process.isAlive()) {
            long pid = -1;
            try {
                pid = process.pid();
            } catch (UnsupportedOperationException ignored) {}
            int exitCode = -1;
            try {
                exitCode = process.exitValue();
            } catch (Exception ignored) {}
            RuntimeLogger.logRuntimeEvent(rootDir, expectedShutdown ? "INFO" : "WARN", "playit.process.exited",
                    "pid=" + pid + ", exitCode=" + exitCode);
        }
    }

    public static String findPlayit(Path rootDir) {
        boolean isWindows = "windows".equals(ToolDownloader.normalizeOs(null));
        String exeName = isWindows ? "playit.exe" : "playit";

        // 1. rootDir/bin/playit.exe
        Path p = rootDir.resolve("bin").resolve(exeName);
        if (ToolDownloader.isUsableBinary(p, null)) return p.toAbsolutePath().toString();

        // 2. rootDir/playit.exe
        p = rootDir.resolve(exeName);
        if (ToolDownloader.isUsableBinary(p, null)) return p.toAbsolutePath().toString();

        // 3. rootDir/tools/playit.exe
        p = rootDir.resolve("tools").resolve(exeName);
        if (ToolDownloader.isUsableBinary(p, null)) return p.toAbsolutePath().toString();

        // 4. jarDir/bin or jarDir root
        try {
            Path jarDir = ClusterUtils.getRunningJarPath().getParent();
            if (jarDir != null) {
                p = jarDir.resolve("bin").resolve(exeName);
                if (ToolDownloader.isUsableBinary(p, null)) return p.toAbsolutePath().toString();
                p = jarDir.resolve(exeName);
                if (ToolDownloader.isUsableBinary(p, null)) return p.toAbsolutePath().toString();
            }
        } catch (Exception ignored) {}

        // 5. System PATH via where/which
        String cmd = isWindows ? "where" : "which";
        try {
            Process proc = new ProcessBuilder(cmd, "playit").start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                if (line != null && !line.trim().isEmpty()
                        && ToolDownloader.isUsableBinary(Paths.get(line.trim()), null)) {
                    return line.trim();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static Path resolveExistingClusterSecretPath(Path rootDir) {
        if (rootDir == null) return null;
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path rootSecret = normalizedRoot.resolve("playit.toml");
        if (Files.isRegularFile(rootSecret)) return rootSecret;
        Path binSecret = normalizedRoot.resolve("bin").resolve("playit.toml");
        if (Files.isRegularFile(binSecret)) return binSecret;
        return null;
    }

    public static Path findLegacyGlobalPlayitSecret(Path rootDir, String playitBin) {
        Path standard = resolveStandardGlobalPlayitSecretPath();
        if (isNonEmptyRegularFile(standard)) {
            return standard;
        }
        if (playitBin != null && !playitBin.isBlank() && rootDir != null) {
            try {
                CommandResult res = ProcessRunner.runToolCommand(2, rootDir, playitBin, "secret-path");
                if (res.exitCode() == 0 && res.stdout() != null) {
                    String line = res.stdout().lines()
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .findFirst()
                            .orElse("");
                    if (!line.isEmpty()) {
                        Path reported = Paths.get(line).toAbsolutePath().normalize();
                        if (isNonEmptyRegularFile(reported)) {
                            return reported;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public static Path prepareClusterSecretPath(Path rootDir, String playitBin) {
        Path jarDir = null;
        try {
            Path jarPath = ClusterUtils.getRunningJarPath();
            if (jarPath != null) jarDir = jarPath.getParent();
        } catch (Exception ignored) {}
        return prepareClusterSecretPath(
                rootDir,
                playitBin,
                jarDir,
                ClusterRegistry.peekRegisteredClusterDirectories(),
                findLegacyGlobalPlayitSecret(rootDir, playitBin)
        );
    }

    /**
     * Resolves a cluster's dedicated {@code playit.toml} path and non-destructively seeds it from
     * a legacy OS-global secret only when upgrading a single-server installation cleanly without
     * clobbering or leaking identities across separate clusters.
     */
    public static Path prepareClusterSecretPath(
            Path rootDir,
            String playitBin,
            Path jarDirOverride,
            List<Path> knownClusterDirs,
            Path globalSecretOverride
    ) {
        if (rootDir == null) {
            throw new IllegalArgumentException("rootDir must not be null");
        }
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path existing = resolveExistingClusterSecretPath(normalizedRoot);
        if (existing != null) {
            return existing;
        }

        Path targetSecret = normalizedRoot.resolve("playit.toml");
        if (isNonEmptyRegularFile(globalSecretOverride)
                && shouldMigrateLegacyGlobalSecret(normalizedRoot, jarDirOverride, knownClusterDirs, globalSecretOverride)) {
            try {
                copyLegacySecretNonDestructively(globalSecretOverride, targetSecret);
            } catch (IOException ignored) {
                // Fall back cleanly to targetSecret so Playit prompts rather than leaking global state
            }
        }
        return targetSecret;
    }

    public static List<String> buildPlayitStartCommand(Path rootDir, String playitBin) {
        return buildPlayitStartCommand(playitBin, prepareClusterSecretPath(rootDir, playitBin));
    }

    public static List<String> buildPlayitStartCommand(String playitBin, Path secretPath) {
        // -s forces line-buffered stdout logging so claim links and tunnel state stream over redirected pipes
        return List.of(playitBin, "--secret_path", secretPath.toAbsolutePath().toString(), "-s", "start");
    }

    public static String extractPlayitClaimUrl(String rawLine) {
        if (rawLine == null) return null;
        Matcher m = PLAYIT_CLAIM_URL_PATTERN.matcher(stripAnsi(rawLine));
        return m.find() ? m.group() : null;
    }

    public static boolean isPlayitClaimPromptLine(String line) {
        return line != null && stripAnsi(line).toLowerCase(Locale.ROOT).contains("playit.gg/claim/");
    }

    private static Path resolveStandardGlobalPlayitSecretPath() {
        String os = ToolDownloader.normalizeOs(null);
        String userHome = System.getProperty("user.home", "");
        if ("windows".equals(os)) {
            String localAppData = System.getenv("LOCALAPPDATA");
            Path base = (localAppData != null && !localAppData.isBlank())
                    ? Paths.get(localAppData)
                    : Paths.get(userHome, "AppData", "Local");
            return base.resolve("playit_gg").resolve("playit.toml").toAbsolutePath().normalize();
        }
        if ("macos".equals(os)) {
            return Paths.get(userHome, "Library", "Application Support", "playit_gg", "playit.toml")
                    .toAbsolutePath().normalize();
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path base = (xdg != null && !xdg.isBlank()) ? Paths.get(xdg) : Paths.get(userHome, ".config");
        return base.resolve("playit_gg").resolve("playit.toml").toAbsolutePath().normalize();
    }

    private static boolean shouldMigrateLegacyGlobalSecret(
            Path normalizedRoot,
            Path jarDirOverride,
            List<Path> knownClusterDirs,
            Path globalSecret
    ) {
        if (isGlobalSecretOwnedByOtherCluster(normalizedRoot, knownClusterDirs, globalSecret)) {
            return false;
        }
        Path normalizedJarDir = jarDirOverride != null ? jarDirOverride.toAbsolutePath().normalize() : null;
        boolean portableLegacyFolder = normalizedJarDir != null && normalizedJarDir.equals(normalizedRoot)
                && (Files.isRegularFile(normalizedRoot.resolve("config.json"))
                    || Files.isRegularFile(normalizedRoot.resolve("logs").resolve("latest.log"))
                    || !ClusterUtils.isWorldEmpty(normalizedRoot));
        if (portableLegacyFolder) {
            return true;
        }
        // Only migrate installed non-portable workspaces if they ran Playit locally on this machine before
        return Files.isRegularFile(normalizedRoot.resolve("logs").resolve("latest.log"))
                && hasConfiguredAddressInConfig(normalizedRoot);
    }

    private static boolean isGlobalSecretOwnedByOtherCluster(
            Path normalizedRoot,
            List<Path> knownClusterDirs,
            Path globalSecret
    ) {
        if (knownClusterDirs == null || knownClusterDirs.isEmpty()) return false;
        String globalNormalized = readNormalizedSecret(globalSecret);
        if (globalNormalized == null) return false;
        for (Path dir : knownClusterDirs) {
            if (dir == null) continue;
            Path other = dir.toAbsolutePath().normalize();
            if (other.equals(normalizedRoot)) continue;
            Path otherSecret = resolveExistingClusterSecretPath(other);
            if (otherSecret != null && globalNormalized.equals(readNormalizedSecret(otherSecret))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasConfiguredAddressInConfig(Path normalizedRoot) {
        Path cfg = normalizedRoot.resolve("config.json");
        if (!Files.isRegularFile(cfg)) return false;
        try {
            String json = Files.readString(cfg, StandardCharsets.UTF_8);
            String serverAddr = ClusterUtils.extractJsonString(json, "server_address");
            String playitAddr = ClusterUtils.extractJsonString(json, "playit_address");
            return !serverAddr.isBlank() || !playitAddr.isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isNonEmptyRegularFile(Path p) {
        try {
            return p != null && Files.isRegularFile(p) && !Files.isSymbolicLink(p) && Files.size(p) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static String readNormalizedSecret(Path secretPath) {
        try {
            if (!isNonEmptyRegularFile(secretPath)) return null;
            return Files.readString(secretPath, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static void copyLegacySecretNonDestructively(Path globalSecret, Path targetSecret) throws IOException {
        if (Files.exists(targetSecret)) return;
        Path parent = targetSecret.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, "playit-secret-", ".tmp");
        try {
            Files.copy(globalSecret, temp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temp, targetSecret, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, targetSecret);
            }
        } finally {
            try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }

    public static String resolvePlayitAddressFromToml(Path rootDir) {
        Path playitToml = resolveExistingClusterSecretPath(rootDir);
        if (playitToml == null) return null;
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        String playitBin = findPlayit(normalizedRoot);
        if (playitBin == null) return null;
        try {
            CommandResult res = ProcessRunner.runToolCommand(5, rootDir, playitBin, "--secret_path", playitToml.toAbsolutePath().toString(), "tunnels", "list");
            if (res.exitCode() == 0 && !res.stdout().isEmpty()) {
                String domain = sanitizeConfiguredServerAddress(
                        ClusterUtils.extractJsonString(res.stdout(), "assigned_srv"));
                if (domain == null || domain.isEmpty()) {
                    domain = sanitizeConfiguredServerAddress(
                            ClusterUtils.extractJsonString(res.stdout(), "assigned_domain"));
                }
                if (domain != null && !domain.isEmpty()) {
                    return domain;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static void purgeLegacyPlayitPlugin(Path rootDir) {
        Path pluginsDir = rootDir.resolve("plugins");
        if (!Files.exists(pluginsDir) || !Files.isDirectory(pluginsDir)) return;
        try (var stream = Files.list(pluginsDir)) {
            stream.filter(p -> p.getFileName().toString().toLowerCase().contains("playit") && p.getFileName().toString().endsWith(".jar"))
                    .forEach(jar -> {
                        try {
                            Files.deleteIfExists(jar);
                            System.out.println("[Migration] Purged legacy PlayIt plugin jar: " + jar.getFileName());
                        } catch (Exception ignored) {}
                    });
        } catch (Exception ignored) {}

        Path playitDir = pluginsDir.resolve("playit-gg");
        if (Files.exists(playitDir)) {
            try (var walk = Files.walk(playitDir)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
                System.out.println("[Migration] Purged legacy PlayIt plugin configuration directory.");
            } catch (Exception ignored) {}
        }
    }

    public static void recordStartedPlayitProcess(Path rootDir, Process process) {
        if (rootDir == null || process == null) return;
        try {
            long pid = process.pid();
            String startedAt = process.toHandle().info().startInstant()
                    .map(DateTimeFormatter.ISO_INSTANT::format)
                    .orElse("");
            ClusterSessionState.updatePlayitProcessInfo(
                    rootDir, pid, startedAt);
        } catch (Exception ignored) {}
    }

    public static boolean isMatchingPlayitProcessHandle(
            long expectedPid,
            String expectedStartIso,
            long actualPid,
            String commandOrCmdLine,
            Optional<Instant> actualStart
    ) {
        if (expectedPid <= 0 || actualPid != expectedPid) return false;
        String cmdLower = commandOrCmdLine != null ? commandOrCmdLine.toLowerCase(Locale.ROOT) : "";
        if (!cmdLower.contains("playit")) {
            return false;
        }
        if (expectedStartIso == null || expectedStartIso.isBlank()
                || actualStart == null || actualStart.isEmpty()) {
            return false;
        }
        try {
            Instant expectedStart = Instant.parse(expectedStartIso);
            long diffMs = Math.abs(Duration.between(expectedStart, actualStart.get()).toMillis());
            if (diffMs > 5000L) {
                return false;
            }
        } catch (Exception ignored) {
            return false;
        }
        return true;
    }

    public static ReapResult reapOrphanedPlayitProcess(Path rootDir) {
        if (rootDir == null) return ReapResult.NO_RECORDED_PROCESS;
        ClusterSessionState.RecoveryInspection inspection = ClusterSessionState.inspect(rootDir);
        if (inspection.sessionCorrupt()) {
            RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "playit.orphan.reap_blocked",
                    "reason=corrupt_cluster_session");
            return ReapResult.BLOCKED_UNVERIFIED;
        }
        ClusterSessionState session = inspection.session();
        long pid = session.playitPid();
        if (pid <= 0) {
            return ReapResult.NO_RECORDED_PROCESS;
        }
        String recordedStart = session.playitStartedAt();
        try {
            Optional<ProcessHandle> match = ProcessHandle.allProcesses()
                    .filter(ph -> ph.pid() == pid)
                    .findFirst();
            if (match.isEmpty() || !match.get().isAlive()) {
                ClusterSessionState.clearPlayitProcessInfo(rootDir);
                return ReapResult.PROCESS_NOT_RUNNING;
            }

            ProcessHandle ph = match.get();
            String cmd = ph.info().command().orElse("") + " " + ph.info().commandLine().orElse("");
            if (!isMatchingPlayitProcessHandle(pid, recordedStart, ph.pid(), cmd, ph.info().startInstant())) {
                RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "playit.orphan.reap_blocked",
                        "pid=" + pid + ", reason=process_identity_unverified");
                System.err.println("[Playit Reaper] Cannot safely verify the recorded Playit process (PID "
                        + pid + "). Close it or resolve the stale process record before starting another tunnel.");
                return ReapResult.BLOCKED_UNVERIFIED;
            }

            ph.destroyForcibly();
            ph.onExit().get(5, TimeUnit.SECONDS);
            if (ph.isAlive()) {
                RuntimeLogger.logRuntimeEvent(rootDir, "ERROR", "playit.orphan.reap_blocked",
                        "pid=" + pid + ", reason=process_did_not_exit");
                return ReapResult.BLOCKED_UNVERIFIED;
            }
            ClusterSessionState.clearPlayitProcessInfo(rootDir);
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "playit.orphan.reaped",
                    "pid=" + pid + ", destroyed=true");
            System.out.println("[Playit Reaper] Cleaned up orphaned Playit process (PID " + pid + ").");
            return ReapResult.REAPED;
        } catch (Exception e) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "playit.orphan.reap_error",
                    "pid=" + pid + ", reason=" + RuntimeLogger.quoteRuntimeLogField(e.getMessage()));
            return ReapResult.BLOCKED_UNVERIFIED;
        }
    }
}
