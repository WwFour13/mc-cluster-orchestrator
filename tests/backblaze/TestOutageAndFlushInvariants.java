import com.cluster.app.CleanupResult;
import com.cluster.app.ServerKiller;
import com.cluster.cloud.lock.CloudLockLease;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.LeaseState;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.server.PaperFlushMonitor;
import com.cluster.server.PlayitOutputFilter;
import com.cluster.server.PlayitService;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;

/**
 * Hermetic verification of mid-game outage resilience vs permanent Force-Unlock supersede,
 * Paper save-all flush console acknowledgment (and chat spoofing rejection / failure save-on),
 * ServerKiller clean-exit vs crash-exit teardown push protection,
 * Playit PID reaper mismatch guard, and Playit tunnel conflict detection.
 */
public class TestOutageAndFlushInvariants {

    public static void main(String[] args) throws Exception {
        System.out.println("================================================================================");
        System.out.println("  [NEW UNIT TEST] Outage Resilience, Paper Flush Sync & Process Safety Guards   ");
        System.out.println("================================================================================");

        int failures = 0;
        MockRcloneHarness.setup();
        String mockRclone = MockRcloneHarness.getMockRclonePath();
        String b2Target = "CLUSTER:unit-test-bucket/server";
        Path tempRoot = Files.createTempDirectory("test-outage-flush");

        try {
            // Test 1: Transient cloud outage pauses writes WITHOUT fail-stop; recovery re-verifies ownership cleanly
            Path outageDir = Files.createDirectories(tempRoot.resolve("outage-resilience"));
            Files.createDirectories(outageDir.resolve("world"));
            Files.writeString(outageDir.resolve("world").resolve("level.dat"), "outage-world", StandardCharsets.UTF_8);
            ServerKiller.prepareNewLaunchSession(outageDir);
            ClusterSessionState.markHostingDirtyBeforeMcStart(outageDir, "outage-lock-1", 12, 0, false, "", "");

            CloudLockLease lease = new CloudLockLease("outage-lock-1", "OutageHost", 12, 300);
            CloudLockManager.setCurrentSession(lease);
            CloudLockManager.setActiveLockId("outage-lock-1");

            MockRcloneHarness.reset();
            MockRcloneHarness.setRule("lockReadExitCode", "1");
            MockRcloneHarness.setRule("lockReadStderr", "connection timed out");
            boolean renewDuringOutage = CloudLockManager.renewHostingLease(outageDir, mockRclone, b2Target, "OutageHost");
            CloudLockManager.OwnershipVerification writeDuringOutage = CloudLockManager.verifyOwnershipForCloudWrite(
                    outageDir, mockRclone, b2Target, "outage-lock-1", false);
            boolean survivedOutage = !renewDuringOutage
                    && lease.getState() == LeaseState.ACTIVE
                    && !lease.isOwnershipVerified()
                    && writeDuringOutage == CloudLockManager.OwnershipVerification.UNVERIFIED_TRANSIENT
                    && !ClusterSessionState.inspect(outageDir).session().supersededByForceUnlock();

            // Connectivity recovers -> lock still ours -> ownership re-verified!
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"OutageHost\",\"lock_id\":\"outage-lock-1\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            boolean renewRecovered = CloudLockManager.renewHostingLease(outageDir, mockRclone, b2Target, "OutageHost");
            if (survivedOutage && renewRecovered && lease.getState() == LeaseState.ACTIVE && lease.isOwnershipVerified()) {
                System.out.println("  ✓ PASS: Mid-game outage paused cloud writes cleanly without fail-stop and re-verified on recovery");
            } else {
                System.err.println("  ✗ FAIL: Outage resilience contract broken! survived=" + survivedOutage
                        + ", renewRecovered=" + renewRecovered + ", state=" + lease.getState()
                        + ", verified=" + lease.isOwnershipVerified());
                failures++;
            }

            // Now peer Force-Unlocks -> immediate fail-stop marks superseded_by_force_unlock = true
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"admin-force\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            boolean renewAfterForceUnlock = CloudLockManager.renewHostingLease(outageDir, mockRclone, b2Target, "OutageHost");
            ClusterSessionState.RecoveryInspection postFuInsp = ClusterSessionState.inspect(outageDir);
            if (!renewAfterForceUnlock && lease.getState() == LeaseState.LOST
                    && postFuInsp.session().supersededByForceUnlock()
                    && postFuInsp.session().unpushedChanges()) {
                System.out.println("  ✓ PASS: Remote Force Unlock triggered immediate fail-stop and permanent supersession lockout");
            } else {
                System.err.println("  ✗ FAIL: Force Unlock supersede failed! state=" + lease.getState()
                        + ", superseded=" + postFuInsp.session().supersededByForceUnlock());
                failures++;
            }
            ServerKiller.prepareNewLaunchSession(outageDir);

            // Test 2: PaperFlushMonitor & triggerIncrementalPush confirmed vs chat spoofing vs failure + save-on recovery
            PaperFlushMonitor spoofCheck = new PaperFlushMonitor();
            spoofCheck.beginFlushAttempt();
            spoofCheck.observeConsoleLine("[12:00:01 INFO]: <Steve> Saved the game");
            PaperFlushMonitor.FlushResult spoofResult = spoofCheck.awaitCompletion(120L);

            Path incDir = Files.createDirectories(tempRoot.resolve("incremental-flush"));
            Files.createDirectories(incDir.resolve("world"));
            Files.writeString(incDir.resolve("world").resolve("level.dat"), "inc-world", StandardCharsets.UTF_8);
            ClusterManifest.writeLocalTupleAndManifest(incDir, 22, 0, "FlushHost", "");
            ClusterSessionState.markHostingDirtyBeforeMcStart(incDir, "flush-lock-1", 22, 0, false, "", "");
            CloudLockLease flushLease = new CloudLockLease("flush-lock-1", "FlushHost", 12, 300);
            CloudLockManager.setCurrentSession(flushLease);
            CloudLockManager.setActiveLockId("flush-lock-1");

            // 2a: Failed flush ("Unable to save the game") -> issues save-on, aborts push cleanly, incremental_gen stays 0
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"FlushHost\",\"lock_id\":\"flush-lock-1\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":22,\"incremental_gen\":0,\"last_host\":\"FlushHost\"}");

            PaperFlushMonitor failMon = new PaperFlushMonitor();
            StringWriter failConsoleCapture = new StringWriter();
            BufferedWriter failMcStdin = createFlushTriggeringStdin(failConsoleCapture, failMon,
                    "[12:01:00 ERROR]: Unable to save the game (is there enough disk space?)");
            CloudSyncService.triggerIncrementalPush(incDir, mockRclone, b2Target, "10M", failMcStdin, failMon, 5_000L);
            waitUntil(() -> failConsoleCapture.toString().contains("save-on\n"), 5_000L);
            Thread.sleep(250);
            boolean noCopyOnFailedFlush = MockRcloneHarness.getRecordedInvocations().stream().noneMatch(i -> i.startsWith("copy"));
            int incGenAfterFail = ClusterManifest.readLocalIncrementalGen(incDir);

            // 2b: Confirmed flush ("Saved the game") -> issues save-on, pushes with --bwlimit, increments only incremental_gen -> 22.1
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"FlushHost\",\"lock_id\":\"flush-lock-1\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":22,\"incremental_gen\":0,\"last_host\":\"FlushHost\"}");

            PaperFlushMonitor okMon = new PaperFlushMonitor();
            StringWriter okConsoleCapture = new StringWriter();
            BufferedWriter okMcStdin = createFlushTriggeringStdin(okConsoleCapture, okMon,
                    "[12:02:00 INFO]: Saved the game");
            CloudSyncService.triggerIncrementalPush(incDir, mockRclone, b2Target, "10M", okMcStdin, okMon, 5_000L);
            boolean manifestUpdated = waitUntil(() -> {
                try {
                    return ClusterManifest.readLocalIncrementalGen(incDir) == 1
                            && Files.exists(MockRcloneHarness.MANIFEST_FILE);
                } catch (Exception e) {
                    return false;
                }
            }, 6_000L);
            CloudGenerationResult postIncManifest = ClusterManifest.checkCloudGeneration(incDir, mockRclone, b2Target);
            ClusterSessionState.RecoveryInspection postIncSession = ClusterSessionState.inspect(incDir);
            boolean copyRanWithBw = MockRcloneHarness.getRecordedInvocations().stream()
                    .anyMatch(i -> i.startsWith("copy") && i.contains("--bwlimit 10M"));

            if (!spoofResult.confirmed()
                    && failConsoleCapture.toString().contains("save-on") && noCopyOnFailedFlush && incGenAfterFail == 0
                    && manifestUpdated && postIncManifest.generation() == 22 && postIncManifest.incrementalGen() == 1
                    && !postIncManifest.lastSaveTimestamp().isBlank() && copyRanWithBw
                    && postIncSession.session().unpushedChanges()) {
                System.out.println("  ✓ PASS: PaperFlushMonitor rejected chat spoof, ran save-on after failure, and committed Gen #22.1 only on confirmed flush");
            } else {
                System.err.println("  ✗ FAIL: Incremental flush checks failed! spoofConfirmed=" + spoofResult.confirmed()
                        + ", noCopyOnFail=" + noCopyOnFailedFlush + ", incAfterFail=" + incGenAfterFail
                        + ", manifestUpdated=" + manifestUpdated
                        + ", cloudTuple=" + postIncManifest.worldTuple().format()
                        + ", unpushed=" + postIncSession.session().unpushedChanges());
                failures++;
            }

            // Test 3: ServerKiller.cleanup refuses push on crashed Paper (exit=1), pushes only on clean exit (exit=0)
            Path crashExitDir = Files.createDirectories(tempRoot.resolve("crash-exit-guard"));
            Files.createDirectories(crashExitDir.resolve("world"));
            Files.writeString(crashExitDir.resolve("world").resolve("level.dat"), "crash-world", StandardCharsets.UTF_8);
            ClusterManifest.writeLocalTupleAndManifest(crashExitDir, 30, 0, "ExitHost", "");

            ServerKiller.prepareNewLaunchSession(crashExitDir);
            String crashLock = "crash-exit-lock";
            ClusterSessionState.markHostingDirtyBeforeMcStart(crashExitDir, crashLock, 30, 0, false, "", "");
            CloudLockManager.setCurrentSession(new CloudLockLease(crashLock, "ExitHost", 12, 300));
            CloudLockManager.setActiveLockId(crashLock);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"ExitHost\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    crashLock, DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":30,\"incremental_gen\":0,\"last_host\":\"ExitHost\"}");

            Process nonZeroMcProc = spawnExitProcess(1);
            CleanupResult crashCleanup = ServerKiller.cleanup(
                    crashExitDir, crashExitDir.resolve(".server_active.lock"), mockRclone, b2Target,
                    "ExitHost", 12, "10M", nonZeroMcProc, null, true);
            boolean noPushOnCrash = MockRcloneHarness.getRecordedInvocations().stream().noneMatch(i -> i.startsWith("copy"));
            boolean dirtyRetainedOnCrash = ClusterSessionState.inspect(crashExitDir).session().unpushedChanges();

            // Clean exit (exit=0) DOES push -> Gen #31 & clears dirty
            ServerKiller.prepareNewLaunchSession(crashExitDir);
            String cleanLock = "clean-exit-lock";
            ClusterSessionState.markHostingDirtyBeforeMcStart(crashExitDir, cleanLock, 30, 0, false, "", "");
            CloudLockManager.setCurrentSession(new CloudLockLease(cleanLock, "ExitHost", 12, 300));
            CloudLockManager.setActiveLockId(cleanLock);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"ExitHost\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    cleanLock, DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":30,\"incremental_gen\":0,\"last_host\":\"ExitHost\"}");

            Process zeroMcProc = spawnExitProcess(0);
            CleanupResult cleanCleanup = ServerKiller.cleanup(
                    crashExitDir, crashExitDir.resolve(".server_active.lock"), mockRclone, b2Target,
                    "ExitHost", 12, "10M", zeroMcProc, null, true);
            boolean dirtyClearedOnClean = !ClusterSessionState.inspect(crashExitDir).session().unpushedChanges();
            CloudGenerationResult cleanExitManifest = ClusterManifest.checkCloudGeneration(crashExitDir, mockRclone, b2Target);

            if (crashCleanup != CleanupResult.CLOUD_SYNCED && noPushOnCrash && dirtyRetainedOnCrash
                    && cleanCleanup == CleanupResult.CLOUD_SYNCED && dirtyClearedOnClean
                    && ClusterManifest.SAVE_SOURCE_OFFLINE_PUSH.equals(cleanExitManifest.lastSaveSource())
                    && ClusterManifest.readLocalGeneration(crashExitDir) == 31) {
                System.out.println("  ✓ PASS: Crash exit withheld push; clean exit synced to Gen #31 without claiming an unconfirmed flush timestamp");
            } else {
                System.err.println("  ✗ FAIL: Teardown exit-code guard failed! crashRes=" + crashCleanup
                        + ", noPushOnCrash=" + noPushOnCrash + ", dirtyCrash=" + dirtyRetainedOnCrash
                        + ", cleanRes=" + cleanCleanup + ", dirtyClear=" + dirtyClearedOnClean
                        + ", saveSource=" + cleanExitManifest.lastSaveSource());
                failures++;
            }

            // Test 4: Playit PID reaper mismatch guard (never kills unrelated live process) & PlayitOutputFilter conflict signals
            Path pidDir = Files.createDirectories(tempRoot.resolve("playit-reaper"));
            Process unrelatedProc = spawnSleepingJavaSubprocess();
            try {
                // Mismatched command ('java' != 'playit') AND mismatched start time must NEVER be killed
                ClusterSessionState.updatePlayitProcessInfo(pidDir, unrelatedProc.pid(),
                        DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(600)));
                PlayitService.ReapResult reapResult = PlayitService.reapOrphanedPlayitProcess(pidDir);
                boolean unrelatedStillAlive = unrelatedProc.isAlive();
                boolean pidRetained = ClusterSessionState.inspect(pidDir).session().playitPid() == unrelatedProc.pid();
                boolean missingStartRejected = !PlayitService.isMatchingPlayitProcessHandle(
                        unrelatedProc.pid(), "", unrelatedProc.pid(), "playit.exe", java.util.Optional.empty());

                PlayitOutputFilter explicitFilter = new PlayitOutputFilter();
                boolean explicitConflict = explicitFilter.checkForTunnelConflict("ERROR control session expired (session not setup)");
                PlayitOutputFilter burstFilter = new PlayitOutputFilter();
                boolean recon1 = burstFilter.checkForTunnelConflict("reconnecting control channel");
                boolean recon2 = burstFilter.checkForTunnelConflict("reconnecting control channel");
                boolean recon3 = burstFilter.checkForTunnelConflict("reconnecting control channel");
                PlayitOutputFilter startupHandshakeFilter = new PlayitOutputFilter();
                Instant t0 = Instant.parse("2026-12-16T12:05:22Z");
                boolean setupWarn1 = startupHandshakeFilter.checkForTunnelConflict(
                        "2026-12-16T12:05:22.860724Z  WARN playit_agent_core::agent_control::maintained_control: session expired reason=SessionNotSetup", t0);
                boolean setupWarn2 = startupHandshakeFilter.checkForTunnelConflict(
                        "2026-12-16T12:05:25.030731Z  WARN playit_agent_core::agent_control::maintained_control: session expired reason=SessionNotSetup", t0.plusSeconds(2));
                boolean setupWarn3 = startupHandshakeFilter.checkForTunnelConflict(
                        "2026-12-16T12:05:30.000000Z  WARN playit_agent_core::agent_control::maintained_control: session expired reason=SessionNotSetup", t0.plusSeconds(7));

                if (unrelatedStillAlive && pidRetained
                        && reapResult == PlayitService.ReapResult.BLOCKED_UNVERIFIED
                        && missingStartRejected && explicitConflict && !recon1 && !recon2 && recon3
                        && !setupWarn1 && !setupWarn2 && setupWarn3) {
                    System.out.println("  ✓ PASS: Playit reaper preserved ambiguous PID metadata, suppressed routine SessionNotSetup handshake warnings, and caught real tunnel conflicts");
                } else {
                    System.err.println("  ✗ FAIL: Playit reaper/conflict check failed! alive=" + unrelatedStillAlive
                            + ", pidRetained=" + pidRetained + ", reap=" + reapResult
                            + ", missingStartRejected=" + missingStartRejected + ", explicit=" + explicitConflict
                            + ", recon=" + recon1 + "/" + recon2 + "/" + recon3
                            + ", setupWarn=" + setupWarn1 + "/" + setupWarn2 + "/" + setupWarn3);
                    failures++;
                }
            } finally {
                unrelatedProc.destroyForcibly();
            }

            // Test 5: PaperFlushMonitor readiness, Command exception fast-fail, and boot-time stop flush skip
            Path bootStopDir = Files.createDirectories(tempRoot.resolve("boot-stop"));
            PaperFlushMonitor readinessMon = new PaperFlushMonitor();
            boolean initiallyReady = readinessMon.isServerReady();
            readinessMon.observeConsoleLine("[04:06:00 INFO]: <Steve> Done (1.0s)! For help, type \"help\"");
            boolean spoofedReady = readinessMon.isServerReady();
            readinessMon.observeConsoleLine("[04:06:37] [Server thread/INFO]: Done (76.968s)! For help, type \"help\"");
            boolean realReady = readinessMon.isServerReady();

            readinessMon.beginFlushAttempt();
            readinessMon.observeConsoleLine("[04:06:37] [Server thread/INFO]: <Steve> Command exception: /save-all flush");
            PaperFlushMonitor.FlushResult spoofCmdExRes = readinessMon.awaitCompletion(80L);
            boolean ignoredSpoofedCmdEx = !spoofCmdExRes.confirmed() && spoofCmdExRes.detail().contains("Timed out");

            readinessMon.beginFlushAttempt();
            readinessMon.observeConsoleLine("[04:06:37] [Server thread/ERROR]: Command exception: /save-all flush");
            PaperFlushMonitor.FlushResult cmdExRes = readinessMon.awaitCompletion(2_000L);

            readinessMon.beginFlushAttempt();
            readinessMon.observeConsoleLine("[04:06:37] [Server thread/INFO]: System chat: An unexpected error occurred while trying to execute that command");
            PaperFlushMonitor.FlushResult sysChatErrRes = readinessMon.awaitCompletion(2_000L);

            readinessMon.beginFlushAttempt();
            readinessMon.observeConsoleLine("[21:04:43] [Server thread/INFO]: <Steve> System chat: Saved the game");
            PaperFlushMonitor.FlushResult spoofSysChatSaveRes = readinessMon.awaitCompletion(80L);

            readinessMon.beginFlushAttempt();
            readinessMon.observeConsoleLine("[21:04:43] [Server thread/INFO]: System chat: Saved the game");
            PaperFlushMonitor.FlushResult sysChatSaveRes = readinessMon.awaitCompletion(2_000L);

            readinessMon.beginFlushAttempt();
            readinessMon.observeConsoleLine("[21:04:43] [Server thread/INFO]: System chat: Saved the world");
            PaperFlushMonitor.FlushResult sysChatWorldSaveRes = readinessMon.awaitCompletion(2_000L);

            ServerKiller.prepareNewLaunchSession(bootStopDir);
            PaperFlushMonitor bootMon = new PaperFlushMonitor();
            PaperFlushMonitor.registerForWorkspace(bootStopDir, bootMon);
            StringWriter bootStopCapture = new StringWriter();
            Process bootProc = spawnSleepingJavaSubprocess();
            try (BufferedWriter bootStdin = new BufferedWriter(bootStopCapture)) {
                ServerKiller.requestGracefulStop(bootStopDir, bootProc, bootStdin);
            } finally {
                bootProc.destroyForcibly();
                PaperFlushMonitor.clearForWorkspace(bootStopDir);
            }

            ServerKiller.prepareNewLaunchSession(bootStopDir);
            PaperFlushMonitor readyMon = new PaperFlushMonitor();
            PaperFlushMonitor.registerForWorkspace(bootStopDir, readyMon);
            readyMon.observeConsoleLine("[04:06:37] [Server thread/INFO]: Done (1.0s)! For help, type \"help\"");
            StringWriter readyStopCapture = new StringWriter();
            Process readyProc = spawnSleepingJavaSubprocess();
            boolean gracefulSysChatStopOk;
            try (BufferedWriter readyStdin = createFlushTriggeringStdin(
                    readyStopCapture, readyMon, "[21:04:43] [Server thread/INFO]: System chat: Saved the game")) {
                gracefulSysChatStopOk = ServerKiller.requestGracefulStop(bootStopDir, readyProc, readyStdin);
            } finally {
                readyProc.destroyForcibly();
                PaperFlushMonitor.clearForWorkspace(bootStopDir);
            }

            String bootWritten = bootStopCapture.toString();
            String readyWritten = readyStopCapture.toString();
            if (!initiallyReady && !spoofedReady && realReady && ignoredSpoofedCmdEx
                    && !cmdExRes.confirmed() && cmdExRes.detail().contains("failure")
                    && !sysChatErrRes.confirmed() && sysChatErrRes.detail().contains("failure")
                    && !spoofSysChatSaveRes.confirmed()
                    && sysChatSaveRes.confirmed() && sysChatWorldSaveRes.confirmed()
                    && gracefulSysChatStopOk
                    && !bootWritten.contains("save-all flush") && bootWritten.contains("stop\n")
                    && readyWritten.contains("save-all flush\n") && readyWritten.contains("stop\n")) {
                System.out.println("  ✓ PASS: PaperFlushMonitor confirmed Paper 26.3 System chat saves, blocked chat spoofs, caught command exceptions, and ServerKiller skipped boot flush");
            } else {
                System.err.println("  ✗ FAIL: Boot/command-exception flush checks failed! ready="
                        + initiallyReady + "/" + spoofedReady + "/" + realReady
                        + ", cmdEx=" + cmdExRes.detail() + ", sysChat=" + sysChatErrRes.detail()
                        + ", sysChatSave=" + sysChatSaveRes.confirmed() + "/" + sysChatWorldSaveRes.confirmed()
                        + ", spoofSysChatSave=" + spoofSysChatSaveRes.confirmed()
                        + ", gracefulSysChatStopOk=" + gracefulSysChatStopOk
                        + ", bootWritten=" + bootWritten + ", readyWritten=" + readyWritten);
                failures++;
            }

        } finally {
            ServerKiller.prepareNewLaunchSession();
            MockRcloneHarness.teardown();
            deleteRecursively(tempRoot);
        }

        System.out.println("--------------------------------------------------------------------------------");
        if (failures == 0) {
            System.out.println("[RESULT] ALL OUTAGE & FLUSH INVARIANT ASSERTIONS PASSED.\n");
            System.exit(0);
        } else {
            System.err.printf("[RESULT] %d ASSERTIONS FAILED.\n\n", failures);
            System.exit(1);
        }
    }

    private static BufferedWriter createFlushTriggeringStdin(
            StringWriter capture,
            PaperFlushMonitor monitor,
            String responseLine
    ) {
        return new BufferedWriter(capture) {
            @Override
            public void write(String s) throws IOException {
                super.write(s);
                if (s != null && s.contains("save-all flush")) {
                    monitor.observeConsoleLine(responseLine);
                }
            }

            @Override
            public void write(String str, int off, int len) throws IOException {
                super.write(str, off, len);
                String part = str.substring(off, off + len);
                if (part.contains("save-all flush")) {
                    monitor.observeConsoleLine(responseLine);
                }
            }
        };
    }

    private static Process spawnExitProcess(int code) throws Exception {
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        ProcessBuilder pb = win
                ? new ProcessBuilder("cmd.exe", "/c", "exit", String.valueOf(code))
                : new ProcessBuilder("sh", "-c", "exit " + code);
        Process p = pb.start();
        p.waitFor();
        return p;
    }

    private static Process spawnSleepingJavaSubprocess() throws Exception {
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        return (win
                ? new ProcessBuilder("cmd.exe", "/c", "ping -n 30 127.0.0.1 >nul")
                : new ProcessBuilder("sh", "-c", "sleep 30"))
                .start();
    }

    private static boolean waitUntil(Check cond, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.ok()) return true;
            Thread.sleep(50L);
        }
        return cond.ok();
    }

    @FunctionalInterface
    private interface Check {
        boolean ok();
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
