package com.cluster.server;

import com.cluster.util.ClusterUtils;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Binary Minecraft Server List Ping (SLP) client with _minecraft._tcp DNS SRV resolution. */
public final class MinecraftServerPinger {

    private MinecraftServerPinger() {}

    public static List<String> extractPlayerSample(String json) {
        List<String> players = new ArrayList<>();
        if (json == null || json.isEmpty()) return players;
        int sampleIdx = json.indexOf("\"sample\"");
        if (sampleIdx != -1) {
            int startBracket = json.indexOf('[', sampleIdx);
            int endBracket = json.indexOf(']', startBracket);
            if (startBracket != -1 && endBracket != -1 && endBracket > startBracket) {
                String sampleArray = json.substring(startBracket, endBracket + 1);
                Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(sampleArray);
                while (m.find()) {
                    String name = m.group(1).trim();
                    if (!name.isEmpty() && !players.contains(name)) {
                        players.add(name);
                    }
                }
            }
        }
        return players;
    }

    public static PingResult pingMinecraftServer(String fullAddress) {
        if (fullAddress == null || fullAddress.isBlank()) return PingResult.offline();
        String host = fullAddress.trim();
        int port = 25565;
        if (host.contains(":")) {
            String[] parts = host.split(":");
            host = parts[0].trim();
            try {
                port = Integer.parseInt(parts[1].trim());
            } catch (Exception ignored) {}
        } else {
            // DNS SRV resolution for Minecraft endpoints without explicit port (PlayIt or custom SRV domains)
            try {
                java.util.Hashtable<String, String> env = new java.util.Hashtable<>();
                env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
                javax.naming.directory.DirContext ctx = new javax.naming.directory.InitialDirContext(env);
                javax.naming.directory.Attributes attrs = ctx.getAttributes("_minecraft._tcp." + host, new String[]{"SRV"});
                javax.naming.directory.Attribute attr = attrs.get("SRV");
                if (attr != null && attr.get() != null) {
                    String[] parts = ((String) attr.get()).split("\\s+");
                    if (parts.length >= 4) {
                        port = Integer.parseInt(parts[2]);
                        String srvTarget = parts[3];
                        if (srvTarget.endsWith(".")) srvTarget = srvTarget.substring(0, srvTarget.length() - 1);
                        if (!srvTarget.isBlank()) host = srvTarget;
                    }
                }
            } catch (Exception ignored) {}
        }

        long startTime = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2500);
            socket.setSoTimeout(2500);

            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            // Handshake packet
            ByteArrayOutputStream handshake = new ByteArrayOutputStream();
            handshake.write(0x00); // packet id
            handshake.write(0x00); // protocol version varint (0)
            byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
            writeVarInt(handshake, hostBytes.length);
            handshake.write(hostBytes);
            handshake.write((port >> 8) & 0xFF);
            handshake.write(port & 0xFF);
            handshake.write(0x01); // next state: status

            byte[] handshakeBytes = handshake.toByteArray();
            writeVarInt(out, handshakeBytes.length);
            out.write(handshakeBytes);

            // Status request packet
            out.write(0x01); // packet length
            out.write(0x00); // packet id
            out.flush();

            // Read response
            readVarInt(in); // packet length
            readVarInt(in); // packet id
            int jsonLength = readVarInt(in);

            byte[] jsonBytes = in.readNBytes(jsonLength);
            long latencyMs = Math.max(1, System.currentTimeMillis() - startTime);
            String json = new String(jsonBytes, StandardCharsets.UTF_8);

            int online = ClusterUtils.extractJsonInt(json, "online", 0);
            int max = ClusterUtils.extractJsonInt(json, "max", 20);
            String motd = ClusterUtils.extractJsonString(json, "description");
            if (motd.isEmpty()) motd = ClusterUtils.extractJsonString(json, "text");
            String version = ClusterUtils.extractJsonString(json, "name");
            List<String> playerSample = extractPlayerSample(json);

            return new PingResult(true, online, max, motd, version, latencyMs, playerSample);
        } catch (Exception e) {
            return PingResult.offline();
        }
    }

    private static void writeVarInt(OutputStream out, int value) throws IOException {
        while ((value & 0xFFFFFF80) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value & 0x7F);
    }

    private static int readVarInt(InputStream in) throws IOException {
        int numRead = 0;
        int result = 0;
        int read;
        do {
            read = in.read();
            if (read == -1) throw new EOFException();
            int value = (read & 0x7F);
            result |= (value << (7 * numRead));
            numRead++;
            if (numRead > 5) throw new RuntimeException("VarInt too big");
        } while ((read & 0x80) != 0);
        return result;
    }
}
