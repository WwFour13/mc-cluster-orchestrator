package com.cluster.util;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared orchestrator constants, environment discovery, JSON helpers, and small utilities. */
public final class ClusterUtils {

    public static final String APP_VERSION = "2.2.0";
    private static final String BUILD_TAG = loadBuildTag();

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static final Object CONFIG_FILE_LOCK = new Object();

    private ClusterUtils() {}

    public static String getBuildTag() {
        return BUILD_TAG;
    }

    public static String getDisplayVersion() {
        return BUILD_TAG.isEmpty() ? APP_VERSION : APP_VERSION + " | test " + BUILD_TAG;
    }

    private static String loadBuildTag() {
        try {
            File f = new File(ClusterUtils.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (f.isFile() && f.getName().endsWith(".jar")) {
                try (JarFile jar = new JarFile(f, false)) {
                    Manifest mf = jar.getManifest();
                    if (mf != null) {
                        String tag = mf.getMainAttributes().getValue("Build-Tag");
                        if (tag != null) {
                            String trimmed = tag.trim();
                            if (!trimmed.isEmpty()) {
                                return trimmed;
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    public static Path getRunningJarPath() {
        try {
            File f = new File(ClusterUtils.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (f.isFile() && f.getName().endsWith(".jar")) {
                return f.toPath().toAbsolutePath();
            }
        } catch (Exception ignored) {}
        return Paths.get("MinecraftCluster.jar").toAbsolutePath();
    }

    public static String resolveJava25Binary() {
        boolean isWin = System.getProperty("os.name").toLowerCase().contains("win");
        boolean isMac = System.getProperty("os.name").toLowerCase().contains("mac");

        // 1. Check if current JVM is already Java 25+ (prefer its exact binary over ambiguous PATH lookup)
        if (Runtime.version().feature() >= 25) {
            String javaHome = System.getProperty("java.home");
            if (javaHome != null && !javaHome.isBlank()) {
                Path currentBin = Paths.get(javaHome, "bin", isWin ? "java.exe" : "java");
                if (Files.isRegularFile(currentBin) && (isWin || Files.isExecutable(currentBin))) {
                    return currentBin.toAbsolutePath().toString();
                }
            }
            return "java";
        }

        List<Path> candidatePaths = new ArrayList<>();

        if (isWin) {
            String[] baseDirs = new String[]{
                    "C:\\Program Files\\Eclipse Adoptium",
                    "C:\\Program Files\\Java",
                    "C:\\Program Files\\Microsoft",
                    System.getenv("LOCALAPPDATA") != null ? System.getenv("LOCALAPPDATA") + "\\Programs\\Eclipse Adoptium" : null
            };
            for (String base : baseDirs) {
                if (base == null) continue;
                Path bPath = Paths.get(base);
                if (Files.exists(bPath) && Files.isDirectory(bPath)) {
                    try (var stream = Files.list(bPath)) {
                        stream.filter(Files::isDirectory).forEach(sub -> {
                            String name = sub.getFileName().toString().toLowerCase();
                            if (name.contains("25")) {
                                Path exe = sub.resolve("bin").resolve("java.exe");
                                if (Files.exists(exe)) {
                                    candidatePaths.add(exe);
                                }
                            }
                        });
                    } catch (Exception ignored) {}
                }
            }
        } else if (isMac) {
            Path macJvm = Paths.get("/Library/Java/JavaVirtualMachines");
            if (Files.exists(macJvm)) {
                try (var stream = Files.list(macJvm)) {
                    stream.filter(Files::isDirectory).forEach(sub -> {
                        if (sub.getFileName().toString().contains("25")) {
                            Path bin = sub.resolve("Contents/Home/bin/java");
                            if (Files.exists(bin)) candidatePaths.add(bin);
                        }
                    });
                } catch (Exception ignored) {}
            }
        } else {
            Path linuxJvm = Paths.get("/usr/lib/jvm");
            if (Files.exists(linuxJvm)) {
                try (var stream = Files.list(linuxJvm)) {
                    stream.filter(Files::isDirectory).forEach(sub -> {
                        if (sub.getFileName().toString().contains("25")) {
                            Path bin = sub.resolve("bin/java");
                            if (Files.exists(bin)) candidatePaths.add(bin);
                        }
                    });
                } catch (Exception ignored) {}
            }
        }

        // Test each candidate path
        for (Path p : candidatePaths) {
            if (isJavaVersionAtLeast(p.toAbsolutePath().toString(), 25)) {
                return p.toAbsolutePath().toString();
            }
        }

        // Check if "java" command on PATH is Java 25
        if (isJavaVersionAtLeast("java", 25)) {
            return "java";
        }

        return null;
    }

    public static boolean isJavaVersionAtLeast(String javaCmd, int minFeature) {
        Process p = null;
        try {
            p = new ProcessBuilder(javaCmd, "-version").start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Pattern pat = Pattern.compile("version\\s+\"?([0-9]+)");
                    Matcher m = pat.matcher(line);
                    if (m.find()) {
                        int ver = Integer.parseInt(m.group(1));
                        if (ver >= minFeature) return true;
                    }
                }
            }
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        return false;
    }

    public static String findRclone(Path rootDir) {
        boolean isWindows = "windows".equals(ToolDownloader.normalizeOs(null));
        Path localBin = rootDir.resolve("bin").resolve(isWindows ? "rclone.exe" : "rclone");
        if (ToolDownloader.isUsableBinary(localBin, null)) {
            return localBin.toAbsolutePath().toString();
        }
        Path jarBin = getRunningJarPath().getParent().resolve("bin").resolve(isWindows ? "rclone.exe" : "rclone");
        if (ToolDownloader.isUsableBinary(jarBin, null)) {
            return jarBin.toAbsolutePath().toString();
        }
        String cmd = isWindows ? "where" : "which";
        Process p = null;
        try {
            p = new ProcessBuilder(cmd, "rclone").start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                if (line != null && !line.trim().isEmpty()
                        && ToolDownloader.isUsableBinary(Paths.get(line.trim()), null)) {
                    return line.trim();
                }
            }
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        return isWindows ? "rclone.exe" : "rclone";
    }

    public static boolean isWorldEmpty(Path rootDir) {
        Path worldDir = rootDir.resolve("world");
        if (!Files.exists(worldDir)) return true;

        // 1. Check standard Spigot/Paper region folder
        Path regionDir = worldDir.resolve("region");
        if (Files.exists(regionDir)) {
            try (var stream = Files.list(regionDir)) {
                if (stream.anyMatch(p -> p.getFileName().toString().endsWith(".mca"))) {
                    return false;
                }
            } catch (Exception ignored) {}
        }

        // 2. Check modern multi-dimension overworld region folder
        Path dimRegionDir = worldDir.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region");
        if (Files.exists(dimRegionDir)) {
            try (var stream = Files.list(dimRegionDir)) {
                if (stream.anyMatch(p -> p.getFileName().toString().endsWith(".mca"))) {
                    return false;
                }
            } catch (Exception ignored) {}
        }

        // 3. Check level.dat as primary indicator of a valid world save
        if (Files.exists(worldDir.resolve("level.dat"))) {
            return false;
        }

        return true;
    }

    public static boolean isPortAvailable(int port) {
        try (ServerSocket ss = new ServerSocket(port)) {
            ss.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static String getHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return System.getenv().getOrDefault("COMPUTERNAME", "UnknownHost");
        }
    }

    public static String getTailscaleIp() {
        Process process = null;
        try {
            process = new ProcessBuilder("tailscale", "ip", "-4").start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                process.waitFor(2, TimeUnit.SECONDS);
                return line != null ? line.trim() : null;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static void updateDuckDns(String domain, String token, String ip) {
        try {
            System.out.printf("[DNS] Updating DuckDNS records (%s.duckdns.org -> %s)...%n", domain, ip);
            String url = String.format("https://www.duckdns.org/update?domains=%s&token=%s&ip=%s", domain, token, ip);
            HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url)).GET().build();
            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if ("OK".equalsIgnoreCase(resp.body().trim())) {
                System.out.println("[DNS] Record synchronization verified.");
            } else {
                System.err.println("[DNS] Upstream DuckDNS rejection: " + resp.body());
            }
        } catch (Exception e) {
            System.err.println("[DNS] Network failure during DNS propagation: " + e.getMessage());
        }
    }

    public static void writeConfigJsonAtomically(Path rootDir, String content) throws IOException {
        if (rootDir == null) return;
        synchronized (CONFIG_FILE_LOCK) {
            Path cfg = rootDir.resolve("config.json");
            if (cfg.getParent() != null) {
                Files.createDirectories(cfg.getParent());
            }
            Path tmp = Files.createTempFile(cfg.getParent(), ".config-", ".tmp");
            try {
                Files.writeString(tmp, content, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, cfg, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, cfg, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    public static void updateConfigJsonStringField(Path rootDir, String key, String value) {
        if (rootDir == null || key == null || key.isBlank() || value == null) return;
        synchronized (CONFIG_FILE_LOCK) {
            try {
                Path cfg = rootDir.resolve("config.json");
                if (!Files.exists(cfg)) return;
                String json = Files.readString(cfg, StandardCharsets.UTF_8);
                String escaped = escapeJsonString(value);
                String quotedKey = Pattern.quote(key);
                Pattern keyPat = Pattern.compile("\"" + quotedKey + "\"\\s*:\\s*\"(?:\\\\.|[^\"\\\\])*\"");
                Matcher existing = keyPat.matcher(json);
                String updated;
                if (existing.find()) {
                    updated = existing.replaceFirst(Matcher.quoteReplacement("\"" + key + "\": \"" + escaped + "\""));
                } else {
                    int lastBrace = json.lastIndexOf('}');
                    if (lastBrace == -1) return;
                    String before = json.substring(0, lastBrace).trim();
                    int openBrace = before.indexOf('{');
                    boolean hasBody = openBrace >= 0 && !before.substring(openBrace + 1).trim().isEmpty();
                    String separator = !hasBody || before.endsWith(",") ? "" : ",";
                    updated = before + separator + "\n  \"" + key + "\": \"" + escaped + "\"\n}\n";
                }
                writeConfigJsonAtomically(rootDir, updated);
            } catch (Exception ignored) {}
        }
    }

    public static void saveServerAddressToConfig(Path rootDir, String address) {
        if (address == null || address.isEmpty()) return;
        updateConfigJsonStringField(rootDir, "server_address", address);
    }

    public static int compareVersions(String v1, String v2) {
        if (v1 == null && v2 == null) return 0;
        if (v1 == null) return -1;
        if (v2 == null) return 1;
        String clean1 = stripBuildMetadata(v1.trim().replaceAll("^[vV]+", "").trim());
        String clean2 = stripBuildMetadata(v2.trim().replaceAll("^[vV]+", "").trim());
        int dash1 = clean1.indexOf('-');
        int dash2 = clean2.indexOf('-');
        String core1 = dash1 >= 0 ? clean1.substring(0, dash1) : clean1;
        String core2 = dash2 >= 0 ? clean2.substring(0, dash2) : clean2;
        String pre1 = dash1 >= 0 ? clean1.substring(dash1 + 1).trim() : "";
        String pre2 = dash2 >= 0 ? clean2.substring(dash2 + 1).trim() : "";

        String[] parts1 = core1.split("\\.");
        String[] parts2 = core2.split("\\.");
        int len = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < len; i++) {
            int n1 = 0;
            int n2 = 0;
            if (i < parts1.length) {
                try { n1 = Integer.parseInt(parts1[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            }
            if (i < parts2.length) {
                try { n2 = Integer.parseInt(parts2[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            }
            if (n1 != n2) {
                return Integer.compare(n1, n2);
            }
        }
        if (pre1.isEmpty() && pre2.isEmpty()) return 0;
        if (pre1.isEmpty()) return 1;
        if (pre2.isEmpty()) return -1;
        return comparePrereleases(pre1, pre2);
    }

    private static int comparePrereleases(String pre1, String pre2) {
        String[] p1 = pre1.split("\\.");
        String[] p2 = pre2.split("\\.");
        int max = Math.max(p1.length, p2.length);
        for (int i = 0; i < max; i++) {
            if (i >= p1.length) return -1;
            if (i >= p2.length) return 1;
            String a = p1[i];
            String b = p2[i];
            boolean aNum = a.matches("[0-9]+");
            boolean bNum = b.matches("[0-9]+");
            if (aNum && bNum) {
                int cmp = compareDecimalStrings(a, b);
                if (cmp != 0) return cmp;
            } else if (aNum != bNum) {
                return aNum ? -1 : 1;
            } else {
                int cmp = a.compareToIgnoreCase(b);
                if (cmp != 0) return cmp;
            }
        }
        return 0;
    }

    private static int compareDecimalStrings(String a, String b) {
        String na = a.replaceFirst("^0+(?!$)", "");
        String nb = b.replaceFirst("^0+(?!$)", "");
        if (na.length() != nb.length()) {
            return Integer.compare(na.length(), nb.length());
        }
        return na.compareTo(nb);
    }

    private static String stripBuildMetadata(String version) {
        int plus = version.indexOf('+');
        return plus >= 0 ? version.substring(0, plus) : version;
    }

    public static boolean isSameContent(Path p1, Path p2) {
        try {
            if (Files.size(p1) != Files.size(p2)) return false;
            return Arrays.equals(Files.readAllBytes(p1), Files.readAllBytes(p2));
        } catch (Exception e) {
            return false;
        }
    }

    public static String escapeJsonString(String value) {
        if (value == null) return "";
        StringBuilder escaped = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (c < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) c));
                    } else {
                        escaped.append(c);
                    }
                }
            }
        }
        return escaped.toString();
    }

    public static String extractJsonString(String json, String key) {
        if (json == null || json.isEmpty() || key == null) return "";
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
            return m.find() ? m.group(1).trim() : "";
        }
        return obj.findString(key, "");
    }

    public static boolean extractJsonBoolean(String json, String key, boolean def) {
        if (json == null || json.isEmpty() || key == null) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE).matcher(json);
            return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
        }
        return obj.findBoolean(key, def);
    }

    public static int extractJsonInt(String json, String key, int def) {
        if (json == null || json.isEmpty() || key == null) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*([0-9]+)").matcher(json);
            if (m.find()) {
                try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
            }
            return def;
        }
        return obj.findInt(key, def);
    }

    public static long extractJsonLong(String json, String key, long def) {
        if (json == null || json.isEmpty() || key == null) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*([0-9]+)").matcher(json);
            if (m.find()) {
                try { return Long.parseLong(m.group(1)); } catch (NumberFormatException ignored) {}
            }
            return def;
        }
        return obj.findLong(key, def);
    }

    public static String shortLockId(String lockId) {
        return lockId == null || lockId.isBlank()
                ? "none"
                : lockId.substring(0, Math.min(8, lockId.length()));
    }
}
