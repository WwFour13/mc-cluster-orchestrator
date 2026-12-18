using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Threading;
using System.Windows.Forms;

namespace MinecraftCluster
{
    internal static class Program
    {
        [DllImport("kernel32.dll")]
        private static extern bool AttachConsole(int dwProcessId);
        private const int ATTACH_PARENT_PROCESS = -1;

        [STAThread]
        private static int Main(string[] args)
        {
            string baseDir = AppDomain.CurrentDomain.BaseDirectory;
            Directory.SetCurrentDirectory(baseDir);

            // If command-line arguments are provided, attach to the caller's console
            if (args != null && args.Length > 0)
            {
                AttachConsole(ATTACH_PARENT_PROCESS);
            }

            while (true)
            {
                // 1. Apply pending runtime update if present
                ApplyPendingUpdate(baseDir);

                // 2. Locate MinecraftCluster.jar
                string jarPath = Path.Combine(baseDir, "MinecraftCluster.jar");
                if (!File.Exists(jarPath))
                {
                    MessageBox.Show(
                        "MinecraftCluster.jar was not found in:\n" + baseDir + "\n\n" +
                        "Please ensure all cluster files were extracted properly.",
                        "Minecraft Cluster Error",
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Error
                    );
                    return 1;
                }

                // 3. Locate Java runtime
                string javaBin = FindJavaExecutable(args != null && args.Length > 0);
                if (string.IsNullOrEmpty(javaBin))
                {
                    DialogResult res = MessageBox.Show(
                        "Java 21 or newer was not detected on your system.\n\n" +
                        "Java 25 is required for hosting PaperMC 26.3, and Java 21 or newer is required to run the launcher.\n\n" +
                        "Would you like to open the official Eclipse Adoptium Java 25 download page now?",
                        "Java Runtime Required",
                        MessageBoxButtons.YesNo,
                        MessageBoxIcon.Warning
                    );
                    if (res == DialogResult.Yes)
                    {
                        try
                        {
                            Process.Start("https://adoptium.net/temurin/releases/?version=25");
                        }
                        catch { }
                    }
                    return 1;
                }

                // 4. Construct process launch info
                ProcessStartInfo psi = new ProcessStartInfo
                {
                    FileName = javaBin,
                    WorkingDirectory = baseDir,
                    UseShellExecute = false
                };

                if (args != null && args.Length > 0)
                {
                    // CLI Mode: Attach to parent console and run with java.exe
                    string[] quotedArgs = new string[args.Length];
                    for (int i = 0; i < args.Length; i++)
                    {
                        quotedArgs[i] = QuoteProcessArgument(args[i]);
                    }
                    psi.Arguments = "-Dcluster.wrapper=true -jar \"" + jarPath + "\" " + string.Join(" ", quotedArgs);
                }
                else
                {
                    // GUI Mode: Run silently with javaw.exe
                    psi.Arguments = "-Dcluster.wrapper=true -jar \"" + jarPath + "\"";
                    psi.CreateNoWindow = true;
                    psi.WindowStyle = ProcessWindowStyle.Hidden;
                    psi.RedirectStandardError = true;
                }

                try
                {
                    using (Process proc = Process.Start(psi))
                    {
                        if (proc == null) return 1;

                        string stdErr = null;
                        if (psi.RedirectStandardError)
                        {
                            stdErr = proc.StandardError.ReadToEnd();
                        }

                        proc.WaitForExit();
                        int exitCode = proc.ExitCode;

                        // Exit Code 100 is the orchestrator's designated self-update trigger
                        if (exitCode == 100 || File.Exists(Path.Combine(baseDir, "MinecraftCluster.jar.update")))
                        {
                            Thread.Sleep(500); // Allow file handles to release
                            continue;          // Loop and apply the update
                        }

                        if (exitCode != 0 && !string.IsNullOrWhiteSpace(stdErr))
                        {
                            MessageBox.Show(
                                "Minecraft Cluster Orchestrator terminated unexpectedly:\n\n" + stdErr.Trim(),
                                "Launch Error",
                                MessageBoxButtons.OK,
                                MessageBoxIcon.Error
                            );
                        }

                        return exitCode;
                    }
                }
                catch (Exception ex)
                {
                    MessageBox.Show(
                        "Failed to launch Minecraft Cluster Orchestrator:\n" + ex.Message,
                        "Launch Error",
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Error
                    );
                    return 1;
                }
            }
        }

        private static string QuoteProcessArgument(string arg)
        {
            if (arg == null) return "\"\"";
            if (arg.Length > 0 && arg.IndexOfAny(new[] { ' ', '\t', '"', '\n', '\r' }) < 0)
            {
                return arg;
            }
            var sb = new System.Text.StringBuilder("\"");
            int backslashes = 0;
            foreach (char c in arg)
            {
                if (c == '\\')
                {
                    backslashes++;
                }
                else if (c == '"')
                {
                    sb.Append('\\', backslashes * 2 + 1);
                    sb.Append('"');
                    backslashes = 0;
                }
                else
                {
                    sb.Append('\\', backslashes);
                    sb.Append(c);
                    backslashes = 0;
                }
            }
            sb.Append('\\', backslashes * 2);
            sb.Append('"');
            return sb.ToString();
        }

        private static void ApplyPendingUpdate(string baseDir)
        {
            string updateJar = Path.Combine(baseDir, "MinecraftCluster.jar.update");
            string targetJar = Path.Combine(baseDir, "MinecraftCluster.jar");
            string backupJar = Path.Combine(baseDir, "MinecraftCluster.jar.bak");

            if (File.Exists(updateJar))
            {
                for (int attempt = 0; attempt < 5; attempt++)
                {
                    try
                    {
                        if (File.Exists(targetJar))
                        {
                            File.Replace(updateJar, targetJar, backupJar, true);
                            if (File.Exists(backupJar))
                            {
                                try { File.Delete(backupJar); } catch { }
                            }
                        }
                        else
                        {
                            File.Move(updateJar, targetJar);
                        }
                        break;
                    }
                    catch
                    {
                        try
                        {
                            if (!File.Exists(targetJar) && File.Exists(backupJar))
                            {
                                File.Move(backupJar, targetJar);
                            }
                        }
                        catch { }
                        Thread.Sleep(250);
                    }
                }
            }
        }

        private static string FindJavaExecutable(bool preferConsole)
        {
            string preferredName = preferConsole ? "java.exe" : "javaw.exe";
            string fallbackName = preferConsole ? "javaw.exe" : "java.exe";

            // Prefer Java 25+ across all locations so users with Java 21 earlier on PATH
            // boot directly under Java 25 once installed; fall back to 21+ otherwise.
            string java25 = FindJavaWithMinVersion(preferredName, fallbackName, 25);
            if (!string.IsNullOrEmpty(java25)) return java25;

            return FindJavaWithMinVersion(preferredName, fallbackName, 21);
        }

        private static string FindJavaWithMinVersion(string preferredName, string fallbackName, int minimumMajor)
        {
            string[] exeNames = new string[] { preferredName, fallbackName };

            // 1. Probe PATH
            string pathEnv = Environment.GetEnvironmentVariable("PATH");
            if (!string.IsNullOrEmpty(pathEnv))
            {
                string[] dirs = pathEnv.Split(Path.PathSeparator);
                foreach (string exeName in exeNames)
                {
                    foreach (string dir in dirs)
                    {
                        if (string.IsNullOrEmpty(dir)) continue;
                        try
                        {
                            string candidate = Path.Combine(dir.Trim(), exeName);
                            if (File.Exists(candidate) && IsJavaAtLeast(candidate, minimumMajor)) return candidate;
                        }
                        catch { }
                    }
                }
            }

            // 2. Probe JAVA_HOME
            string javaHome = Environment.GetEnvironmentVariable("JAVA_HOME");
            if (!string.IsNullOrEmpty(javaHome))
            {
                foreach (string exeName in exeNames)
                {
                    string candidate = Path.Combine(javaHome, "bin", exeName);
                    if (File.Exists(candidate) && IsJavaAtLeast(candidate, minimumMajor)) return candidate;
                }
            }

            // 3. Probe common Windows JDK/JRE install locations
            string[] commonRoots = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Eclipse Adoptium"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Eclipse Adoptium"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Java"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Microsoft")
            };

            foreach (string root in commonRoots)
            {
                if (!Directory.Exists(root)) continue;
                try
                {
                    foreach (string subDir in Directory.GetDirectories(root))
                    {
                        foreach (string exeName in exeNames)
                        {
                            string binPath = Path.Combine(subDir, "bin", exeName);
                            if (File.Exists(binPath) && IsJavaAtLeast(binPath, minimumMajor)) return binPath;
                        }
                    }
                }
                catch { }
            }

            return null;
        }

        private static bool IsJavaAtLeast(string javaPath, int minimumMajor)
        {
            try
            {
                string versionProbe = javaPath.EndsWith("javaw.exe", StringComparison.OrdinalIgnoreCase)
                    ? Path.Combine(Path.GetDirectoryName(javaPath), "java.exe")
                    : javaPath;
                ProcessStartInfo psi = new ProcessStartInfo
                {
                    FileName = versionProbe,
                    Arguments = "-version",
                    RedirectStandardError = true,
                    UseShellExecute = false,
                    CreateNoWindow = true
                };
                using (Process process = Process.Start(psi))
                {
                    if (process == null) return false;
                    string output = process.StandardError.ReadToEnd();
                    if (!process.WaitForExit(5000)) return false;

                    Match match = Regex.Match(output, "version\\s+\"?([0-9]+)");
                    return match.Success && int.Parse(match.Groups[1].Value) >= minimumMajor;
                }
            }
            catch
            {
                return false;
            }
        }
    }
}
