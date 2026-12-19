import com.cluster.ui.ClusterStatusPoller;
import com.cluster.util.ClusterUtils;
import com.cluster.util.GitHubUpdateChecker;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class TestDirectVersionComparator {

    public static void main(String[] args) {
        System.out.println("================================================================================");
        System.out.println("  [DIRECT TEST 5/5] ClusterUtils.compareVersions() SemVer Boundary Tests      ");
        System.out.println("================================================================================");

        int failures = 0;

        // Case 1: Standard minor/patch progression (2.1.13 > 2.1.12)
        int res1 = ClusterUtils.compareVersions("2.1.13", "2.1.12");
        if (res1 > 0) {
            System.out.println("  ✓ PASS: '2.1.13' is correctly evaluated as newer than '2.1.12'");
        } else {
            System.err.printf("  ✗ FAIL: '2.1.13' vs '2.1.12' returned: %d%n", res1);
            failures++;
        }

        // Case 2: Multi-digit vs single-digit patch (2.1.13 > 2.1.2) - prevents alphabetical sort bug
        int res2 = ClusterUtils.compareVersions("2.1.13", "2.1.2");
        if (res2 > 0) {
            System.out.println("  ✓ PASS: '2.1.13' evaluated as newer than '2.1.2' (Numeric parsing enforced)");
        } else {
            System.err.printf("  ✗ FAIL: Numerical comparison failed: '2.1.13' vs '2.1.2' returned: %d%n", res2);
            failures++;
        }

        // Case 3: Version equality
        int res3 = ClusterUtils.compareVersions("2.1.13", "2.1.13");
        if (res3 == 0) {
            System.out.println("  ✓ PASS: '2.1.13' equals '2.1.13'");
        } else {
            System.err.printf("  ✗ FAIL: Identical versions comparison returned: %d%n", res3);
            failures++;
        }

        // Case 4: 'v' prefix tolerance ('v2.1.13' vs '2.1.13')
        int res4 = ClusterUtils.compareVersions("v2.1.13", "2.1.13");
        if (res4 == 0) {
            System.out.println("  ✓ PASS: 'v2.1.13' correctly normalized to match '2.1.13'");
        } else {
            System.err.printf("  ✗ FAIL: 'v' prefix mismatch returned: %d%n", res4);
            failures++;
        }

        // Case 5: Variable component length ('2.1' vs '2.1.0')
        int res5 = ClusterUtils.compareVersions("2.1", "2.1.0");
        if (res5 == 0) {
            System.out.println("  ✓ PASS: '2.1' evaluates equal to '2.1.0' (Implicit zero padding)");
        } else {
            System.err.printf("  ✗ FAIL: Variable length comparison returned: %d%n", res5);
            failures++;
        }

        // Case 6: Major version bump ('3.0.0' > '2.1.13')
        int res6 = ClusterUtils.compareVersions("3.0.0", "2.1.13");
        if (res6 > 0) {
            System.out.println("  ✓ PASS: Major bump '3.0.0' is newer than '2.1.13'");
        } else {
            System.err.printf("  ✗ FAIL: Major bump comparison returned: %d%n", res6);
            failures++;
        }

        // Case 7: Null / Empty safety
        int res7 = ClusterUtils.compareVersions("", "2.1.13");
        int res8 = ClusterUtils.compareVersions(null, "2.1.13");
        if (res7 < 0 && res8 < 0) {
            System.out.println("  ✓ PASS: Null and empty strings fail gracefully as older than valid version");
        } else {
            System.err.printf("  ✗ FAIL: Null/empty handling returned: empty=%d, null=%d%n", res7, res8);
            failures++;
        }

        // Case 8: Pre-release suffixes ('2.2.0-rc1' < '2.2.0' and monotonic pre-release ordering)
        boolean preReleaseLess = ClusterUtils.compareVersions("2.2.0-rc1", "2.2.0") < 0
                && ClusterUtils.compareVersions("2.2.0", "2.2.0-rc1") > 0
                && ClusterUtils.compareVersions("2.2.0-rc1", "2.2.0-rc2") < 0
                && ClusterUtils.compareVersions(" v2.2.0 ", "2.2.0-rc.10") > 0
                && ClusterUtils.compareVersions("2.2.0-rc.2", "2.2.0-rc.10") < 0
                && GitHubUpdateChecker.isNewerVersion("2.2.0-rc1", "2.2.0")
                && !GitHubUpdateChecker.isNewerVersion("2.2.0", "2.2.0-rc1");
        if (preReleaseLess) {
            System.out.println("  ✓ PASS: Pre-release tag ordering ('2.2.0-rc1' < '2.2.0') enforced in both comparator & updater");
        } else {
            System.err.println("  ✗ FAIL: Pre-release version comparison treated -rc1 >= final release!");
            failures++;
        }

        // Case 9: GitHubUpdateChecker.downloadUpdate rejects PK garbage, truncated JARs, non-launcher ZIPs, and accepts valid JARs
        try {
            byte[] validJarBytes = buildMinimalLauncherJarBytes();
            byte[] truncatedJarBytes = Arrays.copyOf(validJarBytes, Math.max(150, validJarBytes.length - 30));
            byte[] nonLauncherZipBytes = buildPlainZipBytes();
            byte[] garbagePkBytes = new byte[2048];
            Arrays.fill(garbagePkBytes, (byte) 'X');
            garbagePkBytes[0] = 'P';
            garbagePkBytes[1] = 'K';

            Path updateTmpDir = Files.createTempDirectory("mc-update-validation-test-");
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            try {
                registerBytesRoute(server, "/garbage-pk.jar", 200, garbagePkBytes);
                registerBytesRoute(server, "/truncated.jar", 200, truncatedJarBytes);
                registerBytesRoute(server, "/non-launcher.zip", 200, nonLauncherZipBytes);
                registerBytesRoute(server, "/not-found.jar", 404, "missing".getBytes(StandardCharsets.UTF_8));
                registerBytesRoute(server, "/valid.jar", 200, validJarBytes);
                server.start();

                String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
                Path stagedTarget = updateTmpDir.resolve("MinecraftCluster.jar.update");

                boolean rejectedGarbage = expectDownloadFailure(baseUrl + "/garbage-pk.jar", stagedTarget)
                        && !Files.exists(stagedTarget);
                boolean rejectedTruncated = expectDownloadFailure(baseUrl + "/truncated.jar", stagedTarget)
                        && !Files.exists(stagedTarget);
                boolean rejectedNonJarZip = expectDownloadFailure(baseUrl + "/non-launcher.zip", stagedTarget)
                        && !Files.exists(stagedTarget);
                boolean rejectedHttp404 = expectDownloadFailure(baseUrl + "/not-found.jar", stagedTarget)
                        && !Files.exists(stagedTarget);

                GitHubUpdateChecker.downloadUpdate(baseUrl + "/valid.jar", stagedTarget, null);
                boolean acceptedValidJar = Files.isRegularFile(stagedTarget)
                        && Files.size(stagedTarget) == validJarBytes.length;

                String validSha = sha256Hex(validJarBytes);
                Files.deleteIfExists(stagedTarget);
                boolean rejectedShaMismatch = expectDownloadFailureWithSha(baseUrl + "/valid.jar", stagedTarget, "0".repeat(64))
                        && !Files.exists(stagedTarget);
                GitHubUpdateChecker.downloadUpdate(baseUrl + "/valid.jar", stagedTarget, null, validSha);
                boolean acceptedShaMatch = Files.isRegularFile(stagedTarget)
                        && Files.size(stagedTarget) == validJarBytes.length;

                boolean chatTunnelBlocked = ClusterStatusPoller.extractDetectedServerAddress("[12:00:00 INFO]: <Steve> tunnel: evil.ply.gg") == null;
                boolean legitTunnelParsed = "legit.ply.gg:12345".equals(
                        ClusterStatusPoller.extractDetectedServerAddress("[12:00:00 INFO]: tunnel => legit.ply.gg:12345"));

                if (rejectedGarbage && rejectedTruncated && rejectedNonJarZip && rejectedHttp404
                        && acceptedValidJar && rejectedShaMismatch && acceptedShaMatch
                        && chatTunnelBlocked && legitTunnelParsed) {
                    System.out.println("  ✓ PASS: downloadUpdate enforced SHA-256 & JAR validation, and ClusterStatusPoller blocked player chat tunnel spoofs");
                } else {
                    System.err.println("  ✗ FAIL: Update/tunnel validation failed! garbage=" + rejectedGarbage
                            + ", truncated=" + rejectedTruncated + ", nonJarZip=" + rejectedNonJarZip
                            + ", http404=" + rejectedHttp404 + ", valid=" + acceptedValidJar
                            + ", shaMismatch=" + rejectedShaMismatch + ", shaMatch=" + acceptedShaMatch
                            + ", chatTunnelBlocked=" + chatTunnelBlocked + ", legitTunnelParsed=" + legitTunnelParsed);
                    failures++;
                }
            } finally {
                server.stop(0);
                try (var walk = Files.walk(updateTmpDir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
                } catch (IOException ignored) {}
            }
        } catch (Exception e) {
            System.err.println("  ✗ FAIL: Update validation test threw exception: " + e.getMessage());
            e.printStackTrace();
            failures++;
        }

        System.out.println("--------------------------------------------------------------------------------");
        if (failures == 0) {
            System.out.println("[RESULT] ALL DIRECT VERSION COMPARISON ASSERTIONS PASSED.\n");
            System.exit(0);
        } else {
            System.err.printf("[RESULT] %d ASSERTIONS FAILED.\n\n", failures);
            System.exit(1);
        }
    }

    private static void registerBytesRoute(HttpServer server, String path, int status, byte[] payload) {
        server.createContext(path, exchange -> {
            exchange.sendResponseHeaders(status, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
    }

    private static boolean expectDownloadFailure(String url, Path target) {
        try {
            GitHubUpdateChecker.downloadUpdate(url, target, null);
            return false;
        } catch (Exception expected) {
            return true;
        }
    }

    private static boolean expectDownloadFailureWithSha(String url, Path target, String sha) {
        try {
            GitHubUpdateChecker.downloadUpdate(url, target, null, sha);
            return false;
        } catch (Exception expected) {
            return true;
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    private static byte[] buildMinimalLauncherJarBytes() throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "com.cluster.app.LauncherApp");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos, manifest)) {
            jos.putNextEntry(new JarEntry("com/cluster/app/LauncherApp.class"));
            jos.write(new byte[] { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE });
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("resources/info.txt"));
            jos.write("mc-cluster-orchestrator-test-payload".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] buildPlainZipBytes() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("hello.txt"));
            byte[] data = new byte[1500];
            Arrays.fill(data, (byte) 'A');
            zos.write(data);
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
