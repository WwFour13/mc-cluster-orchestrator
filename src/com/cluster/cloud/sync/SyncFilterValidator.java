package com.cluster.cloud.sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Enforces the default-deny {@code rclone-filter.txt} allow-list and provides glob rule evaluation.
 */
public final class SyncFilterValidator {

    private static final String DEFAULT_STRICT_ALLOW_FILTER = """
# 1. Strictly exclude local secrets, sessions, locks, caches, archives & runtime binaries first
- /config.json
- /\\[template\\]config.json
- /[template]config.json
- /*.template.json
- playit.toml
- *.toml
- .cluster_session
- .emergency_host.json
- .lost_host_recovery.json
- .server_active.lock
- cluster.lock
- session.lock
- **/session.lock
- remote_stop.signal
- MinecraftCluster.jar
- MinecraftCluster.jar.update
- ServerLauncher.jar
- ServerLauncher.jar.update
- *.jar
- *.update
- *.tmp
- *.log
- *.zip
- *.tar*
- *.7z
- *.rar
- cohost-files*
- *-cohost-files*
- *.class
- *.exe
- *.lnk
- /backups/**
- /bin/**
- /cache/**
- /logs/**
- /crash-reports/**
- /.paper/**
- /libraries/**
- /versions/**
- /tools/**
- /windows/**
- /mac-linux/**
- /plugins/*playit*
- /plugins/playit-gg/**

# 2. Allow strict sync filter itself before script exclusions
+ /rclone-filter.txt
- *.bat
- *.sh
- *.command
- *.ps1
- rclone-filter.txt

# 3. Allow-list cluster world data, plugins, and server configuration
+ /manifest.json
+ /world/**
+ /world_nether/**
+ /world_the_end/**
+ /world*/**
+ /plugins/**
+ /config/**
+ /server.properties
+ /bukkit.yml
+ /spigot.yml
+ /commands.yml
+ /permissions.yml
+ /help.yml
+ /paper.yml
+ /wepif.yml
+ /admin-dist-filter.txt
+ /ops.json
+ /whitelist.json
+ /banned-players.json
+ /banned-ips.json
+ /usercache.json
+ /eula.txt
+ /server-icon.png

# 4. Default-deny everything else dropped in root or unapproved folders
- *
""";

    private static final Set<String> ALLOWED_FILTER_INCLUDES = Set.of(
            "+ /rclone-filter.txt",
            "+ /manifest.json",
            "+ /world/**",
            "+ /world_nether/**",
            "+ /world_the_end/**",
            "+ /world*/**",
            "+ /plugins/**",
            "+ /config/**",
            "+ /server.properties",
            "+ /bukkit.yml",
            "+ /spigot.yml",
            "+ /commands.yml",
            "+ /permissions.yml",
            "+ /help.yml",
            "+ /paper.yml",
            "+ /wepif.yml",
            "+ /admin-dist-filter.txt",
            "+ /ops.json",
            "+ /whitelist.json",
            "+ /banned-players.json",
            "+ /banned-ips.json",
            "+ /usercache.json",
            "+ /eula.txt",
            "+ /server-icon.png");

    private static final List<String> REQUIRED_FILTER_EXCLUDES = List.of(
            "- /config.json",
            "- /\\[template\\]config.json",
            "- /[template]config.json",
            "- /*.template.json",
            "- playit.toml",
            "- *.toml",
            "- .cluster_session",
            "- .emergency_host.json",
            "- .lost_host_recovery.json",
            "- .server_active.lock",
            "- cluster.lock",
            "- session.lock",
            "- **/session.lock",
            "- remote_stop.signal",
            "- MinecraftCluster.jar",
            "- MinecraftCluster.jar.update",
            "- ServerLauncher.jar",
            "- ServerLauncher.jar.update",
            "- *.jar",
            "- *.update",
            "- *.tmp",
            "- *.log",
            "- *.zip",
            "- *.tar*",
            "- *.7z",
            "- *.rar",
            "- cohost-files*",
            "- *-cohost-files*",
            "- *.class",
            "- *.exe",
            "- *.lnk",
            "- /backups/**",
            "- /plugins/*playit*",
            "- /plugins/playit-gg/**");

    private static final String DEFAULT_STRICT_ADMIN_DIST_FILTER = """
# ========================================================
# MC Cluster Orchestrator - Administrative Distribution Filter
# Used by 'publish-update' and 'syncAdminDistribution'
# ========================================================

# Exclude local secrets, sessions, locks, caches, and world data
- /config.json
- /\\[template\\]config.json
- /[template]config.json
- /*.template.json
- playit.toml
- *.toml
- .server_active.lock
- .cluster_session
- .emergency_host.json
- .lost_host_recovery.json
- cluster.lock
- session.lock
- **/session.lock
- remote_stop.signal
- *.zip
- *.tar*
- *.7z
- *.rar
- cohost-files*
- *-cohost-files*
- /world/**
- /world*/**
- /backups/**
- /bin/**
- /cache/**
- /logs/**
- /crash-reports/**
- /.paper/**
- /libraries/**
- /versions/**
- *.tmp
- *.log
- *.update
- /MinecraftCluster.jar
- /MinecraftCluster.jar.update
- /ServerLauncher.jar
- /ServerLauncher.jar.update
- /plugins/ClusterGuard.jar
- /plugins/ClusterGuard-*.jar
- /plugins/*playit*
- /plugins/playit-gg/**
- /tools/**
- *.bat
- *.sh
- *.command
- *.ps1

# Include runtime server assets, filters, plugins, and configs
+ /rclone-filter.txt
+ /admin-dist-filter.txt
+ /server.properties
+ /spigot.yml
+ /bukkit.yml
+ /commands.yml
+ /permissions.yml
+ /help.yml
+ /paper.yml
+ /wepif.yml
+ /config/**
+ /plugins/**
+ /server-icon.png
+ /eula.txt

# Exclude any other loose files
- *
""";

    private static final Set<String> ALLOWED_ADMIN_FILTER_INCLUDES = Set.of(
            "+ /rclone-filter.txt",
            "+ /admin-dist-filter.txt",
            "+ /server.properties",
            "+ /spigot.yml",
            "+ /bukkit.yml",
            "+ /commands.yml",
            "+ /permissions.yml",
            "+ /help.yml",
            "+ /paper.yml",
            "+ /wepif.yml",
            "+ /config/**",
            "+ /plugins/**",
            "+ /server-icon.png",
            "+ /eula.txt");

    private static final List<String> REQUIRED_ADMIN_FILTER_EXCLUDES = List.of(
            "- /config.json",
            "- /\\[template\\]config.json",
            "- /[template]config.json",
            "- /*.template.json",
            "- playit.toml",
            "- *.toml",
            "- .server_active.lock",
            "- .cluster_session",
            "- .emergency_host.json",
            "- .lost_host_recovery.json",
            "- cluster.lock",
            "- session.lock",
            "- **/session.lock",
            "- remote_stop.signal",
            "- *.zip",
            "- *.tar*",
            "- *.7z",
            "- *.rar",
            "- cohost-files*",
            "- *-cohost-files*",
            "- /world/**",
            "- /world*/**",
            "- /backups/**",
            "- /bin/**",
            "- /cache/**",
            "- /logs/**",
            "- /crash-reports/**",
            "- /.paper/**",
            "- /libraries/**",
            "- /versions/**",
            "- *.tmp",
            "- *.log",
            "- *.update",
            "- /MinecraftCluster.jar",
            "- /MinecraftCluster.jar.update",
            "- /ServerLauncher.jar",
            "- /ServerLauncher.jar.update",
            "- /plugins/ClusterGuard.jar",
            "- /plugins/ClusterGuard-*.jar",
            "- /plugins/*playit*",
            "- /plugins/playit-gg/**",
            "- /tools/**",
            "- *.bat",
            "- *.sh",
            "- *.command",
            "- *.ps1");

    private static final Set<String> RETIRED_FILTER_INCLUDES = Set.of(
            "+ /START_SERVER.bat",
            "+ /START_SERVER.command");

    private static final Set<String> OPTIONAL_PRE_RENAME_EXCLUDES = Set.of(
            "- MinecraftCluster.jar",
            "- MinecraftCluster.jar.update");

    private SyncFilterValidator() {}

    public static boolean ensureFilterIntegrity(Path rootDir) {
        if (rootDir == null) {
            System.err.println("[Filter Guard] Cannot verify sync filter without a workspace path.");
            return false;
        }
        Path filterPath = rootDir.resolve("rclone-filter.txt");
        try {
            if (!Files.exists(filterPath)) {
                writeStrictFilter(filterPath, "Initialized strict default-deny sync allow-list.");
            } else {
                String content = Files.readString(filterPath, StandardCharsets.UTF_8);
                boolean legacyCatchAll = content.lines().map(String::trim).anyMatch("+ /**"::equals);
                if (legacyCatchAll) {
                    writeStrictFilter(filterPath, "Migrated legacy permissive filter to strict default-deny allow-list.");
                } else if (hasOnlyRetiredScriptIncludes(content)) {
                    writeStrictFilter(filterPath, "Migrated retired wrapper rules from strict sync allow-list.");
                } else if (isValidPreRenameStrictFilter(content)) {
                    writeStrictFilter(filterPath, "Upgraded pre-rename strict allow-list to exclude MinecraftCluster.jar.");
                } else if (!isStrictSyncFilter(content)) {
                    System.err.println("[Filter Guard] Existing rclone-filter.txt is not a verified strict allow-list. Cloud sync is blocked; replace it with the current template.");
                    return false;
                }
            }

            String verifiedContent = Files.readString(filterPath, StandardCharsets.UTF_8);
            if (!isStrictSyncFilter(verifiedContent)) {
                System.err.println("[Filter Guard] Sync filter read-back did not pass strict allow-list validation. Cloud sync is blocked.");
                return false;
            }
            return true;
        } catch (IOException e) {
            System.err.println("[Filter Guard] Could not create, read, or verify rclone-filter.txt; cloud sync is blocked: " + e.getMessage());
            return false;
        }
    }

    public static boolean ensureAdminFilterIntegrity(Path rootDir) {
        if (rootDir == null) return false;
        Path filterPath = rootDir.resolve("admin-dist-filter.txt");
        try {
            if (!Files.exists(filterPath)) {
                Files.writeString(filterPath, DEFAULT_STRICT_ADMIN_DIST_FILTER.trim() + "\n", StandardCharsets.UTF_8);
                System.out.println("[Filter Guard] Initialized admin-dist-filter.txt with strict default-deny allow-list.");
            } else {
                String content = Files.readString(filterPath, StandardCharsets.UTF_8);
                if (!isStrictAdminFilter(content)) {
                    Files.writeString(filterPath, DEFAULT_STRICT_ADMIN_DIST_FILTER.trim() + "\n", StandardCharsets.UTF_8);
                    System.out.println("[Filter Guard] Updated admin-dist-filter.txt to strict default-deny allow-list.");
                }
            }
            return isStrictAdminFilter(Files.readString(filterPath, StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.err.println("[Filter Guard] Could not verify admin-dist-filter.txt: " + e.getMessage());
            return false;
        }
    }

    private static boolean isStrictAdminFilter(String content) {
        List<String> rules = content.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.startsWith(";"))
                .toList();
        if (rules.isEmpty() || !"- *".equals(rules.get(rules.size() - 1))) {
            return false;
        }
        int firstInclude = rules.size();
        for (int i = 0; i < rules.size(); i++) {
            String rule = rules.get(i);
            if (rule.startsWith("+ ")) {
                firstInclude = Math.min(firstInclude, i);
                if (!ALLOWED_ADMIN_FILTER_INCLUDES.contains(rule)) return false;
            }
        }
        if (firstInclude == rules.size()) return false;
        for (String reqExclude : REQUIRED_ADMIN_FILTER_EXCLUDES) {
            int idx = rules.indexOf(reqExclude);
            if (idx < 0 || idx >= firstInclude) return false;
        }
        return true;
    }

    private static boolean hasOnlyRetiredScriptIncludes(String content) {
        boolean hasRetired = content.lines().map(String::trim).anyMatch(RETIRED_FILTER_INCLUDES::contains);
        if (!hasRetired) return false;
        String stripped = String.join("\n", content.lines()
                .filter(line -> !RETIRED_FILTER_INCLUDES.contains(line.trim()))
                .toList());
        return isStrictSyncFilter(stripped, OPTIONAL_PRE_RENAME_EXCLUDES);
    }

    private static boolean isValidPreRenameStrictFilter(String content) {
        return !isStrictSyncFilter(content, Set.of())
                && isStrictSyncFilter(content, OPTIONAL_PRE_RENAME_EXCLUDES);
    }

    private static void writeStrictFilter(Path filterPath, String successMessage) throws IOException {
        Files.writeString(filterPath, DEFAULT_STRICT_ALLOW_FILTER.trim() + "\n", StandardCharsets.UTF_8);
        System.out.println("[Filter Guard] " + successMessage);
    }

    private static boolean isStrictSyncFilter(String content) {
        return isStrictSyncFilter(content, Set.of());
    }

    private static boolean isStrictSyncFilter(String content, Set<String> optionalExcludes) {
        List<String> rules = content.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.startsWith(";"))
                .toList();
        if (rules.isEmpty() || !"- *".equals(rules.get(rules.size() - 1))) {
            return false;
        }

        int firstInclude = rules.size();
        for (int i = 0; i < rules.size(); i++) {
            String rule = rules.get(i);
            if (rule.startsWith("+ ")) {
                firstInclude = Math.min(firstInclude, i);
                if (!ALLOWED_FILTER_INCLUDES.contains(rule)) return false;
            }
        }
        if (firstInclude == rules.size()) return false;

        for (String requiredExclude : REQUIRED_FILTER_EXCLUDES) {
            if (optionalExcludes != null && optionalExcludes.contains(requiredExclude)) {
                continue;
            }
            int excludeIndex = rules.indexOf(requiredExclude);
            if (excludeIndex < 0 || excludeIndex >= firstInclude) return false;
        }
        return true;
    }

    public static List<String> parseRcloneFilterRules(Path filterFile) throws IOException {
        List<String> rules = new ArrayList<>();
        for (String raw : Files.readAllLines(filterFile, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
            if (line.startsWith("+ ") || line.startsWith("- ")) {
                rules.add(line);
            }
        }
        return rules;
    }

    public static boolean matchesRcloneFilterFile(Path filterFile, String relativePath) throws IOException {
        return matchesRcloneRules(relativePath, parseRcloneFilterRules(filterFile));
    }

    public static boolean matchesRcloneRules(String relPath, List<String> rules) {
        String normalized = relPath.replace('\\', '/').replaceAll("^/+", "");
        String rooted = "/" + normalized;
        String[] segments = normalized.split("/");
        for (String rule : rules) {
            boolean isInclude = rule.startsWith("+ ");
            String pattern = rule.substring(2).trim();
            if (matchesSingleRcloneRule(normalized, rooted, segments, pattern)) {
                return isInclude;
            }
        }
        return true;
    }

    private static boolean matchesSingleRcloneRule(String relPath, String rootedPath, String[] segments, String pattern) {
        if (pattern.startsWith("/")) {
            return compileRcloneGlob(pattern).matcher(rootedPath).matches();
        }
        if (pattern.contains("/")) {
            return compileRcloneGlob(pattern).matcher(relPath).matches();
        }
        Pattern segRegex = compileRcloneGlob(pattern);
        for (String seg : segments) {
            if (segRegex.matcher(seg).matches()) {
                return true;
            }
        }
        return false;
    }

    private static Pattern compileRcloneGlob(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c == '\\' && i + 1 < glob.length()) {
                char next = glob.charAt(i + 1);
                if ("\\.^$|()[]{}+*?".indexOf(next) >= 0) {
                    regex.append('\\');
                }
                regex.append(next);
                i += 2;
            } else if (c == '[') {
                int close = glob.indexOf(']', i + 1);
                if (close > i + 1) {
                    regex.append(glob, i, close + 1);
                    i = close + 1;
                } else {
                    regex.append("\\[");
                    i++;
                }
            } else if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
                        regex.append("(?:.*/)?");
                        i += 3;
                    } else {
                        regex.append(".*");
                        i += 2;
                    }
                } else {
                    regex.append("[^/]*");
                    i++;
                }
            } else if (c == '?') {
                regex.append("[^/]");
                i++;
            } else {
                if ("\\.^$|(){}+]".indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
                i++;
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString());
    }
}
