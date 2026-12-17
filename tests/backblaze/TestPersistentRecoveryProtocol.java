import com.cluster.app.RecoveryCoordinator;
import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.util.ClusterUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;

/**
 * Hermetic verification of persistent recovery workflows, v2.1.16 legacy migration
 * (Case A / Case B / Case C / Case D), pre-reset Emergency Mode exception,
 * Guarded Force Unlock preflight/revalidation, version-gate-only publishing,
 * and tuple-aware zero-egress skipping.
 */
public class TestPersistentRecoveryProtocol {

    public static void main(String[] args) throws Exception {
        System.out.println("================================================================================");
        System.out.println("  [NEW UNIT TEST] Persistent Recovery, Migration, Force Unlock & Version Gate   ");
        System.out.println("================================================================================");

        int failures = 0;
        MockRcloneHarness.setup();
        String mockRclone = MockRcloneHarness.getMockRclonePath();
        String b2Target = "CLUSTER:unit-test-bucket/server";
        Path tempRoot = Files.createTempDirectory("test-persistent-recovery");

        try {
            // Test 1: Aventador v2.1.16 migration (.lost_host_recovery.json + legacy .cluster_session + newer level.dat)
            // Subtest 1a: Resume This Local Save -> matching (34,0), preserves backup, acquires lock, skips pull, clears marker
            Path aventadorResumeDir = createSampleWorld(tempRoot.resolve("aventador-resume"), 34, 0, true);
            Files.writeString(aventadorResumeDir.resolve(".cluster_session"), "{\"base_generation\":34}", StandardCharsets.UTF_8);
            Files.writeString(aventadorResumeDir.resolve(".lost_host_recovery.json"),
                    "{\"reason\":\"Lease lost on old version\",\"base_generation\":34,\"old_lock_id\":\"old-v2116-lock\"}",
                    StandardCharsets.UTF_8);

            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"prev-release\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":34,\"incremental_gen\":0,\"last_host\":\"Aventador\",\"min_orchestrator_version\":\"2.2.0\",\"timestamp\":\""
                            + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(600)) + "\"}");

            RecoveryCoordinator.RecoveryProbe aventadorProbe = RecoveryCoordinator.probe(aventadorResumeDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome resumeOutcome = RecoveryCoordinator.executeCaseCLocalResume(
                    aventadorResumeDir, mockRclone, b2Target, "Aventador", 12, 300, aventadorProbe);
            ClusterSessionState.RecoveryInspection postResumeInsp = ClusterSessionState.inspect(aventadorResumeDir);
            boolean backupCreated1a = hasDirectoryEntry(aventadorResumeDir.resolve("backups"));
            boolean pushedAfterResume = CloudSyncService.pushToB2(
                    aventadorResumeDir, mockRclone, b2Target, "Aventador", 12, "10M", true);

            if (aventadorProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_MATCHING_TUPLE
                    && resumeOutcome.success() && resumeOutcome.shouldSkipWorldPull()
                    && backupCreated1a && !Files.exists(aventadorResumeDir.resolve(".lost_host_recovery.json"))
                    && postResumeInsp.session().unpushedChanges() && !postResumeInsp.session().supersededByForceUnlock()
                    && pushedAfterResume && ClusterManifest.readLocalGeneration(aventadorResumeDir) == 35) {
                System.out.println("  ✓ PASS: Legacy v2.1.16 Aventador migration resumed newer local Gen #34 cleanly and pushed to Gen #35");
            } else {
                System.err.println("  ✗ FAIL: Aventador local resume migration failed! case=" + aventadorProbe.recoveryCase()
                        + ", outcome=" + resumeOutcome.message() + ", backup=" + backupCreated1a
                        + ", pushed=" + pushedAfterResume + ", gen=" + ClusterManifest.readLocalGeneration(aventadorResumeDir));
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 1b: --force may replace local files but must never override a foreign active cloud lock
            Path forcePullGuardDir = createSampleWorld(tempRoot.resolve("force-pull-lock-guard"), 34, 0, false);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"LiveHost\",\"lock_id\":\"live-force-pull-lock\","
                    + "\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(Instant.now()) + "\"}");
            boolean forcePullOverForeignLock = CloudSyncService.pullFromB2(
                    forcePullGuardDir, mockRclone, b2Target, 12, true,
                    -1, -1, -1.0, true, true);
            boolean noWorldCopyOverForeignLock = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(inv -> inv.startsWith("copy"));
            if (!forcePullOverForeignLock && noWorldCopyOverForeignLock
                    && Files.exists(forcePullGuardDir.resolve("world").resolve("level.dat"))) {
                System.out.println("  ✓ PASS: Force pull refused a foreign active cloud lock and preserved local world files");
            } else {
                System.err.println("  ✗ FAIL: Force pull bypassed the foreign lock! success=" + forcePullOverForeignLock
                        + ", noCopy=" + noWorldCopyOverForeignLock);
                failures++;
            }

            // Test 1c: Stash & Pull stops if cloud save version changes after confirmation and lock acquisition
            Path changedTupleDir = createSampleWorld(tempRoot.resolve("changed-tuple-before-pull"), 34, 0, true);
            Files.writeString(changedTupleDir.resolve(".cluster_session"), "{\"base_generation\":34}", StandardCharsets.UTF_8);
            Files.writeString(changedTupleDir.resolve(".lost_host_recovery.json"),
                    "{\"reason\":\"Superseded local save\",\"base_generation\":34}", StandardCharsets.UTF_8);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"prior-release\",\"released\":true,"
                    + "\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":34,\"incremental_gen\":0,\"min_orchestrator_version\":\"2.2.0\"}");
            RecoveryCoordinator.RecoveryProbe changedTupleProbe =
                    RecoveryCoordinator.probe(changedTupleDir, mockRclone, b2Target);
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":35,\"incremental_gen\":0,\"min_orchestrator_version\":\"2.2.0\"}");
            RecoveryCoordinator.RecoveryActionOutcome changedTupleOutcome =
                    RecoveryCoordinator.executeCaseCStashAndPull(
                            changedTupleDir, mockRclone, b2Target, "Aventador", 12, 300, changedTupleProbe);
            boolean noCopyOnChangedTuple = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(inv -> inv.startsWith("copy"));
            boolean localRecoveryStillMarked = ClusterSessionState.inspect(changedTupleDir)
                    .session().supersededByForceUnlock();
            if (changedTupleProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_MATCHING_TUPLE
                    && !changedTupleOutcome.success() && noCopyOnChangedTuple && localRecoveryStillMarked
                    && Files.exists(changedTupleDir.resolve("world").resolve("level.dat"))) {
                System.out.println("  ✓ PASS: Stash & Pull stopped before copying when cloud world changed after confirmation");
            } else {
                System.err.println("  ✗ FAIL: Stash & Pull did not stop on changed cloud world! case="
                        + changedTupleProbe.recoveryCase() + ", success=" + changedTupleOutcome.success()
                        + ", noCopy=" + noCopyOnChangedTuple + ", recoveryMarked=" + localRecoveryStillMarked);
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 1d: Admin runtime publish must not mutate the generation while a local hosting session lock exists
            Path adminDuringHostDir = createSampleWorld(tempRoot.resolve("admin-publish-during-host"), 34, 0, false);
            Files.writeString(adminDuringHostDir.resolve(".server_active.lock"), "{\"host\":\"LiveHost\"}", StandardCharsets.UTF_8);
            MockRcloneHarness.reset();
            boolean adminPublishDuringHost = CloudSyncService.publishAdminUpdate(adminDuringHostDir, mockRclone, b2Target);
            if (!adminPublishDuringHost && MockRcloneHarness.getRecordedInvocations().isEmpty()) {
                System.out.println("  ✓ PASS: Admin distribution publish was blocked before cloud mutation during local hosting");
            } else {
                System.err.println("  ✗ FAIL: Admin publish was not blocked during hosting! success=" + adminPublishDuringHost
                        + ", invocations=" + MockRcloneHarness.getRecordedInvocations());
                failures++;
            }
            Files.deleteIfExists(adminDuringHostDir.resolve(".server_active.lock"));
            CloudLockManager.setActiveLockId("preboot-host-lock");
            CloudLockManager.setCurrentSession(new com.cluster.cloud.lock.CloudLockLease(
                    "preboot-host-lock", "LiveHost", 12, 300));
            MockRcloneHarness.reset();
            boolean adminPublishDuringPreboot = CloudSyncService.publishAdminUpdate(adminDuringHostDir, mockRclone, b2Target);
            boolean noPrebootPublishCalls = MockRcloneHarness.getRecordedInvocations().isEmpty();
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);
            if (!adminPublishDuringPreboot && noPrebootPublishCalls) {
                System.out.println("  ✓ PASS: Admin publishing was blocked while a hosting lock was acquired but server startup was still in progress");
            } else {
                System.err.println("  ✗ FAIL: Admin publishing was not blocked during preboot! success="
                        + adminPublishDuringPreboot + ", invocations=" + MockRcloneHarness.getRecordedInvocations());
                failures++;
            }

            // Subtest 1e: Stash & Pull with world/level.dat newer than cloud manifest (Newer-Local-File Guard bypassed intentionally)
            Path aventadorStashDir = createSampleWorld(tempRoot.resolve("aventador-stash"), 34, 0, true);
            Files.writeString(aventadorStashDir.resolve(".cluster_session"), "{\"base_generation\":34}", StandardCharsets.UTF_8);
            Files.writeString(aventadorStashDir.resolve(".lost_host_recovery.json"),
                    "{\"reason\":\"Lease lost on old version\",\"base_generation\":34,\"old_lock_id\":\"old-v2116-lock\"}",
                    StandardCharsets.UTF_8);

            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"prev-release\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":34,\"incremental_gen\":0,\"last_host\":\"CoHost\",\"min_orchestrator_version\":\"2.2.0\",\"timestamp\":\""
                            + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(3600)) + "\"}");

            RecoveryCoordinator.RecoveryProbe stashProbe = RecoveryCoordinator.probe(aventadorStashDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome stashOutcome = RecoveryCoordinator.executeCaseCStashAndPull(
                    aventadorStashDir, mockRclone, b2Target, "Aventador", 12, 300, stashProbe);
            ClusterSessionState.RecoveryInspection postStashInsp = ClusterSessionState.inspect(aventadorStashDir);
            if (stashOutcome.success()
                    && hasDirectoryEntry(aventadorStashDir.resolve("backups"))
                    && !Files.exists(aventadorStashDir.resolve(".lost_host_recovery.json"))
                    && !postStashInsp.session().unpushedChanges()
                    && !postStashInsp.session().supersededByForceUnlock()) {
                System.out.println("  ✓ PASS: Case C Stash & Pull quarantined newer local world, bypassed Newer-Local-File Guard, and cleared markers");
            } else {
                System.err.println("  ✗ FAIL: Case C Stash & Pull failed! success=" + stashOutcome.success()
                        + ", msg=" + stashOutcome.message()
                        + ", unpushed=" + postStashInsp.session().unpushedChanges());
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 2: Cloud ahead (35.0 vs local 34.0) blocks Local Resume (CASE_C_STASH_ONLY), Foreign lock blocks (CASE_C_BLOCKED_FOREIGN_HOST)
            Path advancedCloudDir = createSampleWorld(tempRoot.resolve("cloud-advanced"), 34, 0, false);
            ClusterSessionState.markHostingDirtyBeforeMcStart(advancedCloudDir, "old-lock", 34, 0, false, "", "");
            ClusterSessionState.markSupersededByForceUnlock(advancedCloudDir);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"t1\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":35,\"incremental_gen\":0,\"last_host\":\"OtherHost\"}");
            RecoveryCoordinator.RecoveryProbe advProbe = RecoveryCoordinator.probe(advancedCloudDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome blockedResume = RecoveryCoordinator.executeCaseCLocalResume(
                    advancedCloudDir, mockRclone, b2Target, "Tester", 12, 300, advProbe);

            MockRcloneHarness.setLockJson("{\"host\":\"OtherHost\",\"lock_id\":\"foreign-live\",\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(Instant.now()) + "\"}");
            RecoveryCoordinator.RecoveryProbe foreignProbe = RecoveryCoordinator.probe(advancedCloudDir, mockRclone, b2Target);
            if (advProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_STASH_ONLY
                    && !blockedResume.success()
                    && foreignProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_BLOCKED_FOREIGN_HOST) {
                System.out.println("  ✓ PASS: Case C blocks local resume when cloud advanced (Gen #35) and blocks when foreign host holds lock");
            } else {
                System.err.println("  ✗ FAIL: Case C guard failed! advCase=" + advProbe.recoveryCase()
                        + ", blockedResume=" + blockedResume.success() + ", foreignCase=" + foreignProbe.recoveryCase());
                failures++;
            }

            // Test 3: Case A Owned Normal -> Push & Unlock
            Path caseADir = createSampleWorld(tempRoot.resolve("case-a-owned"), 10, 1, false);
            String caseALock = "case-a-lock-id";
            ClusterSessionState.markHostingDirtyBeforeMcStart(caseADir, caseALock, 10, 1, false, "", "");
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"HostA\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    caseALock, DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":10,\"incremental_gen\":1,\"last_host\":\"HostA\"}");
            RecoveryCoordinator.RecoveryProbe caseAProbe = RecoveryCoordinator.probe(caseADir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome caseAPush = RecoveryCoordinator.executeCaseAPushAndUnlock(
                    caseADir, mockRclone, b2Target, "HostA", 12, "10M", caseAProbe, s -> {});
            ClusterSessionState.RecoveryInspection postCaseA = ClusterSessionState.inspect(caseADir);
            CloudLockInspection postCaseALock = CloudLockManager.inspectCloudLock(caseADir, mockRclone, b2Target);
            if (caseAProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_A_OWNED_NORMAL
                    && caseAPush.success()
                    && ClusterManifest.readLocalGeneration(caseADir) == 11
                    && !postCaseA.session().unpushedChanges()
                    && postCaseA.session().activeLockId().isEmpty()
                    && postCaseALock.status() == CloudLockInspection.Status.RELEASED) {
                System.out.println("  ✓ PASS: Case A Push & Unlock pushed dirty local world (Gen #10.1 -> #11.0) and released lock");
            } else {
                System.err.println("  ✗ FAIL: Case A Push & Unlock failed! case=" + caseAProbe.recoveryCase()
                        + ", ok=" + caseAPush.success() + ", msg=" + caseAPush.message());
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 4: Pre-Reset Emergency Restart Exception vs Expired Reset Window vs Normal Dirty Quota Outage
            Path emPreResetDir = createSampleWorld(tempRoot.resolve("emergency-prereset"), 20, 0, false);
            String futureReset = DateTimeFormatter.ISO_INSTANT.format(Instant.now().plusSeconds(3600));
            ClusterSessionState.activateEmergencyReservation(emPreResetDir, "EmHost", 20, "em-pre-lock", futureReset);
            MockRcloneHarness.reset();
            MockRcloneHarness.setRule("lockReadExitCode", "1");
            MockRcloneHarness.setRule("lockReadStderr", "403 storage cap exceeded quota_exceeded");
            MockRcloneHarness.setRule("manifestReadExitCode", "1");
            MockRcloneHarness.setRule("manifestReadStderr", "403 quota exceeded");

            RecoveryCoordinator.RecoveryProbe emPreProbe = RecoveryCoordinator.probe(emPreResetDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome emPreResume = RecoveryCoordinator.executeCaseAResumeHosting(
                    emPreResetDir, mockRclone, b2Target, "EmHost", 12, 300, emPreProbe);

            // Expired quota reset window must fail closed!
            String pastReset = DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(60));
            ClusterSessionState.activateEmergencyReservation(emPreResetDir, "EmHost", 20, "em-post-lock", pastReset);
            RecoveryCoordinator.RecoveryProbe emPostResetProbe = RecoveryCoordinator.probe(emPreResetDir, mockRclone, b2Target);

            // Normal dirty save hitting QUOTA_EXCEEDED must NEVER allow offline resume!
            Path normalDirtyQuotaDir = createSampleWorld(tempRoot.resolve("normal-dirty-quota"), 20, 0, false);
            ClusterSessionState.markHostingDirtyBeforeMcStart(normalDirtyQuotaDir, "norm-lock", 20, 0, false, "", "");
            RecoveryCoordinator.RecoveryProbe normalQuotaProbe = RecoveryCoordinator.probe(normalDirtyQuotaDir, mockRclone, b2Target);

            if (emPreProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_B_EMERGENCY_PRE_RESET
                    && emPreResume.success() && emPreResume.shouldSkipWorldPull()
                    && !EmergencyHosting.canResumeEmergencyOfflineBeforeReset(emPreResetDir)
                    && emPostResetProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_B_CLOUD_UNREACHABLE_HOLD
                    && normalQuotaProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_B_CLOUD_UNREACHABLE_HOLD) {
                System.out.println("  ✓ PASS: Pre-reset Emergency offline resume permitted before reset only; refused post-reset & for normal dirty saves");
            } else {
                System.err.println("  ✗ FAIL: Pre-reset Emergency exception boundary failed! emPre=" + emPreProbe.recoveryCase()
                        + ", emPost=" + emPostResetProbe.recoveryCase() + ", normalQuota=" + normalQuotaProbe.recoveryCase());
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 5: Guarded Force Unlock Preflight & Post-Confirmation Revalidation Abort
            Path fuDir = createSampleWorld(tempRoot.resolve("force-unlock"), 40, 2, false);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"HolderA\",\"lock_id\":\"fu-lock-1\",\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(1200)) + "\"}");
            MockRcloneHarness.setRule("manifestMissing", "true");
            CloudLockManager.ForceUnlockPreflight blockedMissingMan = CloudLockManager.prepareForceUnlock(fuDir, mockRclone, b2Target);

            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"HolderA\",\"lock_id\":\"fu-lock-1\",\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(1200)) + "\"}");
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":40,\"incremental_gen\":2,\"last_host\":\"HolderA\"}");
            CloudLockManager.ForceUnlockPreflight readyPreflight = CloudLockManager.prepareForceUnlock(fuDir, mockRclone, b2Target);

            // Simulate HolderA completing an incremental push while operator was staring at confirmation dialog!
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":40,\"incremental_gen\":3,\"last_host\":\"HolderA\"}");
            CloudLockManager.ForceUnlockExecutionResult abortedExec =
                    CloudLockManager.executeGuardedForceUnlock(fuDir, mockRclone, b2Target, readyPreflight);
            boolean noTombstoneWrittenOnChanged = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(inv -> inv.startsWith("rcat"));

            // Now repeat with unchanged state -> succeeds cleanly
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"HolderA\",\"lock_id\":\"fu-lock-2\",\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(1200)) + "\"}");
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":40,\"incremental_gen\":3,\"last_host\":\"HolderA\"}");
            CloudLockManager.ForceUnlockPreflight readyPreflight2 = CloudLockManager.prepareForceUnlock(fuDir, mockRclone, b2Target);
            CloudLockManager.ForceUnlockExecutionResult okExec =
                    CloudLockManager.executeGuardedForceUnlock(fuDir, mockRclone, b2Target, readyPreflight2);

            if (blockedMissingMan.status() == CloudLockManager.ForceUnlockPreflight.Status.BLOCKED
                    && readyPreflight.status() == CloudLockManager.ForceUnlockPreflight.Status.READY
                    && !abortedExec.unlocked() && abortedExec.revalidationChanged() && noTombstoneWrittenOnChanged
                    && okExec.unlocked()) {
                System.out.println("  ✓ PASS: Guarded Force Unlock blocks on missing manifest, aborts when state changes mid-confirm, and unlocks when unchanged");
            } else {
                System.err.println("  ✗ FAIL: Guarded Force Unlock checks failed! blockedMan=" + blockedMissingMan.status()
                        + ", aborted=" + abortedExec.detailMessage() + ", ok=" + okExec.unlocked());
                failures++;
            }

            // Test 6: publishVersionGateOnly (preserves generation) & Version Gate enforcement & Tuple Zero-Egress
            Path vgateDir = createSampleWorld(tempRoot.resolve("version-gate"), 50, 2, false);
            MockRcloneHarness.reset();
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":50,\"incremental_gen\":2,\"last_host\":\"AdminHost\",\"min_orchestrator_version\":\"2.1.16\"}");
            boolean gateUpdated = CloudSyncService.publishVersionGateOnly(vgateDir, mockRclone, b2Target);
            String writtenManifest = Files.readString(MockRcloneHarness.MANIFEST_FILE, StandardCharsets.UTF_8);
            CloudGenerationResult checkVgate = ClusterManifest.checkCloudGeneration(vgateDir, mockRclone, b2Target);

            // Version gate blocks newer required version
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":50,\"incremental_gen\":2,\"last_host\":\"AdminHost\",\"min_orchestrator_version\":\"99.0.0\"}");
            ClusterSessionState.markHostingDirtyBeforeMcStart(vgateDir, "vg-lock", 50, 2, false, "", "");
            RecoveryCoordinator.RecoveryProbe vgProbe = RecoveryCoordinator.probe(vgateDir, mockRclone, b2Target);

            // Tuple zero-egress: local (50, 1) vs cloud (50, 2) must run dry-run (not short-circuit 0 MB), while (50, 2) == (50, 2) returns 0.0 MB cleanly
            ClusterSessionState.completeCleanCloudSync(vgateDir, 50, 1);
            MockRcloneHarness.reset();
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":50,\"incremental_gen\":2,\"last_host\":\"AdminHost\"}");
            CloudSyncService.estimateEgressMb(vgateDir, mockRclone, b2Target, 50, 2);
            boolean ranDryRunOnIncMismatch = MockRcloneHarness.getRecordedInvocations().stream()
                    .anyMatch(inv -> inv.startsWith("copy") && inv.contains("--dry-run"));

            ClusterSessionState.completeCleanCloudSync(vgateDir, 50, 2);
            MockRcloneHarness.reset();
            double zeroMbMatch = CloudSyncService.estimateEgressMb(vgateDir, mockRclone, b2Target, 50, 2);
            boolean skippedDryRunOnExactMatch = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(inv -> inv.startsWith("copy"));

            if (gateUpdated && checkVgate.generation() == 50 && checkVgate.incrementalGen() == 2
                    && ClusterUtils.APP_VERSION.equals(ClusterUtils.extractJsonString(writtenManifest, "min_orchestrator_version"))
                    && !ClusterManifest.isVersionCompatible("99.0.0")
                    && vgProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.VERSION_GATE_BLOCKED
                    && ranDryRunOnIncMismatch && zeroMbMatch == 0.0 && skippedDryRunOnExactMatch) {
                System.out.println("  ✓ PASS: publishVersionGateOnly preserved (50,2), outdated client blocked, and (gen,inc) gated zero-egress accurately");
            } else {
                System.err.println("  ✗ FAIL: Version gate / tuple egress check failed! gateUpdated=" + gateUpdated
                        + ", gen=" + checkVgate.generation() + "." + checkVgate.incrementalGen()
                        + ", vgProbe=" + vgProbe.recoveryCase()
                        + ", ranDryRun=" + ranDryRunOnIncMismatch + ", zeroMatch=" + skippedDryRunOnExactMatch);
                failures++;
            }

        } finally {
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);
            MockRcloneHarness.teardown();
            deleteRecursively(tempRoot);
        }

        System.out.println("--------------------------------------------------------------------------------");
        if (failures == 0) {
            System.out.println("[RESULT] ALL PERSISTENT RECOVERY & GUARD INVARIANTS PASSED.\n");
            System.exit(0);
        } else {
            System.err.printf("[RESULT] %d ASSERTIONS FAILED.\n\n", failures);
            System.exit(1);
        }
    }

    private static Path createSampleWorld(Path dir, int gen, int incGen, boolean futureLevelDat) throws IOException {
        Files.createDirectories(dir.resolve("world").resolve("region"));
        Path levelDat = dir.resolve("world").resolve("level.dat");
        Files.writeString(levelDat, "sample-level-data-" + gen + "-" + incGen, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("world").resolve("region").resolve("r.0.0.mca"), "region-bytes", StandardCharsets.UTF_8);
        if (futureLevelDat) {
            Files.setLastModifiedTime(levelDat, FileTime.from(Instant.now().plusSeconds(1200)));
        }
        ClusterManifest.writeLocalTupleAndManifest(dir, gen, incGen, "LocalHost", "");
        return dir;
    }

    private static boolean hasDirectoryEntry(Path dir) throws IOException {
        if (!Files.exists(dir)) return false;
        try (var stream = Files.list(dir)) {
            return stream.findAny().isPresent();
        }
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
