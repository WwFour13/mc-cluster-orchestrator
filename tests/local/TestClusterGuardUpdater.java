import com.cluster.server.ClusterGuardUpdater;
import com.cluster.util.ClusterUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline unit suite for {@link ClusterGuardUpdater}:
 * 1. Release asset resolution (skipping drafts, missing assets, prereleases, and untrusted URLs).
 * 2. Backward fallback to prior releases when the newest tag omits ClusterGuard.jar.
 * 3. Initial server-start provisioning, missing-digest tolerance, idempotency, and tamper self-healing.
 * 4. Multi-cluster upgrades on app update and zero-network fast path on startup.
 * 5. Emergency Mode preservation and fail-closed SHA-256 verification with local fallback recovery.
 * 6. Packaging script verification ensuring <installDir>/plugins/ClusterGuard.jar offline fallback exists.
 */
public class TestClusterGuardUpdater {

    private static volatile String mockReleasesJson = "[]";
    private static volatile byte[] guard16Bytes;
    private static volatile byte[] guard17Bytes;
    private static volatile byte[] guard18Bytes;
    private static volatile byte[] guardPrereleaseBytes;
    private static volatile boolean serveCorrupt17Bytes = false;

    private static final AtomicInteger releasesApiHits = new AtomicInteger(0);
    private static final AtomicInteger assetDownloadHits = new AtomicInteger(0);

    public static void main(String[] args) throws Exception {
        System.out.println("================================================================================");
        System.out.println("  [UNIT TEST] ClusterGuardUpdater Release Provisioning, Upgrades & Fallback     ");
        System.out.println("================================================================================");

        guard16Bytes = "PK\u0003\u0004MOCK_CLUSTERGUARD_2_1_16".getBytes(StandardCharsets.UTF_8);
        guard17Bytes = "PK\u0003\u0004MOCK_CLUSTERGUARD_2_1_17".getBytes(StandardCharsets.UTF_8);
        guard18Bytes = "PK\u0003\u0004MOCK_CLUSTERGUARD_2_1_18".getBytes(StandardCharsets.UTF_8);
        guardPrereleaseBytes = "PK\u0003\u0004MOCK_CLUSTERGUARD_2_2_0_RC1".getBytes(StandardCharsets.UTF_8);

        String guard16Sha = sha256(guard16Bytes);
        String guard17Sha = sha256(guard17Bytes);
        String guard18Sha = sha256(guard18Bytes);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String releasesUrl = "http://127.0.0.1:" + port + "/github/releases";

        server.createContext("/github/releases", exchange -> {
            releasesApiHits.incrementAndGet();
            if ("__HTTP_500__".equals(mockReleasesJson)) {
                sendText(exchange, 500, "{\"message\":\"simulated offline error\"}");
            } else {
                sendText(exchange, 200, mockReleasesJson);
            }
        });
        server.createContext("/assets/ClusterGuard-2.1.16.jar", exchange -> {
            assetDownloadHits.incrementAndGet();
            sendBytes(exchange, 200, guard16Bytes);
        });
        server.createContext("/assets/ClusterGuard-2.1.17.jar", exchange -> {
            assetDownloadHits.incrementAndGet();
            byte[] body = serveCorrupt17Bytes
                    ? "NOT_A_VALID_ZIP_PAYLOAD".getBytes(StandardCharsets.UTF_8)
                    : guard17Bytes;
            sendBytes(exchange, 200, body);
        });
        server.createContext("/assets/ClusterGuard-2.1.18.jar", exchange -> {
            assetDownloadHits.incrementAndGet();
            sendBytes(exchange, 200, guard18Bytes);
        });
        server.createContext("/assets/ClusterGuard-2.2.0-rc1.jar", exchange -> {
            assetDownloadHits.incrementAndGet();
            sendBytes(exchange, 200, guardPrereleaseBytes);
        });
        server.start();

        Path tempRoot = Files.createTempDirectory("mc-clusterguard-updater-");
        try {
            ClusterGuardUpdater.setReleasesApiUrlOverrideForTesting(releasesUrl);

            // 1. Drafts, prereleases (unless explicitly targeted), missing ClusterGuard assets, and backward lookup
            mockReleasesJson = String.format("""
                [
                  {
                    "tag_name": "v9.9.9",
                    "draft": true,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.18.jar", "digest": "sha256:%s"}
                    ]
                  },
                  {
                    "tag_name": "v2.2.0-rc1",
                    "draft": false,
                    "prerelease": true,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.2.0-rc1.jar"}
                    ]
                  },
                  {
                    "tag_name": "v2.1.18",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "MinecraftCluster.jar", "browser_download_url": "http://127.0.0.1:%d/assets/MinecraftCluster.jar"}
                    ]
                  },
                  {
                    "tag_name": "v2.1.17",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.17.jar", "digest": "sha256:%s"}
                    ]
                  },
                  {
                    "tag_name": "v2.1.16",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.16.jar", "digest": "sha256:%s"}
                    ]
                  }
                ]
                """, port, guard18Sha, port, port, port, guard17Sha, port, guard16Sha);

            ClusterGuardUpdater.ReleaseAsset best = ClusterGuardUpdater.findBestClusterGuardRelease(null, null);
            assertTrue(best != null, "findBestClusterGuardRelease must walk backward to an earlier release");
            assertEquals("2.1.17", best.releaseVersion(),
                    "Should skip draft v9.9.9, prerelease v2.2.0-rc1, and assetless v2.1.18 -> select v2.1.17");

            ClusterGuardUpdater.ReleaseAsset cappedTo16 = ClusterGuardUpdater.findBestClusterGuardRelease("2.1.16", null);
            assertTrue(cappedTo16 != null, "Version-capped release search must find v2.1.16");
            assertEquals("2.1.16", cappedTo16.releaseVersion(), "preferredMaxVersion must cap selection at v2.1.16");

            ClusterGuardUpdater.ReleaseAsset explicitPrerelease = ClusterGuardUpdater.findBestClusterGuardRelease("2.2.0-rc1", null);
            assertTrue(explicitPrerelease != null && "2.2.0-rc1".equals(explicitPrerelease.releaseVersion()),
                    "Explicitly targeting a prerelease tag must allow selecting that prerelease asset");
            System.out.println("  [PASS] Release filtering (drafts, prereleases, version cap, backward lookup) verified.");

            // 2. Reject untrusted non-HTTP(S) URLs and tolerate assets lacking GitHub digest metadata
            String untrustedUrlJson = """
                [
                  {
                    "tag_name": "v3.0.0",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "file:///C:/evil/ClusterGuard.jar"}
                    ]
                  }
                ]
                """;
            assertTrue(ClusterGuardUpdater.selectBestReleaseFromJson(untrustedUrlJson, null) == null,
                    "Non-HTTP(S) download URLs must be rejected");

            Path noDigestCluster = Files.createDirectories(tempRoot.resolve("no-digest-cluster"));
            mockReleasesJson = String.format("""
                [
                  {
                    "tag_name": "v2.1.16",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.16.jar"}
                    ]
                  }
                ]
                """, port);
            int downloadsBeforeNoDigest = assetDownloadHits.get();
            ClusterGuardUpdater.ProvisionResult noDigestFirst =
                    ClusterGuardUpdater.ensureClusterGuardForServerStart(noDigestCluster, msg -> {});
            assertTrue(noDigestFirst.available() && noDigestFirst.updated(),
                    "Asset without digest metadata should still install after PK JAR header check");
            assertEquals(downloadsBeforeNoDigest + 1, assetDownloadHits.get(), "Initial provision should download once");

            ClusterGuardUpdater.ProvisionResult noDigestSecond =
                    ClusterGuardUpdater.ensureClusterGuardForServerStart(noDigestCluster, msg -> {});
            assertTrue(noDigestSecond.available() && !noDigestSecond.updated(),
                    "Subsequent start must see aligned local SHA + release_version without re-downloading");
            assertEquals(downloadsBeforeNoDigest + 1, assetDownloadHits.get(),
                    "Idempotent start must execute 0 extra asset downloads");
            System.out.println("  [PASS] Untrusted URL rejection & digest-less release idempotency verified.");

            // 3. Corrupt/tampered local plugins/ClusterGuard.jar auto-heals from release
            Path tamperedJar = noDigestCluster.resolve("plugins").resolve("ClusterGuard.jar");
            Files.writeString(tamperedJar, "TAMPERED_LOCAL_BYTES", StandardCharsets.UTF_8);
            ClusterGuardUpdater.ProvisionResult healed =
                    ClusterGuardUpdater.ensureClusterGuardForServerStart(noDigestCluster, msg -> {});
            assertTrue(healed.available() && healed.updated(),
                    "Tampered local plugins/ClusterGuard.jar must trigger repair download");
            assertTrue(Arrays.equals(Files.readAllBytes(tamperedJar), guard16Bytes),
                    "Auto-repaired plugins/ClusterGuard.jar must restore verified bytes");
            System.out.println("  [PASS] Tampered local ClusterGuard.jar auto-healed cleanly.");

            // 4. Multi-cluster upgrade on app update (v2.1.16 -> v2.1.17) + startup zero-network fast path
            mockReleasesJson = String.format("""
                [
                  {
                    "tag_name": "v2.1.17",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.17.jar", "digest": "sha256:%s"}
                    ]
                  },
                  {
                    "tag_name": "v2.1.16",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.16.jar", "digest": "sha256:%s"}
                    ]
                  }
                ]
                """, port, guard17Sha, port, guard16Sha);

            Path c1 = Files.createDirectories(tempRoot.resolve("cluster-current"));
            ClusterGuardUpdater.ProvisionResult c1Init = ClusterGuardUpdater.ensureClusterGuardForServerStart(c1, msg -> {});
            assertEquals("2.1.17", c1Init.resolvedVersion(), "Cluster 1 must install v2.1.17");

            Path c2 = Files.createDirectories(tempRoot.resolve("cluster-outdated"));
            Files.writeString(c2.resolve("config.json"), "{\"b2_bucket\":\"b2\"}\n", StandardCharsets.UTF_8);
            Files.createDirectories(c2.resolve("plugins"));
            Files.write(c2.resolve("plugins/ClusterGuard.jar"), guard16Bytes);

            Path c3 = Files.createDirectories(tempRoot.resolve("cluster-missing"));
            Files.writeString(c3.resolve("config.json"), "{\"b2_bucket\":\"b3\"}\n", StandardCharsets.UTF_8);

            int updated = ClusterGuardUpdater.syncClusterGuardOnAppUpdate("2.1.17", c1, List.of(c1, c2, c3), msg -> {});
            assertEquals(2, updated, "App update must upgrade outdated c2 and missing c3 while skipping current c1");
            assertTrue(Arrays.equals(Files.readAllBytes(c2.resolve("plugins/ClusterGuard.jar")), guard17Bytes),
                    "c2 must be upgraded to v2.1.17");
            assertTrue(Arrays.equals(Files.readAllBytes(c3.resolve("plugins/ClusterGuard.jar")), guard17Bytes),
                    "c3 must be provisioned at v2.1.17");

            int hitsBeforeFastCheck = releasesApiHits.get();
            int fastCount = ClusterGuardUpdater.syncStaleRegisteredClustersOnStartup("2.1.17", c1, List.of(c1, c2, c3), msg -> {});
            assertEquals(0, fastCount, "Up-to-date registered clusters must return 0 updates");
            assertEquals(hitsBeforeFastCheck, releasesApiHits.get(),
                    "Startup lag check must issue 0 GitHub API calls when all clusters match currentAppVersion");
            System.out.println("  [PASS] Multi-cluster update propagation and zero-network startup fast path verified.");

            // 5. Emergency Mode retains existing valid ClusterGuard.jar even when newer releases exist
            Path emergencyCluster = Files.createDirectories(tempRoot.resolve("emergency-cluster"));
            Files.createDirectories(emergencyCluster.resolve("plugins"));
            Files.write(emergencyCluster.resolve("plugins/ClusterGuard.jar"), guard16Bytes);
            Files.writeString(emergencyCluster.resolve(".emergency_host.json"),
                    "{\"host\":\"EmergencyHost\",\"local_generation\":9,\"lock_id\":\"em-lock\",\"activated_at\":\"2026-12-09T00:00:00Z\",\"quota_reset_at\":\"2026-12-10T00:00:00Z\",\"reason\":\"B2 quota\"}",
                    StandardCharsets.UTF_8);
            int hitsBeforeEmergency = releasesApiHits.get();
            ClusterGuardUpdater.ProvisionResult emergencyRes = ClusterGuardUpdater.ensureClusterGuardForServerStart(emergencyCluster, msg -> {});
            assertTrue(emergencyRes.available() && !emergencyRes.updated(),
                    "Emergency Mode must retain existing valid plugin without updating");
            assertEquals(hitsBeforeEmergency, releasesApiHits.get(),
                    "Emergency Mode with valid plugin should skip remote GitHub polling");
            assertTrue(Arrays.equals(Files.readAllBytes(emergencyCluster.resolve("plugins/ClusterGuard.jar")), guard16Bytes),
                    "Emergency Mode must preserve existing JAR bytes");
            System.out.println("  [PASS] Emergency Mode plugin preservation verified.");

            // 6. Fail-closed SHA mismatch / offline rejection and local fallback recovery + post-fallback release upgrade
            Path failClosedNoFallback = Files.createDirectories(tempRoot.resolve("failclosed-no-fallback"));
            Files.writeString(failClosedNoFallback.resolve("config.json"), "{\"b2_bucket\":\"b-fail\"}\n", StandardCharsets.UTF_8);
            serveCorrupt17Bytes = true;
            ClusterGuardUpdater.ProvisionResult failedRes = ClusterGuardUpdater.ensureClusterGuardForServerStart(failClosedNoFallback, msg -> {});
            assertTrue(!failedRes.available() && !failedRes.updated(),
                    "Corrupt release download without local fallback must fail without provisioning invalid JAR");
            assertTrue(!Files.exists(failClosedNoFallback.resolve("plugins/ClusterGuard.jar")),
                    "Corrupt payload must never be written to plugins/ClusterGuard.jar");

            byte[] fallbackBytes = ("PK\u0003\u0004LOCAL_INSTALL_FALLBACK_" + ClusterUtils.APP_VERSION).getBytes(StandardCharsets.UTF_8);
            Path localFallbackJar = tempRoot.resolve("install-dir").resolve("plugins").resolve("ClusterGuard.jar");
            Files.createDirectories(localFallbackJar.getParent());
            Files.write(localFallbackJar, fallbackBytes);
            ClusterGuardUpdater.setFallbackJarOverrideForTesting(localFallbackJar);

            ClusterGuardUpdater.ProvisionResult recoveredFromCorrupt =
                    ClusterGuardUpdater.ensureClusterGuardForServerStart(failClosedNoFallback, msg -> {});
            serveCorrupt17Bytes = false;
            assertTrue(recoveredFromCorrupt.available() && recoveredFromCorrupt.updated() && recoveredFromCorrupt.usedFallbackCopy(),
                    "Corrupt GitHub asset with valid local fallback must install fallback copy");
            assertTrue(Arrays.equals(Files.readAllBytes(failClosedNoFallback.resolve("plugins/ClusterGuard.jar")), fallbackBytes),
                    "Installed fallback JAR must match <installDir>/plugins/ClusterGuard.jar");

            // Pure offline start retains already-installed valid JAR when offline
            mockReleasesJson = "__HTTP_500__";
            ClusterGuardUpdater.ProvisionResult offlineRetained =
                    ClusterGuardUpdater.ensureClusterGuardForServerStart(c2, msg -> {});
            assertTrue(offlineRetained.available() && !offlineRetained.updated(),
                    "Offline server start must retain valid existing ClusterGuard.jar");

            // Empty workspace offline uses fallback, then upgrades once v2.1.18 becomes reachable
            Path offlineFreshCluster = Files.createDirectories(tempRoot.resolve("offline-fresh"));
            Files.writeString(offlineFreshCluster.resolve("config.json"), "{\"b2_bucket\":\"b-off\"}\n", StandardCharsets.UTF_8);
            ClusterGuardUpdater.ProvisionResult offlineFallback =
                    ClusterGuardUpdater.ensureClusterGuardForServerStart(offlineFreshCluster, msg -> {});
            assertTrue(offlineFallback.available() && offlineFallback.updated() && offlineFallback.usedFallbackCopy(),
                    "Offline fresh workspace must provision local app fallback");

            ClusterGuardUpdater.setFallbackJarOverrideForTesting(null);
            mockReleasesJson = String.format("""
                [
                  {
                    "tag_name": "v2.1.18",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "ClusterGuard.jar", "browser_download_url": "http://127.0.0.1:%d/assets/ClusterGuard-2.1.18.jar", "digest": "sha256:%s"}
                    ]
                  }
                ]
                """, port, guard18Sha);
            int syncedUpgrades = ClusterGuardUpdater.syncStaleRegisteredClustersOnStartup(
                    "2.1.18", offlineFreshCluster, List.of(c1, offlineFreshCluster), msg -> {});
            assertTrue(syncedUpgrades >= 2,
                    "App upgrade must replace both prior-release and fallback-seeded plugins with v2.1.18");
            assertTrue(Arrays.equals(Files.readAllBytes(c1.resolve("plugins/ClusterGuard.jar")), guard18Bytes)
                    && Arrays.equals(Files.readAllBytes(offlineFreshCluster.resolve("plugins/ClusterGuard.jar")), guard18Bytes),
                    "Both workspaces must converge on v2.1.18 ClusterGuard.jar");
            System.out.println("  [PASS] Corrupt rejection, offline fallback, and post-fallback upgrade verified.");

            // 7. Release packagers must bundle plugins/*.jar (offline fallback) without needing live build dirs in CI
            String winPackager = Files.readString(Paths.get("windows", "package_release_assets.ps1"), StandardCharsets.UTF_8);
            String unixPackager = Files.readString(Paths.get("mac-linux", "package_release_assets.sh"), StandardCharsets.UTF_8);
            assertTrue(winPackager.contains("$distDir\\plugins\\*.jar") && winPackager.contains("ClusterGuard.jar"),
                    "Windows packager must bundle plugins/ClusterGuard.jar offline fallback and standalone ClusterGuard.jar");
            assertTrue(unixPackager.contains("plugin_files=(\"$server_dir/plugins/\"*.jar)") && unixPackager.contains("ClusterGuard.jar"),
                    "macOS/Linux packager must bundle plugins/ClusterGuard.jar offline fallback");
            System.out.println("  [PASS] Release packager scripts retain local <installDir>/plugins/ClusterGuard.jar fallback.");

            System.out.println("--------------------------------------------------------------------------------");
            System.out.println("TestClusterGuardUpdater: ALL ASSERTIONS PASSED (100% SUCCESS)");
        } finally {
            ClusterGuardUpdater.setReleasesApiUrlOverrideForTesting(null);
            ClusterGuardUpdater.setFallbackJarOverrideForTesting(null);
            server.stop(0);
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
