package com.cluster.server;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;

/** Deduplicates routine Playit sidecar console/log output while preserving errors and tunnel addresses. */
public final class PlayitOutputFilter {
    private final Set<String> reportedRoutineStatus = new HashSet<>();

    public boolean shouldLog(String line) {
        if (line == null || line.isBlank()) return true;
        String normalized = line.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("loading secret file_path=")) {
            return false;
        }
        if (isPlayitErrorLine(normalized)) {
            return true;
        }

        Matcher addressMatcher = PlayitService.PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(normalized);
        if (addressMatcher.find()) {
            return reportedRoutineStatus.add("address:" + addressMatcher.group());
        }
        if (normalized.contains("tunnels")) {
            return reportedRoutineStatus.add("status:" + normalized);
        }
        return true;
    }

    public static boolean isPlayitErrorLine(String normalized) {
        return normalized.contains("error") || normalized.contains("warn")
                || normalized.contains("failed") || normalized.contains("failure")
                || normalized.contains("disconnect") || normalized.contains("offline")
                || normalized.contains("fatal") || normalized.contains("panic");
    }
}
