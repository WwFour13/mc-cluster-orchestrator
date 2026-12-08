import java.awt.GraphicsEnvironment;
import javax.swing.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.Locale;
import java.util.ListIterator;
import java.util.Properties;
import java.util.UUID;
import java.util.Set;
import java.util.function.Consumer;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.*;
import java.util.zip.*;

public class ServerLauncher {

    public static final String APP_VERSION = "2.1.16";
    // Older clients ignore the emergency flag and rely only on lease age.
    private static final String EMERGENCY_LOCK_TIMESTAMP = "9999-12-31T23:59:59Z";

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static ScheduledExecutorService heartbeatScheduler;
    private static volatile boolean isShuttingDown = false;
    private static final AtomicBoolean cleanupExecuted = new AtomicBoolean(false);
    private static final AtomicBoolean failStopDispatched = new AtomicBoolean(false);
    private static Thread shutdownHookThread = null;
    private static Process activeMcProcess = null;
    private static Process activePlayitProcess = null;
    private static BufferedWriter activeMcStdin = null;
    private static volatile Consumer<String> activeFailStopListener = null;
    static final AtomicBoolean remoteStopTriggered = new AtomicBoolean(false);
    static final AtomicLong lastStopSignalCheckMs = new AtomicLong(0);
    private static final AtomicBoolean isPushActive = new AtomicBoolean(false);
    private static volatile CompletableFuture<?> activeIncrementalPush = null;
    private static volatile String activeLockId = null;
    private static volatile String lastEmergencyReservationHost = null;
    private static volatile String lastEmergencyReservationResetAt = null;
    private static volatile Path runtimeLogRoot = null;
    private static final Object RUNTIME_LOG_LOCK = new Object();
    private static final AtomicBoolean runtimeLogFailureReported = new AtomicBoolean(false);
    private static final AtomicBoolean testLogShutdownHookRegistered = new AtomicBoolean(false);
    private static volatile Path activeTestLogFile = null;
    private static volatile Path activeTestLogRoot = null;
    private static volatile String activeTestLogTitle = null;
    private static final long RUNTIME_LOG_MAX_BYTES = 2L * 1024L * 1024L;
    private static final int RUNTIME_LOG_ROTATIONS = 4;
    private static final DateTimeFormatter RUNTIME_LOG_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS z", Locale.ROOT);
    private static final DateTimeFormatter TEST_LOG_FILE_TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT);
    private static final Set<Process> activeRcloneProcesses =
            ConcurrentHashMap.newKeySet();
    private static final Pattern PLAYIT_TUNNEL_ADDRESS_PATTERN =
            Pattern.compile("\\b[a-zA-Z0-9.-]+\\.(?:play\\.gg|playit\\.gg|ply\\.gg|duckdns\\.org)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Object HOSTER_MOTD_TRANSFER_LOCK = new Object();
    private static final String HOSTER_MOTD_LINE_PREFIX = "Currently hosted by: ";
    private static TemporaryHosterMotdOverride activeHosterMotdOverride;

    private static final Pattern RCLONE_DEFAULT_CONFIG_NOTICE_PATTERN =
            Pattern.compile("(?m)^\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2} NOTICE: Config file \".*\" not found - using defaults\\r?\\n?");

    public static void configureRuntimeLogging(Path rootDir) {
        if (rootDir == null) return;
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        synchronized (RUNTIME_LOG_LOCK) {
            if (normalizedRoot.equals(runtimeLogRoot)) return;
            if (activeTestLogFile != null) {
                endTestLog(activeTestLogRoot);
            }
            runtimeLogRoot = normalizedRoot;
            String startupBanner = String.format("=== [ORCHESTRATOR STARTUP] %s v%s host=%s pid=%d ===",
                    ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                    APP_VERSION,
                    sanitizeRuntimeLogValue(getHostName()),
                    ProcessHandle.current().pid());
            appendRuntimeLogEntry(runtimeLogRoot, startupBanner, 2);
        }
        logRuntimeEvent(runtimeLogRoot, "INFO", "runtime.log.ready",
                "Infrastructure events are being recorded locally.");
    }

    /** Starts a dedicated titled test log under logs/ and redirects runtime events there until ended or exit. */
    public static Path startTestLog(Path rootDir, String title) {
        Path logRoot = rootDir != null ? rootDir.toAbsolutePath().normalize() : runtimeLogRoot;
        if (logRoot == null) return null;
        String cleanTitle = sanitizeRuntimeLogValue(title);
        if (cleanTitle.isEmpty()) cleanTitle = "Untitled Test";
        String slug = sanitizeTestLogTitleSlug(cleanTitle);

        synchronized (RUNTIME_LOG_LOCK) {
            if (!logRoot.equals(runtimeLogRoot)) {
                configureRuntimeLogging(logRoot);
            } else if (activeTestLogFile != null) {
                endTestLog(logRoot);
            }

            Path logsDir = logRoot.resolve("logs").normalize();
            String stamp = ZonedDateTime.now().format(TEST_LOG_FILE_TS_FORMAT);
            String baseName = "test-" + stamp + "-" + slug;
            Path candidate = logsDir.resolve(baseName + ".log").normalize();
            int suffix = 2;
            while (Files.exists(candidate)) {
                candidate = logsDir.resolve(baseName + "-" + suffix + ".log").normalize();
                suffix++;
            }
            if (!candidate.getParent().equals(logsDir)) {
                throw new IllegalArgumentException("Resolved test log path escapes logs directory.");
            }

            logRuntimeEvent(logRoot, "INFO", "test.log.started",
                    "title=" + quoteRuntimeLogField(cleanTitle)
                            + ", file=" + candidate.getFileName());

            activeTestLogRoot = logRoot;
            activeTestLogTitle = cleanTitle;
            activeTestLogFile = candidate;

            String banner = String.format("=== [TEST LOG STARTED] %s title=%s host=%s pid=%d ===",
                    ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                    quoteRuntimeLogField(cleanTitle),
                    sanitizeRuntimeLogValue(getHostName()),
                    ProcessHandle.current().pid());
            appendRuntimeLogEntry(logRoot, banner, 0);
            logRuntimeEvent(logRoot, "INFO", "test.log.ready",
                    "title=" + quoteRuntimeLogField(cleanTitle) + ", file=" + candidate.getFileName());
            logRuntimeEvent(logRoot, "INFO", "test.log.context",
                    "localGeneration=" + readLocalGeneration(logRoot)
                            + ", worldEmpty=" + isWorldEmpty(logRoot)
                            + ", divergentMarker=" + hasDivergentMarker(logRoot)
                            + ", emergencyMarker=" + isEmergencyModeActive(logRoot)
                            + ", localLockFile=" + Files.exists(logRoot.resolve(".server_active.lock")));

            if (testLogShutdownHookRegistered.compareAndSet(false, true)) {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> endTestLog(null), "TestLogShutdownHook"));
            }
            return candidate;
        }
    }

    /** Ends any active titled test log and resumes writing to regular logs/cluster-orchestrator.log. */
    public static Path endTestLog(Path rootDir) {
        synchronized (RUNTIME_LOG_LOCK) {
            if (activeTestLogFile == null) return null;
            Path targetRoot = activeTestLogRoot != null
                    ? activeTestLogRoot
                    : (rootDir != null ? rootDir.toAbsolutePath().normalize() : runtimeLogRoot);
            Path endedFile = activeTestLogFile;
            String endedTitle = activeTestLogTitle != null ? activeTestLogTitle : "Untitled Test";

            String footer = String.format("=== [TEST LOG ENDED] %s title=%s host=%s pid=%d ===",
                    ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                    quoteRuntimeLogField(endedTitle),
                    sanitizeRuntimeLogValue(getHostName()),
                    ProcessHandle.current().pid());
            appendRuntimeLogEntry(targetRoot, footer, 0);

            activeTestLogFile = null;
            activeTestLogRoot = null;
            activeTestLogTitle = null;

            if (targetRoot != null) {
                logRuntimeEvent(targetRoot, "INFO", "test.log.ended",
                        "title=" + quoteRuntimeLogField(endedTitle)
                                + ", file=" + endedFile.getFileName());
            }
            return endedFile;
        }
    }

    public static boolean isTestLogActive() {
        return activeTestLogFile != null;
    }

    public static Path getActiveTestLogFile() {
        return activeTestLogFile;
    }

    public static String getActiveTestLogTitle() {
        return activeTestLogTitle;
    }

    private static String sanitizeTestLogTitleSlug(String title) {
        if (title == null) return "untitled";
        String slug = title.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.length() > 40) {
            slug = slug.substring(0, 40).replaceAll("-+$", "");
        }
        return slug.isEmpty() ? "untitled" : slug;
    }

    private static Path resolveActiveRuntimeLogFile(Path logRoot) {
        Path testFile = activeTestLogFile;
        Path testRoot = activeTestLogRoot;
        if (testFile != null && testRoot != null && testRoot.equals(logRoot)) {
            return testFile;
        }
        return logRoot.resolve("logs").resolve("cluster-orchestrator.log");
    }

    public static void logRuntimeEvent(Path rootDir, String level, String event, String details) {
        String sanitizedEvent = sanitizeRuntimeLogValue(event);
        String line = String.format("%s [%s] [%s] %s",
                ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                sanitizeRuntimeLogValue(level),
                sanitizedEvent,
                sanitizeRuntimeLogValue(details));
        if ("application.start.requested".equals(sanitizedEvent)) {
            String attemptId = UUID.randomUUID().toString().substring(0, 8);
            String divider = String.format("--- [SESSION START] attempt=%s host=%s pid=%d ---",
                    attemptId,
                    sanitizeRuntimeLogValue(getHostName()),
                    ProcessHandle.current().pid());
            appendRuntimeLogEntry(rootDir, divider + System.lineSeparator() + line, 1);
        } else {
            appendRuntimeLogEntry(rootDir, line, 0);
        }
    }

    private static void appendRuntimeLogEntry(Path rootDir, String entryText, int leadingBlankLinesIfNonEmpty) {
        Path logFile = null;
        try {
            Path logRoot = rootDir != null ? rootDir.toAbsolutePath().normalize() : runtimeLogRoot;
            if (logRoot == null) return;
            String nl = System.lineSeparator();
            synchronized (RUNTIME_LOG_LOCK) {
                logFile = resolveActiveRuntimeLogFile(logRoot);
                Files.createDirectories(logFile.getParent());
                StringBuilder payload = new StringBuilder();
                if (leadingBlankLinesIfNonEmpty > 0 && Files.exists(logFile) && Files.size(logFile) > 0) {
                    payload.append(nl.repeat(leadingBlankLinesIfNonEmpty));
                }
                if (entryText != null && !entryText.isEmpty()) {
                    payload.append(entryText);
                    if (!entryText.endsWith(nl)) {
                        payload.append(nl);
                    }
                }
                if (payload.isEmpty()) return;
                byte[] encoded = payload.toString().getBytes(StandardCharsets.UTF_8);
                if (Files.exists(logFile)
                        && Files.size(logFile) + encoded.length > RUNTIME_LOG_MAX_BYTES) {
                    Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + "." + RUNTIME_LOG_ROTATIONS));
                    for (int i = RUNTIME_LOG_ROTATIONS; i >= 1; i--) {
                        Path source = i == 1
                                ? logFile
                                : logFile.resolveSibling(logFile.getFileName() + "." + (i - 1));
                        Path target = logFile.resolveSibling(logFile.getFileName() + "." + i);
                        if (Files.exists(source)) {
                            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
                Files.write(logFile, encoded, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException | SecurityException e) {
            if (runtimeLogFailureReported.compareAndSet(false, true)) {
                System.err.println("[RUNTIME LOG ERROR] Could not write infrastructure log at "
                        + logFile + ": " + e.getMessage());
            }
        }
    }

    private static String sanitizeRuntimeLogValue(String value) {
        if (value == null) return "";
        return value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
    }

    public static String quoteRuntimeLogField(String value) {
        if (value == null) return "null";
        StringBuilder quoted = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '"' -> quoted.append("\\\"");
                case '\\' -> quoted.append("\\\\");
                case '\n' -> quoted.append("\\n");
                case '\r' -> quoted.append("\\r");
                case '\t' -> quoted.append("\\t");
                case '\b' -> quoted.append("\\b");
                case '\f' -> quoted.append("\\f");
                default -> {
                    if (Character.isISOControl(character)) {
                        quoted.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
                    } else {
                        quoted.append(character);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }

    private static String sanitizeRcloneStderrForLog(String stderr) {
        if (stderr == null || stderr.isEmpty()) return stderr;
        return RCLONE_DEFAULT_CONFIG_NOTICE_PATTERN.matcher(stderr).replaceAll("").trim();
    }

    private static boolean reportCloudLockDecision(Path rootDir, String inspectionId,
                                                   CommandResult result, boolean locked,
                                                   String reason, String additionalDetails) {
        String details = "inspectionId=" + inspectionId
                + ", decision=" + (locked ? "LOCKED" : "UNLOCKED")
                + ", reason=" + reason
                + ", exitCode=" + (result != null ? result.exitCode() : "unavailable")
                + ", rawPayload=" + quoteRuntimeLogField(result != null ? result.stdout() : null)
                + ", stderr=" + quoteRuntimeLogField(result != null ? sanitizeRcloneStderrForLog(result.stderr()) : null);
        if (additionalDetails != null && !additionalDetails.isBlank()) {
            details += ", " + additionalDetails;
        }
        logRuntimeEvent(rootDir, locked ? "WARN" : "INFO", "lock.inspect.decision", details);
        return locked;
    }

    private static void logCloudLockRead(Path rootDir, String readId, String stage, CommandResult result) {
        logRuntimeEvent(rootDir, result.exitCode() == 0 ? "DEBUG" : "WARN", "lock.read.result",
                "readId=" + readId + ", stage=" + stage + ", exitCode=" + result.exitCode()
                        + ", stdout=" + quoteRuntimeLogField(result.stdout())
                        + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(result.stderr())));
    }

    private static boolean reportLockPhaseFailure(Path rootDir, String level, String event,
                                                  String phase, String reason, CommandResult result) {
        logRuntimeEvent(rootDir, level, event,
                "phase=" + phase + ", reason=" + reason
                        + ", exitCode=" + (result != null ? result.exitCode() : "unavailable")
                        + ", rawPayload=" + quoteRuntimeLogField(result != null ? result.stdout() : null)
                        + ", stderr=" + quoteRuntimeLogField(result != null ? sanitizeRcloneStderrForLog(result.stderr()) : null));
        return false;
    }

    private static boolean reportLockAcquireRefusal(Path rootDir, String phase, String reason,
                                                    CommandResult result) {
        return reportLockPhaseFailure(rootDir, "WARN", "lock.acquire.refused.detail", phase, reason, result);
    }

    private static String reportEmergencyLockRefusal(Path rootDir, String phase, String reason,
                                                     CommandResult result) {
        reportLockPhaseFailure(rootDir, "WARN", "lock.emergency.refused.detail", phase, reason, result);
        return null;
    }

    private static boolean reportLockReleaseRefusal(Path rootDir, String phase, String reason,
                                                    CommandResult result) {
        return reportLockPhaseFailure(rootDir, "ERROR", "lock.release.refused.detail", phase, reason, result);
    }

    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile("\\u001B\\[[0-9;?]*[ -/]*[@-~]");

    public static final class PlayitOutputFilter {
        private final Set<String> reportedRoutineStatus = new HashSet<>();

        public boolean shouldLog(String line) {
            if (line == null || line.isBlank()) return true;
            String normalized = line.trim().toLowerCase(Locale.ROOT);
            if (isPlayitErrorLine(normalized)) {
                return true;
            }

            Matcher addressMatcher = PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(normalized);
            if (addressMatcher.find()) {
                return reportedRoutineStatus.add("address:" + addressMatcher.group());
            }
            if (normalized.contains("tunnels")) {
                return reportedRoutineStatus.add("status:" + normalized);
            }
            return true;
        }

        private static boolean isPlayitErrorLine(String normalized) {
            return normalized.contains("error") || normalized.contains("warn")
                    || normalized.contains("failed") || normalized.contains("failure")
                    || normalized.contains("disconnect") || normalized.contains("offline")
                    || normalized.contains("fatal") || normalized.contains("panic");
        }
    }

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
                logRuntimeEvent(rootDir, "INFO", "playit.tunnel.address",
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
            logRuntimeEvent(rootDir, "WARN", "playit.event",
                    "detail=" + quoteRuntimeLogField(safeDetail));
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
            logRuntimeEvent(rootDir, "INFO", "playit.event",
                    "detail=" + quoteRuntimeLogField(safeDetail));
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
            logRuntimeEvent(rootDir, expectedShutdown ? "INFO" : "WARN", "playit.process.exited",
                    "pid=" + pid + ", exitCode=" + exitCode);
        }
    }

    private static final class TemporaryHosterMotdOverride {
        private final Path propertiesPath;
        private final byte[] originalBytes;
        private final boolean originalFileExisted;

        private TemporaryHosterMotdOverride(Path propertiesPath, byte[] originalBytes, boolean originalFileExisted) {
            this.propertiesPath = propertiesPath;
            this.originalBytes = originalBytes;
            this.originalFileExisted = originalFileExisted;
        }

        private void restore() throws IOException {
            if (originalFileExisted) {
                Files.write(propertiesPath, originalBytes, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            } else {
                Files.deleteIfExists(propertiesPath);
            }
        }
    }

    public static void applyHosterMotd(Path rootDir, String host) throws IOException {
        if (rootDir == null) throw new IOException("Cannot set hoster MOTD without a workspace directory.");
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (activeHosterMotdOverride != null) {
                throw new IOException("A temporary hoster MOTD override is already active.");
            }
            recoverStaleHosterMotd(rootDir);
            Path propertiesPath = rootDir.resolve("server.properties").toAbsolutePath().normalize();
            boolean existed = Files.exists(propertiesPath);
            byte[] originalBytes = existed ? Files.readAllBytes(propertiesPath) : new byte[0];
            Properties properties = loadServerProperties(propertiesPath);
            String originalMotd = properties.getProperty("motd", "A Minecraft Server");
            String displayHost = host != null ? host.trim() : "";
            if (displayHost.isEmpty()) displayHost = getHostName();
            displayHost = displayHost == null ? "" : displayHost.replaceAll("\\p{Cntrl}", "").trim();
            if (displayHost.isEmpty()) displayHost = "UnknownHost";

            properties.setProperty("motd", originalMotd + "\n" + HOSTER_MOTD_LINE_PREFIX + displayHost);
            TemporaryHosterMotdOverride override =
                    new TemporaryHosterMotdOverride(propertiesPath, originalBytes, existed);
            activeHosterMotdOverride = override;
            try {
                writeServerProperties(propertiesPath, properties);
            } catch (IOException e) {
                try {
                    override.restore();
                    activeHosterMotdOverride = null;
                } catch (IOException restoreError) {
                    e.addSuppressed(restoreError);
                }
                throw e;
            }
        }
    }

    public static void restoreHosterMotdAfterServerReady(Path rootDir) throws IOException {
        restoreHosterMotd(rootDir);
    }

    private static void restoreHosterMotdAfterServerExit(Path rootDir) throws IOException {
        restoreHosterMotd(rootDir);
    }

    private static void restoreHosterMotd(Path rootDir) throws IOException {
        if (rootDir == null) return;
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (activeHosterMotdOverride != null) {
                if (!activeHosterMotdOverride.propertiesPath.equals(
                        rootDir.resolve("server.properties").toAbsolutePath().normalize())) {
                    throw new IOException("A temporary hoster MOTD override belongs to a different workspace.");
                }
                activeHosterMotdOverride.restore();
                activeHosterMotdOverride = null;
            } else {
                recoverStaleHosterMotd(rootDir);
            }
        }
    }

    private static boolean ensureHosterMotdSafeForTransfer(Path rootDir, String operation) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (activeHosterMotdOverride != null) {
                System.err.println("[HOSTER MOTD GUARD] Refusing " + operation
                        + " while the temporary local hoster MOTD is active.");
                return false;
            }
            try {
                recoverStaleHosterMotd(rootDir);
                return true;
            } catch (IOException e) {
                System.err.println("[HOSTER MOTD GUARD] Refusing " + operation
                        + " because the local MOTD could not be restored: " + e.getMessage());
                return false;
            }
        }
    }

    private static Properties loadServerProperties(Path propertiesPath) throws IOException {
        Properties properties = new Properties();
        if (Files.exists(propertiesPath)) {
            try (Reader reader = Files.newBufferedReader(propertiesPath, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        }
        return properties;
    }

    private static void writeServerProperties(Path propertiesPath, Properties properties) throws IOException {
        StringWriter writer = new StringWriter();
        properties.store(writer, null);
        Files.writeString(propertiesPath, writer.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    private static void recoverStaleHosterMotd(Path rootDir) throws IOException {
        if (rootDir == null) return;
        Path propertiesPath = rootDir.resolve("server.properties");
        if (!Files.exists(propertiesPath)) return;
        Properties properties = loadServerProperties(propertiesPath);
        String motd = properties.getProperty("motd");
        if (motd == null || motd.isEmpty()) return;

        String[] lines = motd.split("\n", -1);
        List<String> cleanedLines = new ArrayList<>();
        boolean removed = false;
        for (int i = 0; i < lines.length; i++) {
            if (i > 0 && lines[i].startsWith(HOSTER_MOTD_LINE_PREFIX)) {
                removed = true;
                continue;
            }
            cleanedLines.add(lines[i]);
        }
        if (removed) {
            properties.setProperty("motd", String.join("\n", cleanedLines));
            writeServerProperties(propertiesPath, properties);
            System.out.println("[HOSTER MOTD] Removed a leftover local hoster line.");
        }
    }

    public static String getActiveLockId() {
        return activeLockId;
    }

    // -------------------------------------------------------------------------
    // Stale-Host Fail-Stop: Hosting Session Lease Tracking
    // -------------------------------------------------------------------------
    public enum SessionState {
        IDLE,
        ACTIVE,
        LOST,
        STOPPING,
        STOPPED
    }

    public enum CleanupResult {
        LOCAL_ONLY,
        CLOUD_SYNCED,
        CLOUD_RELEASED_WITHOUT_PUSH,
        FAILED_RECOVERY_BACKUP,
        FAILED
    }

    public static class HostingSession {
        private final String lockId;
        private final String host;
        private final int staleTimeoutMinutes;
        private final long leaseDurationNanos;
        private volatile SessionState state;
        private volatile long leaseDeadlineNanos;
        private final Object stateLock = new Object();

        public HostingSession(String lockId, String host, int staleTimeoutMinutes, int heartbeatSeconds) {
            this.lockId = lockId;
            this.host = host;
            this.staleTimeoutMinutes = staleTimeoutMinutes;
            this.leaseDurationNanos = calculateLeaseDurationSeconds(staleTimeoutMinutes) * 1_000_000_000L;

            long now = System.nanoTime();
            this.leaseDeadlineNanos = now + this.leaseDurationNanos;
            this.state = SessionState.ACTIVE;
        }

        public String getLockId() { return lockId; }
        public String getHost() { return host; }
        public SessionState getState() { return state; }
        public int getStaleTimeoutMinutes() { return staleTimeoutMinutes; }

        public boolean isLeaseValid() {
            synchronized (stateLock) {
                if (state != SessionState.ACTIVE) return false;
                if (System.nanoTime() >= leaseDeadlineNanos) {
                    transitionToLost("Lease deadline elapsed without verified cloud heartbeat renewal.");
                    return false;
                }
                return true;
            }
        }

        public boolean updateVerifiedHeartbeat() {
            synchronized (stateLock) {
                if (state != SessionState.ACTIVE) {
                    System.err.println("[SAFETY GUARD] Rejecting heartbeat renewal: Session is permanently " + state);
                    return false;
                }
                long now = System.nanoTime();
                if (now >= leaseDeadlineNanos) {
                    transitionToLost("Lease expired before heartbeat verification completed.");
                    return false;
                }
                this.leaseDeadlineNanos = now + leaseDurationNanos;
                return true;
            }
        }

        public void transitionToLost(String reason) {
            synchronized (stateLock) {
                if (state == SessionState.LOST || state == SessionState.STOPPED) return;
                this.state = SessionState.LOST;
                System.err.println("\n========================================================");
                System.err.println("[STALE-HOST FAIL-STOP] HOSTING SESSION PERMANENTLY LOST!");
                System.err.println("  Reason: " + reason);
                System.err.println("  Immediate fail-stop triggered: Minecraft server and Playit tunnel will be halted.");
                System.err.println("  All future heartbeats, cloud pushes, and lock releases are permanently revoked.");
                System.err.println("  Local world will be preserved non-authoritatively for recovery.");
                System.err.println("========================================================\n");
            }
        }

        public void transitionStopping() {
            synchronized (stateLock) {
                if (state == SessionState.ACTIVE) {
                    state = SessionState.STOPPING;
                }
            }
        }

        public void transitionStopped() {
            synchronized (stateLock) {
                state = SessionState.STOPPED;
            }
        }
    }

    private static volatile HostingSession currentSession = null;
    private static final Object heartbeatExecutionLock = new Object();

    private static long calculateLeaseDurationSeconds(int staleTimeoutMinutes) {
        long staleSeconds = Math.max(2, (long) staleTimeoutMinutes * 60L);
        long leaseSeconds = Math.max(10, (long) (staleSeconds * 0.75));
        return Math.min(leaseSeconds, staleSeconds - 1);
    }

    public static int getEffectiveHeartbeatSeconds(int staleTimeoutMinutes, int configuredHeartbeatSeconds) {
        long maxInterval = Math.max(1, calculateLeaseDurationSeconds(staleTimeoutMinutes) / 2);
        return (int) Math.max(1, Math.min(Math.max(1, configuredHeartbeatSeconds), maxInterval));
    }

    public static HostingSession getCurrentSession() {
        return currentSession;
    }

    public static void setCurrentSession(HostingSession session) {
        currentSession = session;
    }

    public static void clearCurrentSession() {
        currentSession = null;
    }

    public static void prepareNewLaunchSession() {
        cleanupExecuted.set(false);
        isShuttingDown = false;
        failStopDispatched.set(false);
        clearActiveRuntimeProcesses();
    }

    public static void registerActivePlayitProcess(Process playitProcess) {
        activePlayitProcess = playitProcess;
    }

    public static void registerActiveMcProcess(Process mcProcess, BufferedWriter mcStdin) {
        activeMcProcess = mcProcess;
        activeMcStdin = mcStdin;
    }

    public static void registerFailStopListener(Consumer<String> listener) {
        activeFailStopListener = listener;
        failStopDispatched.set(false);
    }

    public static void clearActiveRuntimeProcesses() {
        activeMcProcess = null;
        activePlayitProcess = null;
        activeMcStdin = null;
        activeFailStopListener = null;
    }

    // -------------------------------------------------------------------------
    // Stale-Host Recovery & Divergence Management
    // -------------------------------------------------------------------------
    public static final String DIVERGENT_MARKER_FILE = ".lost_host_recovery.json";

    private static String escapeJsonString(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (c < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) c));
                    } else {
                        escaped.append(c);
                    }
                }
            }
        }
        return escaped.toString();
    }

    public static boolean hasDivergentMarker(Path rootDir) {
        if (rootDir == null) return false;
        return Files.exists(rootDir.resolve(DIVERGENT_MARKER_FILE));
    }

    public static void markLocalWorldDivergent(Path rootDir, String reason, String lockId) {
        if (rootDir == null) return;
        try {
            Path marker = rootDir.resolve(DIVERGENT_MARKER_FILE);
            String json = String.format("{\"lost_at\":\"%s\",\"reason\":\"%s\",\"lock_id\":\"%s\",\"base_generation\":%d}",
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                    escapeJsonString(reason != null ? reason : "Lease expired or superseded"),
                    escapeJsonString(lockId != null ? lockId : ""),
                    readLocalGeneration(rootDir));
            Files.writeString(marker, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            System.err.println("[RECOVERY] Marked local world as non-authoritative divergent copy in " + DIVERGENT_MARKER_FILE);
        } catch (Exception e) {
            System.err.println("[WARN] Failed to write divergent marker: " + e.getMessage());
        }
    }

    public static void clearDivergentMarker(Path rootDir) {
        if (rootDir == null) return;
        try {
            Files.deleteIfExists(rootDir.resolve(DIVERGENT_MARKER_FILE));
        } catch (Exception ignored) {}
    }

    public static Path preserveLocalWorldAsRecovery(Path rootDir) {
        if (rootDir == null) return null;
        Path worldDir = rootDir.resolve("world");
        if (!Files.exists(worldDir) || isWorldEmpty(rootDir)) return null;

        String timestamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneOffset.UTC).format(Instant.now());
        Path backupsDir = rootDir.resolve("backups");
        Path recoveryDir = backupsDir.resolve("recovery-world-" + timestamp + "-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            Files.createDirectories(backupsDir);
            copyDirectoryRecursively(worldDir, recoveryDir);
            System.out.println("[RECOVERY] Preserved local divergent world copy to: " + recoveryDir.toAbsolutePath());
            return recoveryDir;
        } catch (Exception e) {
            System.err.println("[WARN] Failed to preserve local recovery world copy: " + e.getMessage());
            return null;
        }
    }

    public static void copyDirectoryRecursively(Path source, Path target) throws IOException {
        Files.walk(source).forEach(src -> {
            try {
                Path dest = target.resolve(source.relativize(src));
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    public static void failStopActiveHosting(Path rootDir, String reason) {
        HostingSession session = currentSession;
        String lockId = (session != null) ? session.getLockId() : activeLockId;
        logRuntimeEvent(rootDir, "ERROR", "hosting.fail_stop",
                "reason=" + reason + ", lockId=" + shortLockId(lockId));
        if (session != null) {
            session.transitionToLost(reason);
        }
        markLocalWorldDivergent(rootDir, reason, lockId);

        // Terminate external rclone processes as well as canceling the Java futures.
        // A cancelled future does not stop an already-running child process.
        for (Process rcloneProcess : activeRcloneProcesses) {
            if (rcloneProcess.isAlive()) {
                try {
                    rcloneProcess.destroyForcibly();
                } catch (Exception ignored) {}
            }
        }

        // Cancel any in-flight cloud autosave push and stop scheduler immediately
        if (activeIncrementalPush != null && !activeIncrementalPush.isDone()) {
            activeIncrementalPush.cancel(true);
        }
        if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.shutdownNow();
        }

        // Promptly stop Playit sidecar to disconnect players immediately
        if (activePlayitProcess != null && activePlayitProcess.isAlive()) {
            try {
                System.err.println("[FAIL-STOP] Terminating Playit sidecar tunnel agent to cut inbound player traffic...");
                activePlayitProcess.destroyForcibly();
            } catch (Exception ignored) {}
        }

        // Stop Minecraft server cleanly if possible, otherwise forcibly
        BufferedWriter mcWriter = activeMcStdin;
        if (mcWriter != null) {
            try {
                synchronized (mcWriter) {
                    mcWriter.write("kick @a [Cluster] Server lease lost. Shutting down safely to prevent world corruption.\n");
                    mcWriter.write("stop\n");
                    mcWriter.flush();
                }
            } catch (Exception ignored) {}
        }

        // Schedule forceful destruction if MC server fails to exit within 15 seconds
        Process mcProc = activeMcProcess;
        if (mcProc != null && mcProc.isAlive()) {
            CompletableFuture.runAsync(() -> {
                try {
                    boolean finished = mcProc.waitFor(15, TimeUnit.SECONDS);
                    if (!finished && mcProc.isAlive()) {
                        System.err.println("[FAIL-STOP] Minecraft process did not exit in 15s; forcibly terminating...");
                        mcProc.destroyForcibly();
                    }
                } catch (Exception ignored) {}
            });
        }

        Consumer<String> listener = activeFailStopListener;
        if (listener != null && failStopDispatched.compareAndSet(false, true)) {
            CompletableFuture.runAsync(() -> {
                try {
                    listener.accept(reason);
                } catch (Exception ignored) {}
            });
        }
    }

    private static String shortLockId(String lockId) {
        return lockId == null || lockId.isBlank()
                ? "none"
                : lockId.substring(0, Math.min(8, lockId.length()));
    }

    public static record CommandResult(int exitCode, String stdout, String stderr) {}

    public static Path getRunningJarPath() {
        try {
            File f = new File(ServerLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (f.isFile() && f.getName().endsWith(".jar")) {
                return f.toPath().toAbsolutePath();
            }
        } catch (Exception ignored) {}
        return Paths.get("ServerLauncher.jar").toAbsolutePath();
    }

    public static void applyUpdateAndRelaunch(Path targetJar, Path updateJar) {
        if (!Files.exists(updateJar)) {
            System.err.println("[Update] No update JAR found at: " + updateJar);
            System.exit(1);
            return;
        }

        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        try {
            Path parentDir = targetJar.getParent() != null ? targetJar.getParent() : Paths.get("").toAbsolutePath();
            if (isWindows) {
                String cmd = String.format("ping 127.0.0.1 -n 2 >nul & move /y \"%s\" \"%s\" & start \"\" javaw -jar \"%s\"",
                        updateJar.toAbsolutePath(), targetJar.toAbsolutePath(), targetJar.toAbsolutePath());
                new ProcessBuilder("cmd.exe", "/c", cmd)
                        .directory(parentDir.toFile())
                        .start();
            } else {
                String sh = String.format("sleep 1 && mv -f \"%s\" \"%s\" && (nohup java -jar \"%s\" >/dev/null 2>&1 &)",
                        updateJar.toAbsolutePath(), targetJar.toAbsolutePath(), targetJar.toAbsolutePath());
                new ProcessBuilder("sh", "-c", sh)
                        .directory(parentDir.toFile())
                        .start();
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(100);
        }
    }

    public static void relaunchWithJava(String javaBinary) {
        Path jarPath = getRunningJarPath();
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
        try {
            Path parentDir = jarPath.getParent() != null ? jarPath.getParent() : Paths.get("").toAbsolutePath();
            String bin = (javaBinary != null && !javaBinary.isEmpty()) ? javaBinary : "java";
            if (isWindows) {
                String javaw = bin.toLowerCase().endsWith("java.exe") ? bin.substring(0, bin.length() - 8) + "javaw.exe" : bin;
                String launchBin = Files.exists(Paths.get(javaw)) ? javaw : bin;
                new ProcessBuilder("cmd.exe", "/c", "start", "\"\"", launchBin, "-jar", jarPath.toAbsolutePath().toString())
                        .directory(parentDir.toFile())
                        .start();
            } else {
                new ProcessBuilder("sh", "-c", "nohup \"" + bin + "\" -jar \"" + jarPath.toAbsolutePath() + "\" >/dev/null 2>&1 &")
                        .directory(parentDir.toFile())
                        .start();
            }
            System.exit(0);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void main(String[] args) {
        Path runningJar = getRunningJarPath();
        Path pendingUpdate = runningJar.resolveSibling("ServerLauncher.jar.update");
        if (Files.exists(pendingUpdate)) {
            if (!isSameContent(runningJar, pendingUpdate)) {
                System.out.println("[Startup] Detected pending orchestrator update payload. Applying and relaunching...");
                applyUpdateAndRelaunch(runningJar, pendingUpdate);
                return;
            } else {
                try { Files.deleteIfExists(pendingUpdate); } catch (Exception ignored) {}
            }
        }

        Path baseDir = Paths.get("").toAbsolutePath();
        if (!Files.exists(baseDir.resolve("config.json")) && Files.exists(baseDir.resolve("minecraft-server").resolve("config.json"))) {
            baseDir = baseDir.resolve("minecraft-server");
        }
        ClusterRegistry registry = ClusterRegistry.getInstance(baseDir);
        Path activeRoot = registry.getActiveClusterPath(baseDir);
        configureRuntimeLogging(activeRoot);

        boolean forceCli = false;
        String initialTestLogTitle = null;
        List<String> positionalArgs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--cli".equalsIgnoreCase(a) || "--nogui".equalsIgnoreCase(a)) {
                forceCli = true;
            } else if (a.startsWith("--test-log=")) {
                initialTestLogTitle = a.substring("--test-log=".length());
            } else if ("--test-log".equalsIgnoreCase(a) && i + 1 < args.length) {
                initialTestLogTitle = args[++i];
            } else {
                positionalArgs.add(a);
            }
        }
        if (initialTestLogTitle != null && !initialTestLogTitle.isBlank()) {
            startTestLog(activeRoot, initialTestLogTitle);
        }
        args = positionalArgs.toArray(new String[0]);

        logRuntimeEvent(activeRoot, "INFO", "application.start",
                "version=" + APP_VERSION);

        boolean isSubcommand = false;
        if (args.length > 0 && !args[0].startsWith("-")) {
            String cmd = args[0].toLowerCase();
            if ("install-tools".equals(cmd) || "bootstrap-tools".equals(cmd)) {
                ToolDownloader.ProvisionResult toolRes = ToolDownloader.ensureToolsInstalled(activeRoot, System.out::println);
                if (!toolRes.rcloneAvailable()) {
                    if (toolRes.errorMessage() != null && !toolRes.errorMessage().isBlank()) {
                        System.err.println("[ERROR] " + toolRes.errorMessage());
                    }
                    System.exit(1);
                }
                return;
            }
            isSubcommand = switch (cmd) {
                case "pull", "push", "publish-update", "publish", "push-update", "push-launcher",
                     "update", "unlock", "remote-stop", "cancel-stop", "status", "export-starterpack", "import-starterpack", "cleanup" -> true;
                default -> false;
            };
        }

        if (!ensureFilterIntegrity(activeRoot)) {
            System.err.println("[ERROR] Strict sync filter could not be established. Startup aborted before cloud access.");
            return;
        }

        if (!forceCli && !isSubcommand && !GraphicsEnvironment.isHeadless()) {
            ClusterGUI.launch(activeRoot);
            return;
        }

        final Path rootDir = activeRoot;

        Path configPath = rootDir.resolve("config.json");
        Path lockPath = rootDir.resolve(".server_active.lock");
        Path coreBinaryPath = rootDir.resolve("bin").resolve("core.dat");

        if (!Files.exists(configPath)) {
            System.err.println("[ERROR] config.json not found in " + rootDir);
            if (Files.exists(rootDir.resolve("[template]config.json"))) {
                System.err.println("[TIP] Found '[template]config.json'! Copy it to 'config.json' and fill in your keys.");
            }
            return;
        }

        try {
            String configJson = Files.readString(configPath);
            String b2Bucket = extractJsonString(configJson, "b2_bucket");
            String b2KeyId = extractJsonString(configJson, "b2_key_id");
            String b2AppKey = extractJsonString(configJson, "b2_application_key");
            String b2Endpoint = extractJsonString(configJson, "b2_endpoint");

            String duckDomain = extractJsonString(configJson, "domain");
            String duckToken = extractJsonString(configJson, "token");
            String javaMemory = extractJsonString(configJson, "java_memory");
            if (javaMemory == null || javaMemory.isEmpty()) javaMemory = "6G";

            int staleMin = extractJsonInt(configJson, "stale_timeout_minutes", 12);
            int configuredHeartbeatSec = extractJsonInt(configJson, "heartbeat_seconds", 300);
            int heartbeatSec = getEffectiveHeartbeatSeconds(staleMin, configuredHeartbeatSec);
            if (heartbeatSec != configuredHeartbeatSec) {
                System.err.printf("[CONFIG] heartbeat_seconds=%d exceeds the safe lease interval; using %d seconds.%n",
                        configuredHeartbeatSec, heartbeatSec);
            }
            int saveIntervalMin = extractJsonInt(configJson, "save_interval_minutes", 60);
            String b2BandwidthLimit = extractJsonString(configJson, "b2_bandwidth_limit");
            if (b2BandwidthLimit == null || b2BandwidthLimit.isEmpty()) b2BandwidthLimit = "10M";

            boolean hasB2 = (b2Bucket != null && !b2Bucket.isEmpty() && !b2Bucket.startsWith("YOUR_")
                    && b2KeyId != null && !b2KeyId.isEmpty() && !b2KeyId.startsWith("YOUR_")
                    && b2AppKey != null && !b2AppKey.isEmpty() && !b2AppKey.startsWith("YOUR_"));

            if (!isSubcommand) {
                ToolDownloader.ProvisionResult toolRes = ToolDownloader.ensureToolsInstalled(rootDir, System.out::println);
                if (hasB2 && !toolRes.rcloneAvailable()) {
                    System.err.println("[ERROR] Could not locate or download verified rclone binary: "
                            + (toolRes.errorMessage() != null ? toolRes.errorMessage() : "unknown error"));
                    System.exit(1);
                    return;
                }
            } else if (hasB2 && args.length > 0) {
                String cliCmd = args[0].toLowerCase();
                if (!"update".equals(cliCmd) && !"push-launcher".equals(cliCmd)
                        && !"export-starterpack".equals(cliCmd) && !"import-starterpack".equals(cliCmd)) {
                    if (!ToolDownloader.ensureRcloneInstalled(rootDir, System.out::println)) {
                        System.err.println("[ERROR] Could not locate or download verified rclone binary.");
                        System.exit(1);
                        return;
                    }
                }
            }

            String rclone = findRclone(rootDir);
            String b2Target = hasB2 ? getB2Remote(b2Bucket, b2KeyId, b2AppKey, b2Endpoint) : null;
            String localHost = getHostName();

            // Handle CLI Subcommands
            if (args.length > 0) {
                String cmd = args[0].toLowerCase();
                boolean force = (args.length > 1 && ("--force".equalsIgnoreCase(args[1]) || "-f".equalsIgnoreCase(args[1])));

                switch (cmd) {
                    case "pull":
                        if (!hasB2) {
                            System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                            return;
                        }
                        pullFromB2(rootDir, rclone, b2Target, staleMin, force);
                        return;

                    case "push":
                        if (!hasB2) {
                            System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                            return;
                        }
                        pushToB2(rootDir, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, false);
                        return;

                    case "publish-update":
                    case "publish":
                    case "push-update":
                        if (!hasB2) {
                            System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                            return;
                        }
                        boolean pubOk = publishAdminUpdate(rootDir, rclone, b2Target);
                        if (!pubOk) {
                            System.exit(1);
                        }
                        return;

                    case "push-launcher":
                        System.out.println("[INFO] Software distribution is managed via GitHub Releases.");
                        System.out.println("Admins and co-hosts update via: https://github.com/WwFour13/mc-cluster-orchestrator/releases");
                        return;

                    case "update":
                        System.out.println("[INFO] Checking GitHub for orchestrator updates...");
                        GitHubUpdateChecker.UpdateInfo info = GitHubUpdateChecker.checkForUpdate(APP_VERSION, GitHubUpdateChecker.DEFAULT_REPO);
                        if (info.hasUpdate()) {
                            System.out.printf("[UPDATE] New release v%s available! Visit: https://github.com/%s/releases%n",
                                    info.latestVersion(), GitHubUpdateChecker.DEFAULT_REPO);
                        } else {
                            System.out.println("[UPDATE] Orchestrator is already up to date (v" + APP_VERSION + ").");
                        }
                        return;

                    case "unlock":
                        System.out.println("[UNLOCK] Releasing local and cloud cluster locks...");
                        Files.deleteIfExists(lockPath);
                        if (hasB2) {
                            boolean unlocked = forceReleaseCloudLock(rootDir, rclone, b2Target);
                            if (unlocked) {
                                if (isEmergencyModeActive(rootDir)) {
                                    preserveLocalWorldAsRecovery(rootDir);
                                    markLocalWorldDivergent(rootDir,
                                            "Emergency reservation manually force-unlocked before final push", "");
                                    clearEmergencyMode(rootDir);
                                }
                                cancelRemoteStop(rootDir, rclone, b2Target);
                                System.out.println("[UNLOCK] Emergency cluster unlock complete.");
                            } else {
                                System.err.println("[UNLOCK] Cloud lock release could not be verified; emergency marker retained.");
                            }
                        } else {
                            System.out.println("[UNLOCK] Local cluster lock removed.");
                        }
                        return;

                    case "remote-stop":
                        if (!hasB2) {
                            System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                            return;
                        }
                        String reason = (args.length > 1) ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "Admin maintenance";
                        if (!dispatchRemoteStop(rootDir, rclone, b2Target, localHost, reason)) {
                            System.exit(1);
                        }
                        return;

                    case "cancel-stop":
                        if (!hasB2) {
                            System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                            return;
                        }
                        cancelRemoteStop(rootDir, rclone, b2Target);
                        return;

                    case "status":
                        System.out.println("[STATUS] Checking cluster lock & sync status...");
                        if (hasB2) {
                            CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
                            if (catRes.exitCode == 0 && !catRes.stdout.isEmpty()) {
                                boolean released = extractJsonBoolean(catRes.stdout, "released", false);
                                String activeHost = extractJsonString(catRes.stdout, "host");
                                if (released || activeHost == null || activeHost.trim().isEmpty()) {
                                    System.out.println("Cloud Lock: FREE (Released)");
                                } else {
                                    System.out.println("Active Cloud Lock: " + catRes.stdout);
                                }
                            } else {
                                System.out.println("Cloud Lock: FREE (No active host)");
                            }
                            CommandResult lsSignal = runCommand(10, rootDir, rclone, "lsf", b2Target, "--files-only", "--include", "/remote_stop.signal", "--retries", "1");
                            if (lsSignal.exitCode == 0 && lsSignal.stdout != null && lsSignal.stdout.contains("remote_stop.signal")) {
                                CommandResult signalRes = runCommand(15, rootDir, rclone, "cat", b2Target + "/remote_stop.signal", "--retries", "1");
                                if (signalRes.exitCode == 0 && !signalRes.stdout.isEmpty()) {
                                    System.out.println("Pending Remote Stop: " + signalRes.stdout);
                                } else {
                                    System.out.println("Pending Remote Stop: None");
                                }
                            } else {
                                System.out.println("Pending Remote Stop: None");
                            }
                            int cloudGen = readCloudGeneration(rootDir, rclone, b2Target);
                            int localGen = readLocalGeneration(rootDir);
                            System.out.printf("Cloud World Generation: #%d | Local World Base: #%d%n", cloudGen, localGen);
                        }
                        if (Files.exists(lockPath)) {
                            System.out.println("Local Lock File: Present (" + Files.readString(lockPath) + ")");
                        } else {
                            System.out.println("Local Lock File: None");
                        }
                        String statusAddr = extractJsonString(configJson, "server_address");
                        if (statusAddr == null || statusAddr.isEmpty()) {
                            statusAddr = resolvePlayitAddressFromToml(rootDir);
                            if (statusAddr != null && !statusAddr.isEmpty()) {
                                saveServerAddressToConfig(rootDir, statusAddr);
                            }
                        }
                        if (statusAddr == null || statusAddr.isEmpty()) {
                            statusAddr = extractJsonString(configJson, "domain");
                            if (statusAddr != null && !statusAddr.isEmpty()) statusAddr += ".duckdns.org";
                        }
                        if (statusAddr != null && !statusAddr.isEmpty()) {
                            PingResult pr = pingMinecraftServer(statusAddr);
                            if (pr.isOnline) {
                                System.out.printf("Public Tunnel Ping (%s): LIVE (%d/%d online | %dms | MOTD: %s)%n", statusAddr, pr.onlinePlayers, pr.maxPlayers, pr.latencyMs, pr.motd);
                                if (!pr.playerSample.isEmpty()) {
                                    System.out.println("  Players: " + String.join(", ", pr.playerSample));
                                }
                            } else {
                                System.out.printf("Public Tunnel Ping (%s): OFFLINE%n", statusAddr);
                            }
                        }
                        return;

                    case "cleanup":
                        if (!hasB2) {
                            System.err.println("[ERROR] Backblaze B2 is not configured in config.json.");
                            return;
                        }
                        purgeDeadRevisions(rootDir, rclone, b2Target);
                        return;

                    case "export-starterpack":
                        int defaultGen = readLocalGeneration(rootDir);
                        String defaultZip = String.format("%s-cohost-files-gen-%d.zip",
                                LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE), defaultGen);
                        Path outZip = args.length > 1 ? Paths.get(args[1]) : rootDir.resolve(defaultZip);
                        exportStarterPack(rootDir, outZip, System.out::println);
                        return;

                    case "import-starterpack":
                        if (args.length < 2) {
                            System.err.println("[ERROR] Usage: java -jar ServerLauncher.jar import-starterpack <path-to-zip> [target-folder]");
                            return;
                        }
                        Path inZip = Paths.get(args[1]);
                        Path targetF = args.length > 2 ? Paths.get(args[2]) : Paths.get(registry.getStorageRoot(), "imported-cluster");
                        importStarterPack(inZip, targetF, registry, System.out::println);
                        return;

                    default:
                        System.err.println("[ERROR] Unknown argument: " + cmd + " (Available: pull, push, publish-update, push-launcher, update, install-tools, unlock, status, remote-stop, cancel-stop, export-starterpack, import-starterpack)");
                        return;
                }
            }

            // Normal Startup Flow
            // Dual-Layer Tunnel Ping Guard: check if a server is actively running on the public address
            String targetServerAddr = extractJsonString(configJson, "server_address");
            if (targetServerAddr == null || targetServerAddr.isEmpty()) {
                targetServerAddr = resolvePlayitAddressFromToml(rootDir);
                if (targetServerAddr != null && !targetServerAddr.isEmpty()) {
                    saveServerAddressToConfig(rootDir, targetServerAddr);
                }
            }
            if (targetServerAddr == null || targetServerAddr.isEmpty()) {
                targetServerAddr = extractJsonString(configJson, "domain");
                if (targetServerAddr != null && !targetServerAddr.isEmpty()) targetServerAddr += ".duckdns.org";
            }
            if (targetServerAddr != null && !targetServerAddr.isEmpty()) {
                PingResult pr = pingMinecraftServer(targetServerAddr);
                if (pr.isOnline) {
                    System.out.println("\n========================================================");
                    System.out.printf("[COLLISION GUARD] Active Minecraft session detected on tunnel '%s'!%n", targetServerAddr);
                    System.out.printf("  Online Players: %d/%d (%dms) | MOTD: %s%n", pr.onlinePlayers, pr.maxPlayers, pr.latencyMs, pr.motd);
                    if (!pr.playerSample.isEmpty()) {
                        System.out.println("  Players: " + String.join(", ", pr.playerSample));
                    }
                    System.out.println("  Launch aborted to prevent split-brain session conflict and data corruption.");
                    System.out.println("  Please join the active session directly!");
                    System.out.println("========================================================\n");
                    return;
                }
            }

            // Active Host Priority Gate: If a host is already live and newcomer has no world, prevent redundant downloads
            if (hasB2 && isWorldEmpty(rootDir) && isCloudLocked(rootDir, rclone, b2Target, staleMin)) {
                String lockHost = readLockHost(rootDir, rclone, b2Target);
                logRuntimeEvent(rootDir, "WARN", "application.start.blocked",
                        "source=cli, reason=active_host_priority_gate, host=" + lockHost);
                System.out.println("\n========================================================");
                System.out.printf("[ACTIVE HOST PRIORITY GATE] Cluster is actively hosted by '%s'!%n", lockHost);
                System.out.println("Initial cloud sync is paused to guarantee live gameplay backup bandwidth.");
                String liveAddr = (duckDomain != null && !duckDomain.isEmpty()) ? duckDomain + ".duckdns.org" : resolvePlayitAddressFromToml(rootDir);
                if (liveAddr == null || liveAddr.isEmpty()) liveAddr = "the active cluster address";
                System.out.println("You can connect directly to the live session at: " + liveAddr);
                System.out.println("========================================================\n");
                return;
            }

            // 1. Port Verification
            System.out.println("[1/6] Verifying port 25565 availability...");
            if (!isPortAvailable(25565)) {
                System.err.println("[ERROR] Port 25565 is already bound by an active process.");
                return;
            }

            // Stale-Host Recovery Gate: If previous session was lost and marked divergent, require recovery pull
            if (hasDivergentMarker(rootDir)) {
                System.err.println("\n========================================================");
                System.err.println("[STALE-HOST RECOVERY REQUIRED]");
                System.err.println("  The previous hosting session lost cloud ownership and world is marked divergent.");
                System.err.println("  A fresh cloud pull is required before hosting can resume.");
                System.err.println("  Your unpushed local world copy will be archived to backups/ before pulling.");
                System.err.println("========================================================\n");
            }

            // 2. Lock State Verification & Acquisition
            System.out.println("[2/6] Evaluating cluster lock state...");

            CloudGenerationResult cCheck = null;
            if (hasB2) {
                boolean emergencyMode = isEmergencyModeActive(rootDir);
                // Anti-Split-Brain Gate: ensure cloud state is reachable and verifiable
                cCheck = checkCloudGeneration(rootDir, rclone, b2Target);
                if (cCheck.status() != CloudGenerationResult.Status.OK && cCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
                    if (cCheck.status() == CloudGenerationResult.Status.QUOTA_EXCEEDED && emergencyMode) {
                        System.out.println("[EMERGENCY MODE] Active: Bypassing cloud generation check and cloud pull.");
                        System.out.printf("[EMERGENCY MODE] Hosting locally on Base Generation #%d.%n", readLocalGeneration(rootDir));
                    } else {
                        System.err.println("\n========================================================");
                        System.err.println("[SPLIT-BRAIN GUARD] Cloud state check failed!");
                        System.err.println("  Reason: " + cCheck.detailMessage());
                        System.err.println("  Launch aborted to prevent split-brain conflicts & world corruption.");
                        System.err.println("========================================================\n");
                        return;
                    }
                }
                if (emergencyMode && !verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
                    System.err.println("[EMERGENCY RESERVATION] Persistent cloud lock cannot be verified. Launch aborted.");
                    return;
                }
                if (!emergencyMode && !acquireCloudLock(rootDir, rclone, b2Target, localHost, staleMin, heartbeatSec)) {
                    return;
                }
                // Clear any leftover stop signal from previous sessions
                cancelRemoteStop(rootDir, rclone, b2Target);
            } else {
                if (Files.exists(lockPath)) {
                    String lockContent = Files.readString(lockPath);
                    String activeHost = extractJsonString(lockContent, "host");
                    String timestampStr = extractJsonString(lockContent, "timestamp");
                    if (timestampStr != null && !timestampStr.isEmpty()) {
                        Instant lastBeat = Instant.parse(timestampStr);
                        long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                        if (elapsedMinutes >= staleMin) {
                            System.out.printf("[WARN] Host '%s' heartbeat expired (%d min elapsed). Reclaiming lock...%n", activeHost, elapsedMinutes);
                            Files.deleteIfExists(lockPath);
                        } else {
                            System.err.printf("[ABORT] Server actively hosted by: %s%n", activeHost);
                            System.err.printf("Active heartbeat was pulsed %d minutes ago.%n", elapsedMinutes);
                            return;
                        }
                    } else {
                        Files.deleteIfExists(lockPath);
                    }
                }
            }

            // Write local lock file
            System.out.println("[3/6] Confirming local cluster lock...");
            writeLockFile(lockPath, localHost);

            // Register Graceful Shutdown Hook
            final String finalB2Target = b2Target;
            final String finalRclone = rclone;
            final String finalLocalHost = localHost;
            final int finalStaleMin = staleMin;
            final String finalBwLimit = b2BandwidthLimit;

            shutdownHookThread = new Thread(() ->
                    cleanup(rootDir, lockPath, finalRclone, finalB2Target, finalLocalHost, finalStaleMin, finalBwLimit,
                            activeMcProcess, activeMcStdin)
            );
            Runtime.getRuntime().addShutdownHook(shutdownHookThread);

            // Dynamic DNS (if DuckDNS configured)
            if (duckToken != null && !duckToken.isEmpty() && !duckToken.startsWith("YOUR_")) {
                String tailscaleIp = getTailscaleIp();
                if (tailscaleIp == null || tailscaleIp.isEmpty()) tailscaleIp = "127.0.0.1";
                updateDuckDns(duckDomain, duckToken, tailscaleIp);
            }

            // Start heartbeat scheduler immediately to protect lease during pre-boot state convergence
            if (hasB2) {
                heartbeatScheduler = Executors.newScheduledThreadPool(2);
                heartbeatScheduler.scheduleAtFixedRate(() -> {
                    try {
                        writeLockFile(lockPath, localHost);
                        if (!isEmergencyModeActive(rootDir)) {
                            renewHostingLease(rootDir, rclone, b2Target, localHost);
                        }
                    } catch (Exception e) {
                        logRuntimeEvent(rootDir, "ERROR", "heartbeat.scheduler.exception",
                                e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                }, 0, heartbeatSec, TimeUnit.SECONDS);
            }

            // 4. Pre-Boot State Convergence
            if (hasB2) {
                if (hasDivergentMarker(rootDir)) {
                    System.out.println("[4/6] Stale-host recovery active: Enforcing fresh cloud synchronization over divergent local state...");
                    syncAdminDistribution(rootDir, rclone, b2Target);
                    boolean pullOk = pullFromB2(rootDir, rclone, b2Target, staleMin, true, cCheck != null ? cCheck.generation() : -1, -1.0);
                    if (!pullOk) {
                        System.err.println("\n========================================================");
                        System.err.println("[FATAL] Recovery cloud pull failed. Cannot resume hosting on divergent local world.");
                        System.err.println("  Launch aborted. Local world retained safely in world/ and backups/.");
                        System.err.println("========================================================\n");
                        cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                        return;
                    }
                } else if (isEmergencyModeActive(rootDir)) {
                    System.out.println("[4/6] Emergency Mode Active: Skipping cloud pull. Booting directly from local world.");
                } else {
                    System.out.println("[4/6] Synchronizing administrative distribution & latest world state...");
                    syncAdminDistribution(rootDir, rclone, b2Target);
                    boolean pullOk = pullFromB2(rootDir, rclone, b2Target, staleMin, true, cCheck != null ? cCheck.generation() : -1, -1.0);
                    if (!pullOk) {
                        System.err.println("\n========================================================");
                        System.err.println("[FATAL] Inbound world synchronization failed or was blocked.");
                        System.err.println("  Aborting launch to prevent hosting on stale or desynchronized data.");
                        System.err.println("========================================================\n");
                        cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                        return;
                    }
                }
                if (!isEmergencyModeActive(rootDir)) {
                    boolean coreOk = ensureCoreBinarySynchronized(rootDir, rclone, b2Target, cCheck, System.out::println);
                    if (!coreOk) {
                        System.err.println("\n========================================================");
                        System.err.println("[FATAL] Authoritative server core synchronization (bin/core.dat) failed.");
                        System.err.println("  Aborting launch so this node does not boot with a mismatched or missing core.");
                        System.err.println("========================================================\n");
                        cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                        return;
                    }
                }
            } else {
                System.out.println("[4/6] No cloud sync provider configured. Running in local standalone mode.");
            }

            if (!Files.isRegularFile(coreBinaryPath)) {
                System.err.println("[ERROR] Server core is missing after synchronization. Expected at: " + coreBinaryPath);
                System.err.println("Configure a cluster core pin or install a server JAR as bin/core.dat before launching standalone.");
                cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                return;
            }

            WorldStructureValidationResult structureCheck = validateWorldStructureForSync(rootDir);
            if (!structureCheck.valid()) {
                System.err.println("\n========================================================");
                System.err.println("[STRUCTURE GUARD] UNSYNCED WORLD / DIRECTORY LAYOUT DETECTED!");
                System.err.println(structureCheck.detailedMessage());
                System.err.println("========================================================\n");
                cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                return;
            }

            // 5. Asynchronous Heartbeat, Remote Stop Poller, & In-Game Autosave Dispatcher
            if (heartbeatScheduler == null || heartbeatScheduler.isShutdown()) {
                heartbeatScheduler = Executors.newScheduledThreadPool(2);
                heartbeatScheduler.scheduleAtFixedRate(() -> {
                    try {
                        writeLockFile(lockPath, localHost);
                        if (hasB2 && !isEmergencyModeActive(rootDir)) {
                            renewHostingLease(rootDir, rclone, b2Target, localHost);
                        }
                    } catch (Exception e) {
                        logRuntimeEvent(rootDir, "ERROR", "heartbeat.scheduler.exception",
                                e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                }, 0, heartbeatSec, TimeUnit.SECONDS);
            }

            // In-Flight Signaling: check every 60 seconds (1 minute cadence, suppressed in emergency mode)
            if (hasB2) {
                heartbeatScheduler.scheduleAtFixedRate(() -> {
                    try {
                        checkRemoteStopSignal(rootDir, rclone, b2Target, activeMcStdin);
                    } catch (Exception ignored) {}
                }, 60, 60, TimeUnit.SECONDS);
            }

            // In-Game Autosave & Incremental Cloud Push (every saveIntervalMin)
            if (hasB2 && saveIntervalMin > 0) {
                heartbeatScheduler.scheduleAtFixedRate(() -> {
                    triggerIncrementalPush(rootDir, rclone, b2Target, finalBwLimit, activeMcStdin);
                }, saveIntervalMin, saveIntervalMin, TimeUnit.MINUTES);
            }

            // Standalone Playit Sidecar Tunnel Daemon
            purgeLegacyPlayitPlugin(rootDir);
            String playitBin = findPlayit(rootDir);
            if (playitBin != null) {
                System.out.println("[Playit Sidecar] Starting standalone Playit tunnel agent (" + playitBin + ")...");
                try {
                    ProcessBuilder playitPb = new ProcessBuilder(playitBin, "start");
                    playitPb.directory(rootDir.toFile());
                    playitPb.redirectErrorStream(true);
                    activePlayitProcess = playitPb.start();
                    Process startedPlayitProcess = activePlayitProcess;
                    logRuntimeEvent(rootDir, "INFO", "playit.process.started",
                            "pid=" + startedPlayitProcess.pid());
                    Thread playitOutputReader = new Thread(() -> {
                        PlayitOutputFilter outputFilter = new PlayitOutputFilter();
                        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                                startedPlayitProcess.getInputStream(), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                logPlayitOutputLine(rootDir, outputFilter, line);
                                if (outputFilter.shouldLog(line)) {
                                    System.out.println("[PlayIt] " + line);
                                }
                            }
                        } catch (IOException e) {
                            if (startedPlayitProcess.isAlive()) {
                                System.err.println("[WARN] PlayIt output reader failed: " + e.getMessage());
                            }
                        } finally {
                            logPlayitProcessExit(rootDir, startedPlayitProcess, isShuttingDown);
                        }
                    }, "playit-output-reader");
                    playitOutputReader.setDaemon(true);
                    playitOutputReader.start();
                    System.out.println("[Playit Sidecar] Standalone tunnel agent active.");
                } catch (Exception e) {
                    logRuntimeEvent(rootDir, "ERROR", "playit.process.failed",
                            "reason=" + quoteRuntimeLogField(e.getMessage()));
                    System.err.println("[WARN] Failed to launch Playit sidecar: " + e.getMessage());
                }
            } else {
                logRuntimeEvent(rootDir, "INFO", "playit.process.skipped", "reason=binary_not_found");
                System.out.println("[Playit Sidecar] Notice: Standalone binary not found in bin/. Anycast tunnel skipped.");
            }

            // Check Java 25 requirement for PaperMC 26.3
            String java25Bin = resolveJava25Binary();
            if (java25Bin == null) {
                System.err.println("\n========================================================");
                System.err.printf("[JAVA ERROR] PaperMC 26.3 requires Java 25 or above! Current runtime: Java %d%n", Runtime.version().feature());
                System.err.println("  Please install Eclipse Adoptium Temurin 25 LTS:");
                System.err.println("  https://adoptium.net/temurin/releases/?version=25");
                System.err.println("========================================================\n");
                cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit, null, null, false);
                return;
            }

            // 6. Launch Server Process with Piped Console Forwarding
            System.out.printf("[5/6] Executing server runtime (%s heap allocation, engine: %s)...%n", javaMemory, java25Bin);
            // Ensure Mojang EULA is accepted
            Path eulaFile = rootDir.resolve("eula.txt");
            try {
                if (!Files.exists(eulaFile) || Files.readString(eulaFile).contains("eula=false")) {
                    Files.writeString(eulaFile, "# Accepted automatically by Minecraft Cluster Orchestrator\neula=true\n");
                    System.out.println("[EULA] Mojang EULA automatically accepted.");
                }
            } catch (Exception ignored) {}

            ProcessBuilder pb = new ProcessBuilder(
                    java25Bin,
                    "-Dcluster.safe_launch=true",
                    "-Xms" + javaMemory,
                    "-Xmx" + javaMemory,
                    "-jar", coreBinaryPath.toString(),
                    "nogui"
            );
            pb.directory(rootDir.toFile());
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);

            applyHosterMotd(rootDir, localHost);
            try {
                activeMcProcess = pb.start();
            } catch (IOException startError) {
                try {
                    restoreHosterMotdAfterServerExit(rootDir);
                } catch (IOException restoreError) {
                    startError.addSuppressed(restoreError);
                }
                throw startError;
            }
            activeMcStdin = new BufferedWriter(new OutputStreamWriter(activeMcProcess.getOutputStream(), StandardCharsets.UTF_8));

            // Forward user keyboard input to Minecraft console
            final BufferedWriter processWriter = activeMcStdin;
            Thread consoleForwarder = new Thread(() -> {
                try (BufferedReader consoleReader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = consoleReader.readLine()) != null) {
                        synchronized (processWriter) {
                            processWriter.write(line + "\n");
                            processWriter.flush();
                        }
                    }
                } catch (IOException ignored) {}
            });
            consoleForwarder.setDaemon(true);
            consoleForwarder.start();

            awaitLocalServerReadyAndRestoreHosterMotd(activeMcProcess, rootDir);
            activeMcProcess.waitFor();

            // 7. Normal Teardown
            cleanup(rootDir, lockPath, rclone, b2Target, localHost, staleMin, b2BandwidthLimit,
                    activeMcProcess, activeMcStdin);

        } catch (Exception e) {
            System.err.println("[ERROR] Fatal exception in orchestrator runtime: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public static void resetCleanupStateForTesting() {
        prepareNewLaunchSession();
    }

    public static synchronized CleanupResult cleanup(Path rootDir, Path lockPath, String rclone, String b2Target,
                                             String host, int staleMin, String bwLimit,
                                             Process mcProcess, BufferedWriter mcStdin) {
        return cleanup(rootDir, lockPath, rclone, b2Target, host, staleMin, bwLimit, mcProcess, mcStdin, mcProcess != null);
    }

    public static synchronized CleanupResult cleanup(Path rootDir, Path lockPath, String rclone, String b2Target,
                                             String host, int staleMin, String bwLimit,
                                             Process mcProcess, BufferedWriter mcStdin,
                                             boolean shouldPushWorld) {
        if (!cleanupExecuted.compareAndSet(false, true)) {
            logRuntimeEvent(rootDir, "WARN", "shutdown.cleanup.skipped",
                    "reason=cleanup_already_executed");
            return CleanupResult.FAILED;
        }
        logRuntimeEvent(rootDir, "INFO", "shutdown.cleanup.begin",
                "shouldPushWorld=" + shouldPushWorld + ", cloudConfigured="
                        + (b2Target != null && !b2Target.isEmpty()));
        isShuttingDown = true;
        if (shutdownHookThread != null && Thread.currentThread() != shutdownHookThread) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHookThread);
            } catch (IllegalStateException ignored) {}
        }

        System.out.println("\n[6/6] Runtime terminated. Stopping background services...");
        if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.shutdownNow();
        }

        if (activePlayitProcess != null && activePlayitProcess.isAlive()) {
            System.out.println("[Playit Sidecar] Stopping standalone Playit tunnel agent...");
            try {
                activePlayitProcess.destroy();
                if (!activePlayitProcess.waitFor(5, TimeUnit.SECONDS)) {
                    activePlayitProcess.destroyForcibly();
                    activePlayitProcess.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {}
        }

        if (mcProcess != null && mcProcess.isAlive()) {
            System.out.println("[Shutdown] Gracefully stopping Minecraft server...");
            try {
                if (mcStdin != null) {
                    synchronized (mcStdin) {
                        mcStdin.write("stop\n");
                        mcStdin.flush();
                    }
                }
                boolean finished = mcProcess.waitFor(60, TimeUnit.SECONDS);
                if (!finished) {
                    mcProcess.destroyForcibly();
                }
            } catch (Exception ignored) {}
        }

        // Concurrency Guard: Await any in-flight cloud autosave before commencing final shutdown push
        if (activeIncrementalPush != null && !activeIncrementalPush.isDone()) {
            System.out.println("[Shutdown] Waiting for in-flight cloud autosave to complete before final push...");
            try {
                activeIncrementalPush.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                System.err.println("[Shutdown] Notice: In-flight autosave wait timed out or was interrupted.");
            }
        }

        boolean hosterMotdRestored = true;
        try {
            restoreHosterMotdAfterServerExit(rootDir);
        } catch (IOException e) {
            hosterMotdRestored = false;
            System.err.println("[HOSTER MOTD GUARD] Could not restore server.properties before shutdown sync: " + e.getMessage());
        }

        CleanupResult cleanupResult = CleanupResult.FAILED;
        // Push final world state to Backblaze B2 with generation progression
        if (b2Target != null && !b2Target.isEmpty()) {
            HostingSession session = currentSession;
            boolean sessionLost = (session != null && session.getState() == SessionState.LOST) || hasDivergentMarker(rootDir);
            if (sessionLost) {
                System.err.println("\n========================================================");
                System.err.println("[STALE-HOST FAIL-STOP] Session was marked LOST during execution.");
                System.err.println("  Cloud world push and lock tombstone are SKIPPED to protect successor hosts.");
                System.err.println("  Local world is preserved non-authoritatively for administrative recovery.");
                System.err.println("========================================================\n");
                boolean recoverySaved = isWorldEmpty(rootDir) || preserveLocalWorldAsRecovery(rootDir) != null;
                cleanupResult = recoverySaved
                        ? CleanupResult.FAILED
                        : CleanupResult.FAILED_RECOVERY_BACKUP;
            } else if (shouldPushWorld && !hosterMotdRestored) {
                System.err.println("[HOSTER MOTD GUARD] Final cloud push skipped; lock retained because server.properties could not be restored.");
                cleanupResult = CleanupResult.FAILED;
            } else if (shouldPushWorld) {
                System.out.println("[B2 Sync] Pushing final world and server state to Backblaze B2...");
                boolean pushed = pushToB2(rootDir, rclone, b2Target, host, staleMin, bwLimit, true);
                if (pushed) {
                    boolean emergencyReservation = isEmergencyModeActive(rootDir);
                    boolean stopSignalCleared = !emergencyReservation || cancelRemoteStop(rootDir, rclone, b2Target);
                    boolean released = stopSignalCleared
                            && releaseCloudLock(rootDir, rclone, b2Target, activeLockId, emergencyReservation);
                    if (released) {
                        if (!emergencyReservation) cancelRemoteStop(rootDir, rclone, b2Target);
                        if (clearEmergencyMode(rootDir)) {
                            System.out.println("[Cluster] Cluster cleanly released. Ready for next host.");
                            cleanupResult = CleanupResult.CLOUD_SYNCED;
                        } else {
                            System.err.println("[EMERGENCY MODE] Cloud reservation was released, but the local emergency marker could not be removed.");
                            cleanupResult = CleanupResult.FAILED;
                        }
                    } else {
                        System.err.println("\n========================================================");
                        System.err.println("[WARN] World pushed, but cloud lock release could not be verified (or emergency stop-signal cleanup failed).");
                        System.err.println(emergencyReservation
                                ? "  Persistent emergency reservation remains; retry release or use Emergency Force Unlock."
                                : "  Cloud lock may remain active until lease timeout.");
                        System.err.println("========================================================\n");
                        cleanupResult = CleanupResult.FAILED;
                    }
                } else {
                    System.err.println("\n========================================================");
                    System.err.println("[SAFETY GUARD] Outbound push failed or could not be verified.");
                    System.err.println("  Cloud lock RETAINED on Backblaze B2 to protect local world progress and prevent split-brain.");
                    System.err.println("  Your latest world progress is safely saved on your local disk.");
                    if (isEmergencyModeActive(rootDir)) {
                        System.out.println("  Emergency reservation remains locked until a verified push and release succeed.");
                    }
                    System.err.println("========================================================\n");
                    cleanupResult = CleanupResult.FAILED;
                }
            } else {
                System.out.println("[Shutdown] Server was not started. Releasing cloud lock without pushing world state...");
                if (isEmergencyModeActive(rootDir)) {
                    System.err.println("[EMERGENCY RESERVATION] Cloud reservation retained because the local world was not pushed.");
                    cleanupResult = CleanupResult.FAILED;
                } else {
                    boolean released = releaseCloudLock(rootDir, rclone, b2Target);
                    if (released) cancelRemoteStop(rootDir, rclone, b2Target);
                    cleanupResult = released ? CleanupResult.CLOUD_RELEASED_WITHOUT_PUSH : CleanupResult.FAILED;
                }
            }
        } else {
            cleanupResult = hosterMotdRestored ? CleanupResult.LOCAL_ONLY : CleanupResult.FAILED;
        }

        try {
            Files.deleteIfExists(lockPath);
        } catch (IOException ignored) {}

        clearActiveRuntimeProcesses();
        logRuntimeEvent(rootDir,
                cleanupResult == CleanupResult.CLOUD_SYNCED || cleanupResult == CleanupResult.LOCAL_ONLY
                        ? "INFO" : "ERROR",
                "shutdown.cleanup.complete",
                "result=" + cleanupResult + ", shouldPushWorld=" + shouldPushWorld);
        return cleanupResult;
    }

    public static boolean retryEmergencyFinalPush(Path rootDir, String rclone, String b2Target,
                                                   String host, int staleMin, String bwLimit,
                                                   Consumer<String> progress) {
        Consumer<String> logger = progress != null ? progress : message -> {};
        logRuntimeEvent(rootDir, "INFO", "emergency.final_push.begin",
                "host=" + sanitizeRuntimeLogValue(host)
                        + ", localGeneration=" + readLocalGeneration(rootDir));
        if (!isEmergencyModeActive(rootDir)) {
            logRuntimeEvent(rootDir, "WARN", "emergency.final_push.result",
                    "success=false, reason=no_local_emergency_marker");
            logger.accept("[EMERGENCY PUSH] No local emergency reservation is active.");
            return false;
        }
        logger.accept("[EMERGENCY PUSH] Verifying ownership of the persistent Backblaze B2 reservation...");
        if (!verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
            logRuntimeEvent(rootDir, "WARN", "emergency.final_push.result",
                    "success=false, reason=reservation_verification_failed");
            logger.accept("[EMERGENCY PUSH] Reservation verification failed; local world and reservation were retained.");
            return false;
        }

        String lockId = activeLockId;
        logger.accept("[EMERGENCY PUSH] Uploading and verifying the final world snapshot...");
        if (!pushToB2(rootDir, rclone, b2Target, host, staleMin, bwLimit, true)) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=cloud_push_failed");
            logger.accept("[EMERGENCY PUSH] Final upload did not complete; local world and reservation were retained.");
            return false;
        }

        try {
            Files.deleteIfExists(rootDir.resolve(".server_active.lock"));
        } catch (IOException e) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=local_lock_delete_failed");
            logger.accept("[EMERGENCY PUSH] Could not clear the local server lock: " + e.getMessage());
            return false;
        }
        if (!cancelRemoteStop(rootDir, rclone, b2Target)) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=remote_stop_cleanup_failed");
            logger.accept("[EMERGENCY PUSH] Could not clear the cloud stop signal; reservation was retained.");
            return false;
        }
        logger.accept("[EMERGENCY PUSH] Final world verified. Releasing the persistent cloud reservation...");
        if (!releaseCloudLock(rootDir, rclone, b2Target, lockId, true)) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=cloud_release_failed");
            logger.accept("[EMERGENCY PUSH] Cloud release was not verified; the emergency marker was retained.");
            return false;
        }
        if (!clearEmergencyMode(rootDir)) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.final_push.result",
                    "success=false, reason=clear_emergency_marker_failed");
            logger.accept("[EMERGENCY PUSH] Cloud release succeeded, but the local emergency marker could not be removed.");
            return false;
        }

        logRuntimeEvent(rootDir, "INFO", "emergency.final_push.result",
                "success=true, newGeneration=" + readLocalGeneration(rootDir));
        logger.accept("[SUCCESS] Emergency world pushed, cloud reservation released, and local emergency artifacts cleared.");
        return true;
    }

    public static void checkRemoteStopSignal(Path rootDir, String rclone, String b2Target, BufferedWriter mcStdin) {
        if (remoteStopTriggered.get()) return;
        if (isEmergencyModeActive(rootDir)) return;

        long now = System.currentTimeMillis();
        long last = lastStopSignalCheckMs.get();
        if (now - last < 60_000L) {
            return;
        }
        if (!lastStopSignalCheckMs.compareAndSet(last, now)) {
            return;
        }

        // Zero-Class-B guard: check if remote_stop.signal exists via 1 Class C listing (lsf) to prevent Class B 404 reads when absent
        CommandResult lsRes = runCommand(10, rootDir, rclone, "lsf", b2Target, "--files-only", "--include", "/remote_stop.signal", "--retries", "1");
        if (lsRes.exitCode != 0 || lsRes.stdout == null || !lsRes.stdout.contains("remote_stop.signal")) {
            return;
        }

        CommandResult res = runCommand(15, rootDir, rclone, "cat", b2Target + "/remote_stop.signal", "--retries", "1");
        if (res.exitCode != 0) {
            logRuntimeEvent(rootDir, "WARN", "remote_stop.read.failed",
                    "exitCode=" + res.exitCode()
                            + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(res.stderr())));
            return;
        }
        if (!res.stdout.isEmpty()) {
            boolean signalActive = extractJsonBoolean(res.stdout, "active", true);
            String reason = extractJsonString(res.stdout, "reason");
            if (reason == null || reason.isEmpty()) reason = "Admin requested server stop";
            String requestedBy = extractJsonString(res.stdout, "requested_by");
            if (requestedBy == null || requestedBy.isEmpty()) requestedBy = "Admin";
            logRuntimeEvent(rootDir, signalActive ? "WARN" : "INFO", "remote_stop.signal.received",
                    "requestedBy=" + quoteRuntimeLogField(requestedBy)
                            + ", reason=" + quoteRuntimeLogField(reason)
                            + ", active=" + signalActive);
            if (!signalActive) {
                return;
            }
            if (remoteStopTriggered.compareAndSet(false, true)) {
                System.out.println("\n========================================================");
                System.out.printf("[REMOTE STOP] Signal received from %s!%n", requestedBy);
                System.out.printf("[REMOTE STOP] Reason: %s%n", reason);
                System.out.println("Broadcasting 30s countdown to players and stopping gracefully...");
                System.out.println("========================================================\n");

                final String finalReason = reason;
                new Thread(() -> {
                    try {
                        if (mcStdin != null) {
                            synchronized (mcStdin) {
                                mcStdin.write("say [CLUSTER] Remote server stop requested by Admin.\n");
                                mcStdin.write("say [CLUSTER] Reason: " + finalReason + "\n");
                                mcStdin.write("say [CLUSTER] Server will save and shut down in 30 seconds...\n");
                                mcStdin.flush();
                            }
                            Thread.sleep(20000); // 20s
                            synchronized (mcStdin) {
                                mcStdin.write("say [CLUSTER] Server shutting down in 10 seconds...\n");
                                mcStdin.flush();
                            }
                            Thread.sleep(5000); // 5s
                            synchronized (mcStdin) {
                                mcStdin.write("say [CLUSTER] Server shutting down in 5 seconds...\n");
                                mcStdin.flush();
                            }
                            Thread.sleep(5000); // 5s
                            synchronized (mcStdin) {
                                mcStdin.write("say [CLUSTER] Stopping now. All progress is saved!\n");
                                mcStdin.write("save-all flush\n");
                                mcStdin.write("stop\n");
                                mcStdin.flush();
                            }
                            logRuntimeEvent(rootDir, "INFO", "remote_stop.countdown.complete",
                                    "action=stop_issued");
                        }
                    } catch (Exception ignored) {}
                }, "RemoteStopWatcher").start();
            }
        }
    }

    public static boolean dispatchRemoteStop(Path rootDir, String rclone, String b2Target, String host, String reason) {
        String resolvedHost = host != null ? host : "Admin";
        String resolvedReason = reason != null ? reason : "Admin requested server stop";
        logRuntimeEvent(rootDir, "INFO", "remote_stop.dispatch.begin",
                "requestedBy=" + quoteRuntimeLogField(resolvedHost)
                        + ", reason=" + quoteRuntimeLogField(resolvedReason));
        String json = String.format("{\"requested_by\":\"%s\",\"reason\":\"%s\",\"timestamp\":\"%s\"}",
                escapeJsonString(resolvedHost),
                escapeJsonString(resolvedReason),
                DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        CommandResult res = runCommandWithInput(json, rootDir, rclone, "rcat", b2Target + "/remote_stop.signal", "--s3-no-head", "--s3-no-head-object");
        logRuntimeEvent(rootDir, res.exitCode() == 0 ? "INFO" : "ERROR", "remote_stop.dispatch.result",
                "requestedBy=" + quoteRuntimeLogField(resolvedHost)
                        + ", exitCode=" + res.exitCode()
                        + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(res.stderr())));
        if (res.exitCode() != 0) {
            System.err.println("[ERROR] Remote stop signal could not be verified as published to Backblaze B2.");
            System.err.printf("  rclone exit code: %d%n%n", res.exitCode());
            return false;
        }
        System.out.println("\n========================================================");
        System.out.println("[SUCCESS] Remote stop signal dispatched to Backblaze B2!");
        System.out.printf("  Reason: %s%n", resolvedReason);
        System.out.println("  The running host will detect this within 30 seconds,");
        System.out.println("  broadcast a 30s countdown to online players, save,");
        System.out.println("  sync to the cloud, and release the lock.");
        System.out.println("========================================================\n");
        return true;
    }

    public static boolean cancelRemoteStop(Path rootDir, String rclone, String b2Target) {
        CommandResult result = runCommand(15, rootDir, rclone, "delete",
                b2Target, "--include", "/remote_stop.signal", "--retries", "1");
        if (result.exitCode() != 0) {
            logRuntimeEvent(rootDir, "WARN", "remote_stop.cancel.failed",
                    "exitCode=" + result.exitCode()
                            + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(result.stderr())));
        }
        return result.exitCode() == 0;
    }

    public static boolean pullFromB2(Path rootDir, String rclone, String b2Target, int staleMin, boolean force) {
        return pullFromB2(rootDir, rclone, b2Target, staleMin, force, -1, -1.0);
    }

    public static boolean pullFromB2(Path rootDir, String rclone, String b2Target, int staleMin, boolean force, int knownCloudGen, double knownEstMb) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            long startedNanos = System.nanoTime();
            logRuntimeEvent(rootDir, "INFO", "sync.pull.begin",
                    "force=" + force + ", knownCloudGeneration=" + knownCloudGen);
            boolean pulled = ensureHosterMotdSafeForTransfer(rootDir, "cloud pull")
                    && pullFromB2Locked(rootDir, rclone, b2Target, staleMin, force, knownCloudGen, knownEstMb);
            logRuntimeEvent(rootDir, pulled ? "INFO" : "WARN",
                    pulled ? "sync.pull.complete" : "sync.pull.failed",
                    "force=" + force + ", localGeneration=" + readLocalGeneration(rootDir)
                            + ", elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return pulled;
        }
    }

    private static boolean pullFromB2Locked(Path rootDir, String rclone, String b2Target, int staleMin,
                                            boolean force, int knownCloudGen, double knownEstMb) {
        if (!ensureFilterIntegrity(rootDir)) return false;
        if (!force && isCloudLocked(rootDir, rclone, b2Target, staleMin)) {
            return false;
        }

        // Recovery Guard: If previous session was lost and marked divergent, preserve local world before pulling
        boolean recoveryPull = hasDivergentMarker(rootDir);
        if (recoveryPull) {
            System.err.println("\n========================================================");
            System.err.println("[STALE-HOST RECOVERY] Local world was marked divergent from a lost session.");
            System.err.println("  Preserving local world into backups/ before syncing fresh cloud world.");
            System.err.println("========================================================\n");
            preserveLocalWorldAsRecovery(rootDir);
        }

        int cloudGen = knownCloudGen > 0 ? knownCloudGen : readCloudGeneration(rootDir, rclone, b2Target);
        int localGen = readLocalGeneration(rootDir);

        // Zero-Egress Generation Short-Circuit:
        // If local generation matches cloud generation and local world exists, skip downloading
        if (!recoveryPull && localGen > 0 && cloudGen > 0 && localGen == cloudGen && !isWorldEmpty(rootDir)) {
            logRuntimeEvent(rootDir, "INFO", "sync.pull.skipped",
                    "reason=generation_match, generation=" + cloudGen);
            System.out.printf("[B2 Sync] Local base matches Cloud Generation #%d. Zero-egress bypass active (0 MB cloud download).%n", cloudGen);
            return true;
        }

        // Quota Cap Resilience: If cloud is quota-capped but local world exists, allow local run
        if (cloudGen == -1 && !isWorldEmpty(rootDir)) {
            logRuntimeEvent(rootDir, "WARN", "sync.pull.skipped",
                    "reason=cloud_quota_or_generation_unavailable, localGeneration=" + localGen);
            System.out.println("[B2 Sync] Backblaze B2 daily download quota is active, but local world is intact.");
            System.out.printf("[B2 Sync] Launching existing local world (Generation #%d). Progress will push upon shutdown.%n", localGen);
            return true;
        }

        // Pre-Flight Egress Guard Calculation (use knownEstMb if already calculated by caller)
        double estMb = knownEstMb >= 0 ? knownEstMb : estimateEgressMb(rootDir, rclone, b2Target, cloudGen);
        if (knownEstMb < 0) {
            System.out.printf("[B2 Sync] Cloud sync volume: %.1f MB estimated.%n", estMb);
        }
        if (estMb > 0 && isWorldEmpty(rootDir)) {
            System.err.println("\n========================================================");
            System.err.printf("[EGRESS GUARD] Initial cloud download of %.1f MB blocked to preserve cluster daily quota.%n", estMb);
            System.err.println("  Downloading full world from scratch risks locking out the entire cluster for 24 hours.");
            System.err.println("  Tip: Ask the active host for a 'YYYY-MM-DD-cohost-files-gen-#.zip' to onboard with zero cloud egress.");
            System.err.println("========================================================\n");
            return false;
        }

        if (estMb > 800.0) {
            System.err.println("\n========================================================");
            System.err.printf("[EGRESS GUARD] Cloud download of %.1f MB blocked to preserve cluster daily quota.%n", estMb);
            System.err.println("  Downloading this volume risks locking out the entire cluster for 24 hours.");
            System.err.println("  Tip: Ask the active host for a 'YYYY-MM-DD-cohost-files-gen-#.zip' to sync with zero cloud egress.");
            System.err.println("========================================================\n");
            return false;
        } else if (estMb >= 350.0) {
            System.out.printf("[B2 Sync Advisory] Notice: Inbound sync will download %.1f MB (~%.0f%% of daily quota).%n", estMb, (estMb / 1000.0) * 100);
            if (!GraphicsEnvironment.isHeadless()) {
                final boolean[] userApproved = new boolean[]{true};
                try {
                    SwingUtilities.invokeAndWait(() -> {
                        int choice = JOptionPane.showConfirmDialog(null,
                                String.format("Inbound cloud synchronization requires downloading %.1f MB\n" +
                                        "(~%.0f%% of cluster daily free bandwidth quota).\n\n" +
                                        "Do you wish to proceed with cloud synchronization?", estMb, (estMb / 1000.0) * 100),
                                "B2 Bandwidth Advisory", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                        userApproved[0] = (choice == JOptionPane.YES_OPTION);
                    });
                } catch (Exception ignored) {}
                if (!userApproved[0]) {
                    System.err.println("[B2 Sync] Download cancelled by user.");
                    return false;
                }
            }
        }

        // Newer-Local-File Guard: If local world exists and was modified AFTER the cloud generation timestamp,
        // do not blindly overwrite local files!
        if (rootDir != null && !isWorldEmpty(rootDir)) {
            Path localLevel = rootDir.resolve("world").resolve("level.dat");
            if (Files.exists(localLevel)) {
                try {
                    Instant localMod = Files.getLastModifiedTime(localLevel).toInstant();
                    CloudGenerationResult cGen = checkCloudGeneration(rootDir, rclone, b2Target);
                    if (cGen.timestamp() != null && !cGen.timestamp().isEmpty()) {
                        Instant cloudInstant = Instant.parse(cGen.timestamp());
                        if (localMod.isAfter(cloudInstant.plus(Duration.ofMinutes(10)))) {
                            System.err.println("\n========================================================");
                            System.err.println("[CONFLICT DETECTED] Local world files are NEWER than cloud generation!");
                            System.err.printf("  Local world modified : %s%n", localMod);
                            System.err.printf("  Cloud manifest time  : %s%n", cloudInstant);
                            System.err.println("  Inbound pull halted to prevent overwriting newer unpushed progress.");
                            System.err.println("  Tip: If this machine holds the active progress, verify base generation.");
                            System.err.println("========================================================\n");
                            return false;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        System.out.printf("[B2 Sync] Pulling latest state from Backblaze B2 (Cloud Gen #%d vs Local Gen #%d)...%n", cloudGen, localGen);
        logRuntimeEvent(rootDir, "INFO", "sync.pull.transfer.begin",
                "cloudGeneration=" + cloudGen + ", localGeneration=" + localGen
                        + ", estimatedMb=" + String.format(Locale.ROOT, "%.1f", estMb));
        Path filterPath = rootDir.resolve("rclone-filter.txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(rclone);
        cmd.add("copy");
        cmd.add(b2Target);
        cmd.add(".");
        if (Files.exists(filterPath)) {
            cmd.add("--filter-from");
            cmd.add(filterPath.toString());
        }
        cmd.add("--exclude");
        cmd.add("/config.json");
        cmd.add("--exclude");
        cmd.add("/\\[template\\]config.json");
        cmd.add("--exclude");
        cmd.add("/[template]config.json");
        cmd.add("--exclude");
        cmd.add("/*.template.json");
        cmd.add("--exclude");
        cmd.add("playit.toml");
        cmd.add("--exclude");
        cmd.add("*.toml");
        cmd.add("--exclude");
        cmd.add(".cluster_session");
        cmd.add("--exclude");
        cmd.add(".emergency_host.json");
        cmd.add("--exclude");
        cmd.add(".lost_host_recovery.json");
        cmd.add("--exclude");
        cmd.add(".server_active.lock");
        cmd.add("--exclude");
        cmd.add("*.zip");
        cmd.add("--exclude");
        cmd.add("*.tar*");
        cmd.add("--exclude");
        cmd.add("cohost-files*");
        cmd.add("--exclude");
        cmd.add("*-cohost-files*");
        cmd.add("--exclude");
        cmd.add("/backups/**");
        cmd.add("--fast-list");
        cmd.add("--use-server-modtime");

        CommandResult res = runCommand(rootDir, cmd.toArray(new String[0]));
        if (res.exitCode == 0) {
            writeLocalGeneration(rootDir, cloudGen);
            clearDivergentMarker(rootDir);
            logRuntimeEvent(rootDir, "INFO", "sync.pull.transfer.success",
                    "generation=" + cloudGen);
            System.out.printf("[B2 Sync] Inbound synchronization complete (World Generation #%d).%n", cloudGen);
            return true;
        } else {
            logRuntimeEvent(rootDir, "ERROR", "sync.pull.transfer.failed",
                    "exitCode=" + res.exitCode
                            + ", quotaExceeded=" + isQuotaExceeded(res)
                            + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(res.stderr)));
            if (isQuotaExceeded(res)) {
                System.err.println("\n========================================================");
                System.err.println("[QUOTA GUARD] Backblaze B2 daily download quota exceeded (403 Cap).");
                System.err.printf("  Free quota resets automatically at 00:00 UTC (in %s).%n", getTimeUntilUtcMidnightFormatted());
                System.err.println("  Purging incomplete temporary download artifacts...");
                purgeTemporaryFiles(rootDir);
                System.err.println("  Tip: Admins can export a 'YYYY-MM-DD-cohost-files-gen-#.zip' to onboard without cloud egress.");
                System.err.println("========================================================\n");
            } else {
                System.err.println("[WARN] Inbound sync returned code " + res.exitCode + ": " + res.stderr);
            }
            return false;
        }
    }

    public static boolean pushToB2(Path rootDir, String rclone, String b2Target, String host, int staleMin, String bwLimit, boolean isNormalTeardown) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            long startedNanos = System.nanoTime();
            logRuntimeEvent(rootDir, "INFO", "sync.push.begin",
                    "host=" + host + ", finalTeardown=" + isNormalTeardown
                            + ", localGeneration=" + readLocalGeneration(rootDir));
            boolean pushed = ensureHosterMotdSafeForTransfer(rootDir, "cloud push")
                    && pushToB2Locked(rootDir, rclone, b2Target, host, staleMin, bwLimit, isNormalTeardown);
            logRuntimeEvent(rootDir, pushed ? "INFO" : "ERROR",
                    pushed ? "sync.push.complete" : "sync.push.failed",
                    "host=" + host + ", finalTeardown=" + isNormalTeardown
                            + ", localGeneration=" + readLocalGeneration(rootDir)
                            + ", elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return pushed;
        }
    }

    private static boolean pushToB2Locked(Path rootDir, String rclone, String b2Target, String host,
                                          int staleMin, String bwLimit, boolean isNormalTeardown) {
        if (!ensureFilterIntegrity(rootDir)) return false;
        if (isEmergencyModeActive(rootDir)) {
            if (!isNormalTeardown) {
                System.err.println("[EMERGENCY MODE] Incremental cloud push blocked; the final push will release the persistent reservation.");
                return false;
            }
            if (!verifyEmergencyCloudLock(rootDir, rclone, b2Target)) {
                System.err.println("[EMERGENCY RESERVATION] Final push refused because this host cannot verify its persistent cloud reservation.");
                return false;
            }
        }
        // Stale-host fail-stop validation: session must not be LOST and must have valid lease
        HostingSession session = currentSession;
        if (session != null) {
            if (session.getState() == SessionState.LOST) {
                System.err.println("[STALE-HOST GUARD] Outbound cloud push rejected: Hosting session is permanently LOST.");
                return false;
            }
            if (!session.isLeaseValid()) {
                failStopActiveHosting(rootDir, "Lease expired prior to outbound push.");
                return false;
            }
        }
        if (hasDivergentMarker(rootDir)) {
            System.err.println("[STALE-HOST GUARD] Outbound cloud push rejected: Local world is marked divergent from a previously lost session.");
            return false;
        }

        if (!isNormalTeardown && isCloudLocked(rootDir, rclone, b2Target, staleMin)) {
            return false;
        }

        // Optimistic Concurrency Control: verify generation alignment
        int cloudGen = readCloudGeneration(rootDir, rclone, b2Target);
        int localGen = readLocalGeneration(rootDir);

        if (cloudGen > 0 && localGen > 0 && localGen < cloudGen) {
            System.err.println("\n========================================================");
            System.err.printf("[CONFLICT DETECTED] Cloud is on Generation #%d, but your local base is Generation #%d.%n", cloudGen, localGen);
            System.err.println("[REJECTED] Push aborted to prevent overwriting newer progress!");
            System.err.println("You must run 'sync_pull' first to update your local files.");
            System.err.println("========================================================\n");
            return false;
        }

        Path filterPath = rootDir.resolve("rclone-filter.txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(rclone);
        cmd.add("copy");
        if (Files.exists(filterPath)) {
            cmd.add(".");
            cmd.add(b2Target);
            cmd.add("--filter-from");
            cmd.add(filterPath.toString());
        } else {
            cmd.add("world");
            cmd.add(b2Target + "/world");
        }
        cmd.add("--exclude");
        cmd.add("/config.json");
        cmd.add("--exclude");
        cmd.add("/\\[template\\]config.json");
        cmd.add("--exclude");
        cmd.add("/[template]config.json");
        cmd.add("--exclude");
        cmd.add("/*.template.json");
        cmd.add("--exclude");
        cmd.add("playit.toml");
        cmd.add("--exclude");
        cmd.add("*.toml");
        cmd.add("--exclude");
        cmd.add(".cluster_session");
        cmd.add("--exclude");
        cmd.add(".emergency_host.json");
        cmd.add("--exclude");
        cmd.add(".lost_host_recovery.json");
        cmd.add("--exclude");
        cmd.add(".server_active.lock");
        cmd.add("--exclude");
        cmd.add("*.zip");
        cmd.add("--exclude");
        cmd.add("*.tar*");
        cmd.add("--exclude");
        cmd.add("*.7z");
        cmd.add("--exclude");
        cmd.add("*.rar");
        cmd.add("--exclude");
        cmd.add("cohost-files*");
        cmd.add("--exclude");
        cmd.add("*-cohost-files*");
        cmd.add("--exclude");
        cmd.add("/backups/**");
        cmd.add("--exclude");
        cmd.add("*.update");
        cmd.add("--exclude");
        cmd.add("*.tmp");
        cmd.add("--fast-list");
        cmd.add("--use-server-modtime");
        cmd.add("--update");
        cmd.add("--s3-no-head");
        cmd.add("--s3-no-head-object");
        if (!isNormalTeardown) {
            cmd.add("--bwlimit");
            cmd.add(bwLimit != null && !bwLimit.isEmpty() ? bwLimit : "10M");
        }

        CommandResult res = runCommand(rootDir, cmd.toArray(new String[0]));
        if (res.exitCode == 0) {
            // Re-verify session state before writing manifest to prevent committing if lease was lost during upload
            if (session != null) {
                if (session.getState() == SessionState.LOST) {
                    System.err.println("[STALE-HOST GUARD] World uploaded, but session became LOST during upload. Aborting manifest write.");
                    return false;
                }
                if (!session.isLeaseValid()) {
                    failStopActiveHosting(rootDir, "Lease expired during world copy upload.");
                    return false;
                }
            }
            int nextGen = Math.max(cloudGen, localGen) + 1;
            boolean genWritten = writeCloudGeneration(rootDir, rclone, b2Target, nextGen, host);
            if (!genWritten) {
                System.err.println("\n========================================================");
                System.err.println("[SAFETY GUARD] World files uploaded, but writing cloud manifest.json failed or timed out.");
                System.err.println("  Cloud lock will be RETAINED and local generation will NOT advance to prevent desynchronization.");
                System.err.println("========================================================\n");
                return false;
            }
            writeLocalGeneration(rootDir, nextGen);
            System.out.printf("[B2 Sync] Outbound synchronization complete (Advanced to Generation #%d).%n", nextGen);
            return true;
        } else {
            logRuntimeEvent(rootDir, "ERROR", "sync.push.transfer.failed",
                    "exitCode=" + res.exitCode
                            + ", quotaExceeded=" + isQuotaExceeded(res)
                            + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(res.stderr)));
            System.err.println("[WARN] Outbound sync returned code " + res.exitCode + ": " + res.stderr);
            return false;
        }
    }

    public static CommandResult readCloudLock(Path rootDir, String rclone, String b2Target) {
        // Zero-Class-B guard: check if cluster.lock exists via 1 Class C listing (lsf) to prevent Class B 404 reads when idle
        String readId = UUID.randomUUID().toString().substring(0, 8);
        logRuntimeEvent(rootDir, "DEBUG", "lock.read.begin",
                "readId=" + readId + ", remoteObject=cluster.lock");
        CommandResult lsRes = runCommand(10, rootDir, rclone, "lsf", b2Target, "--files-only", "--include", "/cluster.lock", "--retries", "1");
        if (lsRes.exitCode == 0) {
            if (lsRes.stdout == null || !lsRes.stdout.contains("cluster.lock")) {
                CommandResult notFound = new CommandResult(4, "", "Object not found (cluster.lock does not exist)");
                logCloudLockRead(rootDir, readId, "listing_not_found", notFound);
                return notFound;
            }
        } else {
            logCloudLockRead(rootDir, readId, "listing_failed", lsRes);
            return lsRes;
        }
        CommandResult catRes = runCommand(15, rootDir, rclone, "cat", b2Target + "/cluster.lock", "--retries", "1");
        logCloudLockRead(rootDir, readId, "payload", catRes);
        return catRes;
    }

    public static boolean isExplicitNotFound(CommandResult res) {
        if (res == null) return false;
        if (res.exitCode == 3 || res.exitCode == 4) return true;
        if (res.exitCode == 0 && (res.stdout == null || res.stdout.isEmpty())) return true;
        String err = res.stderr != null ? res.stderr.toLowerCase() : "";
        return err.contains("status code: 404")
                || err.contains("status code 404")
                || err.contains("404 not found")
                || err.contains("http status 404")
                || err.contains("nosuchkey")
                || err.contains("object not found")
                || err.contains("file not found")
                || err.contains("lock does not exist")
                || err.contains("does not exist")
                || err.contains("directory not found");
    }

    // ---------------------------------------------------------------------------
    // PROVIDER LIMITATION (Recorded as UNRESOLVED):
    // Backblaze B2's S3-compatible API does not support conditional PutObject
    // (If-Match / If-None-Match headers). Atomic compare-and-swap at the storage
    // layer is therefore unavailable on this provider. The current protocol narrows
    // the race window using: (1) UUID candidate tokens with quiescence delay and
    // read-back verification on acquisition, and (2) lease-expiry precondition
    // and post-write read-back on release. These provide best-effort protection
    // but cannot guarantee exclusion against adversarial or high-latency concurrent
    // writes. Production-safe distributed locking on B2 would require a separate
    // coordination service (e.g., a lock server, database, or a provider that
    // implements conditional object writes).
    // ---------------------------------------------------------------------------
    public static boolean isCloudLocked(Path rootDir, String rclone, String b2Target, int staleMin) {
        lastEmergencyReservationHost = null;
        lastEmergencyReservationResetAt = null;
        String inspectionId = UUID.randomUUID().toString().substring(0, 8);
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode == 0) {
            String out = catRes.stdout != null ? catRes.stdout.trim() : "";
            if (out.isEmpty()) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is empty or blank. Failing closed: Treating cluster as locked.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "empty_payload", null);
            }
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is malformed or unparseable JSON: " + catRes.stdout);
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "malformed_json", "parseError=" + e.getClass().getSimpleName());
            }
            if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload lacks mandatory schema fields ('released', 'host', 'timestamp'): " + catRes.stdout);
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "missing_required_fields", null);
            }
            boolean released;
            try {
                released = obj.getStrictBoolean("released");
            } catch (MiniJson.ParseException pe) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'released' field is not a strict JSON boolean. Failing closed.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                        "invalid_released_boolean", "parseError=" + pe.getMessage());
            }
            String activeHost = obj.getString("host");
            if (released) {
                return reportCloudLockDecision(rootDir, inspectionId, catRes, false, "released_tombstone",
                        "host=" + quoteRuntimeLogField(activeHost));
            }
            if (obj.has("emergency")) {
                try {
                    if (obj.getStrictBoolean("emergency")) {
                        lastEmergencyReservationHost = activeHost;
                        lastEmergencyReservationResetAt = obj.getString("quota_reset_at");
                        return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                                "persistent_emergency_reservation",
                                "host=" + quoteRuntimeLogField(activeHost)
                                        + ", quotaResetAt=" + quoteRuntimeLogField(lastEmergencyReservationResetAt));
                    }
                } catch (MiniJson.ParseException pe) {
                    System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'emergency' field is malformed. Failing closed.");
                    return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                            "invalid_emergency_boolean", "parseError=" + pe.getMessage());
                }
            }
            if (activeHost == null || activeHost.trim().isEmpty()) {
                System.err.println("[SPLIT-BRAIN GUARD] Active cloud lock payload lacks host identification: " + catRes.stdout);
                System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "missing_active_host", null);
            }
            String timestampStr = obj.getString("timestamp");
            try {
                Instant lastBeat = Instant.parse(timestampStr);
                long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                if (elapsedMinutes < staleMin) {
                    System.err.printf("[ABORT] Cannot sync: Server is actively hosted by '%s'!%n", activeHost);
                    System.err.printf("Active heartbeat was pulsed %d minutes ago. Wait until they finish and exit.%n", elapsedMinutes);
                    return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "active_lease",
                            "host=" + quoteRuntimeLogField(activeHost)
                                    + ", timestamp=" + quoteRuntimeLogField(timestampStr)
                                    + ", elapsedMinutes=" + elapsedMinutes
                                    + ", staleTimeoutMinutes=" + staleMin);
                } else {
                    // Heartbeat expired, lock is stale and therefore eligible for reclamation
                    return reportCloudLockDecision(rootDir, inspectionId, catRes, false, "stale_lease",
                            "host=" + quoteRuntimeLogField(activeHost)
                                    + ", timestamp=" + quoteRuntimeLogField(timestampStr)
                                    + ", elapsedMinutes=" + elapsedMinutes
                                    + ", staleTimeoutMinutes=" + staleMin);
                }
            } catch (Exception e) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock timestamp is malformed: " + timestampStr + ". Failing closed.");
                return reportCloudLockDecision(rootDir, inspectionId, catRes, true, "invalid_timestamp",
                        "host=" + quoteRuntimeLogField(activeHost)
                                + ", timestamp=" + quoteRuntimeLogField(timestampStr)
                                + ", parseError=" + e.getClass().getSimpleName());
            }
        }

        // Fail-Closed Guard: If reading the cloud lock failed due to network outage, quota exceeded,
        // or auth error (anything OTHER than an authentic 404/not found), we MUST fail closed and
        // treat the cluster as locked to prevent blind overwrites during cloud outages.
        if (!isExplicitNotFound(catRes)) {
            System.err.println("[SPLIT-BRAIN GUARD] Cannot verify cloud lock status due to network or quota error: "
                    + (catRes.stderr != null && !catRes.stderr.isEmpty() ? catRes.stderr : "Exit code " + catRes.exitCode));
            System.err.println("  Failing closed: Treating cluster as locked to prevent world corruption.");
            return reportCloudLockDecision(rootDir, inspectionId, catRes, true,
                    "cloud_read_error", "staleTimeoutMinutes=" + staleMin);
        }

        return reportCloudLockDecision(rootDir, inspectionId, catRes, false, "lock_not_found", null);
    }

    public static String getLastEmergencyReservationHost() {
        return lastEmergencyReservationHost;
    }

    public static String readLockHost(Path rootDir, String rclone, String b2Target) {
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode == 0 && !catRes.stdout.isEmpty()) {
            MiniJson.JsonObject obj = MiniJson.parseObject(catRes.stdout);
            if (obj != null) {
                boolean released;
                try {
                    released = obj.getStrictBoolean("released");
                } catch (MiniJson.ParseException pe) {
                    System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'released' field is malformed. Sync blocked.");
                    return "Active Peer";
                }
                String activeHost = obj.getString("host");
                if (!released && activeHost != null && !activeHost.isEmpty()) {
                    return activeHost;
                }
            }
        }
        return "Active Peer";
    }

    public record CloudGenerationResult(
            int generation,
            Status status,
            String detailMessage,
            String minOrchestratorVersion,
            String timestamp,
            String coreSource,
            String mcVersion,
            int paperBuild,
            String coreSha256
    ) {
        public CloudGenerationResult(int generation, Status status, String detailMessage) {
            this(generation, status, detailMessage, null, null, null, null, 0, null);
        }

        public CloudGenerationResult(int generation, Status status, String detailMessage, String minOrchestratorVersion) {
            this(generation, status, detailMessage, minOrchestratorVersion, null, null, null, 0, null);
        }

        public CloudGenerationResult(int generation, Status status, String detailMessage, String minOrchestratorVersion, String timestamp) {
            this(generation, status, detailMessage, minOrchestratorVersion, timestamp, null, null, 0, null);
        }

        public enum Status {
            OK, FRESH_BUCKET, TIMEOUT, AUTH_ERROR, CLOCK_SKEW, NETWORK_ERROR, CORRUPT_JSON, QUOTA_EXCEEDED, ERROR
        }
    }

    public static boolean acquireCloudLock(Path rootDir, String rclone, String b2Target, String host, int staleMin) {
        return acquireCloudLock(rootDir, rclone, b2Target, host, staleMin, 300);
    }

    public static boolean acquireCloudLock(Path rootDir, String rclone, String b2Target, String host, int staleMin, int heartbeatSeconds) {
        logRuntimeEvent(rootDir, "INFO", "lock.acquire.begin",
                "host=" + host + ", staleTimeoutMinutes=" + staleMin + ", heartbeatSeconds=" + heartbeatSeconds);
        boolean acquired = acquireCloudLockInternal(rootDir, rclone, b2Target, host, staleMin, heartbeatSeconds);
        logRuntimeEvent(rootDir, acquired ? "INFO" : "WARN",
                acquired ? "lock.acquire.verified" : "lock.acquire.refused",
                "host=" + host + ", lockId=" + shortLockId(activeLockId));
        return acquired;
    }

    private static boolean acquireCloudLockInternal(Path rootDir, String rclone, String b2Target, String host,
                                                    int staleMin, int heartbeatSeconds) {
        lastEmergencyReservationHost = null;
        lastEmergencyReservationResetAt = null;
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode == 0) {
            String out = catRes.stdout != null ? catRes.stdout.trim() : "";
            if (out.isEmpty()) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is empty or blank. Acquisition aborted to prevent concurrent hosting.");
                return reportLockAcquireRefusal(rootDir, "initial_read", "empty_payload", catRes);
            }
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload is malformed or unparseable JSON: " + catRes.stdout);
                System.err.println("Lock acquisition aborted to prevent duplicate concurrent hosting!");
                return reportLockAcquireRefusal(rootDir, "initial_read",
                        "malformed_json:" + e.getClass().getSimpleName(), catRes);
            }
            if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock payload lacks mandatory schema fields ('released', 'host', 'timestamp'): " + catRes.stdout);
                System.err.println("Lock acquisition aborted to prevent duplicate concurrent hosting!");
                return reportLockAcquireRefusal(rootDir, "initial_read", "missing_required_fields", catRes);
            }
            boolean released;
            try {
                released = obj.getStrictBoolean("released");
            } catch (MiniJson.ParseException pe) {
                System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'released' field is malformed. Read-locked to avoid split-brain.");
                return reportLockAcquireRefusal(rootDir, "initial_read", "invalid_released_boolean", catRes);
            }
            String activeHost = obj.getString("host");
            if (!released) {
                if (activeHost == null || activeHost.trim().isEmpty()) {
                    System.err.println("[SPLIT-BRAIN GUARD] Active cloud lock payload lacks host identification. Acquisition aborted.");
                    return reportLockAcquireRefusal(rootDir, "initial_read", "missing_active_host", catRes);
                }
                if (obj.has("emergency")) {
                    try {
                        if (obj.getStrictBoolean("emergency")) {
                            lastEmergencyReservationHost = activeHost;
                            lastEmergencyReservationResetAt = obj.getString("quota_reset_at");
                            System.err.printf("[EMERGENCY RESERVATION] Cluster is persistently reserved by '%s'.%n", activeHost);
                            return reportLockAcquireRefusal(rootDir, "initial_read",
                                    "persistent_emergency_reservation", catRes);
                        }
                    } catch (MiniJson.ParseException pe) {
                        System.err.println("[SPLIT-BRAIN GUARD] Cloud lock 'emergency' field is malformed. Acquisition aborted.");
                        return reportLockAcquireRefusal(rootDir, "initial_read", "invalid_emergency_boolean", catRes);
                    }
                }
                String timestampStr = obj.getString("timestamp");
                try {
                    Instant lastBeat = Instant.parse(timestampStr);
                    long elapsedMinutes = Duration.between(lastBeat, Instant.now()).toMinutes();
                    if (elapsedMinutes < staleMin) {
                        System.err.printf("[ABORT] Server actively hosted by: %s%n", activeHost);
                        System.err.printf("Active heartbeat was pulsed %d minutes ago.%n", elapsedMinutes);
                        return reportLockAcquireRefusal(rootDir, "initial_read",
                                "active_lease host=" + activeHost
                                        + " timestamp=" + timestampStr
                                        + " elapsedMinutes=" + elapsedMinutes
                                        + " staleTimeoutMinutes=" + staleMin,
                                catRes);
                    } else {
                        System.out.printf("[WARN] Host '%s' heartbeat expired (%d min elapsed). Reclaiming cloud lock...%n", activeHost, elapsedMinutes);
                    }
                } catch (Exception e) {
                    System.err.println("[SPLIT-BRAIN GUARD] Unparseable lock timestamp: " + timestampStr + ". Acquisition aborted.");
                    return reportLockAcquireRefusal(rootDir, "initial_read",
                            "invalid_timestamp:" + timestampStr, catRes);
                }
            }
        } else if (catRes.exitCode != 0) {
            if (!isExplicitNotFound(catRes)) {
                System.err.println("[SPLIT-BRAIN GUARD] Cannot verify cloud lock status due to network or cloud error: " + (catRes.stderr.isEmpty() ? "Exit code " + catRes.exitCode : catRes.stderr));
                System.err.println("Lock acquisition aborted to prevent duplicate concurrent hosting!");
                return reportLockAcquireRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
            }
        }
        // 2. Fenced Write: Generate unique cryptographic candidate token
        String candidateLockId = UUID.randomUUID().toString();
        System.out.println("[Split-Brain Guard] Publishing fenced lock candidate (ID: " + candidateLockId.substring(0, 8) + ")...");
        CommandResult writeRes = writeCloudHeartbeat(rootDir, rclone, b2Target, host, candidateLockId);
        if (writeRes.exitCode != 0) {
            System.err.println("[SPLIT-BRAIN GUARD] Failed to publish cloud lock to B2 (Code: " + writeRes.exitCode + "): " + writeRes.stderr);
            return reportLockAcquireRefusal(rootDir, "candidate_write", "cloud_write_error", writeRes);
        }
        logRuntimeEvent(rootDir, "INFO", "lock.acquire.candidate.published",
                "host=" + host + ", lockId=" + shortLockId(candidateLockId));

        // 3. Quiescence Delay with Randomized Jitter (2500ms - 3500ms) to allow competing writes to settle
        int settleMs = 2500 + (int) (Math.random() * 1000);
        logRuntimeEvent(rootDir, "INFO", "lock.acquire.quiescence.begin",
                "durationMs=" + settleMs + ", lockId=" + shortLockId(candidateLockId));
        System.out.println("[Split-Brain Guard] Awaiting distributed quiescence (" + settleMs + "ms)...");
        try {
            Thread.sleep(settleMs);
        } catch (InterruptedException ignored) {}

        // 4. Authoritative Read-Back Verification
        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode != 0 || verifyRes.stdout == null || verifyRes.stdout.isEmpty()) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back failed. Standing down to prevent split-brain.");
            return reportLockAcquireRefusal(rootDir, "readback", "verification_read_failed", verifyRes);
        }

        MiniJson.JsonObject vObj;
        try {
            vObj = MiniJson.parseObjectStrict(verifyRes.stdout);
        } catch (Exception e) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back returned unparseable JSON: " + verifyRes.stdout);
            return reportLockAcquireRefusal(rootDir, "readback",
                    "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }

        if (!vObj.has("released") || !vObj.has("host") || !vObj.has("lock_id") || !vObj.has("timestamp")) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back lacks mandatory lock fields.");
            return reportLockAcquireRefusal(rootDir, "readback", "missing_required_fields", verifyRes);
        }
        boolean confirmedReleased;
        try {
            confirmedReleased = vObj.getStrictBoolean("released");
            Instant.parse(vObj.getString("timestamp"));
        } catch (Exception e) {
            System.err.println("[SPLIT-BRAIN GUARD] Verification read-back contains malformed lock fields.");
            return reportLockAcquireRefusal(rootDir, "readback",
                    "invalid_lock_fields:" + e.getClass().getSimpleName(), verifyRes);
        }

        String confirmedHost = vObj.getString("host");
        String confirmedLockId = vObj.getString("lock_id");

        boolean won = !confirmedReleased
                && candidateLockId.equals(confirmedLockId)
                && host.equals(confirmedHost);
        if (!won) {
            System.err.println("\n========================================================");
            System.err.println("[SPLIT-BRAIN GUARD] CONCURRENCY COLLISION DETECTED!");
            System.err.printf("  Our candidate lock (%s, ID: %s) was overwritten%n", host, candidateLockId.substring(0, 8));
            System.err.printf("  Authoritative cloud lock belongs to: %s (ID: %s)%n", confirmedHost, confirmedLockId != null ? confirmedLockId : "legacy");
            System.err.println("  Launch aborted cleanly to protect world integrity.");
            System.err.println("========================================================\n");
            return reportLockAcquireRefusal(rootDir, "readback",
                    "candidate_superseded expectedHost=" + host
                            + " expectedLockId=" + shortLockId(candidateLockId)
                            + " actualHost=" + confirmedHost
                            + " actualLockId=" + shortLockId(confirmedLockId)
                            + " released=" + confirmedReleased,
                    verifyRes);
        }

        activeLockId = candidateLockId;
        logRuntimeEvent(rootDir, "INFO", "lock.acquire.quiescence.complete",
                "lockId=" + shortLockId(candidateLockId));
        // Instantiate and activate explicit hosting session
        currentSession = new HostingSession(candidateLockId, host, staleMin, heartbeatSeconds);
        System.out.println("Cloud lock successfully acquired and verified by: " + host + " (ID: " + activeLockId.substring(0, 8) + ")");
        return true;
    }

    public static String acquireEmergencyCloudLock(Path rootDir, String rclone, String b2Target,
                                                    String host, int staleMin) {
        lastEmergencyReservationHost = null;
        lastEmergencyReservationResetAt = null;
        logRuntimeEvent(rootDir, "INFO", "lock.emergency.begin",
                "host=" + sanitizeRuntimeLogValue(host) + ", staleTimeoutMinutes=" + staleMin);
        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode == 0) {
            String out = catRes.stdout != null ? catRes.stdout.trim() : "";
            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
                if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                    throw new IllegalArgumentException("Cloud lock is missing mandatory fields.");
                }
                boolean released = obj.getStrictBoolean("released");
                if (!released) {
                    if (obj.has("emergency") && obj.getStrictBoolean("emergency")) {
                        lastEmergencyReservationHost = obj.getString("host");
                        lastEmergencyReservationResetAt = obj.getString("quota_reset_at");
                        System.err.println("[EMERGENCY RESERVATION] Another emergency host already holds the persistent reservation.");
                        return reportEmergencyLockRefusal(rootDir, "initial_read",
                                "persistent_emergency_reservation host=" + lastEmergencyReservationHost, catRes);
                    }
                    String activeHost = obj.getString("host");
                    if (activeHost == null || activeHost.trim().isEmpty()) {
                        System.err.println("[EMERGENCY RESERVATION] Existing cloud lock has no identifiable host.");
                        return reportEmergencyLockRefusal(rootDir, "initial_read", "missing_active_host", catRes);
                    }
                    Instant lockTime = Instant.parse(obj.getString("timestamp"));
                    long elapsedMinutes = Duration.between(lockTime, Instant.now()).toMinutes();
                    if (elapsedMinutes < staleMin) {
                        System.err.printf("[EMERGENCY RESERVATION] Active cloud lock belongs to '%s'; reservation refused.%n",
                                activeHost);
                        return reportEmergencyLockRefusal(rootDir, "initial_read",
                                "active_lease host=" + activeHost + " elapsedMinutes=" + elapsedMinutes, catRes);
                    }
                }
            } catch (Exception e) {
                System.err.println("[EMERGENCY RESERVATION] Cannot safely inspect existing cloud lock: " + e.getMessage());
                return reportEmergencyLockRefusal(rootDir, "initial_read",
                        "invalid_payload:" + e.getClass().getSimpleName(), catRes);
            }
        } else if (!isExplicitNotFound(catRes)) {
            System.err.println("[EMERGENCY RESERVATION] Cannot verify cloud lock before claiming reservation: "
                    + (catRes.stderr != null && !catRes.stderr.isEmpty() ? catRes.stderr : "Exit code " + catRes.exitCode));
            return reportEmergencyLockRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
        }

        String candidateLockId = UUID.randomUUID().toString();
        Instant quotaResetAt = Instant.now().atZone(ZoneOffset.UTC).toLocalDate()
                .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        String quotaReset = DateTimeFormatter.ISO_INSTANT.format(quotaResetAt);
        String lockJson = String.format("{\"host\":\"%s\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":true,\"quota_reset_at\":\"%s\",\"timestamp\":\"%s\"}",
                escapeJsonString(host), candidateLockId, quotaReset, EMERGENCY_LOCK_TIMESTAMP);
        CommandResult writeRes = runCommandWithInput(15, lockJson, rootDir, rclone, "rcat",
                b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
        if (writeRes.exitCode != 0) {
            System.err.println("[EMERGENCY RESERVATION] Could not write persistent cloud reservation: " + writeRes.stderr);
            return reportEmergencyLockRefusal(rootDir, "candidate_write", "cloud_write_error", writeRes);
        }
        logRuntimeEvent(rootDir, "INFO", "lock.emergency.candidate.published",
                "host=" + sanitizeRuntimeLogValue(host)
                        + ", lockId=" + shortLockId(candidateLockId)
                        + ", quotaResetAt=" + quotaReset);

        try {
            Thread.sleep(2500 + (int) (Math.random() * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("[EMERGENCY RESERVATION] Interrupted before reservation verification.");
            return reportEmergencyLockRefusal(rootDir, "quiescence", "interrupted", null);
        }

        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode != 0 || verifyRes.stdout == null || verifyRes.stdout.trim().isEmpty()) {
            System.err.println("[EMERGENCY RESERVATION] Reservation write could not be verified; emergency hosting is blocked.");
            return reportEmergencyLockRefusal(rootDir, "readback", "verification_read_failed", verifyRes);
        }
        try {
            MiniJson.JsonObject verified = MiniJson.parseObjectStrict(verifyRes.stdout);
            if (!verified.has("host") || !verified.has("lock_id") || !verified.has("released")
                    || !verified.has("emergency") || !verified.has("quota_reset_at") || !verified.has("timestamp")
                    || verified.getStrictBoolean("released")
                    || !verified.getStrictBoolean("emergency")
                    || !candidateLockId.equals(verified.getString("lock_id"))
                    || !host.equals(verified.getString("host"))
                    || !quotaReset.equals(verified.getString("quota_reset_at"))
                    || !EMERGENCY_LOCK_TIMESTAMP.equals(verified.getString("timestamp"))) {
                System.err.println("[EMERGENCY RESERVATION] Read-back did not confirm ownership; emergency hosting is blocked.");
                return reportEmergencyLockRefusal(rootDir, "readback", "ownership_mismatch", verifyRes);
            }
        } catch (Exception e) {
            System.err.println("[EMERGENCY RESERVATION] Read-back was malformed; emergency hosting is blocked: " + e.getMessage());
            return reportEmergencyLockRefusal(rootDir, "readback",
                    "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }

        activeLockId = candidateLockId;
        currentSession = null;
        lastEmergencyReservationHost = host;
        lastEmergencyReservationResetAt = quotaReset;
        logRuntimeEvent(rootDir, "INFO", "lock.emergency.verified",
                "host=" + sanitizeRuntimeLogValue(host)
                        + ", lockId=" + shortLockId(candidateLockId)
                        + ", quotaResetAt=" + quotaReset);
        System.out.println("[EMERGENCY RESERVATION] Persistent cloud lock verified for " + host + ".");
        return candidateLockId;
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target) {
        return releaseCloudLock(rootDir, rclone, b2Target, activeLockId);
    }

    public static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target, String expectedLockId) {
        return releaseCloudLock(rootDir, rclone, b2Target, expectedLockId, false);
    }

    private static boolean releaseCloudLock(Path rootDir, String rclone, String b2Target,
                                            String expectedLockId, boolean allowEmergencyRelease) {
        logRuntimeEvent(rootDir, "INFO", "lock.release.begin",
                "lockId=" + shortLockId(expectedLockId) + ", emergency=" + allowEmergencyRelease);
        boolean released = releaseCloudLockInternal(rootDir, rclone, b2Target, expectedLockId, allowEmergencyRelease);
        logRuntimeEvent(rootDir, released ? "INFO" : "ERROR",
                released ? "lock.release.verified" : "lock.release.failed",
                "lockId=" + shortLockId(expectedLockId) + ", emergency=" + allowEmergencyRelease);
        return released;
    }

    private static boolean releaseCloudLockInternal(Path rootDir, String rclone, String b2Target,
                                                    String expectedLockId, boolean allowEmergencyRelease) {
        HostingSession session = currentSession;
        if (session != null && session.getState() == SessionState.LOST) {
            System.err.println("[STALE-HOST GUARD] Refusing to release cloud lock: Session is permanently LOST. The remote lock may belong to a successor host.");
            return reportLockReleaseRefusal(rootDir, "ownership_check", "hosting_session_lost", null);
        }

        String currentHeldLock = activeLockId;
        String lockToCheck = (expectedLockId != null && !expectedLockId.isEmpty()) ? expectedLockId : currentHeldLock;

        int staleMin = 12;
        if (rootDir != null) {
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                try {
                    staleMin = extractJsonInt(Files.readString(cfg), "stale_timeout_minutes", 12);
                } catch (Exception ignored) {}
            }
        }

        CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
        if (catRes.exitCode == 0) {
            String out = catRes.stdout != null ? catRes.stdout.trim() : "";
            if (out.isEmpty()) {
                System.err.println("[SAFETY GUARD] Cloud lock payload is empty. Release aborted to prevent clobbering indeterminate state.");
                return reportLockReleaseRefusal(rootDir, "initial_read", "empty_payload", catRes);
            }

            MiniJson.JsonObject obj;
            try {
                obj = MiniJson.parseObjectStrict(out);
            } catch (Exception e) {
                System.err.println("[SAFETY GUARD] Cloud lock payload is malformed or unparseable JSON: " + out);
                return reportLockReleaseRefusal(rootDir, "initial_read",
                        "malformed_json:" + e.getClass().getSimpleName(), catRes);
            }

            if (!obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                System.err.println("[SAFETY GUARD] Cloud lock payload lacks mandatory schema fields ('released', 'host', 'timestamp'): " + out);
                return reportLockReleaseRefusal(rootDir, "initial_read", "missing_required_fields", catRes);
            }

            boolean released;
            try {
                released = obj.getStrictBoolean("released");
            } catch (MiniJson.ParseException pe) {
                System.err.println("[SAFETY GUARD] Cloud lock 'released' field is malformed. Release aborted.");
                return reportLockReleaseRefusal(rootDir, "initial_read", "invalid_released_boolean", catRes);
            }
            if (released) {
                String releasedLockId = obj.getString("lock_id");
                String releasedHost = obj.getString("host");
                String releasedTimestamp = obj.getString("timestamp");
                boolean validReleasedTimestamp;
                try {
                    Instant.parse(releasedTimestamp);
                    validReleasedTimestamp = true;
                } catch (Exception e) {
                    validReleasedTimestamp = false;
                }
                if (lockToCheck != null && lockToCheck.equals(releasedLockId)
                        && "".equals(releasedHost) && validReleasedTimestamp) {
                    activeLockId = null;
                    return true;
                }
                System.err.println("[SAFETY GUARD] Remote tombstone is malformed or its identity does not match the requested release.");
                return reportLockReleaseRefusal(rootDir, "initial_read",
                        "existing_tombstone_identity_mismatch", catRes);
            }

            String cloudLockId = obj.getString("lock_id");
            String cloudHost = obj.getString("host");
            String cloudTimestamp = obj.getString("timestamp");
            boolean emergencyReservation = false;
            if (obj.has("emergency")) {
                try {
                    emergencyReservation = obj.getStrictBoolean("emergency");
                } catch (MiniJson.ParseException pe) {
                    System.err.println("[SAFETY GUARD] Cloud lock 'emergency' field is malformed. Release aborted.");
                    return reportLockReleaseRefusal(rootDir, "initial_read",
                            "invalid_emergency_boolean", catRes);
                }
            }
            if (emergencyReservation && !allowEmergencyRelease) {
                System.err.println("[EMERGENCY RESERVATION] Refusing to release persistent reservation before a verified final push.");
                return reportLockReleaseRefusal(rootDir, "ownership_check",
                        "emergency_release_not_authorized", catRes);
            }

            if (lockToCheck != null && !lockToCheck.isEmpty()) {
                if (cloudLockId != null && !cloudLockId.isEmpty()) {
                    if (!cloudLockId.equals(lockToCheck)) {
                        System.err.printf("[SAFETY GUARD] Refusing to release foreign cloud lock! (Our lock: %s, Cloud lock: %s)%n",
                                lockToCheck.length() > 8 ? lockToCheck.substring(0, 8) : lockToCheck,
                                cloudLockId.length() > 8 ? cloudLockId.substring(0, 8) : cloudLockId);
                        return reportLockReleaseRefusal(rootDir, "ownership_check",
                                "foreign_lock_id cloudHost=" + cloudHost
                                        + " cloudLockId=" + shortLockId(cloudLockId),
                                catRes);
                    }
                } else if (cloudHost != null && !cloudHost.trim().isEmpty()) {
                    if (!cloudHost.equalsIgnoreCase(getHostName())) {
                        System.err.printf("[SAFETY GUARD] Refusing to release legacy foreign cloud lock held by '%s'!%n", cloudHost);
                        return reportLockReleaseRefusal(rootDir, "ownership_check",
                                "foreign_legacy_host host=" + cloudHost, catRes);
                    }
                } else {
                    System.err.println("[SAFETY GUARD] Active cloud lock lacks ownership identification. Release aborted.");
                    return reportLockReleaseRefusal(rootDir, "ownership_check",
                            "active_lock_missing_owner_identity", catRes);
                }
            } else {
                System.err.println("[SAFETY GUARD] Refusing to release active cloud lock without holding a valid lock ID.");
                return reportLockReleaseRefusal(rootDir, "ownership_check",
                        "no_local_lock_id", catRes);
            }

            // Distributed Lease Expiration Precondition:
            // If the remote lock has expired (>= staleMin), another host may have reclaimed the lease.
            // Withhold tombstone write to prevent clobbering the successor host's lock.
            if (!emergencyReservation && cloudTimestamp != null && !cloudTimestamp.isEmpty()) {
                try {
                    Instant lockTime = Instant.parse(cloudTimestamp);
                    long elapsedMinutes = Duration.between(lockTime, Instant.now()).toMinutes();
                    if (elapsedMinutes >= staleMin) {
                        System.err.printf("[SAFETY GUARD] Local lease has expired (%d min >= %d min threshold). Withholding tombstone release to protect successor hosts.%n",
                                elapsedMinutes, staleMin);
                        return reportLockReleaseRefusal(rootDir, "lease_check",
                                "lease_expired elapsedMinutes=" + elapsedMinutes
                                        + " staleTimeoutMinutes=" + staleMin
                                        + " timestamp=" + cloudTimestamp,
                                catRes);
                    }
                } catch (Exception e) {
                    System.err.println("[SAFETY GUARD] Cloud lock timestamp unparseable: " + cloudTimestamp + ". Release aborted.");
                    return reportLockReleaseRefusal(rootDir, "lease_check",
                            "invalid_timestamp:" + cloudTimestamp, catRes);
                }
            }
        } else {
            if (!isExplicitNotFound(catRes)) {
                System.err.println("[SAFETY GUARD] Cannot verify cloud lock ownership due to cloud or network error: " +
                        (catRes.stderr != null && !catRes.stderr.isEmpty() ? catRes.stderr : "Exit code " + catRes.exitCode));
                System.err.println("Lock release aborted to prevent overwriting an unknown remote state.");
                return reportLockReleaseRefusal(rootDir, "initial_read", "cloud_read_error", catRes);
            }
        }

        String tombstoneId = lockToCheck != null ? lockToCheck : "";
        String tombstone = String.format("{\"host\":\"\",\"lock_id\":\"%s\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}", tombstoneId);
        // NOTE: Backblaze B2 does not support conditional PutObject (If-Match / If-None-Match).
        // The tombstone is therefore written unconditionally. The race window is narrowed by the
        // ownership check and lease-expiry precondition above, plus post-write read-back below,
        // but cannot be fully closed at the storage layer. See PROVIDER LIMITATION comment above.
        CommandResult res = runCommandWithInput(15, tombstone, rootDir, rclone, "rcat", b2Target + "/cluster.lock",
                "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode != 0) {
            System.err.println("[SAFETY GUARD] Failed to write tombstone to Backblaze B2 (Exit code " + res.exitCode + "): " + res.stderr);
            return reportLockReleaseRefusal(rootDir, "tombstone_write", "cloud_write_error", res);
        }
        logRuntimeEvent(rootDir, "INFO", "lock.release.tombstone.written",
                "lockId=" + shortLockId(tombstoneId));

        // Post-Release Read-Back Verification: ensure tombstone write was observed and not clobbered
        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode != 0) {
            System.err.println("[SAFETY GUARD] Post-release verification failed due to remote read error: " +
                    (verifyRes.stderr != null && !verifyRes.stderr.isEmpty() ? verifyRes.stderr : "Exit code " + verifyRes.exitCode));
            return reportLockReleaseRefusal(rootDir, "readback", "verification_read_error", verifyRes);
        }
        if (verifyRes.stdout == null || verifyRes.stdout.trim().isEmpty()) {
            System.err.println("[SAFETY GUARD] Post-release verification failed: remote lock payload is empty.");
            return reportLockReleaseRefusal(rootDir, "readback", "empty_verification_payload", verifyRes);
        }
        MiniJson.JsonObject vObj;
        try {
            vObj = MiniJson.parseObjectStrict(verifyRes.stdout);
        } catch (Exception e) {
            System.err.println("[SAFETY GUARD] Post-release verification failed: remote lock JSON is unparseable (" + e.getMessage() + ").");
            return reportLockReleaseRefusal(rootDir, "readback",
                    "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }
        if (!vObj.has("released") || !vObj.has("host") || !vObj.has("lock_id") || !vObj.has("timestamp")) {
            System.err.println("[SAFETY GUARD] Post-release verification failed: remote lock lacks mandatory tombstone fields.");
            return reportLockReleaseRefusal(rootDir, "readback", "missing_required_fields", verifyRes);
        }
        boolean vReleased;
        try {
            vReleased = vObj.getStrictBoolean("released");
            Instant.parse(vObj.getString("timestamp"));
        } catch (MiniJson.ParseException pe) {
            System.err.println("[SAFETY GUARD] Post-release verification found malformed 'released' field.");
            return reportLockReleaseRefusal(rootDir, "readback", "invalid_released_boolean", verifyRes);
        } catch (Exception e) {
            System.err.println("[SAFETY GUARD] Post-release verification found malformed timestamp.");
            return reportLockReleaseRefusal(rootDir, "readback", "invalid_timestamp", verifyRes);
        }
        String vLockId = vObj.getString("lock_id");
        if (!vReleased || !"".equals(vObj.getString("host"))) {
            System.err.printf("[SAFETY GUARD] Post-release verification failed: remote lock is not released (held by: %s, ID: %s).%n",
                    vObj.getString("host"), vLockId);
            return reportLockReleaseRefusal(rootDir, "readback", "remote_lock_still_active", verifyRes);
        }
        if (!tombstoneId.equals(vLockId)) {
            System.err.printf("[SAFETY GUARD] Post-release verification failed: tombstone lock ID '%s' was overwritten by competing ID '%s'.%n",
                    tombstoneId, vLockId);
            return reportLockReleaseRefusal(rootDir, "readback",
                    "tombstone_superseded expectedLockId=" + shortLockId(tombstoneId)
                            + " actualLockId=" + shortLockId(vLockId),
                    verifyRes);
        }
        activeLockId = null;
        logRuntimeEvent(rootDir, "INFO", "lock.release.readback.verified",
                "lockId=" + shortLockId(tombstoneId) + ", released=true");
        return true;
    }

    public static boolean forceReleaseCloudLock(Path rootDir, String rclone, String b2Target) {
        logRuntimeEvent(rootDir, "WARN", "lock.force_unlock.begin", "action=write_tombstone");
        String tombstone = "{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}";
        CommandResult res = runCommandWithInput(15, tombstone, rootDir, rclone, "rcat", b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode != 0) {
            return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                    "tombstone_write", "cloud_write_error", res);
        }
        CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
        if (verifyRes.exitCode != 0 || verifyRes.stdout == null || verifyRes.stdout.trim().isEmpty()) {
            return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                    "readback", "verification_read_failed", verifyRes);
        }
        try {
            MiniJson.JsonObject verified = MiniJson.parseObjectStrict(verifyRes.stdout);
            if (!verified.has("released") || !verified.has("host") || !verified.has("lock_id")
                    || !verified.getStrictBoolean("released")
                    || !"".equals(verified.getString("host"))
                    || !"".equals(verified.getString("lock_id"))) {
                return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                        "readback", "tombstone_verification_mismatch", verifyRes);
            }
        } catch (Exception e) {
            return reportLockPhaseFailure(rootDir, "ERROR", "lock.force_unlock.failed",
                    "readback", "malformed_json:" + e.getClass().getSimpleName(), verifyRes);
        }
        activeLockId = null;
        logRuntimeEvent(rootDir, "WARN", "lock.force_unlock.verified", "released=true");
        return true;
    }

    public static CommandResult writeCloudHeartbeat(Path rootDir, String rclone, String b2Target, String host) {
        HostingSession session = currentSession;
        String lockId = (session != null) ? session.getLockId() : activeLockId;
        return writeCloudHeartbeat(rootDir, rclone, b2Target, host, lockId);
    }

    public static CommandResult writeCloudHeartbeat(Path rootDir, String rclone, String b2Target, String host, String lockId) {
        if (rootDir != null && isEmergencyModeActive(rootDir)) {
            System.err.println("[EMERGENCY MODE] Refusing normal cluster lock heartbeat write.");
            return new CommandResult(1, "", "Emergency mode heartbeat write rejected.");
        }
        HostingSession session = currentSession;
        if (session != null && session.getState() == SessionState.LOST) {
            System.err.println("[STALE-HOST GUARD] Refusing to write cloud heartbeat: Session is permanently LOST.");
            return new CommandResult(1, "", "Session permanently LOST. Heartbeat refused.");
        }
        if (lockId == null || lockId.trim().isEmpty()) {
            System.err.println("[STALE-HOST GUARD] Refusing unowned heartbeat write without valid lock ID.");
            return new CommandResult(1, "", "Unowned heartbeat write rejected.");
        }
        String lockJson = String.format("{\"host\":\"%s\",\"lock_id\":\"%s\",\"released\":false,\"timestamp\":\"%s\"}",
                host, lockId, DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        return runCommandWithInput(15, lockJson, rootDir, rclone, "rcat", b2Target + "/cluster.lock", "--s3-no-head", "--s3-no-head-object");
    }

    /**
     * Executes a verified heartbeat cycle for the active hosting session.
     * Enforces that:
     * 1. Session is not already LOST.
     * 2. Remote lock is read and strictly verified to still match our active lock ID.
     * 3. An interleaved or foreign lock immediately transitions the session to LOST and triggers fail-stop.
     * 4. Heartbeat write is executed and then verified via read-back.
     * 5. Only upon successful verification is the session lease deadline refreshed.
     * 6. Transient network/read errors do NOT immediately mark LOST if within the lease safety window,
     *    but once the monotonic deadline elapses, fail-stop is triggered permanently.
     */
    public static boolean renewHostingLease(Path rootDir, String rclone, String b2Target, String host) {
        logRuntimeEvent(rootDir, "INFO", "heartbeat.verify.begin",
                "host=" + host + ", lockId=" + shortLockId(activeLockId));
        boolean renewed;
        synchronized (heartbeatExecutionLock) {
            renewed = renewHostingLeaseInternal(rootDir, rclone, b2Target, host);
        }
        logRuntimeEvent(rootDir, renewed ? "INFO" : "WARN",
                renewed ? "heartbeat.verify.success" : "heartbeat.verify.incomplete",
                "host=" + host + ", lockId=" + shortLockId(activeLockId)
                        + ", sessionState=" + (currentSession != null ? currentSession.getState() : "legacy"));
        return renewed;
    }

    private static boolean renewHostingLeaseInternal(Path rootDir, String rclone, String b2Target, String host) {
            HostingSession session = currentSession;
            if (session == null) {
                // If no session object, check legacy activeLockId fallback
                if (activeLockId == null || activeLockId.isEmpty()) {
                    System.err.println("[SAFETY GUARD] No active hosting session or lock ID to renew.");
                    return false;
                }
                CommandResult res = writeCloudHeartbeat(rootDir, rclone, b2Target, host, activeLockId);
                return res.exitCode == 0;
            }

            if (session.getState() == SessionState.LOST) {
                System.err.println("[STALE-HOST GUARD] Cannot renew lease: Session is permanently LOST.");
                return false;
            }

            // Check if deadline already elapsed locally
            if (!session.isLeaseValid()) {
                failStopActiveHosting(rootDir, "Local lease deadline elapsed prior to heartbeat cycle.");
                return false;
            }

            String ourLockId = session.getLockId();

            // Step 1: Pre-renewal remote verification
            CommandResult catRes = readCloudLock(rootDir, rclone, b2Target);
            if (catRes.exitCode == 0) {
                String out = catRes.stdout != null ? catRes.stdout.trim() : "";
                if (out.isEmpty()) {
                    failStopActiveHosting(rootDir, "Cloud lock object is empty during heartbeat check.");
                    return false;
                }
                MiniJson.JsonObject obj;
                try {
                    obj = MiniJson.parseObjectStrict(out);
                } catch (Exception e) {
                    failStopActiveHosting(rootDir, "Cloud lock object is malformed JSON during heartbeat check.");
                    return false;
                }

                if (!obj.has("lock_id") || !obj.has("released") || !obj.has("host") || !obj.has("timestamp")) {
                    failStopActiveHosting(rootDir, "Cloud lock object missing mandatory schema fields during heartbeat check.");
                    return false;
                }

                boolean released;
                try {
                    released = obj.getStrictBoolean("released");
                    Instant.parse(obj.getString("timestamp"));
                } catch (Exception pe) {
                    failStopActiveHosting(rootDir, "Cloud lock 'released' or 'timestamp' field is malformed JSON.");
                    return false;
                }
                String remoteLockId = obj.getString("lock_id");
                String remoteHost = obj.getString("host");

                if (released) {
                    failStopActiveHosting(rootDir, "Cloud lock has been marked released by an external process.");
                    return false;
                }

                // Strict ownership check: lock ID must match our session
                if (remoteLockId == null || !ourLockId.equals(remoteLockId) || remoteHost == null || remoteHost.trim().isEmpty()) {
                    failStopActiveHosting(rootDir, String.format("Cloud lock owned by foreign lock ID '%s' (ours: '%s', host: '%s')",
                            remoteLockId, ourLockId, remoteHost));
                    return false;
                }
            } else {
                if (isExplicitNotFound(catRes)) {
                    failStopActiveHosting(rootDir, "Cloud lock object was deleted/missing from cloud storage.");
                    return false;
                }
                // Transient cloud/network error during read: do not renew deadline, check if deadline exceeded
                System.err.println("[WARN] Heartbeat pre-check read failed: " + catRes.stderr);
                if (!session.isLeaseValid()) {
                    failStopActiveHosting(rootDir, "Lease deadline elapsed during cloud read failure: " + catRes.stderr);
                    return false;
                }
                return false;
            }

            // Step 2: Write refreshed heartbeat
            CommandResult writeRes = writeCloudHeartbeat(rootDir, rclone, b2Target, host, ourLockId);
            if (writeRes.exitCode != 0) {
                System.err.println("[WARN] Heartbeat write failed (Code " + writeRes.exitCode + "): " + writeRes.stderr);
                if (!session.isLeaseValid()) {
                    failStopActiveHosting(rootDir, "Lease deadline elapsed following heartbeat write failure.");
                }
                return false;
            }

            // Step 3: Authoritative read-back verification
            CommandResult verifyRes = readCloudLock(rootDir, rclone, b2Target);
            if (verifyRes.exitCode != 0 || verifyRes.stdout == null || verifyRes.stdout.trim().isEmpty()) {
                System.err.println("[WARN] Heartbeat read-back verification failed: " + verifyRes.stderr);
                if (!session.isLeaseValid()) {
                    failStopActiveHosting(rootDir, "Lease deadline elapsed during read-back verification failure.");
                }
                return false;
            }

            MiniJson.JsonObject vObj;
            try {
                vObj = MiniJson.parseObjectStrict(verifyRes.stdout);
            } catch (Exception e) {
                failStopActiveHosting(rootDir, "Heartbeat read-back returned corrupt JSON.");
                return false;
            }

            if (!vObj.has("lock_id") || !vObj.has("host") || !vObj.has("timestamp") || !vObj.has("released")) {
                failStopActiveHosting(rootDir, "Heartbeat read-back lacks mandatory lock fields.");
                return false;
            }

            boolean vReleased;
            try {
                vReleased = vObj.getStrictBoolean("released");
                Instant.parse(vObj.getString("timestamp"));
            } catch (Exception pe) {
                failStopActiveHosting(rootDir, "Heartbeat read-back has malformed lock fields.");
                return false;
            }

            String vLockId = vObj.getString("lock_id");
            String vHost = vObj.getString("host");
            if (vReleased || !ourLockId.equals(vLockId) || vHost.trim().isEmpty()) {
                failStopActiveHosting(rootDir, String.format("Heartbeat was clobbered by competing write (remote ID: '%s', host: '%s', released: %b)",
                        vLockId, vHost, vReleased));
                return false;
            }

            // Successfully verified ownership
            boolean updated = session.updateVerifiedHeartbeat();
            if (updated) {
                System.out.println("[Heartbeat] Verified ownership & extended lease for lock ID: " + ourLockId.substring(0, Math.min(8, ourLockId.length())));
                return true;
            } else {
                failStopActiveHosting(rootDir, "Lease deadline expired before verified heartbeat could be recorded.");
                return false;
        }
    }

    public static CloudGenerationResult checkCloudGeneration(Path rootDir, String rclone, String b2Target) {
        if (b2Target == null || b2Target.isEmpty()) {
            CloudGenerationResult missing = new CloudGenerationResult(
                    -1, CloudGenerationResult.Status.ERROR, "No cloud target configured.");
            logRuntimeEvent(rootDir, "WARN", "manifest.read.result",
                    "status=ERROR, cloudGeneration=-1, minVersion=none, exitCode=unavailable, detail="
                            + quoteRuntimeLogField(missing.detailMessage()));
            return missing;
        }
        logRuntimeEvent(rootDir, "DEBUG", "manifest.read.begin", "remoteObject=manifest.json");
        // Direct Class B read: manifest.json is present in established clusters; handles 404 as FRESH_BUCKET natively
        CommandResult res = runCommand(15, rootDir, rclone, "cat", b2Target + "/manifest.json", "--retries", "1");
        CloudGenerationResult result = parseManifestCommandResult(res);
        String level = (result.status() == CloudGenerationResult.Status.OK
                || result.status() == CloudGenerationResult.Status.FRESH_BUCKET) ? "INFO" : "WARN";
        logRuntimeEvent(rootDir, level, "manifest.read.result",
                "status=" + result.status()
                        + ", cloudGeneration=" + result.generation()
                        + ", minVersion=" + (result.minOrchestratorVersion() != null ? result.minOrchestratorVersion() : "none")
                        + ", exitCode=" + res.exitCode()
                        + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(res.stderr()))
                        + ", detail=" + quoteRuntimeLogField(result.detailMessage()));
        return result;
    }

    private static CloudGenerationResult parseManifestCommandResult(CommandResult res) {
        if (res.exitCode == 0 && !res.stdout.isEmpty()) {
            MiniJson.JsonObject mObj;
            try {
                mObj = MiniJson.parseObjectStrict(res.stdout);
            } catch (Exception e) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (Malformed JSON: " + e.getMessage() + ")");
            }
            if (!mObj.has("generation")) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (Missing 'generation' key)");
            }
            int gen;
            try {
                gen = mObj.getStrictInt("generation");
            } catch (MiniJson.ParseException pe) {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (generation field invalid: " + pe.getMessage() + ")");
            }
            String minVer = mObj.getString("min_orchestrator_version");
            String ts = mObj.getString("timestamp");
            String coreSource = mObj.getString("core_source", "");
            String mcVersion = mObj.getString("mc_version", "");
            int paperBuild = mObj.getInt("paper_build", 0);
            String coreSha256 = mObj.getString("core_sha256", "").toLowerCase(Locale.ROOT);
            if (gen > 0) {
                return new CloudGenerationResult(gen, CloudGenerationResult.Status.OK, "Verified Cloud Generation #" + gen,
                        minVer, ts, coreSource, mcVersion, paperBuild, coreSha256);
            } else {
                return new CloudGenerationResult(-1, CloudGenerationResult.Status.CORRUPT_JSON, "Corrupted manifest.json in cloud (generation must be a positive integer, got: " + gen + ")");
            }
        }
        if (isQuotaExceeded(res)) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.QUOTA_EXCEEDED, "Backblaze B2 daily download/transaction quota exceeded");
        }
        String err = res.stderr != null ? res.stderr.toLowerCase() : "";
        if (res.exitCode == -1 && (err.contains("timed out") || res.stdout.isEmpty())) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.TIMEOUT, "Cloud query timed out after 15s (Network latency or stalled socket)");
        }
        if (err.contains("unauthorized") || err.contains("bad_auth_token") || err.contains("invalid_key")
                || err.contains("accessdenied") || err.contains("signaturedoesnotmatch") || err.contains("401 unauthorized")
                || err.contains("invalidaccesskeyid") || err.contains("malformed access key") || err.contains("statuscode: 403")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.AUTH_ERROR, "B2 Authentication Failed (Check Key ID & Application Key in Settings)");
        }
        if (err.contains("time may be set wrong") || err.contains("clock skew") || err.contains("different from this computer")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.CLOCK_SKEW, "System Clock Skew Detected (VM/PC time desynchronized from cloud)");
        }
        if (isExplicitNotFound(res)) {
            return new CloudGenerationResult(1, CloudGenerationResult.Status.FRESH_BUCKET, "Fresh Bucket (No manifest found; starting Generation #1)");
        }
        if (err.contains("dial tcp") || err.contains("no such host") || err.contains("connection refused") || err.contains("network is unreachable") || err.contains("tls handshake timeout")) {
            return new CloudGenerationResult(-1, CloudGenerationResult.Status.NETWORK_ERROR, "Network Unreachable (Unable to reach Backblaze B2)");
        }
        String nonNoticeErr = res.stderr.lines()
                .filter(line -> !line.contains("NOTICE:"))
                .collect(java.util.stream.Collectors.joining(" "))
                .trim();
        String summary = !nonNoticeErr.isEmpty() ? nonNoticeErr :
                (!res.stderr.isEmpty() ? res.stderr.lines().findFirst().orElse("Unknown error") : "Command exited with code " + res.exitCode);
        return new CloudGenerationResult(-1, CloudGenerationResult.Status.ERROR, summary);
    }

    public static int readCloudGeneration(Path rootDir, String rclone, String b2Target) {
        return checkCloudGeneration(rootDir, rclone, b2Target).generation();
    }

    private static String buildManifestJson(Path rootDir, int gen, String host) {
        String safeHost = escapeJsonString(host != null ? host : "UnknownHost");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"generation\":").append(gen)
                .append(",\"last_host\":\"").append(safeHost).append("\"")
                .append(",\"timestamp\":\"").append(DateTimeFormatter.ISO_INSTANT.format(Instant.now())).append("\"")
                .append(",\"orchestrator_version\":\"").append(escapeJsonString(APP_VERSION)).append("\"")
                .append(",\"min_orchestrator_version\":\"").append(escapeJsonString(APP_VERSION)).append("\"");

        PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && coreMeta.coreSha256() != null && !coreMeta.coreSha256().isBlank()) {
            sb.append(",\"core_source\":\"").append(escapeJsonString(coreMeta.coreSource() != null ? coreMeta.coreSource() : "custom")).append("\"");
            if (coreMeta.mcVersion() != null && !coreMeta.mcVersion().isBlank()) {
                sb.append(",\"mc_version\":\"").append(escapeJsonString(coreMeta.mcVersion())).append("\"");
            }
            if (coreMeta.paperBuild() > 0) {
                sb.append(",\"paper_build\":").append(coreMeta.paperBuild());
            }
            sb.append(",\"core_sha256\":\"").append(escapeJsonString(coreMeta.coreSha256())).append("\"");
        }
        sb.append("}");
        return sb.toString();
    }

    public static boolean writeCloudGeneration(Path rootDir, String rclone, String b2Target, int gen, String host) {
        String json = buildManifestJson(rootDir, gen, host);
        CommandResult res = runCommandWithInput(15, json, rootDir, rclone, "rcat", b2Target + "/manifest.json", "--s3-no-head", "--s3-no-head-object");
        if (res.exitCode != 0) {
            logRuntimeEvent(rootDir, "ERROR", "manifest.write.failed",
                    "generation=" + gen
                            + ", exitCode=" + res.exitCode
                            + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(res.stderr)));
            System.err.println("[SAFETY GUARD] Failed to write manifest.json to cloud (Code: " + res.exitCode + "): " + res.stderr);
            return false;
        }
        CloudGenerationResult verification = checkCloudGeneration(rootDir, rclone, b2Target);
        if (verification.status() != CloudGenerationResult.Status.OK || verification.generation() != gen) {
            logRuntimeEvent(rootDir, "ERROR", "manifest.write.unverified",
                    "expectedGeneration=" + gen
                            + ", observedStatus=" + verification.status()
                            + ", observedGeneration=" + verification.generation());
            System.err.println("[SAFETY GUARD] Manifest write could not be verified at Generation #" + gen
                    + ". Observed: " + verification.detailMessage());
            return false;
        }
        return true;
    }

    public static boolean publishInitialManifestIfFresh(Path rootDir, String rclone, String b2Target, String host) {
        if (rootDir == null || rclone == null || b2Target == null || b2Target.isBlank()) return false;
        CloudGenerationResult check = checkCloudGeneration(rootDir, rclone, b2Target);
        if (check.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            return false;
        }
        PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && !"paper".equalsIgnoreCase(coreMeta.coreSource())) {
            Path coreDat = rootDir.resolve("bin").resolve("core.dat");
            if (Files.isRegularFile(coreDat)) {
                CommandResult uploadRes = runCommand(rootDir, rclone, "copyto",
                        coreDat.toAbsolutePath().toString(),
                        b2Target + "/dist/bin/core.dat",
                        "--s3-no-head", "--s3-no-head-object");
                if (uploadRes.exitCode != 0) {
                    System.err.println("[WARN] Failed to upload custom server core to cloud dist: " + uploadRes.stderr);
                    return false;
                }
            }
        }
        if (writeCloudGeneration(rootDir, rclone, b2Target, 1, host)) {
            writeLocalGeneration(rootDir, 1);
            System.out.println("[Core Pin] Initialized cloud manifest.json (Gen #1) with cluster core metadata.");
            return true;
        }
        return false;
    }

    public static String readCloudMinVersion(Path rootDir, String rclone, String b2Target) {
        return checkCloudGeneration(rootDir, rclone, b2Target).minOrchestratorVersion();
    }

    public static int compareVersions(String v1, String v2) {
        if (v1 == null && v2 == null) return 0;
        if (v1 == null) return -1;
        if (v2 == null) return 1;
        String clean1 = v1.replaceAll("^[vV]", "").trim();
        String clean2 = v2.replaceAll("^[vV]", "").trim();
        String[] parts1 = clean1.split("\\.");
        String[] parts2 = clean2.split("\\.");
        int len = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < len; i++) {
            int n1 = 0;
            int n2 = 0;
            if (i < parts1.length) {
                try { n1 = Integer.parseInt(parts1[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            }
            if (i < parts2.length) {
                try { n2 = Integer.parseInt(parts2[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            }
            if (n1 != n2) {
                return Integer.compare(n1, n2);
            }
        }
        return 0;
    }

    public static int readLocalGeneration(Path rootDir) {
        if (rootDir == null) return 1;
        Path sessionFile = rootDir.resolve(".cluster_session");
        if (Files.exists(sessionFile)) {
            try {
                String json = Files.readString(sessionFile);
                int gen = extractJsonInt(json, "base_generation", -1);
                if (gen > 0) return gen;
            } catch (Exception ignored) {}
        }
        Path manifestFile = rootDir.resolve("manifest.json");
        if (Files.exists(manifestFile)) {
            try {
                String json = Files.readString(manifestFile);
                int gen = extractJsonInt(json, "generation", -1);
                if (gen > 0) {
                    writeLocalGeneration(rootDir, gen);
                    return gen;
                }
            } catch (Exception ignored) {}
        }
        if (!isWorldEmpty(rootDir)) {
            System.err.println("[WARN] Existing world files detected, but local cluster session is uninitialized. Defaulting to base generation #1.");
        }
        return 1;
    }

    public static void writeLocalGeneration(Path rootDir, int gen) {
        if (rootDir == null) return;
        Path sessionFile = rootDir.resolve(".cluster_session");
        Path manifestFile = rootDir.resolve("manifest.json");
        try {
            String json = String.format("{\"base_generation\":%d}", gen);
            Files.writeString(sessionFile, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {}
        // Dual Persistence: Also write local manifest.json so generation memory survives even if sessionFile is removed
        try {
            String mJson = buildManifestJson(rootDir, gen, getHostName());
            Files.writeString(manifestFile, mJson, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {}
    }

    private static final String DEFAULT_STRICT_ALLOW_FILTER = """
# 1. Strictly exclude local secrets, sessions, locks, caches, archives & runtime binaries first
- /config.json
- /\\[template\\]config.json
- /[template]config.json
- /*.template.json
- playit.toml
- *.toml
- .cluster_session
- .emergency_host.json
- .lost_host_recovery.json
- .server_active.lock
- cluster.lock
- session.lock
- **/session.lock
- remote_stop.signal
- ServerLauncher.jar
- ServerLauncher.jar.update
- *.jar
- *.update
- *.tmp
- *.log
- *.zip
- *.tar*
- *.7z
- *.rar
- cohost-files*
- *-cohost-files*
- *.class
- *.exe
- *.lnk
- /backups/**
- /bin/**
- /cache/**
- /logs/**
- /crash-reports/**
- /.paper/**
- /libraries/**
- /versions/**
- /tools/**
- /windows/**
- /mac-linux/**
- /plugins/*playit*
- /plugins/playit-gg/**

# 2. Allow strict sync filter itself before script exclusions
+ /rclone-filter.txt
- *.bat
- *.sh
- *.command
- *.ps1
- rclone-filter.txt

# 3. Allow-list cluster world data, plugins, and server configuration
+ /manifest.json
+ /world/**
+ /world_nether/**
+ /world_the_end/**
+ /world*/**
+ /plugins/**
+ /config/**
+ /server.properties
+ /bukkit.yml
+ /spigot.yml
+ /commands.yml
+ /permissions.yml
+ /help.yml
+ /paper.yml
+ /wepif.yml
+ /admin-dist-filter.txt
+ /ops.json
+ /whitelist.json
+ /banned-players.json
+ /banned-ips.json
+ /usercache.json
+ /eula.txt
+ /server-icon.png

# 4. Default-deny everything else dropped in root or unapproved folders
- *
""";

    private static final Set<String> ALLOWED_FILTER_INCLUDES = Set.of(
            "+ /rclone-filter.txt",
            "+ /manifest.json",
            "+ /world/**",
            "+ /world_nether/**",
            "+ /world_the_end/**",
            "+ /world*/**",
            "+ /plugins/**",
            "+ /config/**",
            "+ /server.properties",
            "+ /bukkit.yml",
            "+ /spigot.yml",
            "+ /commands.yml",
            "+ /permissions.yml",
            "+ /help.yml",
            "+ /paper.yml",
            "+ /wepif.yml",
            "+ /admin-dist-filter.txt",
            "+ /ops.json",
            "+ /whitelist.json",
            "+ /banned-players.json",
            "+ /banned-ips.json",
            "+ /usercache.json",
            "+ /eula.txt",
            "+ /server-icon.png");

    private static final List<String> REQUIRED_FILTER_EXCLUDES = List.of(
            "- /config.json",
            "- /\\[template\\]config.json",
            "- /[template]config.json",
            "- /*.template.json",
            "- playit.toml",
            "- *.toml",
            "- .cluster_session",
            "- .emergency_host.json",
            "- .lost_host_recovery.json",
            "- .server_active.lock",
            "- cluster.lock",
            "- session.lock",
            "- **/session.lock",
            "- remote_stop.signal",
            "- ServerLauncher.jar",
            "- ServerLauncher.jar.update",
            "- *.jar",
            "- *.update",
            "- *.tmp",
            "- *.log",
            "- *.zip",
            "- *.tar*",
            "- *.7z",
            "- *.rar",
            "- cohost-files*",
            "- *-cohost-files*",
            "- *.class",
            "- *.exe",
            "- *.lnk",
            "- /backups/**",
            "- /plugins/*playit*",
            "- /plugins/playit-gg/**");

    private static final Set<String> RETIRED_FILTER_INCLUDES = Set.of(
            "+ /START_SERVER.bat",
            "+ /START_SERVER.command");

    public static boolean ensureFilterIntegrity(Path rootDir) {
        if (rootDir == null) {
            System.err.println("[Filter Guard] Cannot verify sync filter without a workspace path.");
            return false;
        }
        Path filterPath = rootDir.resolve("rclone-filter.txt");
        try {
            if (!Files.exists(filterPath)) {
                writeStrictFilter(filterPath, "Initialized strict default-deny sync allow-list.");
            } else {
                String content = Files.readString(filterPath, StandardCharsets.UTF_8);
                boolean legacyCatchAll = content.lines().map(String::trim).anyMatch("+ /**"::equals);
                if (legacyCatchAll) {
                    writeStrictFilter(filterPath, "Migrated legacy permissive filter to strict default-deny allow-list.");
                } else if (hasOnlyRetiredScriptIncludes(content)) {
                    writeStrictFilter(filterPath, "Migrated retired wrapper rules from strict sync allow-list.");
                } else if (!isStrictSyncFilter(content)) {
                    System.err.println("[Filter Guard] Existing rclone-filter.txt is not a verified strict allow-list. Cloud sync is blocked; replace it with the current template.");
                    return false;
                }
            }

            String verifiedContent = Files.readString(filterPath, StandardCharsets.UTF_8);
            if (!isStrictSyncFilter(verifiedContent)) {
                System.err.println("[Filter Guard] Sync filter read-back did not pass strict allow-list validation. Cloud sync is blocked.");
                return false;
            }
            return true;
        } catch (IOException e) {
            System.err.println("[Filter Guard] Could not create, read, or verify rclone-filter.txt; cloud sync is blocked: " + e.getMessage());
            return false;
        }
    }

    private static boolean hasOnlyRetiredScriptIncludes(String content) {
        boolean hasRetired = content.lines().map(String::trim).anyMatch(RETIRED_FILTER_INCLUDES::contains);
        if (!hasRetired) return false;
        String stripped = String.join("\n", content.lines()
                .filter(line -> !RETIRED_FILTER_INCLUDES.contains(line.trim()))
                .toList());
        return isStrictSyncFilter(stripped);
    }

    private static void writeStrictFilter(Path filterPath, String successMessage) throws IOException {
        Files.writeString(filterPath, DEFAULT_STRICT_ALLOW_FILTER.trim() + "\n", StandardCharsets.UTF_8);
        System.out.println("[Filter Guard] " + successMessage);
    }

    private static boolean isStrictSyncFilter(String content) {
        List<String> rules = content.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.startsWith(";"))
                .toList();
        if (rules.isEmpty() || !"- *".equals(rules.get(rules.size() - 1))) {
            return false;
        }

        int firstInclude = rules.size();
        for (int i = 0; i < rules.size(); i++) {
            String rule = rules.get(i);
            if (rule.startsWith("+ ")) {
                firstInclude = Math.min(firstInclude, i);
                if (!ALLOWED_FILTER_INCLUDES.contains(rule)) return false;
            }
        }
        if (firstInclude == rules.size()) return false;

        for (String requiredExclude : REQUIRED_FILTER_EXCLUDES) {
            int excludeIndex = rules.indexOf(requiredExclude);
            if (excludeIndex < 0 || excludeIndex >= firstInclude) return false;
        }
        return true;
    }

    public record WorldStructureValidationResult(
            boolean valid,
            List<String> issues,
            String detailedMessage
    ) {}

    private static final Set<String> IGNORED_NON_WORLD_ROOT_DIRS = Set.of(
            "backups", "bin", "cache", "logs", "crash-reports", ".paper",
            "libraries", "versions", "tools", "windows", "mac-linux",
            "dist", "plugins", "config", ".git", ".stfolder", ".stversions", ".gradle"
    );

    private static final Set<String> MODDED_OR_UNSYNCED_SPECIAL_DIRS = Set.of(
            "mods", "kubejs", "defaultconfigs", "datapacks"
    );

    private static final Set<String> WORLD_MARKER_FILES = Set.of(
            "level.dat", "level.dat_old", "uid.dat"
    );

    private static final Set<String> WORLD_MARKER_DIRS = Set.of(
            "region", "entities", "poi", "DIM-1", "DIM1", "dimensions",
            "playerdata", "datapacks", "stats", "advancements"
    );

    /**
     * Validates that all detected Minecraft world dimensions, server.properties level-name targets,
     * and modded/root directories inside {@code rootDir} are covered by the active rclone-filter.txt rules.
     * Prevents hosting cleanly when plugins, mods, or server configs create unsyncable world structures.
     */
    public static WorldStructureValidationResult validateWorldStructureForSync(Path rootDir) {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return new WorldStructureValidationResult(false,
                    List.of("Workspace directory does not exist: " + rootDir),
                    "Server workspace directory is invalid. Contact your cluster Admin.");
        }

        List<String> issues = new ArrayList<>();
        if (!ensureFilterIntegrity(rootDir)) {
            issues.add("rclone-filter.txt failed strict allow-list validation (Filter Guard rejected unverified filter rules).");
            return new WorldStructureValidationResult(false, Collections.unmodifiableList(issues),
                    buildStructureValidationMessage(issues));
        }

        List<String> filterRules;
        List<String> distRules = Collections.emptyList();
        try {
            filterRules = parseRcloneFilterRules(rootDir.resolve("rclone-filter.txt"));
            Path distFilter = rootDir.resolve("admin-dist-filter.txt");
            if (Files.isRegularFile(distFilter)) {
                distRules = parseRcloneFilterRules(distFilter);
            }
        } catch (IOException e) {
            issues.add("Could not read rclone-filter.txt: " + e.getMessage());
            return new WorldStructureValidationResult(false, Collections.unmodifiableList(issues),
                    buildStructureValidationMessage(issues));
        }

        // 1. Detect world/dimension artifacts unpacked directly at server root instead of world/
        List<String> rootMarkersFound = new ArrayList<>();
        for (String mf : WORLD_MARKER_FILES) {
            Path p = rootDir.resolve(mf);
            if (Files.isRegularFile(p) && !matchesRcloneRules(mf, filterRules)) {
                rootMarkersFound.add(mf);
            }
        }
        for (String md : WORLD_MARKER_DIRS) {
            Path p = rootDir.resolve(md);
            if (Files.isDirectory(p) && hasAnyEntries(p)) {
                boolean coveredByWorldFilter = matchesRcloneRules(md + "/sample.dat", filterRules);
                if (!coveredByWorldFilter) {
                    if ("datapacks".equals(md)) {
                        issues.add("Root 'datapacks/' directory sits outside 'world/datapacks/' and is excluded by rclone-filter.txt.");
                    } else {
                        rootMarkersFound.add(md + "/");
                    }
                }
            }
        }
        if (!rootMarkersFound.isEmpty()) {
            issues.add("Unpacked world data in server root (" + String.join(", ", rootMarkersFound)
                    + ") instead of inside 'world/'; rclone-filter.txt will NOT sync these files.");
        }

        // 2. Check server.properties level-name target against rclone-filter.txt
        Path propsPath = rootDir.resolve("server.properties");
        if (Files.isRegularFile(propsPath)) {
            try {
                Properties props = loadServerProperties(propsPath);
                String levelName = props.getProperty("level-name", "").trim();
                if (!levelName.isEmpty()) {
                    String normalizedLevel = levelName.replace('\\', '/').replaceAll("^/+|/+$", "");
                    if (!matchesRcloneRules(normalizedLevel + "/level.dat", filterRules)) {
                        issues.add("server.properties sets 'level-name=" + levelName
                                + "', which does not match rclone-filter.txt ('+ /world*/**') and will NOT sync.");
                    }
                }
            } catch (IOException ignored) {}
        }

        // 3. Scan top-level subdirectories for uncovered dimensions (plugins/mods) or modded dirs
        try (var stream = Files.list(rootDir)) {
            List<Path> topDirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path dir : topDirs) {
                String dirName = dir.getFileName().toString();
                String lower = dirName.toLowerCase(Locale.ROOT);
                if (IGNORED_NON_WORLD_ROOT_DIRS.contains(lower)) {
                    continue;
                }
                if (MODDED_OR_UNSYNCED_SPECIAL_DIRS.contains(lower)) {
                    if ("datapacks".equals(lower)) {
                        continue; // Already inspected under root marker check above
                    }
                    if (hasAnyEntries(dir)) {
                        String probe = "mods".equals(lower) ? dirName + "/mod-sample.jar" : dirName + "/sample.cfg";
                        boolean inWorldSync = matchesRcloneRules(probe, filterRules);
                        boolean inDistSync = !distRules.isEmpty() && matchesRcloneRules(probe, distRules);
                        if (!inWorldSync && !inDistSync) {
                            issues.add("Unsupported modded/external directory '" + dirName
                                    + "/' is blocked by default-deny sync filters and will not sync across hosts.");
                        }
                    }
                    continue;
                }

                if (containsWorldOrDimensionArtifacts(dir)) {
                    boolean covered = matchesRcloneRules(dirName + "/level.dat", filterRules)
                            && matchesRcloneRules(dirName + "/region/r.0.0.mca", filterRules);
                    if (!covered) {
                        issues.add("Uncovered world/dimension directory '" + dirName
                                + "/' contains world data outside rclone-filter.txt and will be skipped by cloud sync.");
                    }
                }
            }
        } catch (IOException e) {
            issues.add("Failed to inspect server root directories: " + e.getMessage());
        }

        return new WorldStructureValidationResult(
                issues.isEmpty(),
                Collections.unmodifiableList(issues),
                buildStructureValidationMessage(issues)
        );
    }

    private static boolean containsWorldOrDimensionArtifacts(Path dir) {
        for (String mf : WORLD_MARKER_FILES) {
            if (Files.isRegularFile(dir.resolve(mf))) return true;
        }
        for (String md : WORLD_MARKER_DIRS) {
            if (Files.isDirectory(dir.resolve(md))) return true;
        }
        return false;
    }

    private static boolean hasAnyEntries(Path dir) {
        try (var s = Files.list(dir)) {
            return s.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    private static String buildStructureValidationMessage(List<String> issues) {
        if (issues.isEmpty()) return "Server directory layout matches rclone-filter.txt coverage.";
        StringBuilder sb = new StringBuilder();
        sb.append("Detected directory or dimension structures that are NOT covered by rclone-filter.txt:\n");
        for (String issue : issues) {
            sb.append("  • ").append(issue).append("\n");
        }
        sb.append("\nLaunch was aborted to prevent unsynced world progress or silent data loss.\n")
          .append("Action Required: Contact your cluster Admin before hosting.\n\n")
          .append("How an Admin can resolve this:\n")
          .append("  1. Keep server.properties 'level-name=world' and name plugin multi-worlds starting with 'world_' ")
          .append("(e.g. world_lobby, world_creative), or keep datapack/mod dimensions inside 'world/dimensions/'.\n")
          .append("  2. Note: Manually editing rclone-filter.txt alone with custom '+' rules will be blocked by Filter Guard ")
          .append("unless ServerLauncher ALLOWED_FILTER_INCLUDES + templates/rclone-filter.txt are updated, rebuilt, and pushed via SYNC CONFIGS & PLUGINS.");
        return sb.toString();
    }

    private static List<String> resolveSyncableWorldDirectories(Path rootDir) {
        List<String> dirs = new ArrayList<>();
        if (rootDir == null || !Files.isDirectory(rootDir)) return dirs;
        List<String> rules = Collections.emptyList();
        try {
            Path filterPath = rootDir.resolve("rclone-filter.txt");
            if (Files.isRegularFile(filterPath)) {
                rules = parseRcloneFilterRules(filterPath);
            }
        } catch (IOException ignored) {}

        try (var stream = Files.list(rootDir)) {
            List<Path> candidates = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path candidate : candidates) {
                String name = candidate.getFileName().toString();
                if (name.startsWith("world")) {
                    if (rules.isEmpty() || matchesRcloneRules(name + "/level.dat", rules)) {
                        dirs.add(name);
                    }
                }
            }
        } catch (IOException ignored) {}
        return dirs;
    }

    public static List<String> parseRcloneFilterRules(Path filterFile) throws IOException {
        List<String> rules = new ArrayList<>();
        for (String raw : Files.readAllLines(filterFile, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
            if (line.startsWith("+ ") || line.startsWith("- ")) {
                rules.add(line);
            }
        }
        return rules;
    }

    public static boolean matchesRcloneFilterFile(Path filterFile, String relativePath) throws IOException {
        return matchesRcloneRules(relativePath, parseRcloneFilterRules(filterFile));
    }

    public static boolean matchesRcloneRules(String relPath, List<String> rules) {
        String normalized = relPath.replace('\\', '/').replaceAll("^/+", "");
        String rooted = "/" + normalized;
        String[] segments = normalized.split("/");
        for (String rule : rules) {
            boolean isInclude = rule.startsWith("+ ");
            String pattern = rule.substring(2).trim();
            if (matchesSingleRcloneRule(normalized, rooted, segments, pattern)) {
                return isInclude;
            }
        }
        return true;
    }

    private static boolean matchesSingleRcloneRule(String relPath, String rootedPath, String[] segments, String pattern) {
        if (pattern.startsWith("/")) {
            return compileRcloneGlob(pattern).matcher(rootedPath).matches();
        }
        if (pattern.contains("/")) {
            return compileRcloneGlob(pattern).matcher(relPath).matches();
        }
        Pattern segRegex = compileRcloneGlob(pattern);
        for (String seg : segments) {
            if (segRegex.matcher(seg).matches()) {
                return true;
            }
        }
        return false;
    }

    private static Pattern compileRcloneGlob(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c == '\\' && i + 1 < glob.length()) {
                char next = glob.charAt(i + 1);
                if ("\\.^$|()[]{}+*?".indexOf(next) >= 0) {
                    regex.append('\\');
                }
                regex.append(next);
                i += 2;
            } else if (c == '[') {
                int close = glob.indexOf(']', i + 1);
                if (close > i + 1) {
                    regex.append(glob, i, close + 1);
                    i = close + 1;
                } else {
                    regex.append("\\[");
                    i++;
                }
            } else if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
                        regex.append("(?:.*/)?");
                        i += 3;
                    } else {
                        regex.append(".*");
                        i += 2;
                    }
                } else {
                    regex.append("[^/]*");
                    i++;
                }
            } else if (c == '?') {
                regex.append("[^/]");
                i++;
            } else {
                if ("\\.^$|(){}+]".indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
                i++;
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    public static void triggerIncrementalPush(Path rootDir, String rclone, String b2Target, String bwLimit, BufferedWriter mcStdin) {
        if (isShuttingDown) {
            logRuntimeEvent(rootDir, "INFO", "sync.incremental.skipped", "reason=shutdown_in_progress");
            return;
        }
        if (isEmergencyModeActive(rootDir)) {
            logRuntimeEvent(rootDir, "WARN", "sync.incremental.skipped", "reason=emergency_mode");
            System.err.println("[EMERGENCY MODE] Autosave cloud push skipped.");
            return;
        }
        HostingSession session = currentSession;
        if (session != null) {
            if (session.getState() == SessionState.LOST) {
                logRuntimeEvent(rootDir, "ERROR", "sync.incremental.skipped", "reason=session_lost");
                System.err.println("[STALE-HOST GUARD] Autosave cloud push skipped: Session is permanently LOST.");
                return;
            }
            if (!session.isLeaseValid()) {
                failStopActiveHosting(rootDir, "Lease expired prior to autosave cloud push.");
                return;
            }
        }
        if (hasDivergentMarker(rootDir)) {
            logRuntimeEvent(rootDir, "ERROR", "sync.incremental.skipped", "reason=divergent_world_marker");
            System.err.println("[STALE-HOST GUARD] Autosave cloud push skipped: World is marked divergent.");
            return;
        }

        if (!isPushActive.compareAndSet(false, true)) {
            logRuntimeEvent(rootDir, "INFO", "sync.incremental.skipped", "reason=previous_push_still_running");
            System.out.println("[Autosave] Cloud sync already in flight; skipping overlapping cycle.");
            return;
        }

        appendRuntimeLogEntry(rootDir, "", 1);
        logRuntimeEvent(rootDir, "INFO", "sync.incremental.begin",
                "localGeneration=" + readLocalGeneration(rootDir)
                        + ", bandwidthLimit=" + ((bwLimit != null && !bwLimit.isEmpty()) ? bwLimit : "10M"));
        activeIncrementalPush = CompletableFuture.runAsync(() -> {
            try {
                if (mcStdin != null) {
                    try {
                        synchronized (mcStdin) {
                            mcStdin.write("say [Cluster] Performing cloud checkpoint... A momentary micro-stutter may occur.\n");
                            mcStdin.write("save-off\n");
                            mcStdin.write("save-all flush\n");
                            mcStdin.flush();
                        }
                        System.out.println("[Autosave] Initiated atomic chunk save & disk flush. Settling disk cache...");
                        Thread.sleep(3000);
                    } catch (Exception ignored) {}
                }

                HostingSession pushSession = currentSession;
                if (pushSession != null) {
                    if (pushSession.getState() == SessionState.LOST) {
                        failStopActiveHosting(rootDir, "Session became LOST immediately before incremental upload.");
                        return;
                    }
                    if (!pushSession.isLeaseValid()) {
                        failStopActiveHosting(rootDir, "Lease expired immediately before incremental upload.");
                        return;
                    }
                }
                if (hasDivergentMarker(rootDir)) {
                    failStopActiveHosting(rootDir, "Divergent marker detected immediately before incremental upload.");
                    return;
                }

                String limit = (bwLimit != null && !bwLimit.isEmpty()) ? bwLimit : "10M";
                List<String> worldDimNames = resolveSyncableWorldDirectories(rootDir);
                if (worldDimNames.isEmpty() && Files.exists(rootDir.resolve("world"))) {
                    worldDimNames = List.of("world");
                }
                boolean allOk = true;
                List<String> syncedDims = new ArrayList<>();
                for (String dimName : worldDimNames) {
                    CommandResult r = runCommand(rootDir, rclone, "copy", dimName, b2Target + "/" + dimName,
                            "--exclude", "**/session.lock",
                            "--exclude", "session.lock",
                            "--exclude", "*.tmp",
                            "--exclude", "*.log",
                            "--fast-list", "--use-server-modtime", "--update", "--s3-no-head", "--s3-no-head-object",
                            "--bwlimit", limit);
                    if (r.exitCode == 0) {
                        syncedDims.add(dimName);
                        logRuntimeEvent(rootDir, "INFO", "sync.incremental.dimension.complete",
                                "dimension=" + dimName);
                    } else {
                        allOk = false;
                        logRuntimeEvent(rootDir, "ERROR", "sync.incremental.dimension.failed",
                                "dimension=" + dimName
                                        + ", exitCode=" + r.exitCode
                                        + ", stderr=" + quoteRuntimeLogField(sanitizeRcloneStderrForLog(r.stderr)));
                        System.err.println("[Autosave] Warning: Incremental sync for '" + dimName + "' exited with code " + r.exitCode);
                    }
                }
                if (allOk && !syncedDims.isEmpty()) {
                    logRuntimeEvent(rootDir, "INFO", "sync.incremental.complete",
                            "dimensions=" + String.join(",", syncedDims));
                    System.out.println("[Autosave] Incremental world snapshot synced to Backblaze B2 (" + String.join(", ", syncedDims) + ").");
                } else if (syncedDims.isEmpty() && allOk) {
                    logRuntimeEvent(rootDir, "WARN", "sync.incremental.empty",
                            "reason=no_syncable_world_directories");
                } else {
                    logRuntimeEvent(rootDir, "ERROR", "sync.incremental.incomplete",
                            "successfulDimensions=" + String.join(",", syncedDims));
                }
                appendRuntimeLogEntry(rootDir, "", 1);
            } catch (RuntimeException e) {
                logRuntimeEvent(rootDir, "ERROR", "sync.incremental.exception",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
                appendRuntimeLogEntry(rootDir, "", 1);
                throw e;
            } finally {
                if (mcStdin != null) {
                    try {
                        synchronized (mcStdin) {
                            mcStdin.write("save-on\n");
                            mcStdin.write("say [Cluster] Cloud checkpoint complete! Normal autosaving resumed.\n");
                            mcStdin.flush();
                        }
                    } catch (Exception ignored) {}
                }
                isPushActive.set(false);
            }
        });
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
            Path jarDir = getRunningJarPath().getParent();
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
                Path jarDir = getRunningJarPath().getParent();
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
            CommandResult res = runCommand(5, rootDir, playitBin, "--secret_path", playitToml.toAbsolutePath().toString(), "tunnels", "list");
            if (res.exitCode == 0 && !res.stdout.isEmpty()) {
                String domain = extractJsonString(res.stdout, "assigned_srv");
                if (domain == null || domain.isEmpty()) {
                    domain = extractJsonString(res.stdout, "assigned_domain");
                }
                if (domain != null && !domain.isEmpty()) {
                    return domain;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static String resolveJava25Binary() {
        // 1. Check if current JVM is already Java 25+
        if (Runtime.version().feature() >= 25) {
            return "java";
        }

        boolean isWin = System.getProperty("os.name").toLowerCase().contains("win");
        boolean isMac = System.getProperty("os.name").toLowerCase().contains("mac");

        List<Path> candidatePaths = new ArrayList<>();

        if (isWin) {
            String[] baseDirs = new String[]{
                    "C:\\Program Files\\Eclipse Adoptium",
                    "C:\\Program Files\\Java",
                    "C:\\Program Files\\Microsoft",
                    System.getenv("LOCALAPPDATA") != null ? System.getenv("LOCALAPPDATA") + "\\Programs\\Eclipse Adoptium" : null
            };
            for (String base : baseDirs) {
                if (base == null) continue;
                Path bPath = Paths.get(base);
                if (Files.exists(bPath) && Files.isDirectory(bPath)) {
                    try (var stream = Files.list(bPath)) {
                        stream.filter(Files::isDirectory).forEach(sub -> {
                            String name = sub.getFileName().toString().toLowerCase();
                            if (name.contains("25")) {
                                Path exe = sub.resolve("bin").resolve("java.exe");
                                if (Files.exists(exe)) {
                                    candidatePaths.add(exe);
                                }
                            }
                        });
                    } catch (Exception ignored) {}
                }
            }
        } else if (isMac) {
            Path macJvm = Paths.get("/Library/Java/JavaVirtualMachines");
            if (Files.exists(macJvm)) {
                try (var stream = Files.list(macJvm)) {
                    stream.filter(Files::isDirectory).forEach(sub -> {
                        if (sub.getFileName().toString().contains("25")) {
                            Path bin = sub.resolve("Contents/Home/bin/java");
                            if (Files.exists(bin)) candidatePaths.add(bin);
                        }
                    });
                } catch (Exception ignored) {}
            }
        } else {
            Path linuxJvm = Paths.get("/usr/lib/jvm");
            if (Files.exists(linuxJvm)) {
                try (var stream = Files.list(linuxJvm)) {
                    stream.filter(Files::isDirectory).forEach(sub -> {
                        if (sub.getFileName().toString().contains("25")) {
                            Path bin = sub.resolve("bin/java");
                            if (Files.exists(bin)) candidatePaths.add(bin);
                        }
                    });
                } catch (Exception ignored) {}
            }
        }

        // Test each candidate path
        for (Path p : candidatePaths) {
            if (isJavaVersionAtLeast(p.toAbsolutePath().toString(), 25)) {
                return p.toAbsolutePath().toString();
            }
        }

        // Check if "java" command on PATH is Java 25
        if (isJavaVersionAtLeast("java", 25)) {
            return "java";
        }

        return null;
    }

    public static boolean isJavaVersionAtLeast(String javaCmd, int minFeature) {
        try {
            Process p = new ProcessBuilder(javaCmd, "-version").start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Pattern pat = Pattern.compile("version\\s+\"?([0-9]+)");
                    Matcher m = pat.matcher(line);
                    if (m.find()) {
                        int ver = Integer.parseInt(m.group(1));
                        if (ver >= minFeature) return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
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

    public static void saveServerAddressToConfig(Path rootDir, String address) {
        if (address == null || address.isEmpty()) return;
        try {
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                if (json.contains("\"server_address\"")) {
                    json = json.replaceAll("\"server_address\"\\s*:\\s*\"[^\"]*\"", "\"server_address\": \"" + address + "\"");
                } else {
                    int lastBrace = json.lastIndexOf('}');
                    if (lastBrace != -1) {
                        String prefix = json.substring(0, lastBrace).trim();
                        if (prefix.endsWith(",")) {
                            json = prefix + "\n  \"server_address\": \"" + address + "\"\n}";
                        } else {
                            json = prefix + ",\n  \"server_address\": \"" + address + "\"\n}";
                        }
                    }
                }
                Files.writeString(cfg, json, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            }
        } catch (Exception ignored) {}
    }

    public static boolean publishAdminUpdate(Path rootDir, String rclone, String b2Target) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (!ensureHosterMotdSafeForTransfer(rootDir, "administrative cloud publish")) return false;
            boolean maintenanceLockAcquired = false;
            boolean maintenanceLockReleased = true;
            boolean publishSucceeded = false;
            String maintenanceLockId = null;
            ScheduledExecutorService maintenanceHeartbeat = null;
            try {
                if (currentSession == null) {
                    int staleMin = 12;
                    Path configPath = rootDir != null ? rootDir.resolve("config.json") : null;
                    if (configPath != null && Files.exists(configPath)) {
                        try {
                            staleMin = extractJsonInt(Files.readString(configPath), "stale_timeout_minutes", 12);
                        } catch (IOException e) {
                            System.err.println("[ADMIN PUBLISH] Could not read the lock timeout from config.json: " + e.getMessage());
                            return false;
                        }
                    }
                    staleMin = Math.max(1, staleMin);
                    int heartbeatSeconds = getEffectiveHeartbeatSeconds(staleMin, 30);
                    if (!acquireCloudLock(rootDir, rclone, b2Target, getHostName(), staleMin, heartbeatSeconds)) {
                        System.err.println("[ADMIN PUBLISH] Could not acquire a verified maintenance lock; publish aborted.");
                        return false;
                    }
                    maintenanceLockAcquired = true;
                    maintenanceLockId = getActiveLockId();
                    maintenanceHeartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
                        Thread thread = new Thread(runnable, "admin-publish-lease-heartbeat");
                        thread.setDaemon(true);
                        return thread;
                    });
                    ScheduledExecutorService heartbeatScheduler = maintenanceHeartbeat;
                    heartbeatScheduler.scheduleAtFixedRate(
                            () -> renewHostingLease(rootDir, rclone, b2Target, getHostName()),
                            heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
                }
                publishSucceeded = publishAdminUpdateLocked(rootDir, rclone, b2Target);
            } finally {
                boolean heartbeatStopped = true;
                if (maintenanceHeartbeat != null) {
                    maintenanceHeartbeat.shutdownNow();
                    try {
                        heartbeatStopped = maintenanceHeartbeat.awaitTermination(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        heartbeatStopped = false;
                    }
                }
                if (maintenanceLockAcquired) {
                    HostingSession session = currentSession;
                    if (heartbeatStopped && session != null && session.getState() == SessionState.ACTIVE
                            && session.isLeaseValid()) {
                        maintenanceLockReleased = releaseCloudLock(rootDir, rclone, b2Target, maintenanceLockId);
                        if (maintenanceLockReleased) {
                            clearCurrentSession();
                            clearActiveRuntimeProcesses();
                        } else {
                            System.err.println("[ADMIN PUBLISH] Publish finished, but maintenance lock release could not be verified; the cluster may remain locked until lease expiry.");
                        }
                    } else {
                        System.err.println("[ADMIN PUBLISH] Maintenance lock retained because heartbeat or ownership was not verified.");
                    }
                }
            }
            return publishSucceeded && maintenanceLockReleased;
        }
    }

    private static boolean publishAdminUpdateLocked(Path rootDir, String rclone, String b2Target) {
        HostingSession session = currentSession;
        if (session != null && session.getState() == SessionState.LOST) {
            System.err.println("[STALE-HOST GUARD] Administrative update publish rejected: Hosting session is permanently LOST.");
            return false;
        }
        if (session != null && !session.isLeaseValid()) {
            failStopActiveHosting(rootDir, "Lease expired before administrative update publish.");
            return false;
        }
        if (hasDivergentMarker(rootDir)) {
            System.err.println("[STALE-HOST GUARD] Administrative update publish rejected: world is marked divergent.");
            return false;
        }

        System.out.println("\n========================================================");
        System.out.println("[MC Cluster] Publishing Administrative Update to Cloud...");
        System.out.println("========================================================");

        // Step 1: Validate cloud manifest BEFORE copying any files.
        // A corrupt or missing manifest should abort the publish before mutating dist.
        System.out.println("[1/3] Verifying cloud manifest preconditions...");
        CloudGenerationResult cCheck = checkCloudGeneration(rootDir, rclone, b2Target);
        if (cCheck.status() != CloudGenerationResult.Status.OK && cCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            System.err.println("[ERROR] Cannot publish: failed to verify cloud generation: " + cCheck.detailMessage());
            return false;
        }
        int currentGen = cCheck.generation();
        if (currentGen < 0) {
            System.err.println("[ERROR] Cannot publish: invalid cloud generation (" + currentGen + ") detected. Aborting.");
            return false;
        }

        // Step 2: Synchronize runtime server assets (plugins, custom core.dat if needed, configs, daemons) to b2Target/dist.
        // rclone copy is idempotent; a partial failure here is safe to retry.
        PaperDownloader.CoreMetadata coreMeta = PaperDownloader.resolveEffectiveCoreMetadata(rootDir);
        if (coreMeta != null && !"paper".equalsIgnoreCase(coreMeta.coreSource())) {
            Path coreDat = rootDir.resolve("bin").resolve("core.dat");
            if (Files.isRegularFile(coreDat)) {
                System.out.println("[2/3] Uploading custom server binary (bin/core.dat) to cloud dist channel...");
                CommandResult coreUpload = runCommand(rootDir, rclone, "copyto",
                        coreDat.toAbsolutePath().toString(),
                        b2Target + "/dist/bin/core.dat",
                        "--s3-no-head", "--s3-no-head-object");
                if (coreUpload.exitCode != 0) {
                    System.err.println("[ERROR] Failed to upload custom server binary to B2 dist: " + coreUpload.stderr);
                    return false;
                }
            }
        }
        System.out.println("[2/3] Synchronizing runtime server assets (plugins, configs, daemons) to B2...");
        Path filterPath = rootDir.resolve("admin-dist-filter.txt");
        String[] cmd;
        if (Files.exists(filterPath)) {
            cmd = new String[]{rclone, "copy", ".", b2Target + "/dist", "--filter-from", filterPath.toString(),
                "--fast-list", "--use-server-modtime", "--update", "--s3-no-head"};
        } else {
            cmd = new String[]{rclone, "copy", "plugins", b2Target + "/dist/plugins",
                "--fast-list", "--use-server-modtime", "--update", "--s3-no-head"};
        }
        CommandResult res = runCommand(rootDir, cmd);

        if (res.exitCode != 0) {
            System.err.println("[ERROR] Failed to publish administrative update (rclone copy failed): " + res.stderr);
            System.err.println("[WARN] A partial publish may have occurred. Retry is safe — rclone copy is idempotent.");
            return false;
        }

        if (session != null && session.getState() == SessionState.LOST) {
            System.err.println("[STALE-HOST GUARD] Administrative update copy completed but the session became LOST.");
            return false;
        }
        if (session != null && !session.isLeaseValid()) {
            failStopActiveHosting(rootDir, "Lease expired during administrative update copy.");
            return false;
        }

        CloudGenerationResult postCopyCheck = checkCloudGeneration(rootDir, rclone, b2Target);
        if (postCopyCheck.status() != CloudGenerationResult.Status.OK
                && postCopyCheck.status() != CloudGenerationResult.Status.FRESH_BUCKET) {
            System.err.println("[ERROR] Cannot publish: cloud manifest changed to an invalid state during copy.");
            return false;
        }
        if (postCopyCheck.generation() != currentGen) {
            System.err.printf("[ERROR] Cannot publish: cloud generation changed during copy (was #%d, now #%d). Retry safely.%n",
                    currentGen, postCopyCheck.generation());
            return false;
        }

        // Step 3: Increment and write manifest generation.
        int nextGen = currentGen + 1;
        boolean manifestOk = writeCloudGeneration(rootDir, rclone, b2Target, nextGen, getHostName());
        if (!manifestOk) {
            System.err.println("[ERROR] Administrative update copied, but updating cloud manifest.json failed or timed out.");
            System.err.println("[WARN] Distribution was updated but generation counter was not incremented. Retry the publish to fix.");
            return false;
        }
        System.out.println("[3/3] Enforced orchestrator version v" + APP_VERSION + " in cloud manifest.");
        System.out.println("\n========================================================");
        System.out.println("[SUCCESS] Cluster update published successfully to Backblaze B2!");
        System.out.println("  Cloud channel: " + b2Target + "/dist");
        System.out.println("  World files, save generations, and active locks were untouched.");
        System.out.println("  Next time any hoster launches the cluster, their machine");
        System.out.println("  will silently pull the new core, plugins, configs, and binaries.");
        System.out.println("========================================================\n");
        return true;
    }

    public static void syncAdminDistribution(Path rootDir, String rclone, String b2Target) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (!ensureHosterMotdSafeForTransfer(rootDir, "administrative cloud pull")) return;
            syncAdminDistributionLocked(rootDir, rclone, b2Target);
        }
    }

    private static void syncAdminDistributionLocked(Path rootDir, String rclone, String b2Target) {
        Path filterPath = rootDir.resolve("admin-dist-filter.txt");
        String[] cmd;
        if (Files.exists(filterPath)) {
            cmd = new String[]{rclone, "copy", b2Target + "/dist", ".", "--filter-from", filterPath.toString(), 
                "--fast-list", "--use-server-modtime"};
        } else {
            cmd = new String[]{rclone, "copy", b2Target + "/dist/plugins", "plugins", 
                "--fast-list", "--use-server-modtime"};
        }
        CommandResult res = runCommand(rootDir, cmd);
        if (res.exitCode == 0) {
            System.out.println("[Runtime Sync] Administrative distribution synchronized from B2.");
        } else if (isQuotaExceeded(res)) {
            System.err.println("[QUOTA GUARD] Admin distribution sync halted: Backblaze B2 daily download quota exceeded.");
            purgeTemporaryFiles(rootDir);
        }
    }

    /**
     * Verifies that local bin/core.dat exists and matches the authoritative cluster core pinned in cloud manifest.json.
     * If missing or mismatched (e.g., new co-host without bundled core.dat, or Admin updated Paper/custom JAR),
     * forcibly downloads and SHA-256-verifies the matching JAR into a staging file and atomically replaces bin/core.dat.
     * Fails closed if the pinned core cannot be downloaded or verified.
     */
    public static boolean ensureCoreBinarySynchronized(
            Path rootDir,
            String rclone,
            String b2Target,
            CloudGenerationResult cloudCheck,
            java.util.function.Consumer<String> logger
    ) {
        if (rootDir == null) return false;
        java.util.function.Consumer<String> log = logger != null ? logger : System.out::println;
        Path binDir = rootDir.resolve("bin");
        Path coreDat = binDir.resolve("core.dat");

        if (cloudCheck == null || cloudCheck.status() == CloudGenerationResult.Status.FRESH_BUCKET) {
            if (Files.isRegularFile(coreDat)) return true;
            log.accept("[Core Sync] Server binary missing (bin/core.dat) and cloud manifest has no pinned core yet.");
            return false;
        }

        String expectedSha = cloudCheck.coreSha256() != null ? cloudCheck.coreSha256().trim().toLowerCase(Locale.ROOT) : "";
        String mcVersion = cloudCheck.mcVersion() != null ? cloudCheck.mcVersion().trim() : "";
        int paperBuild = cloudCheck.paperBuild();
        String coreSource = cloudCheck.coreSource() != null ? cloudCheck.coreSource().trim() : "";

        // Legacy manifests created before core pinning carry no core metadata.
        if (expectedSha.isEmpty() && mcVersion.isEmpty() && paperBuild <= 0) {
            if (Files.isRegularFile(coreDat)) {
                return true;
            }
            if (downloadCustomCoreFromCloudDist(rootDir, rclone, b2Target, "", coreSource, mcVersion, paperBuild, log)) {
                return true;
            }
            log.accept("[Core Sync] Server binary missing (bin/core.dat) and cluster manifest has no pinned Paper version.");
            return false;
        }

        try {
            String localSha = Files.isRegularFile(coreDat) ? PaperDownloader.sha256Hex(coreDat) : "";
            if (!expectedSha.isEmpty() && expectedSha.equalsIgnoreCase(localSha)) {
                PaperDownloader.CoreMetadata existingState = PaperDownloader.readCoreState(rootDir);
                if (existingState == null || !expectedSha.equalsIgnoreCase(existingState.coreSha256())) {
                    PaperDownloader.writeCoreState(rootDir, new PaperDownloader.CoreMetadata(
                            !coreSource.isEmpty() ? coreSource : (paperBuild > 0 ? "paper" : "custom"),
                            mcVersion, paperBuild, localSha,
                            DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
                }
                return true;
            }

            if (expectedSha.isEmpty() && Files.isRegularFile(coreDat)) {
                PaperDownloader.CoreMetadata existingState = PaperDownloader.readCoreState(rootDir);
                if (existingState != null && mcVersion.equalsIgnoreCase(existingState.mcVersion())
                        && (paperBuild <= 0 || paperBuild == existingState.paperBuild())) {
                    return true;
                }
            }

            log.accept(Files.isRegularFile(coreDat)
                    ? "[Core Sync] Updating bin/core.dat (local core differs from cluster manifest pin: "
                            + (!mcVersion.isEmpty() ? "MC " + mcVersion + (paperBuild > 0 ? " #" + paperBuild : "") : "SHA mismatch") + ")..."
                    : "[Core Sync] bin/core.dat missing locally; provisioning cluster server core"
                            + (!mcVersion.isEmpty() ? " (MC " + mcVersion + (paperBuild > 0 ? " #" + paperBuild : "") + ")" : "") + "...");

            // 1. Official PaperMC build: download directly from PaperMC Fill v3 API (zero B2 egress!)
            if ("paper".equalsIgnoreCase(coreSource) && !mcVersion.isEmpty()) {
                try {
                    PaperDownloader.downloadPaperBuild(rootDir, mcVersion, paperBuild, expectedSha.isEmpty() ? null : expectedSha, log);
                    String updatedSha = Files.isRegularFile(coreDat) ? PaperDownloader.sha256Hex(coreDat) : "";
                    if (Files.isRegularFile(coreDat) && (expectedSha.isEmpty() || expectedSha.equalsIgnoreCase(updatedSha))) {
                        return true;
                    }
                } catch (Exception paperEx) {
                    log.accept("[Core Sync] PaperMC Fill v3 fetch failed (" + paperEx.getMessage() + "); checking cloud /dist fallback...");
                }
            }

            // 2. Custom JAR (or PaperMC API fallback): fetch from B2 /dist/bin/core.dat and enforce SHA-256 verification
            if (downloadCustomCoreFromCloudDist(rootDir, rclone, b2Target, expectedSha, coreSource, mcVersion, paperBuild, log)) {
                return true;
            }

            log.accept("[Core Sync] FAIL-CLOSED: Unable to acquire or verify authoritative bin/core.dat matching cloud manifest.");
            return false;
        } catch (Exception e) {
            log.accept("[Core Sync] FAIL-CLOSED error during server core synchronization: " + e.getMessage());
            return false;
        }
    }

    private static boolean downloadCustomCoreFromCloudDist(
            Path rootDir,
            String rclone,
            String b2Target,
            String expectedSha,
            String coreSource,
            String mcVersion,
            int paperBuild,
            java.util.function.Consumer<String> log
    ) {
        if (rclone == null || b2Target == null || b2Target.isBlank()) return false;
        // Zero-Class-B listing check before attempting copyto
        CommandResult lsRes = runCommand(15, rootDir, rclone, "lsf", b2Target + "/dist/bin", "--files-only", "--include", "/core.dat", "--retries", "1");
        if (lsRes.exitCode != 0 || lsRes.stdout == null || !lsRes.stdout.contains("core.dat")) {
            return false;
        }

        Path binDir = rootDir.resolve("bin");
        Path coreDat = binDir.resolve("core.dat");
        Path tempCore = binDir.resolve("core.dat.sync." + UUID.randomUUID().toString().substring(0, 8) + ".tmp");
        try {
            Files.createDirectories(binDir);
            log.accept("[Core Sync] Pulling server core binary from cloud dist channel (/dist/bin/core.dat)...");
            CommandResult copyRes = runCommand(rootDir, rclone, "copyto",
                    b2Target + "/dist/bin/core.dat",
                    tempCore.toAbsolutePath().toString(),
                    "--use-server-modtime");
            if (copyRes.exitCode != 0 || !Files.isRegularFile(tempCore)) {
                log.accept("[Core Sync] Cloud dist core download failed (exit " + copyRes.exitCode + ").");
                return false;
            }

            String downloadedSha = PaperDownloader.sha256Hex(tempCore);
            if (expectedSha != null && !expectedSha.isEmpty() && !expectedSha.equalsIgnoreCase(downloadedSha)) {
                log.accept("[Core Sync] INTEGRITY ERROR: Downloaded cloud dist core.dat SHA-256 (" + downloadedSha
                        + ") does not match manifest pin (" + expectedSha + ")!");
                return false;
            }

            PaperDownloader.CoreMetadata syncedMeta = new PaperDownloader.CoreMetadata(
                    !coreSource.isEmpty() ? coreSource : "custom",
                    mcVersion != null ? mcVersion : "",
                    paperBuild,
                    downloadedSha,
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
            PaperDownloader.commitCoreBinaryAndState(rootDir, tempCore, coreDat, syncedMeta);
            log.accept("[Core Sync] Synchronized bin/core.dat from cloud dist channel [SHA-256 verified].");
            return true;
        } catch (Exception e) {
            log.accept("[Core Sync] Error installing cloud dist core.dat: " + e.getMessage());
            return false;
        } finally {
            try { Files.deleteIfExists(tempCore); } catch (Exception ignored) {}
        }
    }

    public static void pushLauncherToB2(Path rootDir, String rclone, String b2Target) {
        System.out.println("[INFO] Software distribution is managed via GitHub Releases.");
        System.out.println("Admins and co-hosts update via: https://github.com/WwFour13/mc-cluster-orchestrator/releases");
    }

    public static boolean checkLauncherUpdate(Path rootDir, String rclone, String b2Target) {
        return false;
    }

    public static boolean isSameContent(Path p1, Path p2) {
        try {
            if (Files.size(p1) != Files.size(p2)) return false;
            return Arrays.equals(Files.readAllBytes(p1), Files.readAllBytes(p2));
        } catch (Exception e) {
            return false;
        }
    }

    public static String findRclone(Path rootDir) {
        boolean isWindows = "windows".equals(ToolDownloader.normalizeOs(null));
        Path localBin = rootDir.resolve("bin").resolve(isWindows ? "rclone.exe" : "rclone");
        if (ToolDownloader.isUsableBinary(localBin, null)) {
            return localBin.toAbsolutePath().toString();
        }
        Path jarBin = getRunningJarPath().getParent().resolve("bin").resolve(isWindows ? "rclone.exe" : "rclone");
        if (ToolDownloader.isUsableBinary(jarBin, null)) {
            return jarBin.toAbsolutePath().toString();
        }
        String cmd = isWindows ? "where" : "which";
        try {
            Process p = new ProcessBuilder(cmd, "rclone").start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                if (line != null && !line.trim().isEmpty()
                        && ToolDownloader.isUsableBinary(Paths.get(line.trim()), null)) {
                    return line.trim();
                }
            }
        } catch (Exception ignored) {}
        return isWindows ? "rclone.exe" : "rclone";
    }

    public static final ConcurrentHashMap<String, String> RCLONE_ENV = new ConcurrentHashMap<>();

    public static String getB2Remote(String bucket, String keyId, String appKey) {
        return getB2Remote(bucket, keyId, appKey, null);
    }

    public static String getB2Remote(String bucket, String keyId, String appKey, String endpoint) {
        if (bucket == null || bucket.trim().isEmpty()) return "";
        bucket = bucket.trim();
        if (keyId != null) keyId = keyId.trim().replaceAll("[^a-zA-Z0-9]", "");
        if (appKey != null) appKey = appKey.trim();
        if (endpoint != null) endpoint = endpoint.trim();

        String s3Endpoint = (endpoint != null && !endpoint.isEmpty()) ? endpoint : null;
        if (s3Endpoint == null && keyId != null && keyId.length() >= 3 && keyId.matches("^00[0-9].*")) {
            String cluster = keyId.substring(0, 3);
            String region = "us-west-";
            if (cluster.equals("005")) region = "us-east-";
            else if (cluster.equals("003")) region = "eu-central-";
            s3Endpoint = "s3." + region + cluster + ".backblazeb2.com";
        }

        if (s3Endpoint != null && keyId != null && !keyId.isEmpty() && appKey != null && !appKey.isEmpty()) {
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_TYPE", "s3");
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_PROVIDER", "Other");
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_ENDPOINT", s3Endpoint);
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_ACCESS_KEY_ID", keyId);
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_SECRET_ACCESS_KEY", appKey);
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_NO_CHECK_BUCKET", "true");
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_NO_HEAD", "true");

            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_TYPE", "b2");
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_ACCOUNT", keyId);
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_KEY", appKey);

            return "CLUSTER:" + bucket + "/server";
        }

        if (keyId != null && !keyId.isEmpty() && appKey != null && !appKey.isEmpty()) {
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_TYPE", "b2");
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_ACCOUNT", keyId);
            RCLONE_ENV.put("RCLONE_CONFIG_CLUSTER_B2_KEY", appKey);
            return "CLUSTER_B2:" + bucket + "/server";
        }

        return "";
    }

    public static CommandResult purgeDeadRevisions(Path rootDir, String rclone, String b2Target) {
        if (b2Target == null || b2Target.isEmpty()) {
            System.err.println("[B2 Maintenance] Aborted: No Backblaze B2 target configured.");
            return new CommandResult(1, "", "No B2 target configured.");
        }
        System.out.println("[B2 Maintenance] Purging hidden chunk revisions & dead file versions...");
        System.out.println("  (Latest save state and active world remain 100% untouched)");
        // Ensure version purge executes against native B2: rclone S3 cleanup only clears incomplete
        // multipart uploads, whereas native B2 cleanup actively purges hidden/superseded file revisions.
        String nativeTarget = convertToNativeB2Target(b2Target);
        CommandResult res = runCommand(rootDir, rclone, "cleanup", nativeTarget);
        if (res.exitCode == 0) {
            System.out.println("[B2 Maintenance] Cloud bucket storage cleaned successfully. Dead revisions purged.");
        } else {
            System.err.println("[B2 Maintenance] Cleanup notice: " + res.stderr);
        }
        return res;
    }

    public static String convertToNativeB2Target(String b2Target) {
        if (b2Target == null) return null;
        if (b2Target.startsWith("CLUSTER:")) {
            return "CLUSTER_B2:" + b2Target.substring("CLUSTER:".length());
        }
        if (b2Target.startsWith(":b2,")) return b2Target;
        if (b2Target.startsWith(":s3,")) {
            int lastColon = b2Target.lastIndexOf(':');
            if (lastColon > 0) {
                String bucketPath = b2Target.substring(lastColon + 1);
                String options = b2Target.substring(4, lastColon);
                String keyId = "";
                String appKey = "";
                for (String part : options.split(",")) {
                    if (part.startsWith("access_key_id=")) {
                        keyId = part.substring("access_key_id=".length());
                    } else if (part.startsWith("secret_access_key=")) {
                        appKey = part.substring("secret_access_key=".length());
                    }
                }
                if (!keyId.isEmpty() && !appKey.isEmpty()) {
                    return String.format(":b2,account=\"%s\",key=\"%s\":%s", keyId, appKey, bucketPath);
                }
            }
        }
        return b2Target;
    }

    public static CommandResult runCommand(Path workingDir, String... command) {
        return runCommand(0, workingDir, command);
    }

    public static CommandResult runCommand(long timeoutSeconds, Path workingDir, String... command) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDir != null) pb.directory(workingDir.toFile());
            if (!RCLONE_ENV.isEmpty()) {
                pb.environment().putAll(RCLONE_ENV);
            }
            p = pb.start();
            activeRcloneProcesses.add(p);
            final Process trackedProcess = p;
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            Thread outThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stdout.append(l).append("\n");
                } catch (IOException ignored) {}
            });
            Thread errThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getErrorStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stderr.append(l).append("\n");
                } catch (IOException ignored) {}
            });
            outThread.start();
            errThread.start();
            if (timeoutSeconds > 0) {
                boolean finished = p.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    outThread.interrupt();
                    errThread.interrupt();
                    return new CommandResult(-1, stdout.toString().trim(), "Command timed out after " + timeoutSeconds + "s");
                }
            } else {
                p.waitFor();
            }
            outThread.join(3000);
            errThread.join(3000);
            return new CommandResult(p.exitValue(), stdout.toString().trim(), stderr.toString().trim());
        } catch (Exception e) {
            return new CommandResult(-1, "", e.getMessage());
        } finally {
            if (p != null) {
                activeRcloneProcesses.remove(p);
            }
        }
    }

    public static CommandResult runCommandWithInput(String input, Path workingDir, String... command) {
        return runCommandWithInput(0, input, workingDir, command);
    }

    public static CommandResult runCommandWithInput(long timeoutSeconds, String input, Path workingDir, String... command) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDir != null) pb.directory(workingDir.toFile());
            if (!RCLONE_ENV.isEmpty()) {
                pb.environment().putAll(RCLONE_ENV);
            }
            p = pb.start();
            activeRcloneProcesses.add(p);
            final Process trackedProcess = p;
            if (input != null) {
                try (OutputStream os = p.getOutputStream()) {
                    os.write(input.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            }
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            Thread outThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stdout.append(l).append("\n");
                } catch (IOException ignored) {}
            });
            Thread errThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getErrorStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stderr.append(l).append("\n");
                } catch (IOException ignored) {}
            });
            outThread.start();
            errThread.start();
            if (timeoutSeconds > 0) {
                boolean finished = p.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    outThread.interrupt();
                    errThread.interrupt();
                    return new CommandResult(-1, stdout.toString().trim(), "Command timed out after " + timeoutSeconds + "s");
                }
            } else {
                p.waitFor();
            }
            outThread.join(3000);
            errThread.join(3000);
            return new CommandResult(p.exitValue(), stdout.toString().trim(), stderr.toString().trim());
        } catch (Exception e) {
            return new CommandResult(-1, "", e.getMessage());
        } finally {
            if (p != null) {
                activeRcloneProcesses.remove(p);
            }
        }
    }

    public static boolean isPortAvailable(int port) {
        try (ServerSocket ss = new ServerSocket(port)) {
            ss.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static String getHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return System.getenv().getOrDefault("COMPUTERNAME", "UnknownHost");
        }
    }

    public static void writeLockFile(Path path, String host) throws IOException {
        String json = String.format("{\"host\":\"%s\",\"timestamp\":\"%s\"}",
                host, DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        Files.writeString(path, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    public static class PingResult {
        public final boolean isOnline;
        public final int onlinePlayers;
        public final int maxPlayers;
        public final String motd;
        public final String version;
        public final long latencyMs;
        public final List<String> playerSample;

        public PingResult(boolean isOnline, int onlinePlayers, int maxPlayers, String motd, String version, long latencyMs, List<String> playerSample) {
            this.isOnline = isOnline;
            this.onlinePlayers = onlinePlayers;
            this.maxPlayers = maxPlayers;
            this.motd = motd;
            this.version = version;
            this.latencyMs = latencyMs;
            this.playerSample = playerSample != null ? Collections.unmodifiableList(playerSample) : Collections.emptyList();
        }

        public PingResult(boolean isOnline, int onlinePlayers, int maxPlayers, String motd, String version) {
            this(isOnline, onlinePlayers, maxPlayers, motd, version, -1, Collections.emptyList());
        }

        public static PingResult offline() {
            return new PingResult(false, 0, 0, "", "", -1, Collections.emptyList());
        }
    }

    public static List<String> extractPlayerSample(String json) {
        List<String> players = new ArrayList<>();
        if (json == null || json.isEmpty()) return players;
        int sampleIdx = json.indexOf("\"sample\"");
        if (sampleIdx != -1) {
            int startBracket = json.indexOf('[', sampleIdx);
            int endBracket = json.indexOf(']', startBracket);
            if (startBracket != -1 && endBracket != -1 && endBracket > startBracket) {
                String sampleArray = json.substring(startBracket, endBracket + 1);
                Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(sampleArray);
                while (m.find()) {
                    String name = m.group(1).trim();
                    if (!name.isEmpty() && !players.contains(name)) {
                        players.add(name);
                    }
                }
            }
        }
        return players;
    }

    public static PingResult pingMinecraftServer(String fullAddress) {
        if (fullAddress == null || fullAddress.isBlank()) return PingResult.offline();
        String host = fullAddress.trim();
        int port = 25565;
        if (host.contains(":")) {
            String[] parts = host.split(":");
            host = parts[0].trim();
            try {
                port = Integer.parseInt(parts[1].trim());
            } catch (Exception ignored) {}
        } else {
            // DNS SRV resolution for Minecraft endpoints without explicit port (PlayIt or custom SRV domains)
            try {
                java.util.Hashtable<String, String> env = new java.util.Hashtable<>();
                env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
                javax.naming.directory.DirContext ctx = new javax.naming.directory.InitialDirContext(env);
                javax.naming.directory.Attributes attrs = ctx.getAttributes("_minecraft._tcp." + host, new String[]{"SRV"});
                javax.naming.directory.Attribute attr = attrs.get("SRV");
                if (attr != null && attr.get() != null) {
                    String[] parts = ((String) attr.get()).split("\\s+");
                    if (parts.length >= 4) {
                        port = Integer.parseInt(parts[2]);
                        String srvTarget = parts[3];
                        if (srvTarget.endsWith(".")) srvTarget = srvTarget.substring(0, srvTarget.length() - 1);
                        if (!srvTarget.isBlank()) host = srvTarget;
                    }
                }
            } catch (Exception ignored) {}
        }

        long startTime = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2500);
            socket.setSoTimeout(2500);

            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            // Handshake packet
            ByteArrayOutputStream handshake = new ByteArrayOutputStream();
            handshake.write(0x00); // packet id
            handshake.write(0x00); // protocol version varint (0)
            byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
            writeVarInt(handshake, hostBytes.length);
            handshake.write(hostBytes);
            handshake.write((port >> 8) & 0xFF);
            handshake.write(port & 0xFF);
            handshake.write(0x01); // next state: status

            byte[] handshakeBytes = handshake.toByteArray();
            writeVarInt(out, handshakeBytes.length);
            out.write(handshakeBytes);

            // Status request packet
            out.write(0x01); // packet length
            out.write(0x00); // packet id
            out.flush();

            // Read response
            readVarInt(in); // packet length
            readVarInt(in); // packet id
            int jsonLength = readVarInt(in);

            byte[] jsonBytes = in.readNBytes(jsonLength);
            long latencyMs = Math.max(1, System.currentTimeMillis() - startTime);
            String json = new String(jsonBytes, StandardCharsets.UTF_8);

            int online = extractJsonInt(json, "online", 0);
            int max = extractJsonInt(json, "max", 20);
            String motd = extractJsonString(json, "description");
            if (motd.isEmpty()) motd = extractJsonString(json, "text");
            String version = extractJsonString(json, "name");
            List<String> playerSample = extractPlayerSample(json);

            return new PingResult(true, online, max, motd, version, latencyMs, playerSample);
        } catch (Exception e) {
            return PingResult.offline();
        }
    }

    private static void awaitLocalServerReadyAndRestoreHosterMotd(Process mcProcess, Path rootDir)
            throws InterruptedException {
        int port = 25565;
        if (rootDir != null) {
            try {
                Properties properties = loadServerProperties(rootDir.resolve("server.properties"));
                String portStr = properties.getProperty("server-port");
                if (portStr != null && !portStr.trim().isEmpty()) {
                    int parsed = Integer.parseInt(portStr.trim());
                    if (parsed > 0 && parsed <= 65535) {
                        port = parsed;
                    }
                }
            } catch (Exception ignored) {}
        }
        String targetAddr = "127.0.0.1:" + port;

        while (mcProcess.isAlive()) {
            if (pingMinecraftServer(targetAddr).isOnline) {
                try {
                    restoreHosterMotdAfterServerReady(rootDir);
                    System.out.println("[HOSTER MOTD] Server loaded the host-specific MOTD; original server.properties restored locally.");
                    return;
                } catch (IOException e) {
                    System.err.println("[HOSTER MOTD GUARD] Could not restore server.properties yet: " + e.getMessage());
                }
            }
            Thread.sleep(1000);
        }
    }

    private static void writeVarInt(OutputStream out, int value) throws IOException {
        while ((value & 0xFFFFFF80) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value & 0x7F);
    }

    private static int readVarInt(InputStream in) throws IOException {
        int numRead = 0;
        int result = 0;
        int read;
        do {
            read = in.read();
            if (read == -1) throw new EOFException();
            int value = (read & 0x7F);
            result |= (value << (7 * numRead));
            numRead++;
            if (numRead > 5) throw new RuntimeException("VarInt too big");
        } while ((read & 0x80) != 0);
        return result;
    }

    public static String getTailscaleIp() {
        try {
            Process process = new ProcessBuilder("tailscale", "ip", "-4").start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                return line != null ? line.trim() : null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    public static void updateDuckDns(String domain, String token, String ip) {
        try {
            System.out.printf("[DNS] Updating DuckDNS records (%s.duckdns.org -> %s)...%n", domain, ip);
            String url = String.format("https://www.duckdns.org/update?domains=%s&token=%s&ip=%s", domain, token, ip);
            HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url)).GET().build();
            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if ("OK".equalsIgnoreCase(resp.body().trim())) {
                System.out.println("[DNS] Record synchronization verified.");
            } else {
                System.err.println("[DNS] Upstream DuckDNS rejection: " + resp.body());
            }
        } catch (Exception e) {
            System.err.println("[DNS] Network failure during DNS propagation: " + e.getMessage());
        }
    }

    public static String extractJsonString(String json, String key) {
        if (json == null || json.isEmpty()) return "";
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
            return m.find() ? m.group(1).trim() : "";
        }
        return obj.findString(key, "");
    }

    public static boolean extractJsonBoolean(String json, String key, boolean def) {
        if (json == null || json.isEmpty()) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE).matcher(json);
            return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
        }
        return obj.findBoolean(key, def);
    }

    public static int extractJsonInt(String json, String key, int def) {
        if (json == null || json.isEmpty()) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9]+)").matcher(json);
            return m.find() ? Integer.parseInt(m.group(1)) : def;
        }
        return obj.findInt(key, def);
    }

    public static long extractJsonLong(String json, String key, long def) {
        if (json == null || json.isEmpty()) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9]+)").matcher(json);
            return m.find() ? Long.parseLong(m.group(1)) : def;
        }
        return obj.findLong(key, def);
    }

    public static boolean isQuotaExceeded(CommandResult res) {
        if (res == null) return false;
        String combined = ((res.stdout != null ? res.stdout : "") + " " + (res.stderr != null ? res.stderr : "")).toLowerCase();
        return combined.contains("download_cap_exceeded")
                || combined.contains("transaction_cap_exceeded")
                || (combined.contains("403") && combined.contains("cap"));
    }

    public static void purgeTemporaryFiles(Path rootDir) {
        try {
            Files.walk(rootDir, 2)
                    .filter(p -> p.toString().endsWith(".tmp") || p.getFileName().toString().startsWith(".rclone-tmp"))
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
        } catch (Exception ignored) {}
    }

    public static String getTimeUntilUtcMidnightFormatted() {
        ZonedDateTime nowUtc = ZonedDateTime.now(ZoneOffset.UTC);
        ZonedDateTime midnightUtc = nowUtc.toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC);
        Duration diff = Duration.between(nowUtc, midnightUtc);
        long hours = diff.toHours();
        long minutes = diff.toMinutesPart();
        return String.format("%d hours, %d minutes", hours, minutes);
    }

    public static boolean isEmergencyModeActive(Path rootDir) {
        if (rootDir == null) return false;
        Path p = rootDir.resolve(".emergency_host.json");
        if (!Files.exists(p)) return false;
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(Files.readString(p));
            if (!marker.has("host") || !marker.has("local_generation")
                    || marker.getString("host").trim().isEmpty()) {
                return false;
            }
            marker.getStrictInt("local_generation");
            return true;
        } catch (Exception e) {
            System.err.println("[EMERGENCY MODE] Ignoring invalid workspace marker: " + e.getMessage());
            return false;
        }
    }

    public static boolean activateEmergencyMode(Path rootDir, String host, int localGen, String reason, String lockId) {
        if (rootDir == null || lockId == null || lockId.trim().isEmpty()) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.mode.activate.failed",
                    "reason=missing_workspace_or_lock_id");
            System.err.println("[EMERGENCY MODE] Cannot activate without a workspace and verified cloud reservation.");
            return false;
        }
        Instant now = Instant.now();
        Instant quotaResetAt = null;
        try {
            if (lastEmergencyReservationResetAt != null) {
                quotaResetAt = Instant.parse(lastEmergencyReservationResetAt);
            }
        } catch (Exception ignored) {}
        if (quotaResetAt == null) {
            quotaResetAt = now.atZone(ZoneOffset.UTC).toLocalDate()
                    .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        String emergencyHost = host != null && !host.trim().isEmpty() ? host.trim() : getHostName();
        if (emergencyHost == null || emergencyHost.trim().isEmpty()) {
            emergencyHost = "UnknownHost";
        }
        String json = String.format("{\"host\":\"%s\",\"local_generation\":%d,\"lock_id\":\"%s\",\"activated_at\":\"%s\",\"quota_reset_at\":\"%s\",\"reason\":\"%s\"}",
                escapeJsonString(emergencyHost), localGen, escapeJsonString(lockId),
                DateTimeFormatter.ISO_INSTANT.format(now), DateTimeFormatter.ISO_INSTANT.format(quotaResetAt),
                escapeJsonString(reason != null ? reason : "QUOTA_EXCEEDED"));
        try {
            Files.createDirectories(rootDir);
            Files.writeString(rootDir.resolve(".emergency_host.json"), json);
            activeLockId = lockId;
            currentSession = null;
            logRuntimeEvent(rootDir, "WARN", "emergency.mode.activated",
                    "host=" + sanitizeRuntimeLogValue(emergencyHost)
                            + ", localGeneration=" + localGen
                            + ", lockId=" + shortLockId(lockId)
                            + ", quotaResetAt=" + DateTimeFormatter.ISO_INSTANT.format(quotaResetAt)
                            + ", reason=" + sanitizeRuntimeLogValue(reason != null ? reason : "QUOTA_EXCEEDED"));
            System.out.println("[EMERGENCY MODE] Activated with a persistent cloud reservation. It remains until a verified final push and release.");
            return true;
        } catch (IOException e) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.mode.activate.failed",
                    "reason=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.err.println("[WARN] Failed to write .emergency_host.json: " + e.getMessage());
            return false;
        }
    }

    public static boolean verifyEmergencyCloudLock(Path rootDir, String rclone, String b2Target) {
        if (!isEmergencyModeActive(rootDir)) {
            logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                    "verified=false, reason=no_local_emergency_marker");
            return false;
        }
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(Files.readString(rootDir.resolve(".emergency_host.json")));
            if (!marker.has("lock_id") || marker.getString("lock_id").trim().isEmpty()) {
                logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                        "verified=false, reason=missing_marker_lock_id");
                System.err.println("[EMERGENCY RESERVATION] Local marker lacks the reservation lock ID.");
                return false;
            }
            String markerHost = marker.getString("host");
            String markerLockId = marker.getString("lock_id");
            CommandResult lockRes = readCloudLock(rootDir, rclone, b2Target);
            if (lockRes.exitCode != 0 || lockRes.stdout == null || lockRes.stdout.trim().isEmpty()) {
                logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                        "verified=false, reason=cloud_read_failed, exitCode=" + lockRes.exitCode()
                                + ", markerHost=" + sanitizeRuntimeLogValue(markerHost)
                                + ", markerLockId=" + shortLockId(markerLockId));
                System.err.println("[EMERGENCY RESERVATION] Could not read back the persistent cloud lock.");
                return false;
            }
            MiniJson.JsonObject cloudLock = MiniJson.parseObjectStrict(lockRes.stdout);
            if (!cloudLock.has("lock_id") || !cloudLock.has("host") || !cloudLock.has("released")
                    || !cloudLock.has("emergency") || !cloudLock.has("quota_reset_at")
                    || cloudLock.getStrictBoolean("released")
                    || !cloudLock.getStrictBoolean("emergency")
                    || !markerLockId.equals(cloudLock.getString("lock_id"))
                    || !markerHost.equals(cloudLock.getString("host"))
                    || !marker.getString("quota_reset_at").equals(cloudLock.getString("quota_reset_at"))) {
                logRuntimeEvent(rootDir, "WARN", "emergency.lock.verify",
                        "verified=false, reason=cloud_reservation_mismatch"
                                + ", markerHost=" + sanitizeRuntimeLogValue(markerHost)
                                + ", cloudHost=" + sanitizeRuntimeLogValue(cloudLock.getString("host"))
                                + ", markerLockId=" + shortLockId(markerLockId)
                                + ", cloudLockId=" + shortLockId(cloudLock.getString("lock_id")));
                System.err.println("[EMERGENCY RESERVATION] Cloud reservation does not match this host's local marker.");
                return false;
            }
            activeLockId = markerLockId;
            currentSession = null;
            logRuntimeEvent(rootDir, "INFO", "emergency.lock.verify",
                    "verified=true, host=" + sanitizeRuntimeLogValue(markerHost)
                            + ", lockId=" + shortLockId(markerLockId));
            return true;
        } catch (Exception e) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.lock.verify",
                    "verified=false, reason=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.err.println("[EMERGENCY RESERVATION] Could not verify persistent cloud lock: " + e.getMessage());
            return false;
        }
    }

    public static boolean isEmergencyCloudReservationReachable(Path rootDir, String rclone, String b2Target) {
        if (!isEmergencyModeActive(rootDir)) return false;
        try {
            MiniJson.JsonObject marker = MiniJson.parseObjectStrict(
                    Files.readString(rootDir.resolve(".emergency_host.json")));
            CommandResult lockRes = readCloudLock(rootDir, rclone, b2Target);
            if (lockRes.exitCode() != 0 || lockRes.stdout() == null || lockRes.stdout().isBlank()) {
                return false;
            }
            MiniJson.JsonObject cloudLock = MiniJson.parseObjectStrict(lockRes.stdout());
            return marker.has("lock_id") && marker.has("host") && marker.has("quota_reset_at")
                    && cloudLock.has("lock_id") && cloudLock.has("host") && cloudLock.has("released")
                    && cloudLock.has("emergency") && cloudLock.has("quota_reset_at")
                    && !cloudLock.getStrictBoolean("released")
                    && cloudLock.getStrictBoolean("emergency")
                    && marker.getString("lock_id").equals(cloudLock.getString("lock_id"))
                    && marker.getString("host").equals(cloudLock.getString("host"))
                    && marker.getString("quota_reset_at").equals(cloudLock.getString("quota_reset_at"));
        } catch (Exception e) {
            return false;
        }
    }

    public static String getEmergencyQuotaResetInstructions(Path rootDir) {
        Instant resetAt = null;
        if (rootDir != null) {
            Path markerPath = rootDir.resolve(".emergency_host.json");
            if (Files.exists(markerPath)) {
                try {
                    MiniJson.JsonObject marker = MiniJson.parseObjectStrict(Files.readString(markerPath));
                    if (marker.has("quota_reset_at")) {
                        resetAt = Instant.parse(marker.getString("quota_reset_at"));
                    }
                } catch (Exception e) {
                    System.err.println("[EMERGENCY MODE] Could not read recorded quota reset time: " + e.getMessage());
                }
            }
            if (resetAt == null && lastEmergencyReservationResetAt != null) {
                try {
                    resetAt = Instant.parse(lastEmergencyReservationResetAt);
                } catch (Exception ignored) {}
            }
        }
        if (resetAt == null) {
            resetAt = Instant.now().atZone(ZoneOffset.UTC).toLocalDate()
                    .plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        }

        String gmtDate = DateTimeFormatter.ofPattern("EEEE, MMMM d, uuuu", Locale.UK)
                .withZone(ZoneOffset.UTC).format(resetAt);
        String localDateTime = DateTimeFormatter.ofPattern("EEEE, MMMM d 'at' h:mm a z", Locale.getDefault())
                .withZone(ZoneId.systemDefault()).format(resetAt);
        if (Instant.now().isBefore(resetAt)) {
            return "The quota resets at 00:00 GMT on " + gmtDate + " (your local time: " + localDateTime + ").";
        }
        return "The 00:00 GMT quota reset on " + gmtDate + " (your local time: " + localDateTime + ") has passed; retry the final push now.";
    }

    public static boolean clearEmergencyMode(Path rootDir) {
        if (rootDir == null) return false;
        Path markerPath = rootDir.resolve(".emergency_host.json");
        boolean existed = Files.exists(markerPath);
        try {
            Files.deleteIfExists(markerPath);
            boolean cleared = !Files.exists(markerPath);
            if (existed && cleared) {
                logRuntimeEvent(rootDir, "INFO", "emergency.mode.cleared", "marker=.emergency_host.json");
            }
            return cleared;
        } catch (IOException e) {
            logRuntimeEvent(rootDir, "ERROR", "emergency.mode.clear.failed",
                    "reason=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            System.err.println("[EMERGENCY MODE] Could not remove the local emergency marker: " + e.getMessage());
        }
        return false;
    }

    public static boolean isWorldEmpty(Path rootDir) {
        Path worldDir = rootDir.resolve("world");
        if (!Files.exists(worldDir)) return true;

        // 1. Check standard Spigot/Paper region folder
        Path regionDir = worldDir.resolve("region");
        if (Files.exists(regionDir)) {
            try (var stream = Files.list(regionDir)) {
                if (stream.anyMatch(p -> p.getFileName().toString().endsWith(".mca"))) {
                    return false;
                }
            } catch (Exception ignored) {}
        }

        // 2. Check modern multi-dimension overworld region folder
        Path dimRegionDir = worldDir.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region");
        if (Files.exists(dimRegionDir)) {
            try (var stream = Files.list(dimRegionDir)) {
                if (stream.anyMatch(p -> p.getFileName().toString().endsWith(".mca"))) {
                    return false;
                }
            } catch (Exception ignored) {}
        }

        // 3. Check level.dat as primary indicator of a valid world save
        if (Files.exists(worldDir.resolve("level.dat"))) {
            return false;
        }

        return true;
    }

    public static boolean isHostingSessionValidForLaunch(Path rootDir) {
        HostingSession session = currentSession;
        if (session != null) {
            if (session.getState() == SessionState.LOST) {
                failStopActiveHosting(rootDir, "Hosting lease was already lost before Minecraft process launch.");
                return false;
            }
            if (!session.isLeaseValid()) {
                failStopActiveHosting(rootDir, "Lease expired before Minecraft process launch.");
                return false;
            }
        }
        return !hasDivergentMarker(rootDir);
    }

    public static double estimateEgressMb(Path rootDir, String rclone, String b2Target) {
        return estimateEgressMb(rootDir, rclone, b2Target, -1);
    }

    public static double estimateEgressMb(Path rootDir, String rclone, String b2Target, int knownCloudGen) {
        if (b2Target == null || b2Target.isEmpty()) return 0.0;
        if (!ensureFilterIntegrity(rootDir)) return Double.POSITIVE_INFINITY;

        // In-memory zero-egress short-circuit: If local generation matches cloud generation and world exists, egress is 0 MB
        int localGen = readLocalGeneration(rootDir);
        int cloudGen = knownCloudGen > 0 ? knownCloudGen : readCloudGeneration(rootDir, rclone, b2Target);
        if (localGen > 0 && cloudGen > 0 && localGen == cloudGen && !isWorldEmpty(rootDir)) {
            return 0.0;
        }

        Path filterPath = rootDir.resolve("rclone-filter.txt");
        List<String> cmd = new ArrayList<>();
        cmd.add(rclone);
        cmd.add("copy");
        cmd.add(b2Target);
        cmd.add(".");
        if (Files.exists(filterPath)) {
            cmd.add("--filter-from");
            cmd.add(filterPath.toString());
        }
        cmd.add("--exclude");
        cmd.add("/config.json");
        cmd.add("--exclude");
        cmd.add("/\\[template\\]config.json");
        cmd.add("--exclude");
        cmd.add("/[template]config.json");
        cmd.add("--exclude");
        cmd.add("/*.template.json");
        cmd.add("--exclude");
        cmd.add("playit.toml");
        cmd.add("--exclude");
        cmd.add("*.toml");
        cmd.add("--exclude");
        cmd.add(".cluster_session");
        cmd.add("--exclude");
        cmd.add(".emergency_host.json");
        cmd.add("--exclude");
        cmd.add(".lost_host_recovery.json");
        cmd.add("--exclude");
        cmd.add(".server_active.lock");
        cmd.add("--exclude");
        cmd.add("*.zip");
        cmd.add("--exclude");
        cmd.add("*.tar*");
        cmd.add("--exclude");
        cmd.add("cohost-files*");
        cmd.add("--exclude");
        cmd.add("*-cohost-files*");
        cmd.add("--exclude");
        cmd.add("/backups/**");
        cmd.add("--fast-list");
        cmd.add("--use-server-modtime");
        cmd.add("--dry-run");

        CommandResult res = runCommand(rootDir, cmd.toArray(new String[0]));
        return parseTransferredMb(res.stdout + " " + res.stderr);
    }

    public static double parseTransferredMb(String output) {
        if (output == null || output.isEmpty()) return 0.0;
        Pattern p = Pattern.compile("Transferred:\\s+([0-9.]+)\\s+(KiB|MiB|GiB|B|Bytes)", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(output);
        if (m.find()) {
            double val = Double.parseDouble(m.group(1));
            String unit = m.group(2).toLowerCase();
            if (unit.contains("gib")) return val * 1024.0;
            if (unit.contains("mib")) return val;
            if (unit.contains("kib")) return val / 1024.0;
            return val / (1024.0 * 1024.0);
        }
        return 0.0;
    }

    public static void exportStarterPack(Path rootDir, Path destZipPath, java.util.function.Consumer<String> logger) throws IOException {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (!ensureHosterMotdSafeForTransfer(rootDir, "co-host export")) {
                throw new IOException("Co-host export blocked because the temporary hoster MOTD is active or could not be restored.");
            }
            exportStarterPackLocked(rootDir, destZipPath, logger);
        }
    }

    private static void exportStarterPackLocked(Path rootDir, Path destZipPath, java.util.function.Consumer<String> logger) throws IOException {
        if (logger == null) logger = System.out::println;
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

            // 5. Ensure manifest.json is embedded with the local generation
            Path manifestPath = rootDir.resolve("manifest.json");
            int localGen = readLocalGeneration(rootDir);
            writeLocalGeneration(rootDir, localGen);
            String mJson;
            if (Files.exists(manifestPath)) {
                mJson = Files.readString(manifestPath);
            } else {
                mJson = String.format("{\"generation\":%d,\"last_host\":\"%s\",\"timestamp\":\"%s\",\"orchestrator_version\":\"%s\"}",
                        localGen, getHostName(), DateTimeFormatter.ISO_INSTANT.format(Instant.now()), APP_VERSION);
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

    private static void addDirectoryToZip(Path dir, String baseEntryName, ZipOutputStream zos, java.util.function.Consumer<String> logger) throws IOException {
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
                            || ("plugins".equals(baseEntryName) && (lowerEntry.startsWith("plugins/playit-gg/")
                                    || (!rel.contains("/") && fileName.contains("playit"))))) {
                        return;
                    }

                    addFileToZip(path, entryName, zos);
                } catch (Exception e) {
                    if (logger != null) logger.accept("[WARN] Could not package " + path + ": " + e.getMessage());
                }
            });
        }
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

    static void ensureZipDestinationWithinRoot(Path targetRoot, Path destination) throws IOException {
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
            java.util.function.Consumer<String> logger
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
                if (entryName.isEmpty()) {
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
                            Files.setLastModifiedTime(outPath, java.nio.file.attribute.FileTime.fromMillis(entry.getTime()));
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
        if (Files.exists(manifestFile)) {
            try {
                String mJson = Files.readString(manifestFile);
                starterGen = extractJsonInt(mJson, "generation", 1);
            } catch (Exception ignored) {}
        }
        writeLocalGeneration(targetDir, starterGen);
        logger.accept("[Starter Pack] Initialized local cluster session at Generation #" + starterGen);

        // Read config.json to identify cluster details
        Path cfgFile = targetDir.resolve("config.json");
        String clusterId = "cluster-" + System.currentTimeMillis();
        String clusterName = "Imported Cluster";
        String bucket = "";
        String domain = "";

        if (Files.exists(cfgFile)) {
            String json = Files.readString(cfgFile);
            bucket = extractJsonString(json, "b2_bucket");
            domain = extractJsonString(json, "domain");
            String sAddr = extractJsonString(json, "server_address");
            if (sAddr.isEmpty()) {
                String playitDomain = resolvePlayitAddressFromToml(targetDir);
                if (playitDomain != null && !playitDomain.isEmpty()) {
                    saveServerAddressToConfig(targetDir, playitDomain);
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

    public static int updateClusterInPlace(Path zipPath, Path rootDir, java.util.function.Consumer<String> logger) throws IOException {
        if (logger == null) logger = System.out::println;
        logger.accept("[Co-host Sync] Updating active cluster from " + zipPath.getFileName() + "...");

        int newGen = -1;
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
                if (name.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                validateZipEntryName(name, targetRoot);
                if (entryCount % 15 == 0 || name.endsWith(".jar") || name.endsWith(".mca") || name.endsWith(".dat") || name.endsWith(".json")) {
                    logger.accept("[Co-host Sync] Updating: " + name);
                }
                // Never overwrite existing local config.json to preserve local machine preferences & keys
                if ("config.json".equalsIgnoreCase(name) && Files.exists(rootDir.resolve("config.json"))) {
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
                // applies ServerLauncher.jar.update after the process exits.
                if ("ServerLauncher.jar".equalsIgnoreCase(name)) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    int read;
                    while ((read = zis.read(buf)) != -1) {
                        baos.write(buf, 0, read);
                    }
                    Path stagedJar = rootDir.resolve("ServerLauncher.jar.update");
                    Files.write(stagedJar, baos.toByteArray(),
                            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    logger.accept("[Co-host Sync] Staged launcher JAR for next restart: ServerLauncher.jar.update");
                    zis.closeEntry();
                    continue;
                }

                Path outPath = rootDir.resolve(name);
                ensureZipDestinationWithinRoot(targetRoot, outPath);
                if (entry.isDirectory()) {
                    Files.createDirectories(outPath);
                } else {
                    if (outPath.getParent() != null) {
                        Files.createDirectories(outPath.getParent());
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    int read;
                    while ((read = zis.read(buf)) != -1) {
                        baos.write(buf, 0, read);
                    }
                    byte[] data = baos.toByteArray();
                    Files.write(outPath, data);
                    if (entry.getTime() > 0) {
                        try {
                            Files.setLastModifiedTime(outPath, java.nio.file.attribute.FileTime.fromMillis(entry.getTime()));
                        } catch (Exception ignored) {}
                    }
                    if ("manifest.json".equalsIgnoreCase(name)) {
                        try {
                            String mJson = new String(data, StandardCharsets.UTF_8);
                            newGen = extractJsonInt(mJson, "generation", -1);
                        } catch (Exception ignored) {}
                    }
                }
                zis.closeEntry();
            }
        }

        if (newGen > 0) {
            writeLocalGeneration(rootDir, newGen);
            logger.accept("[Co-host Sync] Local world base updated to Generation #" + newGen);
        }
        logger.accept("[Co-host Sync] In-place cluster update complete! 0 MB cloud egress consumed.");
        return newGen;
    }
}
