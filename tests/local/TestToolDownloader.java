import com.cluster.util.ToolDownloader;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Offline Unit Test: TestToolDownloader
 *
 * Verifies third-party binary provisioning (rclone v1.75.2 + playit v0.15.26):
 * 1. Pinned OS/architecture asset mapping & SHA-256 metadata completeness.
 * 2. Skip-if-present protection for existing hosters & local dev workspaces (0 HTTP requests).
 * 3. Fail-closed SHA-256 verification & temp cleanup on tampered binaries/archives.
 * 4. End-to-end offline HTTP ZIP extraction & raw binary placement into Installed App bin/.
 * 5. Zip-Slip path traversal rejection on malicious archive entries.
 * 6. macOS playit guidance without failing rclone provisioning.
 * 7. Release packagers strictly omit rclone/playit binaries from Release ZIP scripts.
 */
public class TestToolDownloader {

    public static void main(String[] args) throws Exception {
        System.out.println("Running TestToolDownloader...");
        Path tempRoot = Files.createTempDirectory("mc-tool-dl-test-");
        AtomicInteger requestCount = new AtomicInteger(0);
        Map<String, byte[]> routes = new LinkedHashMap<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            byte[] payload = routes.get(path);
            if (payload == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            // 1. OS/Arch matrix assertions
            assertTrue("macos".equals(ToolDownloader.normalizeOs("Darwin")),
                    "Darwin must normalize as macOS rather than Windows");
            Path binaryFile = tempRoot.resolve("rclone.exe");
            Files.writeString(binaryFile, "TEST_BINARY", StandardCharsets.UTF_8);
            if (Files.getFileAttributeView(binaryFile, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(binaryFile, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE
                ));
                assertTrue(!ToolDownloader.isUsableBinary(binaryFile, "Linux"),
                        "A non-executable Unix binary must not be reported as available");
            } else {
                assertTrue(ToolDownloader.isUsableBinary(binaryFile, "Linux") == Files.isExecutable(binaryFile),
                        "Unix availability must follow executable status on the host filesystem");
                System.out.println("  ℹ POSIX execute-bit assertion skipped on this filesystem");
            }
            assertTrue(ToolDownloader.isUsableBinary(binaryFile, "Windows 11"),
                    "Windows binary availability must not depend on POSIX execute permissions");

            assertPinnedSpec(ToolDownloader.ToolKind.RCLONE, "Windows 11", "amd64", "rclone.exe", true);
            assertPinnedSpec(ToolDownloader.ToolKind.RCLONE, "Windows 11", "aarch64", "rclone.exe", true);
            assertPinnedSpec(ToolDownloader.ToolKind.RCLONE, "Mac OS X", "aarch64", "rclone", true);
            assertPinnedSpec(ToolDownloader.ToolKind.RCLONE, "Mac OS X", "x86_64", "rclone", true);
            assertPinnedSpec(ToolDownloader.ToolKind.RCLONE, "Linux", "amd64", "rclone", true);
            assertPinnedSpec(ToolDownloader.ToolKind.RCLONE, "Linux", "aarch64", "rclone", true);
            assertPinnedSpec(ToolDownloader.ToolKind.PLAYIT, "Windows 11", "amd64", "playit.exe", false);
            assertPinnedSpec(ToolDownloader.ToolKind.PLAYIT, "Linux", "amd64", "playit", false);
            assertPinnedSpec(ToolDownloader.ToolKind.PLAYIT, "Linux", "aarch64", "playit", false);
            assertTrue(ToolDownloader.resolveSpec(ToolDownloader.ToolKind.PLAYIT, "Mac OS X", "aarch64") == null,
                    "macOS playit v0.15.26 must return null cleanly (no upstream binary asset)");
            String windowsPlayitHelp = ToolDownloader.getPlayitManualInstructions(
                    "Windows 11", "amd64", tempRoot.resolve("install").resolve("bin"));
            assertTrue(windowsPlayitHelp.contains("playit-windows-x86_64-signed.exe")
                            && windowsPlayitHelp.contains("playit.exe")
                            && windowsPlayitHelp.contains("github.com/playit-cloud/playit-agent/releases"),
                    "Windows manual Playit guidance must identify the official asset and install name");
            String linuxPlayitHelp = ToolDownloader.getPlayitManualInstructions(
                    "Linux", "aarch64", tempRoot.resolve("install").resolve("bin"));
            assertTrue(linuxPlayitHelp.contains("playit-linux-aarch64")
                            && linuxPlayitHelp.contains("chmod +x"),
                    "Linux manual Playit guidance must identify the architecture asset and executable step");
            System.out.println("  ✓ PASS: Pinned OS/arch specs & 64-char SHA-256 digests verified");

            // 2. Existing hoster / dev setup protection: 0 HTTP requests when binaries exist in workspace or install bin/
            ToolDownloader.setDownloadBaseUrlsForTesting(baseUrl, baseUrl);
            Path devWorkspace = Files.createDirectories(tempRoot.resolve("dev-ws"));
            Path devWsBin = Files.createDirectories(devWorkspace.resolve("bin"));
            Files.writeString(devWsBin.resolve("rclone.exe"), "EXISTING_RCLONE", StandardCharsets.UTF_8);
            Files.writeString(devWsBin.resolve("playit.exe"), "EXISTING_PLAYIT", StandardCharsets.UTF_8);
            Path separateInstallBin = Files.createDirectories(tempRoot.resolve("app-bin"));

            requestCount.set(0);
            ToolDownloader.ProvisionResult existingWsRes = ToolDownloader.ensureTools(
                    separateInstallBin, devWorkspace, "Windows 11", "amd64", false, msg -> {});
            assertTrue(existingWsRes.rcloneAvailable() && existingWsRes.playitAvailable(),
                    "Existing workspace binaries must satisfy tool check");
            assertTrue(!existingWsRes.downloadedAny() && requestCount.get() == 0,
                    "Existing workspace binaries must trigger 0 HTTP requests");
            assertTrue(!Files.exists(separateInstallBin.resolve("rclone.exe")),
                    "Should not duplicate already-available workspace binaries into app bin/");
            System.out.println("  ✓ PASS: Existing workspace/dev binaries preserved with zero downloads");

            // 3. Tampered payload fails closed against real pinned SHA-256 hashes
            routes.put("/rclone-v1.75.2-windows-amd64.zip", "TAMPERED_ZIP".getBytes(StandardCharsets.UTF_8));
            routes.put("/playit-windows-x86_64-signed.exe", "TAMPERED_EXE".getBytes(StandardCharsets.UTF_8));
            Path tamperInstallBin = Files.createDirectories(tempRoot.resolve("tamper-app-bin"));
            Path cleanWs = Files.createDirectories(tempRoot.resolve("clean-ws"));

            ToolDownloader.ProvisionResult tamperRes = ToolDownloader.ensureTools(
                    tamperInstallBin, cleanWs, "Windows 11", "amd64", false, msg -> {});
            assertTrue(!tamperRes.rcloneAvailable() && !tamperRes.playitAvailable(),
                    "Tampered binaries must fail SHA-256 check");
            assertTrue(tamperRes.errorMessage() != null && tamperRes.errorMessage().contains("SHA-256 mismatch"),
                    "Error message must surface SHA-256 mismatch");
            assertTrue(!Files.exists(tamperInstallBin.resolve("rclone.exe"))
                            && !Files.exists(tamperInstallBin.resolve("playit.exe")),
                    "Failed downloads must never write target binaries");
            try (var s = Files.list(tamperInstallBin)) {
                assertTrue(s.findAny().isEmpty(), "Failed downloads must clean up temporary staging files");
            }
            System.out.println("  ✓ PASS: Tampered payloads rejected fail-closed with clean temp rollback");

            // 4. Verified end-to-end download + ZIP extraction + atomic install into Installed App bin/
            byte[] rclonePayload = "VERIFIED_RCLONE_BINARY_V1_75_2".getBytes(StandardCharsets.UTF_8);
            byte[] rcloneZipBytes = buildZipBytes("rclone-v1.75.2-windows-amd64/rclone.exe", rclonePayload, "rclone-v1.75.2-windows-amd64/README.txt");
            byte[] playitPayload = "VERIFIED_PLAYIT_BINARY_V0_15_26".getBytes(StandardCharsets.UTF_8);

            routes.put("/mock-rclone-win.zip", rcloneZipBytes);
            routes.put("/mock-playit-win.exe", playitPayload);
            Map<ToolDownloader.ToolKind, ToolDownloader.ToolSpec> okOverrides = Map.of(
                    ToolDownloader.ToolKind.RCLONE, new ToolDownloader.ToolSpec(
                            ToolDownloader.ToolKind.RCLONE, "mock-rclone-win.zip", "rclone.exe", sha256(rcloneZipBytes), true),
                    ToolDownloader.ToolKind.PLAYIT, new ToolDownloader.ToolSpec(
                            ToolDownloader.ToolKind.PLAYIT, "mock-playit-win.exe", "playit.exe", sha256(playitPayload), false)
            );
            ToolDownloader.setSpecOverridesForTesting(okOverrides);

            Path freshAppBin = Files.createDirectories(tempRoot.resolve("fresh-app-bin"));
            ToolDownloader.ProvisionResult installRes = ToolDownloader.ensureTools(
                    freshAppBin, cleanWs, "Windows 11", "amd64", false, msg -> {});
            assertTrue(installRes.rcloneAvailable() && installRes.playitAvailable() && installRes.downloadedAny(),
                    "Verified downloads must populate Installed App bin/");
            assertTrue(Arrays.equals(Files.readAllBytes(freshAppBin.resolve("rclone.exe")), rclonePayload),
                    "Extracted rclone.exe bytes must match payload");
            assertTrue(Arrays.equals(Files.readAllBytes(freshAppBin.resolve("playit.exe")), playitPayload),
                    "Installed playit.exe bytes must match payload");
            assertTrue(!Files.exists(cleanWs.resolve("bin")),
                    "Cluster workspace must remain free of installed third-party binaries");

            // Second invocation against same freshAppBin + cleanWs must make 0 HTTP requests
            requestCount.set(0);
            ToolDownloader.ProvisionResult secondRes = ToolDownloader.ensureTools(
                    freshAppBin, cleanWs, "Windows 11", "amd64", false, msg -> {});
            assertTrue(secondRes.rcloneAvailable() && secondRes.playitAvailable() && !secondRes.downloadedAny()
                    && requestCount.get() == 0,
                    "Second run must skip downloads when binaries exist in Installed App bin/");
            System.out.println("  ✓ PASS: Verified ZIP extraction, raw binary placement & idempotent re-check");

            // 5. Zip-Slip path traversal entry rejection even when SHA-256 matches
            byte[] zipSlipBytes = buildZipBytes("../../evil/rclone.exe", rclonePayload, null);
            routes.put("/evil-slip.zip", zipSlipBytes);
            ToolDownloader.setSpecOverridesForTesting(Map.of(
                    ToolDownloader.ToolKind.RCLONE, new ToolDownloader.ToolSpec(
                            ToolDownloader.ToolKind.RCLONE, "evil-slip.zip", "rclone.exe", sha256(zipSlipBytes), true),
                    ToolDownloader.ToolKind.PLAYIT, new ToolDownloader.ToolSpec(
                            ToolDownloader.ToolKind.PLAYIT, "mock-playit-win.exe", "playit.exe", sha256(playitPayload), false)
            ));
            Path slipBin = Files.createDirectories(tempRoot.resolve("slip-root").resolve("bin"));
            ToolDownloader.ProvisionResult slipRes = ToolDownloader.ensureTools(
                    slipBin, cleanWs, "Windows 11", "amd64", false, msg -> {});
            assertTrue(!slipRes.rcloneAvailable() && slipRes.errorMessage() != null && slipRes.errorMessage().contains("Unsafe ZIP entry"),
                    "Zip-Slip traversal entry must be rejected");
            assertTrue(!Files.exists(tempRoot.resolve("evil").resolve("rclone.exe")),
                    "Zip-Slip must not write outside target directory");
            System.out.println("  ✓ PASS: Zip-Slip traversal entry rejected fail-closed");

            // 6. macOS behavior: rclone installs cleanly while missing playit warns non-fatally
            byte[] macRcloneBytes = "MAC_RCLONE_BINARY".getBytes(StandardCharsets.UTF_8);
            byte[] macRcloneZip = buildZipBytes("rclone-v1.75.2-osx-arm64/rclone", macRcloneBytes, null);
            routes.put("/mock-rclone-mac.zip", macRcloneZip);
            Map<ToolDownloader.ToolKind, ToolDownloader.ToolSpec> macOverrides = new HashMap<>();
            macOverrides.put(ToolDownloader.ToolKind.RCLONE, new ToolDownloader.ToolSpec(
                    ToolDownloader.ToolKind.RCLONE, "mock-rclone-mac.zip", "rclone", sha256(macRcloneZip), true));
            ToolDownloader.setSpecOverridesForTesting(macOverrides);
            ToolDownloader.setDownloadBaseUrlsForTesting(baseUrl, baseUrl);
            // Reset playit spec to real lookup by keeping PLAYIT absent from override -> simulate macOS returning null:
            // Override RCLONE only cleanly when resolveSpec returns override ONLY if present! Let's test via real resolveSpec check + macOS.
            Path macBin = Files.createDirectories(tempRoot.resolve("mac-app-bin"));
            List<String> macLogs = new ArrayList<>();
            ToolDownloader.ProvisionResult macRes = ToolDownloader.ensureTools(
                    macBin, cleanWs, "Mac OS X", "aarch64", false, macLogs::add);
            assertTrue(macRes.rcloneAvailable() && !macRes.playitAvailable() && macRes.errorMessage() == null,
                    "macOS provisioning must install rclone and stay non-fatal when playit is absent");
            assertTrue(Files.isRegularFile(macBin.resolve("rclone")), "macOS rclone binary must exist in bin/");
            assertTrue(macLogs.stream().anyMatch(s -> s.contains("macOS")),
                    "macOS missing playit must log actionable guidance");
            System.out.println("  ✓ PASS: macOS installs verified rclone and logs playit guidance cleanly");

            // 7. Guard release packagers do not bundle rclone/playit binaries anymore
            String psPackager = Files.readString(Paths.get("windows", "package_release_assets.ps1"), StandardCharsets.UTF_8);
            assertTrue(!psPackager.contains("bin\\rclone.exe") && !psPackager.contains("bin\\playit.exe"),
                    "Windows release packager must NOT bundle third-party rclone.exe or playit.exe");
            String shPackager = Files.readString(Paths.get("mac-linux", "package_release_assets.sh"), StandardCharsets.UTF_8);
            assertTrue(shPackager.contains("rclone|rclone\\.exe|playit|playit\\.exe"),
                    "Unix release packager must reject third-party rclone/playit binaries");
            System.out.println("  ✓ PASS: Windows & Unix release packagers confirmed free of third-party binaries");

            System.out.println("TestToolDownloader: ALL ASSERTIONS PASSED (100% SUCCESS)");
        } finally {
            ToolDownloader.setSpecOverridesForTesting(null);
            ToolDownloader.setDownloadBaseUrlsForTesting(null, null);
            server.stop(0);
            try (var walk = Files.walk(tempRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    private static void assertPinnedSpec(
            ToolDownloader.ToolKind kind, String os, String arch, String expectedBinary, boolean expectZip
    ) {
        ToolDownloader.ToolSpec spec = ToolDownloader.resolveSpec(kind, os, arch);
        assertTrue(spec != null, "Expected spec for " + kind + " " + os + "/" + arch);
        assertTrue(expectedBinary.equals(spec.targetFileName()), "Target filename mismatch for " + os + "/" + arch);
        assertTrue(spec.zipArchive() == expectZip, "zipArchive flag mismatch for " + kind);
        assertTrue(spec.expectedSha256() != null && spec.expectedSha256().matches("^[0-9a-f]{64}$"),
                "Expected valid 64-hex SHA-256 digest for " + spec.assetName());
    }

    private static byte[] buildZipBytes(String entryPath, byte[] content, String extraDocPath) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            if (extraDocPath != null) {
                zos.putNextEntry(new ZipEntry(extraDocPath));
                zos.write("doc\n".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry(entryPath));
            zos.write(content);
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion Failed: " + msg);
    }
}
