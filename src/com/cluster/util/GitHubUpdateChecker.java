package com.cluster.util;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

public class GitHubUpdateChecker {

    public static final String DEFAULT_REPO = "WwFour13/mc-cluster-orchestrator";

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public record UpdateInfo(
            boolean hasUpdate,
            String currentVersion,
            String latestVersion,
            String downloadUrl,
            String releaseNotes,
            String expectedSha256,
            String errorMessage
    ) {
        public UpdateInfo(boolean hasUpdate, String currentVersion, String latestVersion, String downloadUrl, String releaseNotes) {
            this(hasUpdate, currentVersion, latestVersion, downloadUrl, releaseNotes, null, null);
        }
    }

    public static CompletableFuture<UpdateInfo> checkAsync(String currentVersion, String repo) {
        return CompletableFuture.supplyAsync(() -> checkForUpdate(currentVersion, repo));
    }

    public static UpdateInfo checkForUpdate(String currentVersion, String repo) {
        if (repo == null || repo.isBlank()) repo = DEFAULT_REPO;

        try {
            String url = "https://api.github.com/repos/" + repo + "/releases/latest";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", "MC-Cluster-Orchestrator/" + currentVersion)
                    .header("Accept", "application/vnd.github.v3+json")
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();

            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return new UpdateInfo(false, currentVersion, currentVersion, null, null, null,
                        "GitHub release check returned HTTP " + resp.statusCode());
            }

            String body = resp.body();
            MiniJson.JsonObject releaseObj = MiniJson.parseObjectStrict(body);
            if (releaseObj == null) {
                return new UpdateInfo(false, currentVersion, currentVersion, null, null, null,
                        "GitHub release metadata could not be parsed.");
            }

            String tagName = releaseObj.getString("tag_name");
            if (tagName == null || tagName.isBlank()) {
                return new UpdateInfo(false, currentVersion, currentVersion, null, null);
            }

            String cleanTag = tagName.startsWith("v") || tagName.startsWith("V") ? tagName.substring(1) : tagName;
            boolean isNewer = isNewerVersion(currentVersion, cleanTag);

            String primaryUrl = null;
            String primaryDigest = null;
            String legacyUrl = null;
            String legacyDigest = null;
            String checksumsUrl = null;
            String chosenName = null;

            Object assetsObj = releaseObj.get("assets");
            if (assetsObj instanceof List<?> assets) {
                for (Object entry : assets) {
                    if (!(entry instanceof MiniJson.JsonObject asset)) continue;
                    String name = asset.getString("name");
                    String dl = asset.getString("browser_download_url");
                    if (name == null || dl == null || (!dl.startsWith("https://") && !dl.startsWith("http://"))) {
                        continue;
                    }
                    String sha = parseSha256Digest(asset.getString("digest"));
                    if ("MinecraftCluster.jar".equalsIgnoreCase(name)) {
                        primaryUrl = dl;
                        primaryDigest = sha;
                    } else if ("ServerLauncher.jar".equalsIgnoreCase(name)) {
                        legacyUrl = dl;
                        legacyDigest = sha;
                    } else if ("SHA256SUMS.txt".equalsIgnoreCase(name)) {
                        checksumsUrl = dl;
                    }
                }
            }

            String downloadUrl = primaryUrl != null ? primaryUrl : legacyUrl;
            chosenName = primaryUrl != null ? "MinecraftCluster.jar" : (legacyUrl != null ? "ServerLauncher.jar" : null);
            String expectedSha256 = primaryUrl != null ? primaryDigest : legacyDigest;
            if ((expectedSha256 == null || expectedSha256.isBlank()) && checksumsUrl != null && chosenName != null) {
                expectedSha256 = fetchSha256FromChecksumsAsset(checksumsUrl, chosenName);
            }

            String releaseNotes = releaseObj.getString("body");
            return new UpdateInfo(isNewer, currentVersion, cleanTag, downloadUrl, releaseNotes, expectedSha256, null);

        } catch (Exception e) {
            return new UpdateInfo(false, currentVersion, currentVersion, null, null, null,
                    e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private static String parseSha256Digest(String digest) {
        if (digest == null || digest.isBlank()) return null;
        String trimmed = digest.trim().toLowerCase(Locale.ROOT);
        if (trimmed.startsWith("sha256:")) {
            trimmed = trimmed.substring("sha256:".length()).trim();
        }
        return trimmed.matches("[0-9a-f]{64}") ? trimmed : null;
    }

    private static String fetchSha256FromChecksumsAsset(String checksumsUrl, String targetName) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(checksumsUrl))
                    .header("User-Agent", "MC-Cluster-Orchestrator")
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null) return null;
            for (String rawLine : resp.body().split("\\R")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+", 2);
                if (parts.length == 2) {
                    String hash = parts[0].trim().toLowerCase(Locale.ROOT);
                    String file = parts[1].trim().replaceAll("^\\*", "");
                    if (hash.matches("[0-9a-f]{64}") && (file.equalsIgnoreCase(targetName) || file.endsWith("/" + targetName))) {
                        return hash;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean isNewerVersion(String current, String remote) {
        if (current == null || remote == null) return false;
        return ClusterUtils.compareVersions(current, remote) < 0;
    }

    public static void downloadUpdate(String downloadUrl, Path targetLocation, Consumer<Integer> progressConsumer) throws Exception {
        downloadUpdate(downloadUrl, targetLocation, progressConsumer, null);
    }

    public static void downloadUpdate(
            String downloadUrl,
            Path targetLocation,
            Consumer<Integer> progressConsumer,
            String expectedSha256
    ) throws Exception {
        if (progressConsumer == null) progressConsumer = p -> {};
        if (downloadUrl == null) throw new IllegalArgumentException("Download URL is missing");

        Path updateFile = Files.isDirectory(targetLocation)
                ? targetLocation.resolve("MinecraftCluster.jar.update")
                : targetLocation;
        Path parentDir = updateFile.toAbsolutePath().getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(downloadUrl))
                .header("User-Agent", "MC-Cluster-Orchestrator")
                .timeout(Duration.ofMinutes(2))
                .GET()
                .build();

        HttpResponse<InputStream> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            InputStream errBody = resp.body();
            if (errBody != null) {
                errBody.close();
            }
            throw new IOException("Failed to download update: HTTP " + resp.statusCode());
        }

        long contentLength = resp.headers().firstValueAsLong("Content-Length").orElse(-1L);
        Path tempFile = Files.createTempFile(parentDir, ".update-", ".tmp");
        try {
            long totalRead = 0;
            byte[] header = new byte[2];
            int headerLen = 0;
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            try (InputStream in = resp.body();
                 OutputStream out = Files.newOutputStream(tempFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {

                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (headerLen < 2) {
                        int copy = Math.min(2 - headerLen, read);
                        System.arraycopy(buffer, 0, header, headerLen, copy);
                        headerLen += copy;
                    }
                    sha256.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                    totalRead += read;
                    if (contentLength > 0) {
                        int percent = (int) ((totalRead * 100) / contentLength);
                        progressConsumer.accept(percent);
                    }
                }
            }
            if (totalRead < 128 || headerLen < 2 || header[0] != 'P' || header[1] != 'K') {
                throw new IOException("Downloaded update file is corrupt or not a valid JAR archive.");
            }
            if (contentLength > 0 && totalRead != contentLength) {
                throw new IOException("Incomplete update download (" + totalRead + " of " + contentLength + " bytes).");
            }
            String cleanExpectedSha = parseSha256Digest(expectedSha256);
            if (cleanExpectedSha != null) {
                byte[] digestBytes = sha256.digest();
                StringBuilder hex = new StringBuilder(digestBytes.length * 2);
                for (byte b : digestBytes) {
                    hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                    hex.append(Character.forDigit(b & 0xF, 16));
                }
                if (!cleanExpectedSha.equalsIgnoreCase(hex.toString())) {
                    throw new IOException("Downloaded update SHA-256 mismatch (expected " + cleanExpectedSha + ", got " + hex + ").");
                }
            }
            validateUpdateJarArchive(tempFile);
            try {
                Files.move(tempFile, updateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, updateFile, StandardCopyOption.REPLACE_EXISTING);
            }
            progressConsumer.accept(100);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    public static void validateUpdateJarArchive(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
            Manifest manifest = jar.getManifest();
            if (manifest == null || jar.getJarEntry("META-INF/MANIFEST.MF") == null) {
                throw new IOException("Downloaded update file is missing META-INF/MANIFEST.MF.");
            }
            String mainClass = manifest.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
            if (!"com.cluster.app.LauncherApp".equals(mainClass != null ? mainClass.trim() : "")) {
                throw new IOException("Downloaded update archive is not a valid MinecraftCluster launcher JAR.");
            }
            if (jar.getJarEntry("com/cluster/app/LauncherApp.class") == null) {
                throw new IOException("Downloaded update archive is missing com/cluster/app/LauncherApp.class.");
            }
            byte[] drainBuffer = new byte[8192];
            Enumeration<JarEntry> entries = jar.entries();
            int entryCount = 0;
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                entryCount++;
                if (!entry.isDirectory()) {
                    try (InputStream entryIn = jar.getInputStream(entry)) {
                        while (entryIn.read(drainBuffer) != -1) {
                            // Verify compressed entry stream and CRC integrity
                        }
                    }
                }
            }
            if (entryCount == 0) {
                throw new IOException("Downloaded update JAR archive is empty.");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Downloaded update JAR failed structural verification: " + e.getMessage(), e);
        }
    }
}
