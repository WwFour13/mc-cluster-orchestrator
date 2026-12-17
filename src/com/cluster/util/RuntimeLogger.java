package com.cluster.util;

import com.cluster.cluster.ClusterRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Local infrastructure log engine managing rotation, session dividers, and titled test logs. */
public final class RuntimeLogger {

    /** Immutable pre-collected workspace snapshot passed by callers when starting a titled test log. */
    public record TestLogContext(
            int localGeneration,
            boolean worldEmpty,
            boolean divergentMarker,
            boolean emergencyMarker,
            boolean localLockFile
    ) {}

    public static final String LOG_DIR_PROPERTY = "cluster.logs.dir";

    private static volatile Path runtimeLogRoot = null;
    private static volatile Path lastConfiguredWorkspace = null;
    private static volatile Path logDirectoryOverrideForTesting = null;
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
    private static final Pattern RCLONE_DEFAULT_CONFIG_NOTICE_PATTERN =
            Pattern.compile("(?m)^\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2} NOTICE: Config file \".*\" not found - using defaults\\r?\\n?");

    private RuntimeLogger() {}

    /** Returns the central orchestrator log directory ({@code ~/.minecraft-cluster/logs} unless overridden). */
    public static Path getGlobalLogsDirectory() {
        Path override = logDirectoryOverrideForTesting;
        if (override != null) {
            return override;
        }
        String prop = System.getProperty(LOG_DIR_PROPERTY, "").trim();
        if (!prop.isEmpty()) {
            return Paths.get(prop).toAbsolutePath().normalize();
        }
        return ClusterRegistry.resolveGlobalConfigDirectory().resolve("logs").normalize();
    }

    /** Returns the central orchestrator log file path ({@code ~/.minecraft-cluster/logs/cluster-orchestrator.log}). */
    public static Path getMainLogFile() {
        return getGlobalLogsDirectory().resolve("cluster-orchestrator.log");
    }

    /** Redirects all orchestrator logging to a temporary directory for hermetic unit tests; pass {@code null} to clear. */
    public static void setLogDirectoryOverrideForTesting(Path logsDir) {
        synchronized (RUNTIME_LOG_LOCK) {
            if (activeTestLogFile != null) {
                endTestLog(null);
            }
            logDirectoryOverrideForTesting = logsDir != null ? logsDir.toAbsolutePath().normalize() : null;
            runtimeLogRoot = null;
            lastConfiguredWorkspace = null;
            runtimeLogFailureReported.set(false);
        }
    }

    public static void configureRuntimeLogging(Path rootDir) {
        Path normalizedWorkspace = rootDir != null ? rootDir.toAbsolutePath().normalize() : null;
        Path targetLogsDir = getGlobalLogsDirectory();
        boolean emitStartup = false;
        boolean emitSwitch = false;
        synchronized (RUNTIME_LOG_LOCK) {
            if (!targetLogsDir.equals(runtimeLogRoot)) {
                if (activeTestLogFile != null) {
                    endTestLog(null);
                }
                runtimeLogRoot = targetLogsDir;
                lastConfiguredWorkspace = normalizedWorkspace;
                String clusterLabel = resolveClusterLabel(normalizedWorkspace);
                String clusterPart = clusterLabel.isEmpty() ? "" : " cluster=" + clusterLabel;
                String startupBanner = String.format("=== [ORCHESTRATOR STARTUP] %s v%s host=%s pid=%d%s ===",
                        ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                        ClusterUtils.APP_VERSION,
                        sanitizeRuntimeLogValue(ClusterUtils.getHostName()),
                        ProcessHandle.current().pid(),
                        clusterPart);
                appendRuntimeLogEntry(runtimeLogRoot, startupBanner, 2);
                emitStartup = true;
            } else if (normalizedWorkspace != null && !normalizedWorkspace.equals(lastConfiguredWorkspace)) {
                lastConfiguredWorkspace = normalizedWorkspace;
                emitSwitch = true;
            } else {
                return;
            }
        }
        if (emitStartup) {
            logRuntimeEvent(normalizedWorkspace, "INFO", "runtime.log.ready",
                    "Infrastructure events are being recorded centrally in " + quoteRuntimeLogField(targetLogsDir.toString()));
        } else if (emitSwitch) {
            logRuntimeEvent(normalizedWorkspace, "INFO", "cluster.switched",
                    "path=" + quoteRuntimeLogField(normalizedWorkspace.toString()));
        }
    }

    /** Starts a dedicated titled test log in the global orchestrator logs folder and redirects runtime events there until ended or exit. */
    public static Path startTestLog(Path rootDir, String title) {
        return startTestLog(rootDir, title, null);
    }

    /** Starts a dedicated titled test log with an immutable caller-provided context snapshot. */
    public static Path startTestLog(Path rootDir, String title, TestLogContext context) {
        Path workspaceRoot = rootDir != null ? rootDir.toAbsolutePath().normalize() : lastConfiguredWorkspace;
        String cleanTitle = sanitizeRuntimeLogValue(title);
        if (cleanTitle.isEmpty()) cleanTitle = "Untitled Test";
        String slug = sanitizeTestLogTitleSlug(cleanTitle);

        synchronized (RUNTIME_LOG_LOCK) {
            Path logsDir = getGlobalLogsDirectory();
            if (!logsDir.equals(runtimeLogRoot)) {
                configureRuntimeLogging(workspaceRoot);
            } else if (activeTestLogFile != null) {
                endTestLog(workspaceRoot);
            }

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

            logRuntimeEvent(workspaceRoot, "INFO", "test.log.started",
                    "title=" + quoteRuntimeLogField(cleanTitle)
                            + ", file=" + candidate.getFileName());

            activeTestLogRoot = logsDir;
            activeTestLogTitle = cleanTitle;
            activeTestLogFile = candidate;

            String clusterLabel = resolveClusterLabel(workspaceRoot);
            String clusterPart = clusterLabel.isEmpty() ? "" : " cluster=" + clusterLabel;
            String banner = String.format("=== [TEST LOG STARTED] %s title=%s host=%s pid=%d%s ===",
                    ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                    quoteRuntimeLogField(cleanTitle),
                    sanitizeRuntimeLogValue(ClusterUtils.getHostName()),
                    ProcessHandle.current().pid(),
                    clusterPart);
            appendRuntimeLogEntry(logsDir, banner, 0);
            logRuntimeEvent(workspaceRoot, "INFO", "test.log.ready",
                    "title=" + quoteRuntimeLogField(cleanTitle) + ", file=" + candidate.getFileName());
            if (context != null) {
                logRuntimeEvent(workspaceRoot, "INFO", "test.log.context",
                        "localGeneration=" + context.localGeneration()
                                + ", worldEmpty=" + context.worldEmpty()
                                + ", divergentMarker=" + context.divergentMarker()
                                + ", emergencyMarker=" + context.emergencyMarker()
                                + ", localLockFile=" + context.localLockFile());
            }

            if (testLogShutdownHookRegistered.compareAndSet(false, true)) {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> endTestLog(null), "TestLogShutdownHook"));
            }
            return candidate;
        }
    }

    /** Ends any active titled test log and resumes writing to the central cluster-orchestrator.log. */
    public static Path endTestLog(Path rootDir) {
        synchronized (RUNTIME_LOG_LOCK) {
            if (activeTestLogFile == null) return null;
            Path workspaceRoot = rootDir != null ? rootDir.toAbsolutePath().normalize() : lastConfiguredWorkspace;
            Path targetLogsDir = activeTestLogRoot != null ? activeTestLogRoot : getGlobalLogsDirectory();
            Path endedFile = activeTestLogFile;
            String endedTitle = activeTestLogTitle != null ? activeTestLogTitle : "Untitled Test";

            String footer = String.format("=== [TEST LOG ENDED] %s title=%s host=%s pid=%d ===",
                    ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                    quoteRuntimeLogField(endedTitle),
                    sanitizeRuntimeLogValue(ClusterUtils.getHostName()),
                    ProcessHandle.current().pid());
            appendRuntimeLogEntry(targetLogsDir, footer, 0);

            activeTestLogFile = null;
            activeTestLogRoot = null;
            activeTestLogTitle = null;

            logRuntimeEvent(workspaceRoot, "INFO", "test.log.ended",
                    "title=" + quoteRuntimeLogField(endedTitle)
                            + ", file=" + endedFile.getFileName());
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

    private static Path resolveActiveRuntimeLogFile(Path targetLogsDir) {
        Path testFile = activeTestLogFile;
        if (testFile != null) {
            return testFile;
        }
        Path dir = targetLogsDir != null ? targetLogsDir : getGlobalLogsDirectory();
        return dir.resolve("cluster-orchestrator.log");
    }

    private static String resolveClusterLabel(Path workspaceRoot) {
        if (workspaceRoot == null) return "";
        Path norm = workspaceRoot.toAbsolutePath().normalize();
        Path fileName = norm.getFileName();
        if (fileName == null) return sanitizeRuntimeLogValue(norm.toString());
        return sanitizeRuntimeLogValue(fileName.toString());
    }

    public static void logRuntimeEvent(Path rootDir, String level, String event, String details) {
        String sanitizedEvent = sanitizeRuntimeLogValue(event);
        String sanitizedDetails = sanitizeRuntimeLogValue(details);
        String clusterLabel = resolveClusterLabel(rootDir);
        String eventDetails = sanitizedDetails;
        if (!clusterLabel.isEmpty() && !sanitizedDetails.contains("cluster=")) {
            eventDetails = sanitizedDetails.isEmpty()
                    ? "cluster=" + clusterLabel
                    : sanitizedDetails + ", cluster=" + clusterLabel;
        }
        String line = String.format("%s [%s] [%s] %s",
                ZonedDateTime.now().format(RUNTIME_LOG_TIMESTAMP_FORMAT),
                sanitizeRuntimeLogValue(level),
                sanitizedEvent,
                eventDetails);
        if ("application.start.requested".equals(sanitizedEvent)) {
            String attemptId = UUID.randomUUID().toString().substring(0, 8);
            String clusterPart = clusterLabel.isEmpty() ? "" : " cluster=" + clusterLabel;
            String divider = String.format("--- [SESSION START] attempt=%s host=%s pid=%d%s ---",
                    attemptId,
                    sanitizeRuntimeLogValue(ClusterUtils.getHostName()),
                    ProcessHandle.current().pid(),
                    clusterPart);
            appendRuntimeLogEntry(getGlobalLogsDirectory(), divider + System.lineSeparator() + line, 1);
        } else {
            appendRuntimeLogEntry(getGlobalLogsDirectory(), line, 0);
        }
    }

    public static void logBlankLine(Path rootDir) {
        appendRuntimeLogEntry(getGlobalLogsDirectory(), "", 1);
    }

    private static void appendRuntimeLogEntry(Path logsDir, String entryText, int leadingBlankLinesIfNonEmpty) {
        Path logFile = null;
        try {
            Path targetDir = logsDir != null ? logsDir.toAbsolutePath().normalize() : getGlobalLogsDirectory();
            String nl = System.lineSeparator();
            synchronized (RUNTIME_LOG_LOCK) {
                logFile = resolveActiveRuntimeLogFile(targetDir);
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

    public static String sanitizeRuntimeLogValue(String value) {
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

    public static String sanitizeRcloneStderrForLog(String stderr) {
        if (stderr == null || stderr.isEmpty()) return stderr;
        return RCLONE_DEFAULT_CONFIG_NOTICE_PATTERN.matcher(stderr).replaceAll("").trim();
    }
}
