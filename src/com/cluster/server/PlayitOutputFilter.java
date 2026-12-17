package com.cluster.server;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deduplicates routine Playit sidecar console/log output while preserving errors, claims, conflicts, and tunnel addresses. */
public final class PlayitOutputFilter {
    private static final Pattern LEADING_ISO_TIMESTAMP = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}t[0-9:.]+z\\s+");
    private static final Pattern EPOCH_DIGITS = Pattern.compile("\\b\\d{10,}\\b");

    private final Set<String> reportedRoutineStatus = new HashSet<>();
    private final Deque<Instant> recentReconnectEvents = new ArrayDeque<>();
    private boolean conflictReported = false;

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
                || normalized.contains("fatal") || normalized.contains("panic")
                || normalized.contains("control session expired")
                || normalized.contains("sessionnotsetup")
                || normalized.contains("session not setup");
    }

    /**
     * Inspects a Playit output line for duplicate-agent session-stealing signatures or rapid
     * reconnect loops. Returns {@code true} once per session when a tunnel conflict is detected.
     */
    public boolean checkForTunnelConflict(String rawLine) {
        return checkForTunnelConflict(rawLine, Instant.now());
    }

    public synchronized boolean checkForTunnelConflict(String rawLine, Instant now) {
        if (rawLine == null || rawLine.isBlank()) return false;
        String clean = PlayitService.stripAnsi(rawLine).toLowerCase(Locale.ROOT);
        boolean directConflict = clean.contains("control session expired")
                || clean.contains("duplicate agent")
                || clean.contains("session stolen")
                || clean.contains("another agent");
        if (directConflict) {
            if (!conflictReported) {
                conflictReported = true;
                return true;
            }
            return false;
        }

        // Playit v0.15.26 routinely emits up to two SessionNotSetup warnings during normal startup
        // handshake (control + UDP setup); only escalate if it loops repeatedly within 60 seconds.
        boolean reconnectSignal = clean.contains("reconnecting")
                || clean.contains("re-establishing control")
                || clean.contains("control channel closed")
                || clean.contains("connection reset by peer")
                || clean.contains("sessionnotsetup")
                || clean.contains("session not setup");
        if (reconnectSignal) {
            Instant ts = now != null ? now : Instant.now();
            recentReconnectEvents.addLast(ts);
            Instant cutoff = ts.minus(Duration.ofSeconds(60));
            while (!recentReconnectEvents.isEmpty() && recentReconnectEvents.peekFirst().isBefore(cutoff)) {
                recentReconnectEvents.removeFirst();
            }
            if (recentReconnectEvents.size() >= 3 && !conflictReported) {
                conflictReported = true;
                return true;
            }
        }
        return false;
    }
}
