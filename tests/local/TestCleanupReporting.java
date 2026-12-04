import java.nio.file.Files;
import java.nio.file.Path;

public class TestCleanupReporting {

    public static void main(String[] args) throws Exception {
        Path tempRoot = Files.createTempDirectory("test-cleanup-reporting");
        try {
            ServerLauncher.configureRuntimeLogging(tempRoot);
            ServerLauncher.CleanupResult result = ServerLauncher.cleanup(
                    tempRoot,
                    tempRoot.resolve(".server_active.lock"),
                    null,
                    null,
                    "LocalHost",
                    12,
                    "",
                    null,
                    null,
                    true);

            if (result != ServerLauncher.CleanupResult.LOCAL_ONLY) {
                throw new AssertionError("Expected local-only cleanup result, got " + result);
            }
            String runtimeLog = Files.readString(
                    tempRoot.resolve("logs").resolve("cluster-orchestrator.log"));
            if (!runtimeLog.contains("[shutdown.cleanup.begin]")
                    || !runtimeLog.contains("[shutdown.cleanup.complete] result=LOCAL_ONLY")) {
                throw new AssertionError("Runtime log should preserve shutdown events and the final outcome.");
            }
            System.out.println("[PASS] Local-only shutdown is not reported as cloud-synced.");
        } finally {
            ServerLauncher.resetCleanupStateForTesting();
            try (var paths = Files.walk(tempRoot)) {
                paths.sorted((left, right) -> right.compareTo(left))
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (Exception e) {
                                System.err.println("Could not remove test path " + path + ": " + e.getMessage());
                            }
                        });
            }
        }
    }
}
