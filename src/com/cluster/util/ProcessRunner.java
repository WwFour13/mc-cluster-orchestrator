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

/** Executes tracked external tool commands (rclone, playit) with timeout and teardown support. */
public final class ProcessRunner {

    public static final ConcurrentHashMap<String, String> RCLONE_ENV = new ConcurrentHashMap<>();
    private static final Set<Process> activeRcloneProcesses = ConcurrentHashMap.newKeySet();

    private ProcessRunner() {}

    public static void killTrackedProcesses() {
        for (Process rcloneProcess : activeRcloneProcesses) {
            if (rcloneProcess.isAlive()) {
                try {
                    rcloneProcess.destroyForcibly();
                } catch (Exception ignored) {}
            }
        }
    }

    public static CommandResult runCommand(Path workingDir, String... command) {
        return runCommand(0, workingDir, command);
    }

    public static CommandResult runCommand(long timeoutSeconds, Path workingDir, String... command) {
        return executeProcess(timeoutSeconds, null, false, workingDir, command);
    }

    public static CommandResult runCommandWithInput(String input, Path workingDir, String... command) {
        return runCommandWithInput(0, input, workingDir, command);
    }

    public static CommandResult runCommandWithInput(long timeoutSeconds, String input, Path workingDir, String... command) {
        return executeProcess(timeoutSeconds, input, true, workingDir, command);
    }

    private static CommandResult executeProcess(long timeoutSeconds, String input, boolean sendInput,
                                                Path workingDir, String... command) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDir != null) pb.directory(workingDir.toFile());
            if (!RCLONE_ENV.isEmpty()) {
                pb.environment().putAll(RCLONE_ENV);
            }
            p = pb.start();
            activeRcloneProcesses.add(p);
            final Process trackedProcess = p;
            if (sendInput && input != null) {
                try (OutputStream os = p.getOutputStream()) {
                    os.write(input.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            }
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            Thread outThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stdout.append(l).append("\n");
                } catch (IOException ignored) {}
            });
            Thread errThread = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(trackedProcess.getErrorStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) stderr.append(l).append("\n");
                } catch (IOException ignored) {}
            });
            outThread.start();
            errThread.start();
            if (timeoutSeconds > 0) {
                boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    outThread.interrupt();
                    errThread.interrupt();
                    return new CommandResult(-1, stdout.toString().trim(), "Command timed out after " + timeoutSeconds + "s");
                }
            } else {
                p.waitFor();
            }
            outThread.join(3000);
            errThread.join(3000);
            return new CommandResult(p.exitValue(), stdout.toString().trim(), stderr.toString().trim());
        } catch (Exception e) {
            return new CommandResult(-1, "", e.getMessage());
        } finally {
            if (p != null) {
                activeRcloneProcesses.remove(p);
            }
        }
    }
}
