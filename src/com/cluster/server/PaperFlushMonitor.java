package com.cluster.server;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Observes PaperMC console output lines for synchronous {@code save-all flush} completion or failure
 * across supported Minecraft/Paper versions ({@code 1.20.x} through {@code 26.x}) and captures a
 * confirmed completion timestamp only upon positive acknowledgment.
 */
public final class PaperFlushMonitor {

    public enum FlushOutcome {
        CONFIRMED,
        FAILED
    }

    public record FlushResult(boolean confirmed, Instant confirmedAt, String detail) {}

    public static final long DEFAULT_FLUSH_TIMEOUT_MS = 45_000L;

    private static final Map<Path, PaperFlushMonitor> ACTIVE_MONITORS = new ConcurrentHashMap<>();

    private final Object lock = new Object();
    private final AtomicBoolean serverReady = new AtomicBoolean(false);
    private final List<CompletableFuture<FlushOutcome>> pendingFlushes = new ArrayList<>();
    private final ThreadLocal<CompletableFuture<FlushOutcome>> currentFlush = new ThreadLocal<>();

    public static void registerForWorkspace(Path rootDir, PaperFlushMonitor monitor) {
        if (rootDir == null) return;
        Path norm = rootDir.toAbsolutePath().normalize();
        if (monitor == null) {
            ACTIVE_MONITORS.remove(norm);
        } else {
            ACTIVE_MONITORS.put(norm, monitor);
        }
    }

    public static PaperFlushMonitor getForWorkspace(Path rootDir) {
        if (rootDir == null) return null;
        return ACTIVE_MONITORS.get(rootDir.toAbsolutePath().normalize());
    }

    public static void clearForWorkspace(Path rootDir) {
        if (rootDir == null) return;
        ACTIVE_MONITORS.remove(rootDir.toAbsolutePath().normalize());
    }

    public void beginFlushAttempt() {
        CompletableFuture<FlushOutcome> future = new CompletableFuture<>();
        synchronized (lock) {
            pendingFlushes.add(future);
        }
        currentFlush.set(future);
    }

    public void clearPending() {
        CompletableFuture<FlushOutcome> mine = currentFlush.get();
        currentFlush.remove();
        if (mine != null) {
            synchronized (lock) {
                pendingFlushes.remove(mine);
            }
        }
    }

    public boolean isServerReady() {
        return serverReady.get();
    }

    public void observeConsoleLine(String rawLine) {
        if (rawLine == null || rawLine.isBlank()) return;
        String clean = PlayitService.stripAnsi(rawLine).trim();
        if (clean.isEmpty()) return;

        if (isServerReadyLine(clean)) {
            serverReady.set(true);
        }

        List<CompletableFuture<FlushOutcome>> snapshot;
        synchronized (lock) {
            if (pendingFlushes.isEmpty()) return;
            snapshot = new ArrayList<>(pendingFlushes);
        }

        if (isConfirmedSaveLine(clean)) {
            for (CompletableFuture<FlushOutcome> f : snapshot) {
                f.complete(FlushOutcome.CONFIRMED);
            }
        } else if (isFailedSaveLine(clean)) {
            for (CompletableFuture<FlushOutcome> f : snapshot) {
                f.complete(FlushOutcome.FAILED);
            }
        }
    }

    public static boolean isServerReadyLine(String cleanLine) {
        if (cleanLine == null || cleanLine.isEmpty()) return false;
        if (cleanLine.contains("<")) return false;
        return cleanLine.contains("Done (") && cleanLine.contains("For help, type");
    }

    public static boolean isConfirmedSaveLine(String cleanLine) {
        if (cleanLine == null || cleanLine.isEmpty()) return false;
        // Guard against player chat spoofing (e.g., "<Player> Saved the game")
        if (cleanLine.contains("<")) return false;
        return cleanLine.endsWith("]: Saved the game")
                || cleanLine.endsWith("]: Saved the world")
                || cleanLine.endsWith("]: System chat: Saved the game")
                || cleanLine.endsWith("]: System chat: Saved the world")
                || cleanLine.equals("Saved the game")
                || cleanLine.equals("Saved the world")
                || cleanLine.equals("System chat: Saved the game")
                || cleanLine.equals("System chat: Saved the world");
    }

    public static boolean isFailedSaveLine(String cleanLine) {
        if (cleanLine == null || cleanLine.isEmpty()) return false;
        if (cleanLine.contains("<")) return false;
        return cleanLine.contains("Unable to save the game")
                || cleanLine.contains("Saving failed")
                || cleanLine.contains("Failed to save")
                || cleanLine.contains("Unknown or incomplete command")
                || cleanLine.contains("Command exception: /save-all")
                || cleanLine.endsWith("]: System chat: An unexpected error occurred while trying to execute that command")
                || cleanLine.endsWith("]: An unexpected error occurred while trying to execute that command")
                || cleanLine.equals("An unexpected error occurred while trying to execute that command");
    }

    public FlushResult awaitCompletion(long timeoutMs) {
        CompletableFuture<FlushOutcome> future = currentFlush.get();
        synchronized (lock) {
            if (future == null && !pendingFlushes.isEmpty()) {
                future = pendingFlushes.get(pendingFlushes.size() - 1);
            }
        }
        if (future == null) {
            currentFlush.remove();
            return new FlushResult(false, null, "No active flush monitor attempt");
        }
        try {
            FlushOutcome outcome = future.get(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            if (outcome == FlushOutcome.CONFIRMED) {
                return new FlushResult(true, Instant.now(), "Confirmed PaperMC save-all flush completion");
            }
            return new FlushResult(false, null, "PaperMC reported save-all flush failure");
        } catch (TimeoutException te) {
            return new FlushResult(false, null, "Timed out after " + timeoutMs + "ms waiting for save-all flush acknowledgment");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new FlushResult(false, null, "Interrupted while waiting for save-all flush acknowledgment");
        } catch (ExecutionException ee) {
            return new FlushResult(false, null, "Flush monitor error: " + ee.getMessage());
        } finally {
            currentFlush.remove();
            synchronized (lock) {
                pendingFlushes.remove(future);
            }
        }
    }
}
