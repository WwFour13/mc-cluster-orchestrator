package com.cluster.server;

import com.cluster.util.ClusterUtils;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Guards server.properties against leaking temporary hoster MOTD lines during cloud transfers or exports. */
public final class HostMotd {

    @FunctionalInterface
    public interface TransferSupplier<T, E extends Exception> {
        T get() throws E;
    }

    @FunctionalInterface
    public interface TransferAction<E extends Exception> {
        void run() throws E;
    }

    private static final class TemporaryHosterMotdOverride {
        private final Path propertiesPath;
        private final byte[] originalBytes;
        private final boolean originalFileExisted;

        private TemporaryHosterMotdOverride(Path propertiesPath, byte[] originalBytes, boolean originalFileExisted) {
            this.propertiesPath = propertiesPath;
            this.originalBytes = originalBytes;
            this.originalFileExisted = originalFileExisted;
        }

        private void restore() throws IOException {
            if (originalFileExisted) {
                Files.write(propertiesPath, originalBytes, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            } else {
                Files.deleteIfExists(propertiesPath);
            }
        }
    }

    private static final Object HOSTER_MOTD_TRANSFER_LOCK = new Object();
    private static final String HOSTER_MOTD_LINE_PREFIX = "Currently hosted by: ";
    private static TemporaryHosterMotdOverride activeHosterMotdOverride;

    private HostMotd() {}

    public static <T, E extends Exception> T withTransferLock(TransferSupplier<T, E> action) throws E {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            return action.get();
        }
    }

    public static boolean withSafeTransferLock(Path rootDir, String operation, TransferSupplier<Boolean, RuntimeException> action) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (!ensureHosterMotdSafeForTransfer(rootDir, operation)) {
                return false;
            }
            return Boolean.TRUE.equals(action.get());
        }
    }

    public static <E extends Exception> boolean withSafeTransferLock(Path rootDir, String operation, TransferAction<E> action) throws E {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (!ensureHosterMotdSafeForTransfer(rootDir, operation)) {
                return false;
            }
            action.run();
            return true;
        }
    }

    public static void applyHosterMotd(Path rootDir, String host) throws IOException {
        if (rootDir == null) throw new IOException("Cannot set hoster MOTD without a workspace directory.");
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (activeHosterMotdOverride != null) {
                throw new IOException("A temporary hoster MOTD override is already active.");
            }
            recoverStaleHosterMotd(rootDir);
            Path propertiesPath = rootDir.resolve("server.properties").toAbsolutePath().normalize();
            boolean existed = Files.exists(propertiesPath);
            byte[] originalBytes = existed ? Files.readAllBytes(propertiesPath) : new byte[0];
            Properties properties = loadServerProperties(propertiesPath);
            String originalMotd = properties.getProperty("motd", "A Minecraft Server");
            String displayHost = host != null ? host.trim() : "";
            if (displayHost.isEmpty()) displayHost = ClusterUtils.getHostName();
            displayHost = displayHost == null ? "" : displayHost.replaceAll("\\p{Cntrl}", "").trim();
            if (displayHost.isEmpty()) displayHost = "UnknownHost";

            properties.setProperty("motd", originalMotd + "\n" + HOSTER_MOTD_LINE_PREFIX + displayHost);
            TemporaryHosterMotdOverride override =
                    new TemporaryHosterMotdOverride(propertiesPath, originalBytes, existed);
            activeHosterMotdOverride = override;
            try {
                writeServerProperties(propertiesPath, properties);
            } catch (IOException e) {
                try {
                    override.restore();
                    activeHosterMotdOverride = null;
                } catch (IOException restoreError) {
                    e.addSuppressed(restoreError);
                }
                throw e;
            }
        }
    }

    public static void restoreHosterMotdAfterServerReady(Path rootDir) throws IOException {
        restoreHosterMotd(rootDir);
    }

    public static void restoreHosterMotdAfterServerExit(Path rootDir) throws IOException {
        restoreHosterMotd(rootDir);
    }

    private static void restoreHosterMotd(Path rootDir) throws IOException {
        if (rootDir == null) return;
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (activeHosterMotdOverride != null) {
                if (!activeHosterMotdOverride.propertiesPath.equals(
                        rootDir.resolve("server.properties").toAbsolutePath().normalize())) {
                    throw new IOException("A temporary hoster MOTD override belongs to a different workspace.");
                }
                activeHosterMotdOverride.restore();
                activeHosterMotdOverride = null;
            } else {
                recoverStaleHosterMotd(rootDir);
            }
        }
    }

    public static boolean ensureHosterMotdSafeForTransfer(Path rootDir, String operation) {
        synchronized (HOSTER_MOTD_TRANSFER_LOCK) {
            if (activeHosterMotdOverride != null) {
                System.err.println("[HOSTER MOTD GUARD] Refusing " + operation
                        + " while the temporary local hoster MOTD is active.");
                return false;
            }
            try {
                recoverStaleHosterMotd(rootDir);
                return true;
            } catch (IOException e) {
                System.err.println("[HOSTER MOTD GUARD] Refusing " + operation
                        + " because the local MOTD could not be restored: " + e.getMessage());
                return false;
            }
        }
    }

    public static Properties loadServerProperties(Path propertiesPath) throws IOException {
        Properties properties = new Properties();
        if (Files.exists(propertiesPath)) {
            try (Reader reader = Files.newBufferedReader(propertiesPath, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        }
        return properties;
    }

    private static void writeServerProperties(Path propertiesPath, Properties properties) throws IOException {
        StringWriter writer = new StringWriter();
        properties.store(writer, null);
        Files.writeString(propertiesPath, writer.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    public static void recoverStaleHosterMotd(Path rootDir) throws IOException {
        if (rootDir == null) return;
        Path propertiesPath = rootDir.resolve("server.properties");
        if (!Files.exists(propertiesPath)) return;
        Properties properties = loadServerProperties(propertiesPath);
        String motd = properties.getProperty("motd");
        if (motd == null || motd.isEmpty()) return;

        String[] lines = motd.split("\n", -1);
        List<String> cleanedLines = new ArrayList<>();
        boolean removed = false;
        for (int i = 0; i < lines.length; i++) {
            if (i > 0 && lines[i].startsWith(HOSTER_MOTD_LINE_PREFIX)) {
                removed = true;
                continue;
            }
            cleanedLines.add(lines[i]);
        }
        if (removed) {
            properties.setProperty("motd", String.join("\n", cleanedLines));
            writeServerProperties(propertiesPath, properties);
            System.out.println("[HOSTER MOTD] Removed a leftover local hoster line.");
        }
    }
}
