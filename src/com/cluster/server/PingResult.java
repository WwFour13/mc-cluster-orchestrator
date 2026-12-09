package com.cluster.server;

import java.util.Collections;
import java.util.List;

/** Status ping telemetry snapshot returned by MinecraftServerPinger. */
public class PingResult {
    public final boolean isOnline;
    public final int onlinePlayers;
    public final int maxPlayers;
    public final String motd;
    public final String version;
    public final long latencyMs;
    public final List<String> playerSample;

    public PingResult(boolean isOnline, int onlinePlayers, int maxPlayers, String motd, String version, long latencyMs, List<String> playerSample) {
        this.isOnline = isOnline;
        this.onlinePlayers = onlinePlayers;
        this.maxPlayers = maxPlayers;
        this.motd = motd;
        this.version = version;
        this.latencyMs = latencyMs;
        this.playerSample = playerSample != null ? Collections.unmodifiableList(playerSample) : Collections.emptyList();
    }

    public PingResult(boolean isOnline, int onlinePlayers, int maxPlayers, String motd, String version) {
        this(isOnline, onlinePlayers, maxPlayers, motd, version, -1, Collections.emptyList());
    }

    public static PingResult offline() {
        return new PingResult(false, 0, 0, "", "", -1, Collections.emptyList());
    }
}
