import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

public class TestRuntimeLogging {

    private static final Pattern READABLE_TS_PATTERN =
            Pattern.compile("(?m)^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\S+ \\[INFO\\] \\[runtime\\.log\\.ready\\]");

    public static void main(String[] args) throws Exception {
        Path tempRoot1 = Files.createTempDirectory("test-runtime-logging-1");
        Path tempRoot2 = Files.createTempDirectory("test-runtime-logging-2");
        try {
            // 1. Readable timestamp, Big startup banner deduplication, and Medium session divider
            ServerLauncher.configureRuntimeLogging(tempRoot1);
            ServerLauncher.configureRuntimeLogging(tempRoot1);
            ServerLauncher.logRuntimeEvent(tempRoot1, "INFO", "application.start.requested",
                    "source=gui, localServerRunning=false");

            Path mainLog1 = tempRoot1.resolve("logs").resolve("cluster-orchestrator.log");
            String initialContent = Files.readString(mainLog1);
            if (!READABLE_TS_PATTERN.matcher(initialContent).find()) {
                throw new AssertionError("Expected readable local timestamp in cluster-orchestrator.log:\n" + initialContent);
            }
            if (countOccurrences(initialContent, "=== [ORCHESTRATOR STARTUP]") != 1) {
                throw new AssertionError("Duplicate configureRuntimeLogging() on same root should emit 1 startup banner:\n" + initialContent);
            }
            if (!initialContent.contains("--- [SESSION START] attempt=")
                    || !initialContent.contains("[application.start.requested]")) {
                throw new AssertionError("Expected compact [SESSION START] divider before application.start.requested:\n" + initialContent);
            }
            System.out.println("  [PASS] Readable timestamp, deduplicated startup banner, and session divider verified.");

            // 2. Start dedicated titled test log (including path-traversal/special character sanitization)
            Path testLog = ServerLauncher.startTestLog(tempRoot1, "../../Race #1: Simultaneous Start?!");
            Path logsDir1 = tempRoot1.resolve("logs").normalize();
            if (testLog == null || !testLog.normalize().getParent().equals(logsDir1)) {
                throw new AssertionError("Test log path must stay strictly inside logs/: " + testLog);
            }
            String testFileName = testLog.getFileName().toString();
            if (!testFileName.startsWith("test-") || !testFileName.endsWith(".log") || testFileName.contains("..")) {
                throw new AssertionError("Unexpected sanitized test log filename: " + testFileName);
            }
            if (!ServerLauncher.isTestLogActive() || !testLog.equals(ServerLauncher.getActiveTestLogFile())) {
                throw new AssertionError("Expected ServerLauncher.isTestLogActive() to reflect active test log.");
            }

            ServerLauncher.logRuntimeEvent(tempRoot1, "INFO", "preflight.tunnel.ping", "endpoint=test, online=false");
            String mainDuringTest = Files.readString(mainLog1);
            if (!mainDuringTest.contains("[test.log.started]")
                    || mainDuringTest.contains("[preflight.tunnel.ping]")) {
                throw new AssertionError("Regular log should record test.log.started pointer only and redirect test events:\n" + mainDuringTest);
            }

            String testContent = Files.readString(testLog);
            if (!testContent.contains("=== [TEST LOG STARTED]")
                    || !testContent.contains("[test.log.ready]")
                    || !testContent.contains("[preflight.tunnel.ping]")) {
                throw new AssertionError("Dedicated test log missing start banner or redirected events:\n" + testContent);
            }
            System.out.println("  [PASS] Dedicated titled test log safely sanitized and isolated runtime events.");

            // 3. End test log and verify resumption in regular cluster-orchestrator.log
            Path ended = ServerLauncher.endTestLog(tempRoot1);
            if (!testLog.equals(ended) || ServerLauncher.isTestLogActive()) {
                throw new AssertionError("Expected endTestLog() to close active test log and clear active state.");
            }
            ServerLauncher.logRuntimeEvent(tempRoot1, "INFO", "post.test.event", "status=resumed");

            String testAfterEnd = Files.readString(testLog);
            if (!testAfterEnd.contains("=== [TEST LOG ENDED]") || testAfterEnd.contains("[post.test.event]")) {
                throw new AssertionError("Test log should end with footer and not receive post-end events:\n" + testAfterEnd);
            }
            String mainAfterEnd = Files.readString(mainLog1);
            if (!mainAfterEnd.contains("[test.log.ended]") || !mainAfterEnd.contains("[post.test.event]")) {
                throw new AssertionError("Regular log should record test.log.ended and resume normal events:\n" + mainAfterEnd);
            }
            System.out.println("  [PASS] endTestLog() wrote closing banner and resumed regular cluster-orchestrator.log.");

            // 4. Switching cluster root auto-ends active test log cleanly
            Path secondTestLog = ServerLauncher.startTestLog(tempRoot1, "Switch Cluster Test");
            ServerLauncher.configureRuntimeLogging(tempRoot2);
            if (ServerLauncher.isTestLogActive()) {
                throw new AssertionError("Switching cluster root should automatically end any active test log.");
            }
            String switchedOutTestContent = Files.readString(secondTestLog);
            if (!switchedOutTestContent.contains("=== [TEST LOG ENDED]")) {
                throw new AssertionError("Auto-ended test log on cluster switch should still receive footer banner.");
            }
            if (!Files.exists(tempRoot2.resolve("logs").resolve("cluster-orchestrator.log"))) {
                throw new AssertionError("New cluster root should receive its own startup log.");
            }
            System.out.println("  [PASS] Switching cluster root cleanly ends prior test log and initializes new log.");
            System.out.println("TestRuntimeLogging: ALL ASSERTIONS PASSED (100% SUCCESS)");
        } finally {
            ServerLauncher.endTestLog(null);
            deleteDirectoryRecursively(tempRoot1);
            deleteDirectoryRecursively(tempRoot2);
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static void deleteDirectoryRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
