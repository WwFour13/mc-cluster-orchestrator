package com.cluster.server;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deduplicates routine Playit sidecar console/log output while preserving errors, claims, and tunnel addresses. */
public final class PlayitOutputFilter {
    private static final Pattern LEADING_ISO_TIMESTAMP = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}t[0-9:.]+z\\s+");
    private static final Pattern EPOCH_DIGITS = Pattern.compile("\\b\\d{10,}\\b");

    private final Set<String> reportedRoutineStatus = new HashSet<>();

    public boolean shouldLog(String line) {
        if (line == null || line.isBlank()) return true;
        String normalized = LEADING_ISO_TIMESTAMP.matcher(line.trim().toLowerCase(Locale.ROOT)).replaceFirst("");
        if (isBenignTelemetry(normalized)) {
            return false;
        }
        if (isPlayitErrorLine(normalized)) {
            return true;
        }

        Matcher addressMatcher = PlayitService.PLAYIT_TUNNEL_ADDRESS_PATTERN.matcher(normalized);
        if (addressMatcher.find()) {
            return reportedRoutineStatus.add("address:" + addressMatcher.group());
        }
        if (normalized.contains("tunnel running") || normalized.contains("tunnels")) {
            String compactStatus = EPOCH_DIGITS.matcher(normalized).replaceAll("#");
            return reportedRoutineStatus.add("status:" + compactStatus);
        }
        return true;
    }

    /** Returns true for known noisy Playit v0.15.26 -s telemetry that does not indicate tunnel health problems. */
    public static boolean isBenignTelemetry(String normalized) {
        if (normalized == null) return false;
        return normalized.contains("loading secret file_path=")
                || normalized.contains("reqpingget")
                || normalized.contains("error running ping monitor")
                || normalized.contains("resend udp session")
                || normalized.contains("udp session confirmed")
                || normalized.contains("udp channel requires auth")
                || normalized.contains("udp session details received")
                || normalized.contains("updating udp details")
                || normalized.contains("udp session updated")
                || normalized.contains("send keepalive");
    }

    public static boolean isPlayitErrorLine(String normalized) {
        return normalized.contains("error") || normalized.contains("warn")
                || normalized.contains("failed") || normalized.contains("failure")
                || normalized.contains("disconnect") || normalized.contains("offline")
                || normalized.contains("fatal") || normalized.contains("panic");
    }
}
