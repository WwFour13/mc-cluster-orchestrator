package com.cluster.server;

import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;
import com.cluster.util.ToolDownloader;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Manages Playit sidecar binary discovery, tunnel address resolution, telemetry filtering, and legacy plugin cleanup. */
public final class PlayitService {

    public static final Pattern PLAYIT_TUNNEL_ADDRESS_PATTERN =
            Pattern.compile("\\b[a-zA-Z0-9.-]+\\.(?:play\\.gg|playit\\.gg|ply\\.gg|duckdns\\.org)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile("\\u001B\\[[0-9;?]*[ -/]*[@-~]");

    private PlayitService() {}

    /** Logs high-signal Playit output (tunnel addresses, state changes, conflicts, and errors) without noise. */
    public static void logPlayitOutputLine(Path rootDir, PlayitOutputFilter filter, String rawLine) {
        if (rawLine == null) return;
        String cleaned = ANSI_ESCAPE_PATTERN.matcher(rawLine).replaceAll("").trim();
        if (cleaned.isEmpty()) return;
        if (cleaned.codePoints().allMatch(c -> c == ' ' || (c >= 0x2500 && c <= 0x259F))) return;

        String normalized = cleaned.toLowerCase(Locale.ROOT);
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

        Matcher addressMatcher = PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(normalized);
        if (addressMatcher.find()) {
            if (filter == null || filter.shouldLog(cleaned)) {
                RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "playit.tunnel.address",
                        "address=" + addressMatcher.group());
            }
            return;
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

    public static String resolvePlayitAddressFromToml(Path rootDir) {
        Path playitToml = rootDir.resolve("playit.toml");
        if (!Files.exists(playitToml)) {
            playitToml = rootDir.resolve("bin").resolve("playit.toml");
        }
        if (!Files.exists(playitToml)) {
            try {
                Path jarDir = ClusterUtils.getRunningJarPath().getParent();
                if (jarDir != null) {
                    Path pj = jarDir.resolve("playit.toml");
                    if (Files.exists(pj)) playitToml = pj;
                }
            } catch (Exception ignored) {}
        }
        if (playitToml == null || !Files.exists(playitToml)) return null;
        String playitBin = findPlayit(rootDir);
        if (playitBin == null) return null;
        try {
            CommandResult res = ProcessRunner.runCommand(5, rootDir, playitBin, "--secret_path", playitToml.toAbsolutePath().toString(), "tunnels", "list");
            if (res.exitCode() == 0 && !res.stdout().isEmpty()) {
                String domain = ClusterUtils.extractJsonString(res.stdout(), "assigned_srv");
                if (domain == null || domain.isEmpty()) {
                    domain = ClusterUtils.extractJsonString(res.stdout(), "assigned_domain");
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
}
