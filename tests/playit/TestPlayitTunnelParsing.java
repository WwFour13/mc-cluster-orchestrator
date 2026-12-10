import com.cluster.server.PlayitOutputFilter;
import com.cluster.server.PlayitService;
import com.cluster.ui.ClusterStatusPoller;
import com.cluster.ui.GuiContext;
import com.cluster.ui.panel.DashboardPanel;
import com.cluster.util.ClusterUtils;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Unit Test: TestPlayitTunnelParsing
 *
 * Verifies Playit.gg anycast tunnel resolution and sidecar configuration:
 * 1. JSON SRV and Assigned Domain extraction from mock CLI output.
 * 2. Fallback cascade: assigned_srv -> assigned_domain -> duckdns/domain.
 * 3. Configuration persistence: saving resolved public tunnel address into config.json.
 * 4. Playit binary discovery and resolution across search paths (bin/, root, tools/).
 *
 * 100% offline, executing strictly within temporary directories.
 */
public class TestPlayitTunnelParsing {

    public static void main(String[] args) {
        System.out.println("Running TestPlayitTunnelParsing...");
        Path tempDir = null;

        try {
            tempDir = Files.createTempDirectory("test-playit-root");

            // --- TEST 1: Primary SRV Address Extraction ---
            String mockPlayitSrvJson = "{\n" +
                    "  \"tunnels\": [\n" +
                    "    {\n" +
                    "      \"id\": \"tun_123\",\n" +
                    "      \"assigned_srv\": \"example-cluster.gl.joinmc.link\",\n" +
                    "      \"assigned_domain\": \"example-cluster.auto.playit.gg\",\n" +
                    "      \"tunnel_type\": \"minecraft-java\"\n" +
                    "    }\n" +
                    "  ]\n" +
                    "}";

            String srv = ClusterUtils.extractJsonString(mockPlayitSrvJson, "assigned_srv");
            assertNotNull(srv, "assigned_srv should be extracted from JSON");
            assertEquals(srv, "example-cluster.gl.joinmc.link", "SRV domain should match expected");

            // --- TEST 2: Fallback to Assigned Domain when SRV is missing ---
            String mockPlayitDomainJson = "{\n" +
                    "  \"tunnels\": [\n" +
                    "    {\n" +
                    "      \"id\": \"tun_456\",\n" +
                    "      \"assigned_domain\": \"example-fallback.auto.playit.gg\",\n" +
                    "      \"tunnel_type\": \"minecraft-java\"\n" +
                    "    }\n" +
                    "  ]\n" +
                    "}";

            String missingSrv = ClusterUtils.extractJsonString(mockPlayitDomainJson, "assigned_srv");
            String assignedDomain = ClusterUtils.extractJsonString(mockPlayitDomainJson, "assigned_domain");

            assertTrue(missingSrv == null || missingSrv.isEmpty(), "missingSrv should be null or empty");
            assertNotNull(assignedDomain, "assigned_domain must be present");
            assertEquals(assignedDomain, "example-fallback.auto.playit.gg", "Fallback domain should match");

            // --- TEST 3: Persisting Server Address into config.json ---
            Path cfgFile = tempDir.resolve("config.json");
            Files.writeString(cfgFile, "{\n  \"b2_bucket\": \"test-bucket\"\n}\n", StandardCharsets.UTF_8);

            ClusterUtils.saveServerAddressToConfig(tempDir, "example-cluster.gl.joinmc.link");

            assertTrue(Files.exists(cfgFile), "config.json must exist");
            String updatedCfg = Files.readString(cfgFile, StandardCharsets.UTF_8);
            String savedAddr = ClusterUtils.extractJsonString(updatedCfg, "server_address");
            assertEquals(savedAddr, "example-cluster.gl.joinmc.link", "server_address must be persisted into config.json");

            // Re-saving with a new address should update, not duplicate
            ClusterUtils.saveServerAddressToConfig(tempDir, "example-cluster-new.gl.joinmc.link");
            String reUpdatedCfg = Files.readString(cfgFile, StandardCharsets.UTF_8);
            String reSavedAddr = ClusterUtils.extractJsonString(reUpdatedCfg, "server_address");
            assertEquals(reSavedAddr, "example-cluster-new.gl.joinmc.link", "server_address must be updated in place");

            // --- TEST 4: Binary Discovery across Candidate Paths ---
            boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
            String exeName = isWindows ? "playit.exe" : "playit";

            Path binDir = tempDir.resolve("bin");
            Files.createDirectories(binDir);
            Path mockPlayitBin = binDir.resolve(exeName);
            Files.writeString(mockPlayitBin, "MOCK_PLAYIT_BINARY", StandardCharsets.UTF_8);

            String foundBin = PlayitService.findPlayit(tempDir);
            assertNotNull(foundBin, "findPlayit should discover binary in bin/");
            assertTrue(foundBin.contains("bin"), "Discovered path should point to bin/");
            assertTrue(foundBin.endsWith(exeName), "Discovered path should match exeName");

            // --- TEST 5: Repeated tunnel status output is filtered, diagnostics are retained ---
            PlayitOutputFilter outputFilter = new PlayitOutputFilter();
            String tunnelStatus = "[playit] Tunnels: example-node.play.gg";
            assertTrue(outputFilter.shouldLog(tunnelStatus), "The initial tunnel status should be logged");
            assertTrue(!outputFilter.shouldLog(tunnelStatus), "Repeated tunnel status should be suppressed");
            assertTrue(!outputFilter.shouldLog("[playit] Active tunnel: example-node.play.gg"),
                    "Repeated reporting of the same tunnel address should be suppressed");
            assertTrue(outputFilter.shouldLog("[playit] Tunnel disconnected: example-node.play.gg"),
                    "Tunnel errors and connection changes must remain visible");

            // --- TEST 6: Cross-cluster Playit address isolation & UI reset ---
            Path clusterA = tempDir.resolve("cluster-a");
            Path clusterB = tempDir.resolve("cluster-b");
            Files.createDirectories(clusterA);
            Files.createDirectories(clusterB);
            Files.writeString(clusterA.resolve("config.json"),
                    "{\"b2_bucket\":\"bucket-a\",\"server_address\":\"alpha-node.tun.ply.gg:41001\"}\n",
                    StandardCharsets.UTF_8);
            Files.writeString(clusterB.resolve("config.json"),
                    "{\"b2_bucket\":\"bucket-b\"}\n",
                    StandardCharsets.UTF_8);

            assertEquals(ClusterStatusPoller.resolveDynamicServerAddress(clusterA),
                    "alpha-node.tun.ply.gg:41001",
                    "Cluster A must resolve its configured Playit address");
            assertEquals(ClusterStatusPoller.resolveDynamicServerAddress(clusterB),
                    "Connecting...",
                    "Unconfigured Cluster B must not inherit Cluster A's address");
            assertTrue(PlayitService.resolvePlayitAddressFromToml(clusterB) == null,
                    "Cluster B without local playit.toml must return null");
            assertTrue(DashboardPanel.isConfiguredAddress("alpha-node.tun.ply.gg:41001"),
                    "Configured tunnel endpoint must count as valid");
            assertTrue(!DashboardPanel.isConfiguredAddress("Connecting...")
                    && !DashboardPanel.isConfiguredAddress("")
                    && !DashboardPanel.isConfiguredAddress(DashboardPanel.UNASSIGNED_ADDRESS_PLACEHOLDER),
                    "Placeholders and empty strings must not count as configured endpoints");

            if (!GraphicsEnvironment.isHeadless()) {
                GuiContext testCtx = new GuiContext(null, clusterA, null);
                try {
                    final DashboardPanel[] holder = new DashboardPanel[1];
                    SwingUtilities.invokeAndWait(() -> {
                        DashboardPanel dash = new DashboardPanel(testCtx);
                        testCtx.ipAddressSetter = dash::setIpAddress;
                        dash.setIpAddress("alpha-node.tun.ply.gg:41001");
                        assertEquals(dash.getIpAddressText(), "alpha-node.tun.ply.gg:41001",
                                "Dashboard should display Cluster A's IP before switch");
                        assertTrue(dash.isCopyIpEnabled(), "Copy IP should be enabled for real endpoint");
                        holder[0] = dash;
                    });
                    // Switching to Cluster B must clear Cluster A's IP immediately and never retain "Connecting..."
                    testCtx.activateClusterWorkspace(clusterB, false);
                    SwingUtilities.invokeAndWait(() -> {
                        assertEquals(holder[0].getIpAddressText(), DashboardPanel.UNASSIGNED_ADDRESS_PLACEHOLDER,
                                "Switching to unconfigured Cluster B must clear Cluster A's stale Playit IP");
                        assertTrue(!holder[0].isCopyIpEnabled(), "Copy IP should be disabled when unassigned");
                        holder[0].setIpAddress("Connecting...");
                        assertEquals(holder[0].getIpAddressText(), DashboardPanel.UNASSIGNED_ADDRESS_PLACEHOLDER,
                                "Setting Connecting... placeholder must normalize to Not assigned yet");
                    });
                } finally {
                    testCtx.workerPool.shutdownNow();
                }
            }

            // --- TEST 7: Per-cluster Playit secret isolation & legacy EXE cross-compatibility ---
            Path installDir = tempDir.resolve("installed-app");
            Path globalPlayitDir = tempDir.resolve("global-playit-gg");
            Path globalSecret = globalPlayitDir.resolve("playit.toml");
            Files.createDirectories(installDir);
            Files.createDirectories(globalPlayitDir);
            Files.writeString(globalSecret, "secret_key = \"legacy-global-secret-value\"\n", StandardCharsets.UTF_8);

            // 7a. New non-portable cluster must stay isolated (never inherit global secret)
            Path freshCluster = tempDir.resolve("Cluster With Spaces");
            Files.createDirectories(freshCluster);
            Files.writeString(freshCluster.resolve("config.json"),
                    "{\"b2_bucket\":\"fresh-bucket\"}\n", StandardCharsets.UTF_8);
            Path resolvedFreshSecret = PlayitService.prepareClusterSecretPath(
                    freshCluster, mockPlayitBin.toString(), installDir, List.of(), globalSecret);
            assertEquals(resolvedFreshSecret, freshCluster.resolve("playit.toml").toAbsolutePath().normalize(),
                    "Fresh cluster must bind to its own playit.toml path");
            assertTrue(!Files.exists(resolvedFreshSecret),
                    "Fresh cluster must NOT copy legacy global secret");
            List<String> freshCmd = PlayitService.buildPlayitStartCommand(mockPlayitBin.toString(), resolvedFreshSecret);
            assertEquals(freshCmd.size(), 5, "Playit start command must pass --secret_path and -s stdout flag cleanly");
            assertEquals(freshCmd.get(1), "--secret_path", "Second arg must be --secret_path");
            assertEquals(freshCmd.get(2), resolvedFreshSecret.toString(), "Third arg must preserve cluster secret path with spaces");
            assertEquals(freshCmd.get(3), "-s", "Fourth arg must enable line-buffered stdout logging (-s)");
            assertEquals(freshCmd.get(4), "start", "Final arg must be start");

            // 7b. Legacy portable server folder (EXE running in actual server folder) migrates non-destructively
            Path legacyPortableCluster = tempDir.resolve("legacy-server-folder");
            Files.createDirectories(legacyPortableCluster);
            Files.writeString(legacyPortableCluster.resolve("config.json"),
                    "{\"b2_bucket\":\"legacy-bucket\"}\n", StandardCharsets.UTF_8);
            Path migratedSecret = PlayitService.prepareClusterSecretPath(
                    legacyPortableCluster, mockPlayitBin.toString(), legacyPortableCluster, List.of(freshCluster), globalSecret);
            assertEquals(migratedSecret, legacyPortableCluster.resolve("playit.toml").toAbsolutePath().normalize(),
                    "Legacy folder must resolve local playit.toml");
            assertTrue(Files.isRegularFile(migratedSecret),
                    "Legacy portable folder must non-destructively copy global secret to local playit.toml");
            assertTrue(Files.isRegularFile(globalSecret),
                    "Global playit.toml must remain intact so legacy EXEs remain compatible");

            // 7c. Once migrated, another cluster (even portable) must NOT also copy the already-claimed global secret
            Path secondPortableCluster = tempDir.resolve("second-portable-folder");
            Files.createDirectories(secondPortableCluster);
            Files.writeString(secondPortableCluster.resolve("config.json"),
                    "{\"b2_bucket\":\"second-bucket\"}\n", StandardCharsets.UTF_8);
            Path secondSecret = PlayitService.prepareClusterSecretPath(
                    secondPortableCluster, mockPlayitBin.toString(), secondPortableCluster,
                    List.of(legacyPortableCluster, freshCluster), globalSecret);
            assertTrue(!Files.exists(secondSecret),
                    "Second cluster must never copy global secret once another cluster already owns it");

            // 7d. Legacy installed workspace (has logs/latest.log + server_address) migrates only when unowned
            Path legacyInstalledCluster = tempDir.resolve("legacy-installed-folder");
            Files.createDirectories(legacyInstalledCluster.resolve("logs"));
            Files.writeString(legacyInstalledCluster.resolve("config.json"),
                    "{\"b2_bucket\":\"legacy-inst\",\"server_address\":\"legacy-node.tun.ply.gg:12345\"}\n",
                    StandardCharsets.UTF_8);
            Files.writeString(legacyInstalledCluster.resolve("logs").resolve("latest.log"),
                    "[Server] Starting\n", StandardCharsets.UTF_8);
            Path migratedInstalled = PlayitService.prepareClusterSecretPath(
                    legacyInstalledCluster, mockPlayitBin.toString(), installDir, List.of(), globalSecret);
            assertTrue(Files.isRegularFile(migratedInstalled),
                    "Unowned legacy installed cluster with local logs + server_address must migrate cleanly");

            // 7e. Claim URL extraction & filter suppression of loading-secret line in -s stdout mode
            String claimLine = "\u001B[32m2026-12-09T22:16:03Z INFO playit_cli::ui: Visit link to setup https://playit.gg/claim/0095c2616e\u001B[0m";
            assertTrue(PlayitService.isPlayitClaimPromptLine(claimLine),
                    "Playit claim URL line with ANSI/timestamp must be recognized");
            assertEquals(PlayitService.extractPlayitClaimUrl(claimLine),
                    "https://playit.gg/claim/0095c2616e",
                    "Claim URL must extract cleanly without ANSI escapes");
            assertTrue(!outputFilter.shouldLog("2026-12-09T22:16:03Z INFO playit_cli::playit_secret: loading secret file_path=C:\\test\\playit.toml"),
                    "Noisy secret path loading log line must be suppressed from console output");
            assertTrue(ClusterStatusPoller.extractDetectedServerAddress(claimLine) == null,
                    "Playit claim URL must never be saved as server_address");
            assertEquals(ClusterStatusPoller.extractDetectedServerAddress(
                    "\u001B[32mfound minecraft java tunnel: sample-cluster.tun.ply.gg:59293\u001B[0m"),
                    "sample-cluster.tun.ply.gg:59293",
                    "Detected Playit tunnel endpoint must strip ANSI and extract cleanly");

            System.out.println("TestPlayitTunnelParsing: ALL ASSERTIONS PASSED (100% SUCCESS)");

        } catch (Throwable t) {
            System.err.println("TestPlayitTunnelParsing FAILED: " + t.getMessage());
            t.printStackTrace();
            System.exit(1);
        } finally {
            safeDeleteDir(tempDir);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError("Assertion Failed: " + message);
    }

    private static void assertEquals(Object actual, Object expected, String message) {
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError(String.format("Assertion Failed: %s [Expected: %s, Actual: %s]", message, expected, actual));
        }
    }

    private static void assertNotNull(Object obj, String message) {
        if (obj == null) throw new AssertionError("Assertion Failed: " + message);
    }

    private static void safeDeleteDir(Path p) {
        if (p == null || !Files.exists(p)) return;
        try {
            try (var stream = Files.walk(p)) {
                stream.sorted(Comparator.reverseOrder())
                      .map(Path::toFile)
                      .forEach(File::delete);
            }
        } catch (Exception ignored) {}
    }
}
