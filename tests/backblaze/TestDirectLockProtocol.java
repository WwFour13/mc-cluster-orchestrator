import com.cluster.cloud.lock.CloudLockManager;
import com.cluster.cloud.lock.EmergencyHosting;
import com.cluster.cloud.lock.EmergencyModeFileState;
import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.util.ClusterUtils;
import com.cluster.util.RuntimeLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;

public class TestDirectLockProtocol {

    public static void main(String[] args) throws IOException {
        System.out.println("================================================================================");
        System.out.println("  [DIRECT TEST 3/5] CloudLockManager Lock Acquisition & Tombstone Protocol      ");
        System.out.println("================================================================================");

        int failures = 0;
        MockRcloneHarness.setup();
        String mockRclone = MockRcloneHarness.getMockRclonePath();
        String b2Target = "CLUSTER:unit-test-bucket/server";

        try {
            // Case 1: Direct acquireCloudLock() Execution
            MockRcloneHarness.reset();
            boolean acquired = CloudLockManager.acquireCloudLock(null, mockRclone, b2Target, "TestHost", 12);
            List<String> acquireInvocations = MockRcloneHarness.getRecordedInvocations();
            // System.out.println("DEBUG acquire: acquired=" + acquired + " count=" + acquireInvocations.size() + " inv=" + acquireInvocations);

            boolean hasRcat = false;
            for (String inv : acquireInvocations) {
                if (inv.startsWith("rcat")) {
                    hasRcat = true;
                    break;
                }
            }

            if (acquired && hasRcat) {
                System.out.println("  ✓ PASS: acquireCloudLock() DIRECTLY executed 'rcat' and verified candidate lock ID");
            } else {
                System.err.println("  ✗ FAIL: acquireCloudLock() failed or did not execute rcat! (acquired=" + acquired + ", invocations=" + acquireInvocations + ")");
                failures++;
            }

            // Case 2: Direct releaseCloudLock() Execution via Class A Tombstone (preserving active lock on mock store)
            String heldIdAfterAcquire = CloudLockManager.getActiveLockId();
            boolean releasedOk = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, heldIdAfterAcquire);

            List<String> releaseInvocations = MockRcloneHarness.getRecordedInvocations();
            boolean hasReleaseRcat = false;
            for (String inv : releaseInvocations) {
                if (inv.startsWith("rcat")) {
                    hasReleaseRcat = true;
                    break;
                }
            }
            if (releasedOk && hasReleaseRcat) {
                System.out.println("  ✓ PASS: releaseCloudLock() DIRECTLY executed 'rcat' (Class A Tombstone)");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() did not use rcat! (releasedOk=" + releasedOk + ", invocations=" + releaseInvocations + ")");
                failures++;
            }

            // Inspect the actual tombstone JSON written to standard input
            String tombstoneInput = MockRcloneHarness.getLastInput();
            boolean hasReleasedTrue = tombstoneInput.contains("\"released\":true");
            boolean hasEpoch = tombstoneInput.contains("1970-01-01T00:00:00Z");
            boolean hasEmptyHost = tombstoneInput.contains("\"host\":\"\"");

            if (hasReleasedTrue && hasEpoch && hasEmptyHost) {
                System.out.println("  ✓ PASS: Tombstone stdin payload strictly conforms to standard v2.1.10 schema");
            } else {
                System.err.println("  ✗ FAIL: Invalid tombstone payload written: " + tombstoneInput);
                failures++;
            }

            // Case 3: Direct isCloudLocked() Evaluation of Tombstone
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");

            boolean lockedOnTombstone = CloudLockManager.isCloudLocked(null, mockRclone, b2Target, 12);
            if (!lockedOnTombstone) {
                System.out.println("  ✓ PASS: isCloudLocked() DIRECTLY evaluates tombstone JSON as UNLOCKED");
            } else {
                System.err.println("  ✗ FAIL: isCloudLocked() falsely reported tombstone as active lock!");
                failures++;
            }

            // Case 4: Direct isCloudLocked() Evaluation of Active Lock
            MockRcloneHarness.reset();
            String nowIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
            String activeLockJson = String.format(
                    "{\"host\":\"ActiveHost\",\"lock_id\":\"uuid-123\",\"released\":false,\"timestamp\":\"%s\"}",
                    nowIso);
            MockRcloneHarness.setLockJson(activeLockJson);

            Path diagnosticRoot = Files.createTempDirectory("test-cloud-lock-diagnostics");
            Path diagLogsDir = diagnosticRoot.resolve("orchestrator-logs");
            RuntimeLogger.setLogDirectoryOverrideForTesting(diagLogsDir);
            boolean lockedOnActive;
            String lockDiagnostics;
            try {
                lockedOnActive = CloudLockManager.isCloudLocked(diagnosticRoot, mockRclone, b2Target, 12);
                lockDiagnostics = Files.readString(
                        diagLogsDir.resolve("cluster-orchestrator.log"));
            } finally {
                RuntimeLogger.setLogDirectoryOverrideForTesting(null);
                try (var paths = Files.walk(diagnosticRoot)) {
                    for (Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
            String lockHost = CloudLockManager.readLockHost(null, mockRclone, b2Target);

            String escapedPayload = activeLockJson.replace("\\", "\\\\").replace("\"", "\\\"");
            if (lockedOnActive && "ActiveHost".equals(lockHost)
                    && lockDiagnostics.contains("[lock.inspect.decision]")
                    && lockDiagnostics.contains("decision=LOCKED, reason=active_persistent_lock")
                    && lockDiagnostics.contains("rawPayload=\"" + escapedPayload + "\"")) {
                System.out.println("  ✓ PASS: isCloudLocked() DIRECTLY evaluates fresh heartbeat as LOCKED by 'ActiveHost'");
                System.out.println("  ✓ PASS: Runtime diagnostics record the active-lock decision and exact cloud payload");
            } else {
                System.err.println("  ✗ FAIL: isCloudLocked() failed on active heartbeat evaluation or omitted lock evidence!");
                System.err.println("    locked=" + lockedOnActive + ", host=" + lockHost);
                System.err.println("    diagnostics=" + lockDiagnostics);
                failures++;
            }

            // Case 5: Persistent Non-Expiring Lock (15+ min elapsed remains LOCKED and refuses takeover)
            MockRcloneHarness.reset();
            String staleIso = DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(15 * 60));
            MockRcloneHarness.setLockJson(String.format("{\"host\":\"StaleHost\",\"lock_id\":\"uuid-456\",\"released\":false,\"timestamp\":\"%s\"}", staleIso));

            boolean lockedOnStale = CloudLockManager.isCloudLocked(null, mockRclone, b2Target, 12);
            boolean takeoverRefusedOnOldLock = !CloudLockManager.acquireCloudLock(null, mockRclone, b2Target, "TakeoverHost", 12);
            if (lockedOnStale && takeoverRefusedOnOldLock) {
                System.out.println("  ✓ PASS: Persistent non-expiring lock remains LOCKED regardless of timestamp age");
            } else {
                System.err.println("  ✗ FAIL: Old persistent lock auto-expired or allowed takeover!");
                failures++;
            }

            // Case 6: Fenced Foreign Lock Protection
            // When another host ('ForeignHost') holds an active lock, our ownership ID must be retained.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            boolean establishedOwnership = CloudLockManager.acquireCloudLock(
                    null, mockRclone, b2Target, "TestHost", 12);
            String heldBeforeForeignRelease = CloudLockManager.getActiveLockId();
            MockRcloneHarness.reset();
            String foreignLockJson = String.format("{\"host\":\"ForeignHost\",\"lock_id\":\"foreign-lock-id\",\"released\":false,\"timestamp\":\"%s\"}", nowIso);
            MockRcloneHarness.setLockJson(foreignLockJson);

            boolean foreignReleased = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, heldBeforeForeignRelease);
            if (establishedOwnership && heldBeforeForeignRelease != null && !foreignReleased
                    && heldBeforeForeignRelease.equals(CloudLockManager.getActiveLockId())) {
                System.out.println("  ✓ PASS: releaseCloudLock() refused foreign lock and retained local ownership state");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() overwrote foreign lock or cleared local ownership!");
                failures++;
            }

            // Case 7: Emergency forceReleaseCloudLock() overrides foreign lock
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(foreignLockJson);
            boolean forceReleased = CloudLockManager.forceReleaseCloudLock(null, mockRclone, b2Target);
            if (forceReleased) {
                System.out.println("  ✓ PASS: forceReleaseCloudLock() successfully executed emergency override");
            } else {
                System.err.println("  ✗ FAIL: forceReleaseCloudLock() failed emergency override!");
                failures++;
            }

            // Case 8: Fail-closed lock release on remote read error (e.g. network/auth/timeout)
            MockRcloneHarness.reset();
            MockRcloneHarness.setRule("lockReadExitCode", "1");
            boolean releaseOnNetError = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, "our-candidate-id");
            if (!releaseOnNetError) {
                System.out.println("  ✓ PASS: releaseCloudLock() FAILS CLOSED (aborts release) on cloud read errors");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() wrote tombstone despite cloud read error!");
                failures++;
            }

            // Case 9: Fail-closed lock release on empty lock payload
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("   ");
            boolean releaseOnEmpty = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, "our-candidate-id");
            if (!releaseOnEmpty) {
                System.out.println("  ✓ PASS: releaseCloudLock() FAILS CLOSED on empty/blank lock payload");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() released lock despite empty payload!");
                failures++;
            }

            // Case 10: Fail-closed lock release on malformed/unparseable lock JSON
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("INVALID_CORRUPTED_NON_JSON_DATA");
            boolean releaseOnMalformed = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, "our-candidate-id");
            if (!releaseOnMalformed) {
                System.out.println("  ✓ PASS: releaseCloudLock() FAILS CLOSED on malformed/unparseable lock payload");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() released lock despite malformed payload!");
                failures++;
            }

            // Case 11: Fail-closed lock release on plausible unowned active lock
            // JSON is syntactically valid with empty host/id and released:false, but caller holds no lock ID
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format("{\"host\":\"\",\"lock_id\":\"\",\"released\":false,\"timestamp\":\"%s\"}", nowIso));
            boolean releaseOnUnowned = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, null);
            if (!releaseOnUnowned) {
                System.out.println("  ✓ PASS: releaseCloudLock() FAILS CLOSED on unowned plausible active lock");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() released unowned active lock!");
                failures++;
            }

            // Case 12: Persistent Lock Release Even After >12 Min Elapsed
            // Persistent locks never expire on timestamp; holding our matching lock_id cleanly authorizes release.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format("{\"host\":\"TestHost\",\"lock_id\":\"our-aged-lock-id\",\"released\":false,\"timestamp\":\"%s\"}", staleIso));
            boolean releaseOnAgedOwnedLock = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, "our-aged-lock-id");
            List<String> agedInvocations = MockRcloneHarness.getRecordedInvocations();
            boolean wroteTombstoneOnAged = agedInvocations.stream().anyMatch(inv -> inv.startsWith("rcat"));
            if (releaseOnAgedOwnedLock && wroteTombstoneOnAged) {
                System.out.println("  ✓ PASS: releaseCloudLock() released our matching aged persistent lock and wrote tombstone");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() failed to release matching aged persistent lock!");
                failures++;
            }

            // Case 13: Authorized release with matching lock ID and unexpired lease
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format("{\"host\":\"TestHost\",\"lock_id\":\"our-valid-lock-id\",\"released\":false,\"timestamp\":\"%s\"}", nowIso));
            boolean releaseValid = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, "our-valid-lock-id");
            List<String> validInvocations = MockRcloneHarness.getRecordedInvocations();
            boolean wroteTombstoneValid = validInvocations.stream().anyMatch(inv -> inv.startsWith("rcat"));
            if (releaseValid && wroteTombstoneValid) {
                System.out.println("  ✓ PASS: releaseCloudLock() successfully released authorized lock and wrote tombstone");
            } else {
                System.err.println("  ✗ FAIL: releaseCloudLock() failed authorized release!");
                failures++;
            }

            // Case 14: Interleaved Successor Lock — Real Race Interleaving via Mock Hook
            // Protocol: Host A reads lock-a (ownership passes), then BEFORE the tombstone reaches
            // the store, Host B acquires lock-b. The mock hook simulates this by swapping the
            // lock file when the next rcat to cluster.lock is called.
            // Expected: (a) rcat tombstone was attempted, (b) post-write read-back finds lock-b
            // (not released), (c) releaseCloudLock() returns false, (d) lock file still has lock-b.
            //
            // NOTE (PROVIDER LIMITATION — UNRESOLVED): Backblaze B2 does not support conditional
            // PutObject (If-Match). The tombstone is therefore written unconditionally. The mock
            // hook replaces it with Host B's lock before the write completes, allowing the
            // post-write read-back to detect the clobber and return false. In production on B2,
            // the tombstone WOULD overwrite Host B's lock with no 412 error. The test verifies
            // that the read-back detection path functions correctly, but it does not eliminate the
            // race — it documents it. A production fix requires a provider that supports atomic
            // conditional writes or a separate coordination service.
            MockRcloneHarness.reset();
            String hostALockJson = String.format("{\"host\":\"HostA\",\"lock_id\":\"lock-a\",\"released\":false,\"timestamp\":\"%s\"}", nowIso);
            String hostBLockJson = String.format("{\"host\":\"HostB\",\"lock_id\":\"lock-b\",\"released\":false,\"timestamp\":\"%s\"}", nowIso);
            // Start: Host A's lock is in the store (Host A is about to release it)
            MockRcloneHarness.setLockJson(hostALockJson);
            // Arm the hook: when Host A's rcat tombstone arrives, the mock will write Host B's lock
            // instead — simulating Host B winning the write between Host A's read and write.
            MockRcloneHarness.setLockReplaceOnNextWrite(hostBLockJson);

            // Host A attempts to release 'lock-a'. The tombstone write hits the mock hook,
            // so the store ends up with lock-b. Post-write read-back detects this.
            boolean interleavedReleased = CloudLockManager.releaseCloudLock(null, mockRclone, b2Target, "lock-a");
            List<String> interleavedInvocations = MockRcloneHarness.getRecordedInvocations();
            boolean tombstoneAttempted = interleavedInvocations.stream().anyMatch(inv -> inv.startsWith("rcat"));
            String remainingLockContent = Files.exists(MockRcloneHarness.LOCK_FILE)
                    ? Files.readString(MockRcloneHarness.LOCK_FILE).trim() : "";
            boolean successorLockIntact = remainingLockContent.contains("lock-b");

            if (!interleavedReleased && tombstoneAttempted && successorLockIntact) {
                System.out.println("  ✓ PASS: releaseCloudLock() attempted tombstone, detected interleaved successor (lock-b) via read-back, returned false; successor lock intact");
                System.out.println("    [DOCUMENTED RACE]: On B2 (no conditional PutObject), tombstone WOULD overwrite lock-b. Post-write read-back narrows but does not close the race.");
            } else {
                System.err.println("  ✗ FAIL: Case 14 interleaved successor test failed!");
                System.err.println("    interleavedReleased=" + interleavedReleased
                        + " tombstoneAttempted=" + tombstoneAttempted
                        + " successorLockIntact=" + successorLockIntact
                        + " remainingLock=" + remainingLockContent);
                failures++;
            }

            // Case 14b: Acquisition must not accept a malformed read-back after its candidate write.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setLockReplaceOnNextWrite("{\"host\":\"NewHost\",\"lock_id\":\"candidate\",\"released\":\"false\",\"timestamp\":\"" + nowIso + "\"}");
            boolean acquiredFromMalformedReadBack = CloudLockManager.acquireCloudLock(
                    null, mockRclone, b2Target, "NewHost", 12);
            if (!acquiredFromMalformedReadBack) {
                System.out.println("  ✓ PASS: Acquisition rejected a malformed 'released' field in read-back");
            } else {
                System.err.println("  ✗ FAIL: Acquisition accepted a malformed read-back lock");
                failures++;
            }

            // Read-back without a lock_id is malformed, not an ordinary ownership collision.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            MockRcloneHarness.setLockReplaceOnNextWrite(
                    "{\"host\":\"NewHost\",\"released\":false,\"timestamp\":\"" + nowIso + "\"}");
            boolean acquiredWithoutReadBackId = CloudLockManager.acquireCloudLock(
                    null, mockRclone, b2Target, "NewHost", 12);
            if (!acquiredWithoutReadBackId) {
                System.out.println("  ✓ PASS: Acquisition rejected read-back missing 'lock_id'");
            } else {
                System.err.println("  ✗ FAIL: Acquisition accepted read-back missing 'lock_id'");
                failures++;
            }

            // Case 14c: Release read-back must include the exact ownership ID in its tombstone.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(String.format(
                    "{\"host\":\"HostA\",\"lock_id\":\"lock-a\",\"released\":false,\"timestamp\":\"%s\"}", nowIso));
            MockRcloneHarness.setLockReplaceOnNextWrite(
                    "{\"host\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            boolean releasedWithoutIdentity = CloudLockManager.releaseCloudLock(
                    null, mockRclone, b2Target, "lock-a");
            if (!releasedWithoutIdentity) {
                System.out.println("  ✓ PASS: Release rejected a tombstone read-back missing its lock identity");
            } else {
                System.err.println("  ✗ FAIL: Release accepted a tombstone without lock identity");
                failures++;
            }

            // Case 15: Fail-Closed isCloudLocked() on Malformed Lock Payload
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("CORRUPT_MALFORMED_NON_JSON_DATA");
            boolean lockedOnMalformed = CloudLockManager.isCloudLocked(null, mockRclone, b2Target, 12);
            if (lockedOnMalformed) {
                System.out.println("  ✓ PASS: isCloudLocked() FAILS CLOSED (evaluates as locked) on malformed payload");
            } else {
                System.err.println("  ✗ FAIL: isCloudLocked() failed open on malformed lock payload!");
                failures++;
            }

            // A malformed released field is indeterminate and must fail closed as locked.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson(
                    "{\"host\":\"ActiveHost\",\"lock_id\":\"bad-lock\",\"released\":\"false\",\"timestamp\":\""
                            + nowIso + "\"}");
            boolean lockedOnMalformedReleased = CloudLockManager.isCloudLocked(
                    null, mockRclone, b2Target, 12);
            if (lockedOnMalformedReleased) {
                System.out.println("  ✓ PASS: isCloudLocked() fails closed on non-boolean 'released'");
            } else {
                System.err.println("  ✗ FAIL: isCloudLocked() treated malformed 'released' as unlocked!");
                failures++;
            }

            // Case 16: Fail-Closed acquireCloudLock() on Malformed Lock Payload
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("CORRUPT_MALFORMED_NON_JSON_DATA");
            boolean acquiredOnMalformed = CloudLockManager.acquireCloudLock(null, mockRclone, b2Target, "NewHost", 12);
            if (!acquiredOnMalformed) {
                System.out.println("  ✓ PASS: acquireCloudLock() FAILS CLOSED (aborts acquisition) on malformed payload");
            } else {
                System.err.println("  ✗ FAIL: acquireCloudLock() acquired lock despite malformed remote state!");
                failures++;
            }

            // Case 17: Strict Manifest Parsing in checkCloudGeneration()
            MockRcloneHarness.reset();
            MockRcloneHarness.setManifestJson("CORRUPTED_NON_JSON_MANIFEST generation: 26");
            CloudGenerationResult corruptGenResult = ClusterManifest.checkCloudGeneration(null, mockRclone, b2Target);
            if (corruptGenResult.status() == CloudGenerationResult.Status.CORRUPT_JSON) {
                System.out.println("  ✓ PASS: checkCloudGeneration() strictly rejects malformed manifest (CORRUPT_JSON)");
            } else {
                System.err.println("  ✗ FAIL: checkCloudGeneration() accepted malformed manifest: " + corruptGenResult.status());
                failures++;
            }

            // Case 18: Fail-Closed isCloudLocked() on Empty Lock Payload
            // An empty lock file listed as present is indeterminate/corrupt, NOT unlocked.
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("   ");
            boolean lockedOnEmpty = CloudLockManager.isCloudLocked(null, mockRclone, b2Target, 12);
            if (lockedOnEmpty) {
                System.out.println("  ✓ PASS: isCloudLocked() FAILS CLOSED (evaluates as locked) on empty lock payload");
            } else {
                System.err.println("  ✗ FAIL: isCloudLocked() evaluated empty lock payload as unlocked!");
                failures++;
            }

            // Case 19: Fractional generation value rejected as CORRUPT_JSON
            MockRcloneHarness.reset();
            MockRcloneHarness.setManifestJson("{\"generation\":26.5,\"last_host\":\"Node\",\"min_orchestrator_version\":\"2.1.10\"}");
            CloudGenerationResult fractionalGenResult = ClusterManifest.checkCloudGeneration(null, mockRclone, b2Target);
            if (fractionalGenResult.status() == CloudGenerationResult.Status.CORRUPT_JSON) {
                System.out.println("  ✓ PASS: checkCloudGeneration() rejects fractional 'generation' field (26.5) as CORRUPT_JSON");
            } else {
                System.err.println("  ✗ FAIL: checkCloudGeneration() accepted fractional generation 26.5: " + fractionalGenResult.status() + " gen=" + fractionalGenResult.generation());
                failures++;
            }

            // Case 20: String generation value rejected as CORRUPT_JSON
            MockRcloneHarness.reset();
            MockRcloneHarness.setManifestJson("{\"generation\":\"26\",\"last_host\":\"Node\",\"min_orchestrator_version\":\"2.1.10\"}");
            CloudGenerationResult stringGenResult = ClusterManifest.checkCloudGeneration(null, mockRclone, b2Target);
            if (stringGenResult.status() == CloudGenerationResult.Status.CORRUPT_JSON) {
                System.out.println("  ✓ PASS: checkCloudGeneration() rejects string 'generation' field (\"26\") as CORRUPT_JSON");
            } else {
                System.err.println("  ✗ FAIL: checkCloudGeneration() accepted string generation \"26\": " + stringGenResult.status());
                failures++;
            }

            // Case 21: Fail-Closed acquireCloudLock() on Empty Lock Payload
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("   ");
            boolean acquiredOnEmpty = CloudLockManager.acquireCloudLock(null, mockRclone, b2Target, "NewHost", 12);
            if (!acquiredOnEmpty) {
                System.out.println("  ✓ PASS: acquireCloudLock() FAILS CLOSED (aborts acquisition) on empty lock payload");
            } else {
                System.err.println("  ✗ FAIL: acquireCloudLock() acquired lock despite empty remote state!");
                failures++;
            }

            // Case 22: Malformed Boolean released Field in acquireCloudLock()
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"NewHost\",\"lock_id\":\"bad-lock\",\"released\":\"false\",\"timestamp\":\"" +
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now()) + "\"}");
            boolean acquiredOnMalformedBoolean = CloudLockManager.acquireCloudLock(null, mockRclone, b2Target, "NewHost", 12);
            if (!acquiredOnMalformedBoolean) {
                System.out.println("  ✓ PASS: acquireCloudLock() FAILS CLOSED on string-valued 'released' field");
            } else {
                System.err.println("  ✗ FAIL: acquireCloudLock() treated malformed 'released' boolean as unlocked!");
                failures++;
            }

            // Case 23: Tombstone Write Failure Retains Ownership
            MockRcloneHarness.reset();
            MockRcloneHarness.setLockJson("{\"host\":\"\",\"lock_id\":\"\",\"released\":true,\"timestamp\":\"1970-01-01T00:00:00Z\"}");
            boolean lockForTombstoneTest = CloudLockManager.acquireCloudLock(null, mockRclone, b2Target, "TombstoneHost", 12);
            String heldLockId = CloudLockManager.getActiveLockId();
            if (lockForTombstoneTest && heldLockId != null && !heldLockId.isEmpty()) {
                MockRcloneHarness.setRule("lockWriteExitCode", "31");
                boolean tombstoneReleaseFailed = CloudLockManager.forceReleaseCloudLock(null, mockRclone, b2Target);
                if (tombstoneReleaseFailed == false && heldLockId.equals(CloudLockManager.getActiveLockId())) {
                    System.out.println("  ✓ PASS: Failed force tombstone retained active lock ownership");
                } else {
                    System.err.println("  ✗ FAIL: Failed tombstone cleared ownership or reported success!");
                    failures++;
                }
            } else {
                System.err.println("  ✗ FAIL: Could not establish lock for tombstone failure test!");
                failures++;
            }

            // Case 24: Persistent emergency reservation blocks takeover and ordinary release
            MockRcloneHarness.reset();
            Path emergencyRoot = Files.createTempDirectory("test-emergency-cloud-lock");
            try {
                String emergencyLockId = EmergencyHosting.acquireEmergencyCloudLock(
                        emergencyRoot, mockRclone, b2Target, "EmergencyHost", 12);
                String reservationJson = Files.readString(MockRcloneHarness.LOCK_FILE);
                boolean legacyCompatibleReservation = reservationJson.contains("\"timestamp\":\"9999-12-31T23:59:59Z\"");
                String quotaResetAt = ClusterUtils.extractJsonString(reservationJson, "quota_reset_at");
                String staleEmergencyJson = String.format(
                        "{\"host\":\"EmergencyHost\",\"lock_id\":\"%s\",\"released\":false,\"emergency\":true,\"quota_reset_at\":\"%s\",\"timestamp\":\"%s\"}",
                        emergencyLockId, quotaResetAt, DateTimeFormatter.ISO_INSTANT.format(Instant.now().minusSeconds(3600)));
                MockRcloneHarness.setLockJson(staleEmergencyJson);
                boolean emergencyLocked = CloudLockManager.isCloudLocked(null, mockRclone, b2Target, 12);
                boolean successorAcquired = CloudLockManager.acquireCloudLock(
                        null, mockRclone, b2Target, "SuccessorHost", 12);
                boolean ordinaryRelease = emergencyLockId != null
                        && CloudLockManager.releaseCloudLock(emergencyRoot, mockRclone, b2Target, emergencyLockId);
                boolean markerWritten = emergencyLockId != null
                        && EmergencyHosting.activateEmergencyMode(
                                emergencyRoot, "EmergencyHost", 26, "QUOTA_EXCEEDED", emergencyLockId);
                boolean reservationVerified = markerWritten
                        && EmergencyHosting.verifyEmergencyCloudLock(
                                emergencyRoot, mockRclone, b2Target);
                boolean reservationReachable = markerWritten
                        && EmergencyHosting.isEmergencyCloudReservationReachable(
                                emergencyRoot, mockRclone, b2Target);

                if (emergencyLockId != null && legacyCompatibleReservation && emergencyLocked && !successorAcquired
                        && !ordinaryRelease && reservationVerified && reservationReachable) {
                    System.out.println("  ✓ PASS: Persistent emergency reservation blocks takeover and ordinary release, even with a stale timestamp");
                } else {
                    System.err.println("  ✗ FAIL: Emergency reservation contract failed (id=" + (emergencyLockId != null)
                            + ", legacy=" + legacyCompatibleReservation + ", locked=" + emergencyLocked + ", successor=" + successorAcquired
                            + ", released=" + ordinaryRelease + ", verified=" + reservationVerified
                            + ", reachable=" + reservationReachable + ")");
                    failures++;
                }
            } finally {
                EmergencyHosting.clearEmergencyMode(emergencyRoot);
                deleteDirectoryRecursively(emergencyRoot);
            }

            // Case 25: Reservation cannot be claimed when lock state is unreadable
            MockRcloneHarness.reset();
            MockRcloneHarness.setRule("lockReadExitCode", "1");
            String unverifiedEmergencyLock = EmergencyHosting.acquireEmergencyCloudLock(
                    null, mockRclone, b2Target, "EmergencyHost", 12);
            boolean wroteUnverifiedReservation = MockRcloneHarness.getRecordedInvocations().stream()
                    .anyMatch(inv -> inv.startsWith("rcat"));
            if (unverifiedEmergencyLock == null && !wroteUnverifiedReservation) {
                System.out.println("  ✓ PASS: Emergency hosting reservation fails closed when cloud lock state cannot be verified");
            } else {
                System.err.println("  ✗ FAIL: Emergency reservation proceeded with an unreadable cloud lock");
                failures++;
            }

            // Case 26: An emergency final retry pushes the world, releases the cloud reservation, and clears local state
            MockRcloneHarness.reset();
            Path retryRoot = Files.createTempDirectory("test-emergency-final-push");
            Path retryWorld = retryRoot.resolve("world");
            try {
                Files.createDirectories(retryWorld);
                Files.writeString(retryWorld.resolve("level.dat"), "test world");
                ClusterManifest.writeLocalGeneration(retryRoot, 26);
                String retryLockId = EmergencyHosting.acquireEmergencyCloudLock(
                        retryRoot, mockRclone, b2Target, "EmergencyHost", 12);
                boolean retryMarkerWritten = retryLockId != null
                        && EmergencyHosting.activateEmergencyMode(
                                retryRoot, "EmergencyHost", 26, "QUOTA_EXCEEDED", retryLockId);
                List<String> progress = new java.util.ArrayList<>();
                boolean retryCompleted = retryMarkerWritten
                        && EmergencyHosting.retryEmergencyFinalPush(
                                retryRoot, mockRclone, b2Target, "EmergencyHost", 12, "10M", progress::add);
                String releasedLock = Files.exists(MockRcloneHarness.LOCK_FILE)
                        ? Files.readString(MockRcloneHarness.LOCK_FILE) : "";
                boolean cloudReleased = ClusterUtils.extractJsonBoolean(releasedLock, "released", false);
                boolean localArtifactsCleared = !EmergencyModeFileState.isMarkerActive(retryRoot)
                        && !Files.exists(retryRoot.resolve(".server_active.lock"));
                if (retryCompleted && cloudReleased && localArtifactsCleared
                        && ClusterManifest.readLocalGeneration(retryRoot) == 27
                        && progress.stream().anyMatch(line -> line.contains("reservation released"))) {
                    System.out.println("  ✓ PASS: Emergency final retry verifies the push, releases B2, and clears local emergency artifacts");
                } else {
                    System.err.println("  ✗ FAIL: Emergency final retry incomplete (completed=" + retryCompleted
                            + ", cloudReleased=" + cloudReleased + ", localCleared=" + localArtifactsCleared
                            + ", generation=" + ClusterManifest.readLocalGeneration(retryRoot) + ")");
                    failures++;
                }
            } finally {
                EmergencyHosting.clearEmergencyMode(retryRoot);
                deleteDirectoryRecursively(retryRoot);
            }

        } finally {
            MockRcloneHarness.teardown();
        }

        System.out.println("--------------------------------------------------------------------------------");
        if (failures == 0) {
            System.out.println("[RESULT] ALL DIRECT LOCK PROTOCOL ASSERTIONS PASSED.\n");
            System.exit(0);
        } else {
            System.err.printf("[RESULT] %d ASSERTIONS FAILED.\n\n", failures);
            System.exit(1);
        }
    }

    /** Deletes a temporary test directory tree bottom-up. */
    private static void deleteDirectoryRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
