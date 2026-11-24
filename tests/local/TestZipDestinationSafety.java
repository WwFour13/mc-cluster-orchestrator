import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class TestZipDestinationSafety {

    public static void main(String[] args) throws Exception {
        Path tempRoot = Files.createTempDirectory("test-zip-destination");
        int failures = 0;
        int skippedSymlinkCases = 0;

        try {
            Path exampleZip = Paths.get("tests", "examples", "cohost-files-2026-11-18-gen26.zip");
            List<Path> exampleEntries = readFileEntries(exampleZip);
            if (exampleEntries.isEmpty()) {
                throw new AssertionError("Cohost ZIP fixture contains no file entries: " + exampleZip);
            }

            Path validRoot = Files.createDirectory(tempRoot.resolve("valid-root"));
            for (Path entry : exampleEntries) {
                ServerLauncher.ensureZipDestinationWithinRoot(validRoot, validRoot.resolve(entry));
            }
            System.out.println("  PASS: All file entries from the co-host ZIP fixture remain within the target root");

            Path outsideRoot = Files.createDirectory(tempRoot.resolve("outside-root"));
            assertRejected(outsideRoot, outsideRoot.resolve("..").resolve("outside.txt"),
                    "lexically escaping destination");
            System.out.println("  PASS: Lexically escaping destination was rejected");

            Path nestedEntry = exampleEntries.stream()
                    .filter(entry -> entry.getNameCount() > 1)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Cohost ZIP fixture has no nested file entry"));
            Path linkTarget = Files.createDirectory(tempRoot.resolve("link-target"));
            Path existingLinkRoot = Files.createDirectory(tempRoot.resolve("existing-link-root"));
            if (tryCreateSymbolicLink(existingLinkRoot.resolve(nestedEntry.getName(0)), linkTarget)) {
                assertRejected(existingLinkRoot, existingLinkRoot.resolve(nestedEntry),
                        "destination beneath existing symbolic link");
                System.out.println("  PASS: Destination beneath an existing symbolic link was rejected");
            } else {
                skippedSymlinkCases++;
                System.out.println("  SKIP: Existing-symbolic-link case is unavailable on this filesystem");
            }

            Path danglingLinkRoot = Files.createDirectory(tempRoot.resolve("dangling-link-root"));
            Path missingTarget = tempRoot.resolve("target-that-does-not-exist");
            if (tryCreateSymbolicLink(danglingLinkRoot.resolve(nestedEntry.getName(0)), missingTarget)) {
                assertRejected(danglingLinkRoot, danglingLinkRoot.resolve(nestedEntry),
                        "destination beneath dangling symbolic link");
                System.out.println("  PASS: Destination beneath a dangling symbolic link was rejected");
            } else {
                skippedSymlinkCases++;
                System.out.println("  SKIP: Dangling-symbolic-link case is unavailable on this filesystem");
            }

            Path existingPathRoot = Files.createDirectory(tempRoot.resolve("existing-path-root"));
            Path existingEntry = existingPathRoot.resolve(nestedEntry);
            Files.createDirectories(existingEntry.getParent());
            Files.createFile(existingEntry);
            ServerLauncher.ensureZipDestinationWithinRoot(existingPathRoot, existingEntry);
            System.out.println("  PASS: Existing ordinary destination remains valid");
        } catch (Exception | AssertionError t) {
            failures++;
            t.printStackTrace(System.err);
        } finally {
            try (var paths = Files.walk(tempRoot)) {
                paths.sorted((left, right) -> right.compareTo(left))
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (IOException e) {
                                System.err.println("Could not remove test path " + path + ": " + e.getMessage());
                            }
                        });
            }
        }

        System.out.println("  Symlink cases skipped: " + skippedSymlinkCases);
        if (failures != 0) {
            System.err.println("[FAIL] ZIP destination safety checks failed.");
            System.exit(1);
        }
        System.out.println("[PASS] ZIP destination safety checks passed.");
    }

    private static List<Path> readFileEntries(Path zipPath) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> zipEntries = zip.entries();
            while (zipEntries.hasMoreElements()) {
                ZipEntry entry = zipEntries.nextElement();
                if (!entry.isDirectory()) {
                    entries.add(Paths.get(entry.getName().replace('/', java.io.File.separatorChar)));
                }
            }
        }
        return entries;
    }

    private static boolean tryCreateSymbolicLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }

    private static void assertRejected(Path targetRoot, Path destination, String description) throws IOException {
        try {
            ServerLauncher.ensureZipDestinationWithinRoot(targetRoot, destination);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected ZIP destination check to reject " + description + ": " + destination);
    }
}
