package com.cluster.cloud.lock;

import com.cluster.app.ServerKiller;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;
import com.cluster.util.ProcessRunner;
import com.cluster.util.RuntimeLogger;

import java.io.BufferedWriter;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Handles administrative remote stop signaling ({@code remote_stop.signal}) with rate-limited
 * Class C polling and graceful player broadcast countdowns.
 */
public final class RemoteStopService {

    public static final AtomicBoolean remoteStopTriggered = new AtomicBoolean(false);
    public static final AtomicLong lastStopSignalCheckMs = new AtomicLong(0);

    private RemoteStopService() {}

    public static void checkRemoteStopSignal(Path rootDir, String rclone, String b2Target, BufferedWriter mcStdin) {
        if (remoteStopTriggered.get()) return;
        if (EmergencyModeFileState.isMarkerActive(rootDir)) return;

        long now = System.currentTimeMillis();
        long last = lastStopSignalCheckMs.get();
        if (now - last < 60_000L) {
            return;
        }
        if (!lastStopSignalCheckMs.compareAndSet(last, now)) {
            return;
        }

        // Zero-Class-B guard: check if remote_stop.signal exists via 1 Class C listing (lsf) to prevent Class B 404 reads when absent
        String lsfTarget = b2Target.endsWith("/") ? b2Target : b2Target + "/";
        CommandResult lsRes = ProcessRunner.runCommand(10, rootDir, rclone, "lsf", lsfTarget, "--files-only", "--include", "/remote_stop.signal", "--retries", "1");
        if (lsRes.exitCode() != 0 || lsRes.stdout() == null || !lsRes.stdout().contains("remote_stop.signal")) {
            return;
        }

        CommandResult res = ProcessRunner.runCommand(15, rootDir, rclone, "cat", b2Target + "/remote_stop.signal", "--retries", "1");
        if (res.exitCode() != 0) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "remote_stop.read.failed",
                    "exitCode=" + res.exitCode()
                            + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr())));
            return;
        }
        if (!res.stdout().isEmpty()) {
            boolean signalActive = ClusterUtils.extractJsonBoolean(res.stdout(), "active", true);
            String reason = ClusterUtils.extractJsonString(res.stdout(), "reason");
            if (reason == null || reason.isEmpty()) reason = "Admin requested server stop";
            String requestedBy = ClusterUtils.extractJsonString(res.stdout(), "requested_by");
            if (requestedBy == null || requestedBy.isEmpty()) requestedBy = "Admin";
            RuntimeLogger.logRuntimeEvent(rootDir, signalActive ? "WARN" : "INFO", "remote_stop.signal.received",
                    "requestedBy=" + RuntimeLogger.quoteRuntimeLogField(requestedBy)
                            + ", reason=" + RuntimeLogger.quoteRuntimeLogField(reason)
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
                                mcStdin.write("say [CLUSTER] Stopping now. Saving the final world...\n");
                                mcStdin.flush();
                            }
                            if (ServerKiller.getActiveMcProcess() != null) {
                                ServerKiller.requestGracefulStop(
                                        rootDir, ServerKiller.getActiveMcProcess(), mcStdin);
                            } else {
                                synchronized (mcStdin) {
                                    mcStdin.write("save-all flush\n");
                                    mcStdin.write("stop\n");
                                    mcStdin.flush();
                                }
                            }
                            RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "remote_stop.countdown.complete",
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
        RuntimeLogger.logRuntimeEvent(rootDir, "INFO", "remote_stop.dispatch.begin",
                "requestedBy=" + RuntimeLogger.quoteRuntimeLogField(resolvedHost)
                        + ", reason=" + RuntimeLogger.quoteRuntimeLogField(resolvedReason));
        String json = String.format("{\"requested_by\":\"%s\",\"reason\":\"%s\",\"timestamp\":\"%s\"}",
                ClusterUtils.escapeJsonString(resolvedHost),
                ClusterUtils.escapeJsonString(resolvedReason),
                DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        CommandResult res = ProcessRunner.runCommandWithInput(json, rootDir, rclone, "rcat", b2Target + "/remote_stop.signal", "--s3-no-head", "--s3-no-head-object");
        RuntimeLogger.logRuntimeEvent(rootDir, res.exitCode() == 0 ? "INFO" : "ERROR", "remote_stop.dispatch.result",
                "requestedBy=" + RuntimeLogger.quoteRuntimeLogField(resolvedHost)
                        + ", exitCode=" + res.exitCode()
                        + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(res.stderr())));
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

    public static void resetSessionState() {
        remoteStopTriggered.set(false);
        lastStopSignalCheckMs.set(0L);
    }

    public static boolean cancelRemoteStop(Path rootDir, String rclone, String b2Target) {
        resetSessionState();
        CommandResult result = ProcessRunner.runCommand(15, rootDir, rclone, "delete",
                b2Target, "--include", "/remote_stop.signal", "--retries", "1");
        if (result.exitCode() != 0) {
            RuntimeLogger.logRuntimeEvent(rootDir, "WARN", "remote_stop.cancel.failed",
                    "exitCode=" + result.exitCode()
                            + ", stderr=" + RuntimeLogger.quoteRuntimeLogField(RuntimeLogger.sanitizeRcloneStderrForLog(result.stderr())));
        }
        return result.exitCode() == 0;
    }
}
