import com.cluster.app.ServerKiller;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.lock.RemoteStopService;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.server.PlayitOutputFilter;
import com.cluster.server.PlayitService;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class TestRuntimeLogging {

    private static final Pattern READABLE_TS_PATTERN =
            Pattern.compile("(?m)^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\S+ \\[INFO\\] \\[runtime\\.log\\.ready\\]");

    public static void main(String[] args) throws Exception {
        Path tempRoot1 = Files.createTempDirectory("test-runtime-logging-1");
        Path tempRoot2 = Files.createTempDirectory("test-runtime-logging-2");
        Path centralLogsDir = Files.createTempDirectory("test-runtime-central-logs");
        RuntimeLogger.setLogDirectoryOverrideForTesting(centralLogsDir);
        try {
            // 1. Readable timestamp, Big startup banner deduplication, and Medium session divider
            RuntimeLogger.configureRuntimeLogging(tempRoot1);
            RuntimeLogger.configureRuntimeLogging(tempRoot1);
            RuntimeLogger.logRuntimeEvent(tempRoot1, "INFO", "application.start.requested",
                    "source=gui, localServerRunning=false");

            Path mainLog1 = RuntimeLogger.getMainLogFile();
            String initialContent = Files.readString(mainLog1);
            if (!READABLE_TS_PATTERN.matcher(initialContent).find()) {
                throw new AssertionError("Expected readable local timestamp in cluster-orchestrator.log:\n" + initialContent);
            }
            if (countOccurrences(initialContent, "=== [ORCHESTRATOR STARTUP]") != 1) {
                throw new AssertionError("Duplicate configureRuntimeLogging() on same root should emit 1 startup banner:\n" + initialContent);
            }
            if (!initialContent.contains("--- [SESSION START] attempt=")
                    || !initialContent.contains("[application.start.requested]")
                    || !initialContent.contains("cluster=" + tempRoot1.getFileName())) {
                throw new AssertionError("Expected compact [SESSION START] divider and cluster tag before application.start.requested:\n" + initialContent);
            }
            if (Files.exists(tempRoot1.resolve("logs"))) {
                throw new AssertionError("Server workspace should not receive orchestrator logs/: " + tempRoot1.resolve("logs"));
            }
            System.out.println("  [PASS] Readable timestamp, centralized location, deduplicated startup banner, and session divider verified.");

            // 2. Start dedicated titled test log (including path-traversal/special character sanitization)
            Path testLog = RuntimeLogger.startTestLog(tempRoot1, "../../Race #1: Simultaneous Start?!");
            Path logsDir1 = centralLogsDir.toAbsolutePath().normalize();
            if (testLog == null || !testLog.normalize().getParent().equals(logsDir1)) {
                throw new AssertionError("Test log path must stay strictly inside central logs directory: " + testLog);
            }
            String testFileName = testLog.getFileName().toString();
            if (!testFileName.startsWith("test-") || !testFileName.endsWith(".log") || testFileName.contains("..")) {
                throw new AssertionError("Unexpected sanitized test log filename: " + testFileName);
            }
            if (!RuntimeLogger.isTestLogActive() || !testLog.equals(RuntimeLogger.getActiveTestLogFile())) {
                throw new AssertionError("Expected RuntimeLogger.isTestLogActive() to reflect active test log.");
            }

            RuntimeLogger.logRuntimeEvent(tempRoot1, "INFO", "preflight.tunnel.ping", "endpoint=test, online=false");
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
            Path ended = RuntimeLogger.endTestLog(tempRoot1);
            if (!testLog.equals(ended) || RuntimeLogger.isTestLogActive()) {
                throw new AssertionError("Expected endTestLog() to close active test log and clear active state.");
            }
            RuntimeLogger.logRuntimeEvent(tempRoot1, "INFO", "post.test.event", "status=resumed");

            String testAfterEnd = Files.readString(testLog);
            if (!testAfterEnd.contains("=== [TEST LOG ENDED]") || testAfterEnd.contains("[post.test.event]")) {
                throw new AssertionError("Test log should end with footer and not receive post-end events:\n" + testAfterEnd);
            }
            String mainAfterEnd = Files.readString(mainLog1);
            if (!mainAfterEnd.contains("[test.log.ended]") || !mainAfterEnd.contains("[post.test.event]")) {
                throw new AssertionError("Regular log should record test.log.ended and resume normal events:\n" + mainAfterEnd);
            }
            System.out.println("  [PASS] endTestLog() wrote closing banner and resumed central cluster-orchestrator.log.");

            // 4. Switching cluster keeps central log & active test log intact, logging [cluster.switched]
            Path secondTestLog = RuntimeLogger.startTestLog(tempRoot1, "Switch Cluster Test");
            RuntimeLogger.configureRuntimeLogging(tempRoot2);
            if (!RuntimeLogger.isTestLogActive()) {
                throw new AssertionError("Switching cluster workspace in central logging mode should preserve active test log.");
            }
            String switchedTestContent = Files.readString(secondTestLog);
            if (!switchedTestContent.contains("[cluster.switched]")
                    || !switchedTestContent.contains("cluster=" + tempRoot2.getFileName())) {
                throw new AssertionError("Expected [cluster.switched] event with cluster tag in active test log:\n" + switchedTestContent);
            }
            if (Files.exists(tempRoot2.resolve("logs"))) {
                throw new AssertionError("Switched cluster workspace should not receive its own orchestrator log folder.");
            }
            RuntimeLogger.endTestLog(tempRoot2);
            RuntimeLogger.configureRuntimeLogging(tempRoot1);
            String centralAfterSwitch = Files.readString(mainLog1);
            if (countOccurrences(centralAfterSwitch, "=== [ORCHESTRATOR STARTUP]") != 1
                    || !centralAfterSwitch.contains("[cluster.switched]")) {
                throw new AssertionError("Central log should keep single startup banner and record cluster.switched:\n" + centralAfterSwitch);
            }
            System.out.println("  [PASS] Switching cluster workspace preserves unified test log and records [cluster.switched].");

            // 5. Verify test.log.context, manifest.read.*, lock.emergency.*, and emergency.mode.* telemetry
            MockRcloneHarness.setup();
            try {
                MockRcloneHarness.reset();
                String mockRclone = MockRcloneHarness.getMockRclonePath();
                String b2Target = "CLUSTER:unit-test-bucket/server";
                Path emLog = RuntimeLogger.startTestLog(tempRoot1, "Emergency Telemetry Check",
                        new RuntimeLogger.TestLogContext(
                                ClusterManifest.readLocalGeneration(tempRoot1),
                                ClusterUtils.isWorldEmpty(tempRoot1),
                                ServerKiller.hasDivergentMarker(tempRoot1),
                                EmergencyModeFileState.isMarkerActive(tempRoot1),
                                Files.exists(tempRoot1.resolve(".server_active.lock"))));

                CloudGenerationResult manifestOk =
                        ClusterManifest.checkCloudGeneration(tempRoot1, mockRclone, b2Target);
                if (manifestOk.status() != CloudGenerationResult.Status.OK || manifestOk.generation() != 26) {
                    throw new AssertionError("Expected OK manifest Gen #26 from mock harness, got " + manifestOk);
                }

                // Force initial_read failure for acquireEmergencyCloudLock (mirroring B2 quota block)
                MockRcloneHarness.setRule("lockReadExitCode", "1");
                String refusedLock = EmergencyHosting.acquireEmergencyCloudLock(tempRoot1, mockRclone, b2Target, "TesterHost", 12);
                if (refusedLock != null) {
                    throw new AssertionError("Expected acquireEmergencyCloudLock to fail closed when lock read fails.");
                }

                // Clear failure rule and acquire + activate + verify + clear emergency lock
                MockRcloneHarness.reset();
                String acquiredLock = EmergencyHosting.acquireEmergencyCloudLock(tempRoot1, mockRclone, b2Target, "TesterHost", 12);
                if (acquiredLock == null) {
                    throw new AssertionError("Expected acquireEmergencyCloudLock to succeed after resetting failure rule.");
                }
                if (!EmergencyHosting.activateEmergencyMode(tempRoot1, "TesterHost", 26, "QUOTA_EXCEEDED", acquiredLock)) {
                    throw new AssertionError("Expected activateEmergencyMode to write marker cleanly.");
                }
                if (!EmergencyHosting.verifyEmergencyCloudLock(tempRoot1, mockRclone, b2Target)) {
                    throw new AssertionError("Expected verifyEmergencyCloudLock to succeed for matching reservation.");
                }
                if (!EmergencyHosting.clearEmergencyMode(tempRoot1)) {
                    throw new AssertionError("Expected clearEmergencyMode to remove marker cleanly.");
                }

                // Force-unlock logging (failure + verified success) and remote-stop dispatch logging
                MockRcloneHarness.setRule("lockWriteExitCode", "1");
                if (CloudLockManager.forceReleaseCloudLock(tempRoot1, mockRclone, b2Target)) {
                    throw new AssertionError("Expected forceReleaseCloudLock to fail when lock write fails.");
                }
                MockRcloneHarness.reset();
                if (!CloudLockManager.forceReleaseCloudLock(tempRoot1, mockRclone, b2Target)) {
                    throw new AssertionError("Expected forceReleaseCloudLock to succeed and verify tombstone.");
                }
                MockRcloneHarness.setRule("remoteStopWriteExitCode", "1");
                if (RemoteStopService.dispatchRemoteStop(tempRoot1, mockRclone, b2Target, "AdminHost", "Maintenance")) {
                    throw new AssertionError("Expected remote stop dispatch to report a failed write.");
                }
                MockRcloneHarness.reset();
                if (!RemoteStopService.dispatchRemoteStop(tempRoot1, mockRclone, b2Target, "AdminHost", "Maintenance")) {
                    throw new AssertionError("Expected remote stop dispatch to report a successful write.");
                }

                // Important Playit telemetry filtering (strips ANSI, suppresses QR/duplicates, logs conflicts/addresses)
                PlayitOutputFilter playitFilter = new PlayitOutputFilter();
                PlayitService.logPlayitOutputLine(tempRoot1, playitFilter, "\u001B[32mexample-node.auto.playit.gg\u001B[0m");
                PlayitService.logPlayitOutputLine(tempRoot1, playitFilter, "example-node.auto.playit.gg");
                PlayitService.logPlayitOutputLine(tempRoot1, playitFilter, "██████████");
                PlayitService.logPlayitOutputLine(tempRoot1, playitFilter, "WARN control session expired, retrying");
                PlayitService.logPlayitOutputLine(tempRoot1, playitFilter, "Agent secret: log-test-secret-value");
                PlayitService.logPlayitOutputLine(tempRoot1, playitFilter, "WARN agent token: log-test-token-value");
                PlayitService.logPlayitProcessExit(tempRoot1, new MockPlayitProcess(4242L, 7, false), false);
                PlayitService.logPlayitProcessExit(tempRoot1, new MockPlayitProcess(4343L, 0, true), true);
                if (!"\"line1\\n\\\"quoted\\\"\"".equals(RuntimeLogger.quoteRuntimeLogField("line1\n\"quoted\""))) {
                    throw new AssertionError("quoteRuntimeLogField must escape newlines and quotes safely.");
                }
                RuntimeLogger.endTestLog(tempRoot1);

                String emLogContent = Files.readString(emLog);
                String[] requiredMarkers = {
                        "[test.log.context]",
                        "[manifest.read.begin]",
                        "[manifest.read.result] status=OK, cloudGeneration=26",
                        "[lock.emergency.begin]",
                        "[lock.emergency.refused.detail] phase=initial_read, reason=cloud_read_error",
                        "[lock.emergency.candidate.published]",
                        "[lock.emergency.verified]",
                        "[emergency.mode.activated]",
                        "[emergency.lock.verify] verified=true",
                        "[emergency.mode.cleared]",
                        "[lock.force_unlock.begin]",
                        "[lock.force_unlock.failed] phase=tombstone_write",
                        "[lock.force_unlock.verified] released=true",
                        "[remote_stop.dispatch.begin]",
                        "[remote_stop.dispatch.result] requestedBy=\"AdminHost\", exitCode=1",
                        "[remote_stop.dispatch.result] requestedBy=\"AdminHost\", exitCode=0",
                        "[playit.tunnel.address] address=example-node.auto.playit.gg",
                        "[playit.event] detail=\"WARN control session expired, retrying\"",
                        "[playit.event] detail=\"[redacted sensitive Playit output]\"",
                        "[WARN] [playit.process.exited] pid=4242, exitCode=7",
                        "[INFO] [playit.process.exited] pid=4343, exitCode=0"
                };
                for (String marker : requiredMarkers) {
                    if (!emLogContent.contains(marker)) {
                        throw new AssertionError("Missing expected telemetry marker '" + marker + "' in:\n" + emLogContent);
                    }
                }
                if (countOccurrences(emLogContent, "[playit.tunnel.address]") != 1) {
                    throw new AssertionError("Duplicate Playit tunnel address should be logged once:\n" + emLogContent);
                }
                if (emLogContent.contains("██████████")) {
                    throw new AssertionError("Playit QR/box-drawing lines should not pollute runtime logs:\n" + emLogContent);
                }
                if (emLogContent.contains("log-test-secret-value") || emLogContent.contains("log-test-token-value")) {
                    throw new AssertionError("Sensitive Playit output must not be written to runtime logs:\n" + emLogContent);
                }
                System.out.println("  [PASS] test.log.context, manifest, emergency, force_unlock, remote_stop, and Playit telemetry verified.");
            } finally {
                MockRcloneHarness.teardown();
            }

            System.out.println("TestRuntimeLogging: ALL ASSERTIONS PASSED (100% SUCCESS)");
        } finally {
            RuntimeLogger.setLogDirectoryOverrideForTesting(null);
            deleteDirectoryRecursively(centralLogsDir);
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

    private static final class MockPlayitProcess extends Process {
        private final long pid;
        private final int exitCode;
        private boolean alive;

        private MockPlayitProcess(long pid, int exitCode, boolean finishDuringWait) {
            this.pid = pid;
            this.exitCode = exitCode;
            this.alive = finishDuringWait;
        }

        @Override
        public long pid() {
            return pid;
        }

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() {
            alive = false;
            return exitCode;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            alive = false;
            return true;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException("Process still alive");
            }
            return exitCode;
        }

        @Override
        public void destroy() {
            alive = false;
        }

        @Override
        public Process destroyForcibly() {
            alive = false;
            return this;
        }
    }
}
