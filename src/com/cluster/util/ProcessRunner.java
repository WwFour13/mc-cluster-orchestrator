package com.cluster.util;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Executes tracked external tool commands (rclone, playit) with timeout and teardown support. */
public final class ProcessRunner {

    public static final ConcurrentHashMap<String, String> RCLONE_ENV = new ConcurrentHashMap<>();
    private static final Set<Process> activeRcloneProcesses = ConcurrentHashMap.newKeySet();

    private ProcessRunner() {}

    public static void killTrackedProcesses() {
        for (Process rcloneProcess : activeRcloneProcesses) {
            destroyProcessTree(rcloneProcess);
        }
    }

    public static void destroyProcessTree(Process p) {
        if (p == null) return;
        try {
            p.descendants().forEach(ph -> {
                try {
                    ph.destroyForcibly();
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        if (p.isAlive()) {
            try {
                p.destroyForcibly();
            } catch (Exception ignored) {}
        }
    }

    public static CommandResult runCommand(Path workingDir, String... command) {
        return runCommand(0, workingDir, command);
    }

    public static CommandResult runCommand(long timeoutSeconds, Path workingDir, String... command) {
        return executeProcess(timeoutSeconds, null, false, true, workingDir, null, command);
    }

    public static CommandResult runToolCommand(long timeoutSeconds, Path workingDir, String... command) {
        return executeProcess(timeoutSeconds, null, false, false, workingDir, null, command);
    }

    public static CommandResult runCommandWithInput(String input, Path workingDir, String... command) {
        return runCommandWithInput(0, input, workingDir, command);
    }

    public static CommandResult runCommandWithInput(long timeoutSeconds, String input, Path workingDir, String... command) {
        return executeProcess(timeoutSeconds, input, true, true, workingDir, null, command);
    }

    public static CommandResult runCancellableCommand(AtomicReference<Process> activeProcessRef, Path workingDir, String... command) {
        return executeProcess(0, null, false, true, workingDir, activeProcessRef, command);
    }

    private static boolean shouldInjectRcloneEnv(boolean inheritRcloneEnv, String... command) {
        if (!inheritRcloneEnv || RCLONE_ENV.isEmpty() || command == null || command.length == 0 || command[0] == null) {
            return false;
        }
        String exeName = command[0].toLowerCase(java.util.Locale.ROOT);
        return !exeName.contains("playit");
    }

    private static CommandResult executeProcess(long timeoutSeconds, String input, boolean sendInput,
                                                boolean inheritRcloneEnv, Path workingDir,
                                                AtomicReference<Process> activeProcessRef,
                                                String... command) {
        if (Thread.currentThread().isInterrupted()) {
            return new CommandResult(-1, "", "Command cancelled before execution");
        }
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDir != null) pb.directory(workingDir.toFile());
            if (shouldInjectRcloneEnv(inheritRcloneEnv, command)) {
                pb.environment().putAll(RCLONE_ENV);
            }
            p = pb.start();
            activeRcloneProcesses.add(p);
            if (activeProcessRef != null) {
                activeProcessRef.set(p);
            }
            final Process trackedProcess = p;
            StringBuffer stdout = new StringBuffer();
            StringBuffer stderr = new StringBuffer();
            Thread outThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stdout.append(l).append("\n");
                } catch (IOException ignored) {}
            }, "proc-stdout-drain");
            Thread errThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getErrorStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stderr.append(l).append("\n");
                } catch (IOException ignored) {}
            }, "proc-stderr-drain");
            outThread.setDaemon(true);
            errThread.setDaemon(true);
            outThread.start();
            errThread.start();
            if (sendInput && input != null) {
                try (OutputStream os = p.getOutputStream()) {
                    os.write(input.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            }
            try {
                if (timeoutSeconds > 0) {
                    boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
                    if (!finished) {
                        destroyProcessTree(p);
                        outThread.join(1000);
                        errThread.join(1000);
                        return new CommandResult(-1, stdout.toString().trim(), "Command timed out after " + timeoutSeconds + "s");
                    }
                } else {
                    p.waitFor();
                }
                outThread.join(3000);
                errThread.join(3000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                destroyProcessTree(p);
                try { outThread.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                try { errThread.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return new CommandResult(-1, stdout.toString().trim(), "Command interrupted/cancelled");
            }
            return new CommandResult(p.exitValue(), stdout.toString().trim(), stderr.toString().trim());
        } catch (Exception e) {
            if (p != null) {
                destroyProcessTree(p);
            }
            return new CommandResult(-1, "", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            if (p != null) {
                if (activeProcessRef != null) {
                    activeProcessRef.compareAndSet(p, null);
                }
                activeRcloneProcesses.remove(p);
            }
        }
    }
}
