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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared orchestrator constants, environment discovery, JSON helpers, and small utilities. */
public final class ClusterUtils {

    public static final String APP_VERSION = "2.1.17";

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private ClusterUtils() {}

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
        // 1. Check if current JVM is already Java 25+
        if (Runtime.version().feature() >= 25) {
            return "java";
        }

        boolean isWin = System.getProperty("os.name").toLowerCase().contains("win");
        boolean isMac = System.getProperty("os.name").toLowerCase().contains("mac");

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
        try {
            Process p = new ProcessBuilder(javaCmd, "-version").start();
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
        } catch (Exception ignored) {}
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
        try {
            Process p = new ProcessBuilder(cmd, "rclone").start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                if (line != null && !line.trim().isEmpty()
                        && ToolDownloader.isUsableBinary(Paths.get(line.trim()), null)) {
                    return line.trim();
                }
            }
        } catch (Exception ignored) {}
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
        try {
            Process process = new ProcessBuilder("tailscale", "ip", "-4").start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                return line != null ? line.trim() : null;
            }
        } catch (Exception e) {
            return null;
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

    public static void saveServerAddressToConfig(Path rootDir, String address) {
        if (address == null || address.isEmpty()) return;
        try {
            Path cfg = rootDir.resolve("config.json");
            if (Files.exists(cfg)) {
                String json = Files.readString(cfg);
                if (json.contains("\"server_address\"")) {
                    json = json.replaceAll("\"server_address\"\\s*:\\s*\"[^\"]*\"", "\"server_address\": \"" + address + "\"");
                } else {
                    int lastBrace = json.lastIndexOf('}');
                    if (lastBrace != -1) {
                        String prefix = json.substring(0, lastBrace).trim();
                        if (prefix.endsWith(",")) {
                            json = prefix + "\n  \"server_address\": \"" + address + "\"\n}";
                        } else {
                            json = prefix + ",\n  \"server_address\": \"" + address + "\"\n}";
                        }
                    }
                }
                Files.writeString(cfg, json, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            }
        } catch (Exception ignored) {}
    }

    public static int compareVersions(String v1, String v2) {
        if (v1 == null && v2 == null) return 0;
        if (v1 == null) return -1;
        if (v2 == null) return 1;
        String clean1 = v1.replaceAll("^[vV]", "").trim();
        String clean2 = v2.replaceAll("^[vV]", "").trim();
        String[] parts1 = clean1.split("\\.");
        String[] parts2 = clean2.split("\\.");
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
        return 0;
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
        if (json == null || json.isEmpty()) return "";
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
            return m.find() ? m.group(1).trim() : "";
        }
        return obj.findString(key, "");
    }

    public static boolean extractJsonBoolean(String json, String key, boolean def) {
        if (json == null || json.isEmpty()) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE).matcher(json);
            return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
        }
        return obj.findBoolean(key, def);
    }

    public static int extractJsonInt(String json, String key, int def) {
        if (json == null || json.isEmpty()) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9]+)").matcher(json);
            return m.find() ? Integer.parseInt(m.group(1)) : def;
        }
        return obj.findInt(key, def);
    }

    public static long extractJsonLong(String json, String key, long def) {
        if (json == null || json.isEmpty()) return def;
        MiniJson.JsonObject obj = MiniJson.parseObject(json);
        if (obj == null) {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9]+)").matcher(json);
            return m.find() ? Long.parseLong(m.group(1)) : def;
        }
        return obj.findLong(key, def);
    }

    public static String shortLockId(String lockId) {
        return lockId == null || lockId.isBlank()
                ? "none"
                : lockId.substring(0, Math.min(8, lockId.length()));
    }
}
