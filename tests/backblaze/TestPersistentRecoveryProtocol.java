import com.cluster.app.CleanupResult;
import com.cluster.app.RecoveryCoordinator;
import com.cluster.app.ServerKiller;
import com.cluster.cloud.lock.CloudLockInspection;
import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cloud.sync.ClusterSessionState;
import com.cluster.util.ClusterUtils;
import com.cluster.util.CommandResult;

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
            // Test 1: Legacy v2.1.16 host migration (.lost_host_recovery.json + legacy .cluster_session + newer level.dat)
            // Subtest 1a: Resume This Local Save -> matching (34,0), preserves backup, acquires lock, skips pull, clears marker
            Path legacyResumeDir = createSampleWorld(tempRoot.resolve("legacy-resume"), 34, 0, true);
            Files.writeString(legacyResumeDir.resolve(".cluster_session"), "{\"base_generation\":34}", StandardCharsets.UTF_8);
            Files.writeString(legacyResumeDir.resolve(".lost_host_recovery.json"),
                    "{\"reason\":\"Lease lost on old version\",\"base_generation\":34,\"old_lock_id\":\"old-v2116-lock\"}",
                    StandardCharsets.UTF_8);

            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"prev-release\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":34,\"incremental_gen\":0,\"last_host\":\"MockLegacyHost\",\"min_orchestrator_version\":\"2.2.0\",\"timestamp\":\""
                            + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(600)) + "\"}");

            RecoveryCoordinator.RecoveryProbe legacyProbe = RecoveryCoordinator.probe(legacyResumeDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome resumeOutcome = RecoveryCoordinator.executeCaseCLocalResume(
                    legacyResumeDir, mockRclone, b2Target, "MockLegacyHost", 12, 300, legacyProbe);
            ClusterSessionState.RecoveryInspection postResumeInsp = ClusterSessionState.inspect(legacyResumeDir);
            boolean backupCreated1a = hasDirectoryEntry(legacyResumeDir.resolve("backups"));
            boolean pushedAfterResume = CloudSyncService.pushToB2(
                    legacyResumeDir, mockRclone, b2Target, "MockLegacyHost", 12, "10M", true);

            if (legacyProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_MATCHING_TUPLE
                    && resumeOutcome.success() && resumeOutcome.shouldSkipWorldPull()
                    && backupCreated1a && !Files.exists(legacyResumeDir.resolve(".lost_host_recovery.json"))
                    && postResumeInsp.session().unpushedChanges() && !postResumeInsp.session().supersededByForceUnlock()
                    && pushedAfterResume && ClusterManifest.readLocalGeneration(legacyResumeDir) == 35) {
                System.out.println("  ✓ PASS: Legacy v2.1.16 host migration resumed newer local Gen #34 cleanly and pushed to Gen #35");
            } else {
                System.err.println("  ✗ FAIL: Legacy local resume migration failed! case=" + legacyProbe.recoveryCase()
                        + ", outcome=" + resumeOutcome.message() + ", backup=" + backupCreated1a
                        + ", pushed=" + pushedAfterResume + ", gen=" + ClusterManifest.readLocalGeneration(legacyResumeDir));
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
                            changedTupleDir, mockRclone, b2Target, "MockLegacyHost", 12, 300, changedTupleProbe);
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
            Path legacyStashDir = createSampleWorld(tempRoot.resolve("legacy-stash"), 34, 0, true);
            Files.writeString(legacyStashDir.resolve(".cluster_session"), "{\"base_generation\":34}", StandardCharsets.UTF_8);
            Files.writeString(legacyStashDir.resolve(".lost_host_recovery.json"),
                    "{\"reason\":\"Lease lost on old version\",\"base_generation\":34,\"old_lock_id\":\"old-v2116-lock\"}",
                    StandardCharsets.UTF_8);

            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"prev-release\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson",
                    "{\"generation\":34,\"incremental_gen\":0,\"last_host\":\"CoHost\",\"min_orchestrator_version\":\"2.2.0\",\"timestamp\":\""
                            + DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(3600)) + "\"}");

            RecoveryCoordinator.RecoveryProbe stashProbe = RecoveryCoordinator.probe(legacyStashDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome stashOutcome = RecoveryCoordinator.executeCaseCStashAndPull(
                    legacyStashDir, mockRclone, b2Target, "MockLegacyHost", 12, 300, stashProbe);
            ClusterSessionState.RecoveryInspection postStashInsp = ClusterSessionState.inspect(legacyStashDir);
            if (stashOutcome.success()
                    && hasDirectoryEntry(legacyStashDir.resolve("backups"))
                    && !Files.exists(legacyStashDir.resolve(".lost_host_recovery.json"))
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

            // Test 2b: Rollback of freshly acquired Case C recovery lock releases newLockId while rejecting release under superseded lock ID and preserving superseded state
            Path rollbackDir = createSampleWorld(tempRoot.resolve("case-c-rollback"), 40, 0, true);
            ClusterSessionState.markHostingDirtyBeforeMcStart(rollbackDir, "superseded-old-lock", 40, 0, false, "", "");
            ClusterSessionState.markSupersededByForceUnlock(rollbackDir);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"prev\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":40,\"incremental_gen\":0,\"last_host\":\"PrevHost\"}");
            boolean acquiredForRollback = CloudLockManager.acquireCloudLock(rollbackDir, mockRclone, b2Target, "Tester", 12, 300);
            String freshRollbackLock = CloudLockManager.getActiveLockId();
            boolean rejectedOldRelease = !CloudLockManager.releaseFreshlyAcquiredRecoveryLock(
                    rollbackDir, mockRclone, b2Target, "superseded-old-lock", "superseded-old-lock");
            CloudLockInspection stillLockedAfterOldAttempt = CloudLockManager.inspectCloudLock(rollbackDir, mockRclone, b2Target);
            boolean rolledBackFreshLock = CloudLockManager.releaseFreshlyAcquiredRecoveryLock(
                    rollbackDir, mockRclone, b2Target, freshRollbackLock, "superseded-old-lock");
            CloudLockInspection releasedAfterFreshRollback = CloudLockManager.inspectCloudLock(rollbackDir, mockRclone, b2Target);
            ClusterSessionState.RecoveryInspection postRollbackInsp = ClusterSessionState.inspect(rollbackDir);
            if (acquiredForRollback && rejectedOldRelease
                    && stillLockedAfterOldAttempt.status() == CloudLockInspection.Status.ACTIVE_NORMAL
                    && rolledBackFreshLock
                    && releasedAfterFreshRollback.status() == CloudLockInspection.Status.RELEASED
                    && postRollbackInsp.session().supersededByForceUnlock()
                    && postRollbackInsp.session().unpushedChanges()) {
                System.out.println("  ✓ PASS: releaseFreshlyAcquiredRecoveryLock released fresh lock and rejected old superseded lock ID while preserving local dirty flags");
            } else {
                System.err.println("  ✗ FAIL: Case C recovery lock rollback failed! acquired=" + acquiredForRollback
                        + ", rejectedOld=" + rejectedOldRelease + ", rolledBack=" + rolledBackFreshLock
                        + ", releasedStatus=" + releasedAfterFreshRollback.status()
                        + ", superseded=" + postRollbackInsp.session().supersededByForceUnlock()
                        + ", unpushed=" + postRollbackInsp.session().unpushedChanges());
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 2c: Case C Matching Tuple -> Push Local & Unlock without booting server (refuses when cloud advanced)
            Path caseCPushDir = createSampleWorld(tempRoot.resolve("case-c-push-unlock"), 41, 0, true);
            ClusterSessionState.markHostingDirtyBeforeMcStart(caseCPushDir, "old-superseded-41", 41, 0, false, "", "");
            ClusterSessionState.markSupersededByForceUnlock(caseCPushDir);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":41,\"incremental_gen\":0,\"last_host\":\"PrevHost\",\"min_orchestrator_version\":\"2.2.0\"}");
            RecoveryCoordinator.RecoveryProbe caseCPushProbe = RecoveryCoordinator.probe(caseCPushDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome caseCPushOutcome = RecoveryCoordinator.executeCaseCPushAndUnlock(
                    caseCPushDir, mockRclone, b2Target, "TesterC", 12, 270, "10M", caseCPushProbe, s -> {});
            ClusterSessionState.RecoveryInspection postCaseCPush = ClusterSessionState.inspect(caseCPushDir);
            CloudLockInspection postCaseCPushLock = CloudLockManager.inspectCloudLock(caseCPushDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome refusedAdvPush = RecoveryCoordinator.executeCaseCPushAndUnlock(
                    advancedCloudDir, mockRclone, b2Target, "TesterC", 12, 270, "10M", advProbe, s -> {});
            boolean trailingSlashLsf = MockRcloneHarness.getRecordedInvocations().stream()
                    .anyMatch(inv -> inv.startsWith("lsf " + b2Target + "/ "));
            if (caseCPushProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_C_MATCHING_TUPLE
                    && caseCPushOutcome.success()
                    && !caseCPushOutcome.shouldSkipWorldPull()
                    && hasDirectoryEntry(caseCPushDir.resolve("backups"))
                    && ClusterManifest.readLocalGeneration(caseCPushDir) == 42
                    && !postCaseCPush.session().unpushedChanges()
                    && !postCaseCPush.session().supersededByForceUnlock()
                    && postCaseCPush.session().activeLockId().isEmpty()
                    && postCaseCPushLock.status() == CloudLockInspection.Status.RELEASED
                    && !refusedAdvPush.success()
                    && trailingSlashLsf) {
                System.out.println("  ✓ PASS: Case C Push & Unlock backed up local world, pushed #41.0 -> #42.0, released lock, used trailing-slash lsf, and refused advanced cloud");
            } else {
                System.err.println("  ✗ FAIL: Case C Push & Unlock failed! case=" + caseCPushProbe.recoveryCase()
                        + ", ok=" + caseCPushOutcome.success() + ", msg=" + caseCPushOutcome.message()
                        + ", gen=" + ClusterManifest.readLocalGeneration(caseCPushDir)
                        + ", lockStatus=" + postCaseCPushLock.status()
                        + ", refusedAdv=" + !refusedAdvPush.success()
                        + ", trailingSlashLsf=" + trailingSlashLsf);
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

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

            // Test 7: Stranded active_lock_id (unpushed=false, tuple==cloud) still pushes external edits before unlock
            Path strandedDir = createSampleWorld(tempRoot.resolve("stranded-lock"), 12, 0, false);
            String strandedLock = "stranded-lock-id";
            ClusterSessionState.markHostingDirtyBeforeMcStart(strandedDir, strandedLock, 11, 0, false, "", "");
            ClusterSessionState.updateAfterFinalPush(strandedDir, 12);
            Files.writeString(strandedDir.resolve("world").resolve("level.dat"), "external-post-push-edit", StandardCharsets.UTF_8);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"HostS\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    strandedLock, DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":12,\"incremental_gen\":0,\"last_host\":\"HostS\"}");
            ClusterSessionState.RecoveryInspection strandedInsp = ClusterSessionState.inspect(strandedDir);
            RecoveryCoordinator.RecoveryProbe strandedProbe = RecoveryCoordinator.probe(strandedDir, mockRclone, b2Target);
            RecoveryCoordinator.RecoveryActionOutcome strandedUnlock = RecoveryCoordinator.executeCaseAPushAndUnlock(
                    strandedDir, mockRclone, b2Target, "HostS", 12, "10M", strandedProbe, s -> {});
            boolean ranPushCopy = MockRcloneHarness.getRecordedInvocations().stream().anyMatch(inv -> inv.startsWith("copy"));
            CloudGenerationResult postStrandedManifest = ClusterManifest.checkCloudGeneration(strandedDir, mockRclone, b2Target);
            ClusterSessionState.RecoveryInspection postStrandedInsp = ClusterSessionState.inspect(strandedDir);
            if (strandedInsp.requiresRecoveryOrDirtyPrompt()
                    && strandedProbe.recoveryCase() == RecoveryCoordinator.RecoveryCase.CASE_A_OWNED_NORMAL
                    && strandedUnlock.success() && ranPushCopy
                    && postStrandedManifest.generation() == 13
                    && ClusterManifest.readLocalGeneration(strandedDir) == 13
                    && postStrandedInsp.session().activeLockId().isEmpty()) {
                System.out.println("  ✓ PASS: Stranded active_lock_id pushed local edits cleanly to Gen #13 before releasing cloud lock");
            } else {
                System.err.println("  ✗ FAIL: Stranded lock recovery failed! req=" + strandedInsp.requiresRecoveryOrDirtyPrompt()
                        + ", case=" + strandedProbe.recoveryCase() + ", unlocked=" + strandedUnlock.success()
                        + ", ranPushCopy=" + ranPushCopy + ", cloudGen=" + postStrandedManifest.generation());
                failures++;
            }
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 8: cleanup(..., shouldPushWorld=false) preserves dirty lock AND markHostingDirty refuses superseded state
            Path prebootDirtyDir = createSampleWorld(tempRoot.resolve("preboot-dirty-abort"), 15, 0, false);
            String prebootLock = "preboot-dirty-lock";
            ClusterSessionState.markHostingDirtyBeforeMcStart(prebootDirtyDir, prebootLock, 15, 0, false, "", "");
            CloudLockManager.setActiveLockId(prebootLock);
            ServerKiller.prepareNewLaunchSession();
            CloudLockManager.setActiveLockId(prebootLock);
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"HostP\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":false,\"timestamp\":\"%s\"}",
                    prebootLock, DateTimeFormatter.ISO_INSTANT.format(Instant.now())));
            CleanupResult prebootAbortRes = ServerKiller.cleanup(prebootDirtyDir, prebootDirtyDir.resolve(".server_active.lock"),
                    mockRclone, b2Target, "HostP", 12, "10M", null, null, false);
            boolean noReleaseOnDirtyAbort = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(inv -> inv.startsWith("rcat"));
            ClusterSessionState.markSupersededByForceUnlock(prebootDirtyDir);
            boolean dirtyOnSuperseded = ClusterSessionState.markHostingDirtyBeforeMcStart(
                    prebootDirtyDir, "new-lock", 15, 0, false, "", "");
            if (prebootAbortRes == CleanupResult.FAILED && noReleaseOnDirtyAbort
                    && !dirtyOnSuperseded && ClusterSessionState.inspect(prebootDirtyDir).session().supersededByForceUnlock()) {
                System.out.println("  ✓ PASS: Pre-boot abort retained unpushed lock and superseded session refused markHostingDirtyBeforeMcStart");
            } else {
                System.err.println("  ✗ FAIL: Dirty pre-boot lock retention or supersession guard failed! res=" + prebootAbortRes
                        + ", noRcat=" + noReleaseOnDirtyAbort + ", dirtyOnSuperseded=" + dirtyOnSuperseded);
                failures++;
            }
            ServerKiller.prepareNewLaunchSession();
            CloudLockManager.clearCurrentSession();
            CloudLockManager.setActiveLockId(null);

            // Test 9: Empty 0-byte manifest.json fails closed as CORRUPT_JSON & Force Unlock timestamp drift aborts tombstone write
            CloudGenerationResult zeroByteManifest = ClusterManifest.parseManifestCommandResult(new CommandResult(0, "", ""));
            Path tsFuDir = createSampleWorld(tempRoot.resolve("fu-ts-drift"), 40, 2, false);
            MockRcloneHarness.reset();
            Instant t1 = Instant.now().minusSeconds(60);
            MockRcloneHarness.setLockJson("{\"host\":\"HolderA\",\"lock_id\":\"fu-ts-lock\",\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(t1) + "\"}");
            MockRcloneHarness.setRule("manifestJson", "{\"generation\":40,\"incremental_gen\":2,\"last_host\":\"HolderA\"}");
            CloudLockManager.ForceUnlockPreflight tsPreflight = CloudLockManager.prepareForceUnlock(tsFuDir, mockRclone, b2Target);
            MockRcloneHarness.setLockJson("{\"host\":\"HolderA\",\"lock_id\":\"fu-ts-lock\",\"released\":false,\"emergency\":false,\"timestamp\":\""
                    + DateTimeFormatter.ISO_INSTANT.format(t1.plusSeconds(30)) + "\"}");
            CloudLockManager.ForceUnlockExecutionResult tsDriftExec =
                    CloudLockManager.executeGuardedForceUnlock(tsFuDir, mockRclone, b2Target, tsPreflight);
            boolean noTsDriftTombstone = MockRcloneHarness.getRecordedInvocations().stream()
                    .noneMatch(inv -> inv.startsWith("rcat"));
            if (zeroByteManifest.status() == CloudGenerationResult.Status.CORRUPT_JSON
                    && !tsDriftExec.unlocked() && tsDriftExec.revalidationChanged() && noTsDriftTombstone) {
                System.out.println("  ✓ PASS: 0-byte manifest failed closed (CORRUPT_JSON) and lock timestamp drift aborted Force Unlock");
            } else {
                System.err.println("  ✗ FAIL: Zero-byte manifest or lock timestamp drift check failed! manifest="
                        + zeroByteManifest.status() + ", unlocked=" + tsDriftExec.unlocked());
                failures++;
            }

            // Test 10: preserveLocalWorldAsRecovery backs up ALL dimensions (world, world_nether, world_the_end, world_custom)
            Path multiDimDir = createSampleWorld(tempRoot.resolve("multi-dim-recovery"), 10, 0, false);
            Files.createDirectories(multiDimDir.resolve("world_nether").resolve("DIM-1"));
            Files.writeString(multiDimDir.resolve("world_nether").resolve("DIM-1").resolve("level.dat"), "nether", StandardCharsets.UTF_8);
            Files.createDirectories(multiDimDir.resolve("world_the_end").resolve("DIM1"));
            Files.writeString(multiDimDir.resolve("world_the_end").resolve("DIM1").resolve("level.dat"), "end", StandardCharsets.UTF_8);
            Files.createDirectories(multiDimDir.resolve("world_custom"));
            Files.writeString(multiDimDir.resolve("world_custom").resolve("level.dat"), "custom", StandardCharsets.UTF_8);
            Path recoveryCopy = ServerKiller.preserveLocalWorldAsRecovery(multiDimDir);
            if (recoveryCopy != null
                    && Files.isRegularFile(recoveryCopy.resolve("world").resolve("level.dat"))
                    && Files.isRegularFile(recoveryCopy.resolve("world_nether").resolve("DIM-1").resolve("level.dat"))
                    && Files.isRegularFile(recoveryCopy.resolve("world_the_end").resolve("DIM1").resolve("level.dat"))
                    && Files.isRegularFile(recoveryCopy.resolve("world_custom").resolve("level.dat"))) {
                System.out.println("  ✓ PASS: preserveLocalWorldAsRecovery preserved all world* dimensions into backups/");
            } else {
                System.err.println("  ✗ FAIL: Multi-dimension recovery backup omitted dimension folders! path=" + recoveryCopy);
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
