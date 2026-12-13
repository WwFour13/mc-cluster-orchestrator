import com.cluster.cloud.sync.CloudGenerationResult;
import com.cluster.cloud.sync.CloudSyncService;
import com.cluster.cloud.sync.ClusterManifest;
import com.cluster.cluster.ClusterToken;
import com.cluster.server.PaperDownloader;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline end-to-end test covering:
 * 1. Dynamic PaperMC Fill v3 API version discovery & new Admin cluster core initialization.
 * 2. New Co-Host provisioning missing bin/core.dat matching cloud manifest.json (0 B2 egress for Paper builds).
 * 3. Current Admin updating PaperMC build or custom server JAR & bumping cloud manifest.json pin.
 * 4. Current Co-Host forcibly updating outdated bin/core.dat (even with newer local modtimes / same gen)
 *    with strict SHA-256 verification and fail-closed corruption rejection.
 * 5. GitHub Release packaging verification (no core.dat bundled, MIT LICENSE + THIRD-PARTY-NOTICES.md shipped).
 */
public class TestPaperCoreLifecycle {

    private static volatile byte[] servePaper270Bytes = "PAPER_26_3_BUILD_270_BINARY_PAYLOAD".getBytes(StandardCharsets.UTF_8);
    private static volatile byte[] servePaper285Bytes = "PAPER_26_3_BUILD_285_UPGRADED_BINARY".getBytes(StandardCharsets.UTF_8);
    private static volatile String servePaper270Sha;
    private static volatile String servePaper285Sha;
    private static volatile boolean includeBuild285InApi = false;
    private static volatile boolean serveCorruptDownloadFor270 = false;
    private static volatile boolean omitChecksumsFor270 = false;
    private static final AtomicInteger downloadRequestCount = new AtomicInteger(0);

    public static void main(String[] args) throws Exception {
        System.out.println("================================================================================");
        System.out.println("  [UNIT TEST] Paper Core Selection, Manifest Pinning & Forced Co-Host Sync    ");
        System.out.println("================================================================================");

        servePaper270Sha = sha256(servePaper270Bytes);
        servePaper285Sha = sha256(servePaper285Bytes);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port + "/v3";

        server.createContext("/v3/projects/paper", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String ua = exchange.getRequestHeaders().getFirst("User-Agent");
            if (ua == null || !ua.contains("mc-cluster-orchestrator")) {
                sendText(exchange, 400, "{\"error\":\"User-Agent header required\"}");
                return;
            }

            if (path.equals("/v3/projects/paper")) {
                String json = """
                    {
                      "project": {"id": "paper", "name": "Paper"},
                      "versions": {
                        "26.3": ["26.3", "26.3-rc-3"],
                        "26.2": ["26.2"],
                        "1.21": ["1.21.11", "1.21.4", "1.21.1"],
                        "1.20": ["1.20.4", "1.20.1"],
                        "1.8": ["1.8.8"]
                      }
                    }
                    """;
                sendText(exchange, 200, json);
            } else if (path.equals("/v3/projects/paper/versions/26.3/builds")) {
                String build285Json = String.format("""
                    {
                      "id": 285,
                      "channel": "STABLE",
                      "downloads": {
                        "server:default": {
                          "name": "paper-26.3-285.jar",
                          "checksums": {"sha256": "%s"},
                          "url": "http://127.0.0.1:%d/v1/objects/285/paper-26.3-285.jar"
                        }
                      }
                    },""", servePaper285Sha, port);

                String buildsJson = "["
                        + (includeBuild285InApi ? build285Json : "")
                        + String.format("""
                    {
                      "id": 271,
                      "channel": "ALPHA",
                      "downloads": {
                        "server:default": {
                          "name": "paper-26.3-271.jar",
                          "checksums": {"sha256": "%s"},
                          "url": "http://127.0.0.1:%d/v1/objects/270/paper-26.3-270.jar"
                        }
                      }
                    },
                    {
                      "id": 270,
                      "channel": "STABLE",
                      "downloads": {
                        "server:default": {
                          "name": "paper-26.3-270.jar",
                          "checksums": {"sha256": "%s"},
                          "url": "http://127.0.0.1:%d/v1/objects/270/paper-26.3-270.jar"
                        }
                      }
                    }]
                    """, servePaper270Sha, port, servePaper270Sha, port);
                if (omitChecksumsFor270) {
                    buildsJson = buildsJson.replace("\"checksums\": {\"sha256\": \"" + servePaper270Sha + "\"},", "");
                }
                sendText(exchange, 200, buildsJson);
            } else {
                sendText(exchange, 404, "{\"error\":\"Not found\"}");
            }
        });

        server.createContext("/v1/objects/270/paper-26.3-270.jar", exchange -> {
            downloadRequestCount.incrementAndGet();
            byte[] payload = serveCorruptDownloadFor270
                    ? "TAMPERED_CORRUPT_JAR_BYTES".getBytes(StandardCharsets.UTF_8)
                    : servePaper270Bytes;
            sendBytes(exchange, 200, payload);
        });
        server.createContext("/v1/objects/285/paper-26.3-285.jar", exchange -> {
            downloadRequestCount.incrementAndGet();
            sendBytes(exchange, 200, servePaper285Bytes);
        });
        server.start();

        Path tempRoot = Files.createTempDirectory("mc-paper-core-lifecycle-");
        try {
            PaperDownloader.setApiBaseUrlForTesting(baseUrl);
            MockRcloneHarness.setup();
            String mockRclone = MockRcloneHarness.getMockRclonePath();
            String b2Target = "CLUSTER:mock-bucket/server";

            // 1. Dynamic Fill v3 version enumeration
            List<String> availableVersions = PaperDownloader.fetchAvailableVersions();
            assertTrue(availableVersions.contains("26.3") && availableVersions.contains("1.8.8") && availableVersions.contains("1.21.11"),
                    "Fill v3 version query must enumerate full version tree (26.3 down to 1.8.8)");
            System.out.println("  ✓ PASS: Dynamic PaperMC Fill v3 version discovery returned " + availableVersions.size() + " versions");

            // 2. Flow 1: New Admin initializes fresh server & pins manifest in cloud
            Path adminRoot = Files.createDirectories(tempRoot.resolve("admin"));
            MockRcloneHarness.setRule("manifestMissing", "true");
            PaperDownloader.setupFreshServer(adminRoot, "26.3", msg -> {});
            Properties freshProps = new Properties();
            try (var reader = Files.newBufferedReader(adminRoot.resolve("server.properties"), StandardCharsets.UTF_8)) {
                freshProps.load(reader);
            }
            assertEquals("false", freshProps.getProperty("white-list"),
                    "Fresh Paper setup must default white-list=false so invited friends can join");
            assertEquals("false", freshProps.getProperty("enforce-whitelist"),
                    "Fresh Paper setup must default enforce-whitelist=false");

            // Existing admin server.properties must never be clobbered by setupFreshServer
            Path existingWhitelistRoot = Files.createDirectories(tempRoot.resolve("existing-whitelist-admin"));
            Files.writeString(existingWhitelistRoot.resolve("server.properties"),
                    "white-list=true\nenforce-whitelist=true\nmotd=Custom Admin MOTD\n",
                    StandardCharsets.UTF_8);
            PaperDownloader.setupFreshServer(existingWhitelistRoot, "26.3", msg -> {});
            Properties preservedProps = new Properties();
            try (var reader = Files.newBufferedReader(existingWhitelistRoot.resolve("server.properties"), StandardCharsets.UTF_8)) {
                preservedProps.load(reader);
            }
            assertEquals("true", preservedProps.getProperty("white-list"),
                    "Existing server.properties white-list=true must be preserved");
            assertEquals("Custom Admin MOTD", preservedProps.getProperty("motd"),
                    "Existing custom MOTD must be preserved");
            Path adminCore = adminRoot.resolve("bin").resolve("core.dat");
            assertTrue(Arrays.equals(Files.readAllBytes(adminCore), servePaper270Bytes),
                    "Admin setupFreshServer must pick highest STABLE build #270 over ALPHA #271");

            assertTrue(ClusterManifest.publishInitialManifestIfFresh(adminRoot, mockRclone, b2Target, "AdminNode"),
                    "Admin onboarding must automatically publish Gen #1 manifest with pinned Paper 26.3 #270 on a fresh bucket");
            MockRcloneHarness.setRule("manifestMissing", "false");
            assertEquals(1, ClusterManifest.readLocalGeneration(adminRoot),
                    "Admin local generation must be initialized to #1");

            assertTrue(!Files.exists(MockRcloneHarness.DIST_CORE_FILE),
                    "Official Paper builds must NOT upload 50MB+ JAR to B2 /dist channel (uses Fill v3)");

            CloudGenerationResult cloudState1 = ClusterManifest.checkCloudGeneration(adminRoot, mockRclone, b2Target);
            assertEquals(1, cloudState1.generation(), "Cloud manifest generation must be #1");
            assertEquals("paper", cloudState1.coreSource(), "Cloud manifest core_source must be 'paper'");
            assertEquals("26.3", cloudState1.mcVersion(), "Cloud manifest mc_version must be '26.3'");
            assertEquals(270, cloudState1.paperBuild(), "Cloud manifest paper_build must match #270");
            assertEquals(servePaper270Sha, cloudState1.coreSha256(), "Cloud manifest core_sha256 must match SHA-256 of #270");
            System.out.println("  ✓ PASS: New Admin selected Paper 26.3 #270 and pinned SHA-256 in cloud manifest.json (Gen #1)");

            // 3. Flow 2: Brand-new Co-Host (from coreless Release ZIP) auto-downloads exact matching JAR
            Path cohostRoot = Files.createDirectories(tempRoot.resolve("cohost"));
            assertTrue(!Files.exists(cohostRoot.resolve("bin").resolve("core.dat")),
                    "Precondition: brand-new cohost starts without bin/core.dat");

            downloadRequestCount.set(0);
            boolean newCohostSynced = CloudSyncService.ensureCoreBinarySynchronized(cohostRoot, mockRclone, b2Target, cloudState1, msg -> {});
            assertTrue(newCohostSynced, "New co-host must provision missing bin/core.dat from Fill v3 matching manifest pin");
            assertTrue(Arrays.equals(Files.readAllBytes(cohostRoot.resolve("bin").resolve("core.dat")), servePaper270Bytes),
                    "Co-host bin/core.dat bytes must match Admin's #270 JAR");
            assertEquals(1, downloadRequestCount.get(), "Exactly 1 Fill v3 download required for new co-host");
            System.out.println("  ✓ PASS: New Co-Host without core.dat automatically fetched pinned Paper 26.3 #270");

            // Fail-closed test on tampered PaperMC download
            Path corruptTestRoot = Files.createDirectories(tempRoot.resolve("corrupt-cohost"));
            serveCorruptDownloadFor270 = true;
            boolean blockedCorrupt = !CloudSyncService.ensureCoreBinarySynchronized(corruptTestRoot, mockRclone, b2Target, cloudState1, msg -> {});
            serveCorruptDownloadFor270 = false;
            assertTrue(blockedCorrupt, "SHA-256 mismatch on downloaded JAR must fail closed");
            assertTrue(!Files.exists(corruptTestRoot.resolve("bin").resolve("core.dat")),
                    "Corrupt download must never replace or write bin/core.dat");
            System.out.println("  ✓ PASS: Tampered JAR download was rejected fail-closed before touching bin/core.dat");

            Path checksumlessTestRoot = Files.createDirectories(tempRoot.resolve("checksumless-admin"));
            omitChecksumsFor270 = true;
            boolean blockedMissingChecksum = false;
            try {
                PaperDownloader.setupFreshServer(checksumlessTestRoot, "26.3", msg -> {});
            } catch (IOException e) {
                blockedMissingChecksum = true;
            } finally {
                omitChecksumsFor270 = false;
            }
            assertTrue(blockedMissingChecksum, "Fresh Paper install must fail closed when API checksum metadata is missing and no manifest pin exists");
            assertTrue(!Files.exists(checksumlessTestRoot.resolve("bin").resolve("core.dat")),
                    "A Paper JAR without API checksum metadata must not be installed");
            System.out.println("  ✓ PASS: Missing PaperMC SHA-256 metadata was rejected for an unpinned fresh install");

            Path manifestPinnedChecksumlessRoot = Files.createDirectories(tempRoot.resolve("checksumless-pinned-cohost"));
            omitChecksumsFor270 = true;
            boolean pinnedChecksumlessAccepted;
            try {
                pinnedChecksumlessAccepted = CloudSyncService.ensureCoreBinarySynchronized(
                        manifestPinnedChecksumlessRoot, mockRclone, b2Target, cloudState1, msg -> {});
            } finally {
                omitChecksumsFor270 = false;
            }
            assertTrue(pinnedChecksumlessAccepted, "A valid cloud manifest SHA-256 pin must independently verify a Paper download");
            assertTrue(Arrays.equals(Files.readAllBytes(manifestPinnedChecksumlessRoot.resolve("bin").resolve("core.dat")), servePaper270Bytes),
                    "Manifest-pinned Paper download must install only the exact pinned JAR when API checksum metadata is absent");

            // Repeat sync on healthy co-host -> 0 downloads
            downloadRequestCount.set(0);
            assertTrue(CloudSyncService.ensureCoreBinarySynchronized(cohostRoot, mockRclone, b2Target, cloudState1, msg -> {}),
                    "Healthy SHA-matched co-host must pass immediately");
            assertEquals(0, downloadRequestCount.get(), "Matching local SHA-256 must trigger ZERO network downloads");
            System.out.println("  ✓ PASS: Verified matching co-host core executes 0 redundant downloads");

            // 4. Flow 3: Current Admin updates Paper JAR -> #285
            includeBuild285InApi = true;
            PaperDownloader.CoreMetadata upgradedMeta = PaperDownloader.downloadPaperBuild(adminRoot, "26.3", -1, null, msg -> {});
            assertEquals(285, upgradedMeta.paperBuild(), "Admin upgrade must fetch newest stable build #285");
            assertTrue(CloudSyncService.publishAdminUpdate(adminRoot, mockRclone, b2Target),
                    "Admin core update publish must succeed");
            CloudGenerationResult cloudState2 = ClusterManifest.checkCloudGeneration(adminRoot, mockRclone, b2Target);
            assertEquals(285, cloudState2.paperBuild(), "Cloud manifest must advance to #285");
            assertEquals(servePaper285Sha, cloudState2.coreSha256(), "Cloud manifest SHA-256 must update to #285");
            System.out.println("  ✓ PASS: Current Admin updated cluster core from #270 -> #285 in manifest.json");

            // 5. Flow 4: Current Co-Host with outdated #270 JAR (and artificially FUTURE file mtime) is FORCIBLY updated
            Path cohostCore = cohostRoot.resolve("bin").resolve("core.dat");
            Files.setLastModifiedTime(cohostCore, FileTime.from(Instant.now().plusSeconds(86400L * 365)));
            boolean forcedOk = CloudSyncService.ensureCoreBinarySynchronized(cohostRoot, mockRclone, b2Target, cloudState2, msg -> {});
            assertTrue(forcedOk, "Current co-host must be forcibly updated to #285");
            assertTrue(Arrays.equals(Files.readAllBytes(cohostCore), servePaper285Bytes),
                    "Co-host bin/core.dat must contain upgraded #285 payload despite future file modtime");
            System.out.println("  ✓ PASS: Current Co-Host with old #270 JAR was forcibly updated to #285 regardless of timestamps");

            // 6. Custom JAR fallback (Purpur/Fabric/local patched JAR via /dist/bin/core.dat)
            byte[] customJarBytes = "CUSTOM_PURPUR_1_21_4_PATCHED_JAR".getBytes(StandardCharsets.UTF_8);
            String customSha = sha256(customJarBytes);
            Path customJarSrc = tempRoot.resolve("purpur-26.3-custom.jar");
            Files.write(customJarSrc, customJarBytes);

            PaperDownloader.installCustomCoreJar(adminRoot, customJarSrc, "26.3", msg -> {});
            assertTrue(CloudSyncService.publishAdminUpdate(adminRoot, mockRclone, b2Target),
                    "Admin custom JAR publish must succeed");
            assertTrue(Files.exists(MockRcloneHarness.DIST_CORE_FILE),
                    "Custom server JAR must be uploaded to /dist/bin/core.dat");
            CloudGenerationResult cloudStateCustom = ClusterManifest.checkCloudGeneration(adminRoot, mockRclone, b2Target);
            assertEquals("custom", cloudStateCustom.coreSource(), "Custom JAR manifest must record core_source='custom'");
            assertEquals(customSha, cloudStateCustom.coreSha256(), "Custom JAR manifest must record custom SHA-256");

            assertTrue(CloudSyncService.ensureCoreBinarySynchronized(cohostRoot, mockRclone, b2Target, cloudStateCustom, msg -> {}),
                    "Co-host must pull custom server JAR from /dist/bin/core.dat");
            assertTrue(Arrays.equals(Files.readAllBytes(cohostCore), customJarBytes),
                    "Co-host bin/core.dat must match Admin's custom JAR byte-for-byte");

            // Fail-closed if /dist/bin/core.dat is tampered relative to manifest pin
            Files.writeString(MockRcloneHarness.DIST_CORE_FILE, "WRONG_CORE_PAYLOAD", StandardCharsets.UTF_8);
            Files.deleteIfExists(cohostCore);
            assertTrue(!CloudSyncService.ensureCoreBinarySynchronized(cohostRoot, mockRclone, b2Target, cloudStateCustom, msg -> {}),
                    "Tampered /dist/bin/core.dat must fail closed on SHA-256 mismatch");
            System.out.println("  ✓ PASS: Custom server JAR synced via /dist/bin/core.dat & rejected tampered SHA-256");

            // 7. Verify GitHub Release packager & MIT/Notices packaging
            String packagerText = Files.readString(Paths.get("windows", "package_release_assets.ps1"), StandardCharsets.UTF_8);
            assertTrue(!packagerText.contains("bin\\core.dat") && !packagerText.contains("bin/core.dat"),
                    "package_release_assets.ps1 must NOT bundle bin/core.dat into GitHub Release ZIPs");
            assertTrue(packagerText.contains("LICENSE") && packagerText.contains("THIRD-PARTY-NOTICES.md"),
                    "package_release_assets.ps1 must copy LICENSE and THIRD-PARTY-NOTICES.md into Release ZIPs");
            String licenseText = Files.readString(Paths.get("LICENSE"), StandardCharsets.UTF_8);
            assertTrue(licenseText.contains("MIT License"), "LICENSE must remain MIT License");
            System.out.println("  ✓ PASS: Release packager omits core.dat and bundles MIT LICENSE + THIRD-PARTY-NOTICES.md");

            // 8. Regression Tests: Fail loudly & roll back when bin/.core_state.json cannot be persisted
            Path blockedFreshRoot = Files.createDirectories(tempRoot.resolve("blocked-core-state-fresh"));
            Path blockedStateDir = Files.createDirectories(blockedFreshRoot.resolve("bin").resolve(".core_state.json"));
            Files.writeString(blockedStateDir.resolve("lock-marker.txt"), "non-empty-dir-prevents-atomic-replace", StandardCharsets.UTF_8);

            List<String> freshStatusLogs = new ArrayList<>();
            boolean freshThrew = false;
            try {
                PaperDownloader.downloadPaperBuild(blockedFreshRoot, "26.3", 270, null, freshStatusLogs::add);
            } catch (IOException expected) {
                freshThrew = true;
                assertTrue(expected.getMessage() != null && expected.getMessage().contains(".core_state.json"),
                        "Thrown IOException must mention bin/.core_state.json persistence failure");
            }
            assertTrue(freshThrew, "downloadPaperBuild MUST throw IOException when .core_state.json cannot be persisted");
            assertTrue(freshStatusLogs.stream().noneMatch(s -> s.startsWith("Installed Paper")),
                    "downloadPaperBuild must NEVER log installation success after .core_state.json write failure");
            assertTrue(!Files.exists(blockedFreshRoot.resolve("bin").resolve("core.dat")),
                    "Failed .core_state.json persistence on fresh dir must roll back core.dat (no unclassified 'custom' core left behind)");
            assertTrue(PaperDownloader.resolveEffectiveCoreMetadata(blockedFreshRoot) == null,
                    "Rolled-back fresh dir must not misclassify failed Paper install as 'custom'");

            // Existing #270 installation + upgrade to #285 while .core_state.json becomes unwriteable -> must roll back to #270
            Path rollbackUpgradeRoot = Files.createDirectories(tempRoot.resolve("rollback-upgrade-state"));
            PaperDownloader.downloadPaperBuild(rollbackUpgradeRoot, "26.3", 270, null, msg -> {});
            Path upgradeStateFile = rollbackUpgradeRoot.resolve(PaperDownloader.CORE_STATE_RELATIVE_PATH);
            Files.deleteIfExists(upgradeStateFile);
            Files.createDirectories(upgradeStateFile);
            Files.writeString(upgradeStateFile.resolve("blocker.txt"), "prevent-replace", StandardCharsets.UTF_8);

            boolean upgradeThrew = false;
            try {
                PaperDownloader.downloadPaperBuild(rollbackUpgradeRoot, "26.3", 285, null, msg -> {});
            } catch (IOException expected) {
                upgradeThrew = true;
            }
            assertTrue(upgradeThrew, "Upgrading downloadPaperBuild must throw IOException when .core_state.json write fails");
            assertTrue(Arrays.equals(Files.readAllBytes(rollbackUpgradeRoot.resolve("bin").resolve("core.dat")), servePaper270Bytes),
                    "Failed upgrade must restore previous bin/core.dat (#270) rather than leaving #285 with stale/missing state");

            boolean customThrew = false;
            try {
                PaperDownloader.installCustomCoreJar(blockedFreshRoot, customJarSrc, "26.3", msg -> {});
            } catch (IOException expected) {
                customThrew = true;
            }
            assertTrue(customThrew, "installCustomCoreJar must surface .core_state.json persistence failure");
            assertTrue(!Files.exists(blockedFreshRoot.resolve("bin").resolve("core.dat")),
                    "installCustomCoreJar failure must roll back custom bin/core.dat");

            List<String> syncFailureLogs = new ArrayList<>();
            boolean syncFailClosed = !CloudSyncService.ensureCoreBinarySynchronized(
                    blockedFreshRoot, mockRclone, b2Target, cloudState1, syncFailureLogs::add);
            assertTrue(syncFailClosed, "ensureCoreBinarySynchronized must fail closed when .core_state.json cannot be persisted");
            assertTrue(!Files.exists(blockedFreshRoot.resolve("bin").resolve("core.dat")),
                    "ensureCoreBinarySynchronized failure must leave no unclassified core.dat on disk");
            System.out.println("  ✓ PASS: Core metadata persistence failures propagate IOException, roll back core.dat & fail closed");

            // 9. Verify TestTokenDecoder secret redaction & manual diagnostic .bat script paths
            String sampleToken = ClusterToken.encode(new ClusterToken.ClusterConfig(
                    "super-secret-bucket-99", "005secretKeyId0001", "K005verySecretAppKey999", 10, "10M",
                    "secret-server.playit.gg", "duck-secret-token-xyz"));
            String maskedTok = TestTokenDecoder.maskToken(sampleToken);
            assertTrue(!maskedTok.contains("super-secret-bucket-99") && !maskedTok.contains("K005verySecretAppKey999")
                    && !maskedTok.contains("005secretKeyId0001"), "maskToken must never expose raw payload or credentials");
            String samplePayloadJson = "{\"b2_bucket\":\"super-secret-bucket-99\",\"b2_key_id\":\"005secretKeyId0001\",\"b2_application_key\":\"K005verySecretAppKey999\",\"stale_timeout_minutes\":10,\"b2_bandwidth_limit\":\"10M\",\"domain\":\"secret-server.playit.gg\",\"token\":\"duck-secret-token-xyz\"}";
            String sanitizedPreview = TestTokenDecoder.redactJsonPayload(samplePayloadJson);
            assertTrue(!sanitizedPreview.contains("super-secret-bucket-99")
                    && !sanitizedPreview.contains("005secretKeyId0001")
                    && !sanitizedPreview.contains("K005verySecretAppKey999")
                    && !sanitizedPreview.contains("secret-server.playit.gg")
                    && !sanitizedPreview.contains("duck-secret-token-xyz"),
                    "redactJsonPayload must strip all credential/domain/token secrets");

            String tokenBat = Files.readString(Paths.get("tests", "run_token_test.bat"), StandardCharsets.UTF_8);
            String emergencyBat = Files.readString(Paths.get("tests", "run_emergency_test.bat"), StandardCharsets.UTF_8);
            assertTrue(tokenBat.contains("tests\\local\\TestTokenDecoder.java")
                    && Files.isRegularFile(Paths.get("tests", "local", "TestTokenDecoder.java")),
                    "run_token_test.bat must point to existing tests\\local\\TestTokenDecoder.java");
            assertTrue(emergencyBat.contains("tests\\backblaze\\TestEmergencyOperations.java")
                    && Files.isRegularFile(Paths.get("tests", "backblaze", "TestEmergencyOperations.java")),
                    "run_emergency_test.bat must point to existing tests\\backblaze\\TestEmergencyOperations.java");
            System.out.println("  ✓ PASS: TestTokenDecoder redacts credentials & manual batch test paths match real files");

            System.out.println("--------------------------------------------------------------------------------");
            System.out.println("[RESULT] ALL PAPER CORE LIFECYCLE ASSERTIONS PASSED.\n");
        } finally {
            PaperDownloader.setApiBaseUrlForTesting(null);
            server.stop(0);
            MockRcloneHarness.teardown();
            try (var walk = Files.walk(tempRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    private static void sendText(HttpExchange ex, int status, String body) throws IOException {
        sendBytes(ex, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange ex, int status, byte[] bytes) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("ASSERTION FAILED: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertEquals(int expected, int actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("ASSERTION FAILED: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
