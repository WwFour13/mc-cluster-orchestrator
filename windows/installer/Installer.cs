using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace MinecraftClusterInstaller
{
    public class InstallerForm : Form
    {
        private Label titleLabel;
        private Label subtitleLabel;
        private Label statusLabel;
        private ProgressBar progressBar;
        private Label pathLabel;
        private TextBox pathBox;
        private Button browseBtn;
        private Button installBtn;
        private Button cancelBtn;

        private const string GITHUB_REPO = "WwFour13/mc-cluster-orchestrator";
        private string targetDirectory;

        [STAThread]
        public static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12 | (SecurityProtocolType)3072;
            Application.Run(new InstallerForm());
        }

        public InstallerForm()
        {
            InitializeComponent();
        }

        private void InitializeComponent()
        {
            this.Text = "Minecraft Cluster Server Setup";
            this.Size = new Size(580, 360);
            this.FormBorderStyle = FormBorderStyle.FixedDialog;
            this.MaximizeBox = false;
            this.StartPosition = FormStartPosition.CenterScreen;
            this.BackColor = Color.FromArgb(24, 24, 27);
            this.ForeColor = Color.FromArgb(244, 244, 245);
            this.Font = new Font("Segoe UI", 9F, FontStyle.Regular);

            // Default target directory: %LOCALAPPDATA%\MinecraftCluster
            string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            targetDirectory = Path.Combine(localAppData, "MinecraftCluster");

            // Header Title
            titleLabel = new Label
            {
                Text = "Minecraft Cluster Orchestrator",
                Font = new Font("Segoe UI", 16F, FontStyle.Bold),
                ForeColor = Color.FromArgb(16, 185, 129), // Emerald
                Location = new Point(24, 20),
                AutoSize = true
            };

            subtitleLabel = new Label
            {
                Text = "Distributed Peer-to-Peer Minecraft Server Platform",
                Font = new Font("Segoe UI", 10F, FontStyle.Regular),
                ForeColor = Color.FromArgb(161, 161, 170), // Muted
                Location = new Point(26, 52),
                AutoSize = true
            };

            // Path Selector
            pathLabel = new Label
            {
                Text = "Install Location:",
                Location = new Point(26, 95),
                AutoSize = true,
                ForeColor = Color.FromArgb(244, 244, 245)
            };

            pathBox = new TextBox
            {
                Text = targetDirectory,
                Location = new Point(28, 118),
                Size = new Size(410, 26),
                BackColor = Color.FromArgb(39, 39, 42),
                ForeColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle
            };

            browseBtn = new Button
            {
                Text = "Browse...",
                Location = new Point(448, 116),
                Size = new Size(92, 28),
                BackColor = Color.FromArgb(39, 39, 42),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat
            };
            browseBtn.FlatAppearance.BorderColor = Color.FromArgb(63, 63, 70);
            browseBtn.Click += BrowseBtn_Click;

            // Status Label
            statusLabel = new Label
            {
                Text = "Ready to install. Click 'Install' to begin.",
                Location = new Point(26, 175),
                Size = new Size(514, 38),
                ForeColor = Color.FromArgb(228, 228, 231)
            };

            // Progress Bar
            progressBar = new ProgressBar
            {
                Location = new Point(28, 220),
                Size = new Size(512, 22),
                Style = ProgressBarStyle.Continuous
            };

            // Buttons
            installBtn = new Button
            {
                Text = "Install & Launch",
                Location = new Point(300, 270),
                Size = new Size(130, 36),
                BackColor = Color.FromArgb(16, 185, 129),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat,
                Font = new Font("Segoe UI", 10F, FontStyle.Bold)
            };
            installBtn.FlatAppearance.BorderSize = 0;
            installBtn.Click += InstallBtn_Click;

            cancelBtn = new Button
            {
                Text = "Cancel",
                Location = new Point(442, 270),
                Size = new Size(98, 36),
                BackColor = Color.FromArgb(39, 39, 42),
                ForeColor = Color.FromArgb(161, 161, 170),
                FlatStyle = FlatStyle.Flat
            };
            cancelBtn.FlatAppearance.BorderColor = Color.FromArgb(63, 63, 70);
            cancelBtn.Click += (s, e) => this.Close();

            this.Controls.Add(titleLabel);
            this.Controls.Add(subtitleLabel);
            this.Controls.Add(pathLabel);
            this.Controls.Add(pathBox);
            this.Controls.Add(browseBtn);
            this.Controls.Add(statusLabel);
            this.Controls.Add(progressBar);
            this.Controls.Add(installBtn);
            this.Controls.Add(cancelBtn);
        }

        private void BrowseBtn_Click(object sender, EventArgs e)
        {
            using (FolderBrowserDialog fbd = new FolderBrowserDialog())
            {
                fbd.SelectedPath = pathBox.Text;
                if (fbd.ShowDialog() == DialogResult.OK)
                {
                    pathBox.Text = Path.Combine(fbd.SelectedPath, "MinecraftCluster");
                }
            }
        }

        private void InstallBtn_Click(object sender, EventArgs e)
        {
            installBtn.Enabled = false;
            browseBtn.Enabled = false;
            pathBox.Enabled = false;
            targetDirectory = pathBox.Text.Trim();

            Thread worker = new Thread(RunInstallation) { IsBackground = true };
            worker.Start();
        }

        private void UpdateStatus(string message, int progressPercent)
        {
            if (this.InvokeRequired)
            {
                this.Invoke(new Action(() => UpdateStatus(message, progressPercent)));
                return;
            }
            statusLabel.Text = message;
            if (progressPercent >= 0 && progressPercent <= 100)
            {
                progressBar.Value = progressPercent;
            }
        }

        private void RunInstallation()
        {
            try
            {
                // Step 1: Java 25 Check & Auto-Install
                UpdateStatus("[1/5] Verifying Java 25 runtime...", 15);
                string javaExe = EnsureJava25();

                // Step 2: Prepare Target Directory
                UpdateStatus("[2/5] Preparing installation directory...", 30);
                if (!Directory.Exists(targetDirectory))
                {
                    Directory.CreateDirectory(targetDirectory);
                }

                // Step 3: Deploy or Download Application Bundle
                UpdateStatus("[3/5] Deploying cluster platform assets...", 45);
                DeployApplicationBundle();

                // Step 4: Fetch Verified Third-Party Helpers (rclone & playit)
                UpdateStatus("[4/5] Fetching verified rclone & optional Playit binaries...", 78);
                string toolNotice = EnsureThirdPartyTools(javaExe);

                // Step 5: Register Desktop and Start Menu Shortcuts
                UpdateStatus("[5/5] Configuring Desktop and Windows Search shortcuts...", 92);
                CreateShortcuts();

                if (!string.IsNullOrWhiteSpace(toolNotice))
                {
                    this.Invoke(new Action(() => MessageBox.Show(this, toolNotice, "Playit Tunnel Not Installed",
                        MessageBoxButtons.OK, MessageBoxIcon.Warning)));
                }

                // Step 6: Launch Application
                UpdateStatus("Installation complete! Launching Minecraft Cluster...", 100);
                Thread.Sleep(1000);

                string launcherExe = Path.Combine(targetDirectory, "MinecraftCluster.exe");
                if (File.Exists(launcherExe))
                {
                    ProcessStartInfo psi = new ProcessStartInfo
                    {
                        FileName = launcherExe,
                        WorkingDirectory = targetDirectory,
                        UseShellExecute = true
                    };
                    Process.Start(psi);
                }
                else
                {
                    string jarPath = Path.Combine(targetDirectory, "MinecraftCluster.jar");
                    if (File.Exists(jarPath))
                    {
                        ProcessStartInfo psi = new ProcessStartInfo
                        {
                            FileName = "javaw.exe",
                            Arguments = "-jar \"" + jarPath + "\"",
                            WorkingDirectory = targetDirectory,
                            UseShellExecute = true
                        };
                        Process.Start(psi);
                    }
                }

                this.Invoke(new Action(() => this.Close()));
            }
            catch (Exception ex)
            {
                Exception displayEx = ex;
                if (displayEx is AggregateException && displayEx.InnerException != null)
                {
                    displayEx = displayEx.InnerException;
                }
                UpdateStatus("Error: " + displayEx.Message, 0);
                MessageBox.Show("Installation failed:\n" + displayEx.Message, "Setup Error", MessageBoxButtons.OK, MessageBoxIcon.Error);
                if (this.InvokeRequired)
                {
                    this.Invoke(new Action(() => { installBtn.Enabled = true; }));
                }
            }
        }

        private string EnsureJava25()
        {
            int javaMajor;
            string javaPath = ResolveJava25Executable(out javaMajor);
            if (javaMajor >= 25 && !string.IsNullOrEmpty(javaPath))
            {
                UpdateStatus("[1/5] Detected compatible Java " + javaMajor + " LTS.", 22);
                return javaPath;
            }

            UpdateStatus("[1/5] Java 25 not found (Detected " + (javaMajor > 0 ? javaMajor.ToString() : "none") + "). Installing Eclipse Adoptium Temurin 25 via winget...", 18);
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo
                {
                    FileName = "winget",
                    Arguments = "install EclipseAdoptium.Temurin.25.JDK -e --silent --accept-source-agreements --accept-package-agreements",
                    CreateNoWindow = true,
                    UseShellExecute = false
                };
                Process p = Process.Start(psi);
                if (p == null)
                {
                    throw new InvalidOperationException("Windows could not start winget.");
                }
                using (p)
                {
                    if (!p.WaitForExit(180000))
                    {
                        throw new TimeoutException("The Java 25 installation did not finish within three minutes.");
                    }
                    if (p.ExitCode != 0)
                    {
                        throw new InvalidOperationException("winget exited with code " + p.ExitCode + ".");
                    }
                }

                javaPath = ResolveJava25Executable(out javaMajor);
                if (javaMajor < 25 || string.IsNullOrEmpty(javaPath))
                {
                    throw new InvalidOperationException("winget completed, but Java 25 was not detected. Restart the installer after Java 25 is installed.");
                }
                UpdateStatus("[1/5] Detected compatible Java " + javaMajor + " LTS.", 25);
                return javaPath;
            }
            catch (Exception ex)
            {
                throw new InvalidOperationException(
                    "Java 25 could not be installed or verified. Install it manually from https://adoptium.net/temurin/releases/?version=25, then run setup again. " + ex.Message,
                    ex);
            }
        }

        private string EnsureThirdPartyTools(string javaExe)
        {
            string jarPath = Path.Combine(targetDirectory, "MinecraftCluster.jar");
            if (!File.Exists(jarPath))
            {
                throw new FileNotFoundException("MinecraftCluster.jar was not found after extracting the release package.", jarPath);
            }
            string legacyJarPath = Path.Combine(targetDirectory, "ServerLauncher.jar");
            if (File.Exists(legacyJarPath))
            {
                try { File.Delete(legacyJarPath); } catch { }
            }
            string javaCommand = string.IsNullOrEmpty(javaExe) ? "java" : javaExe;
            ProcessStartInfo psi = new ProcessStartInfo
            {
                FileName = javaCommand,
                Arguments = "-jar \"" + jarPath + "\" install-tools",
                WorkingDirectory = targetDirectory,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                CreateNoWindow = true,
                UseShellExecute = false
            };
            using (Process p = Process.Start(psi))
            {
                if (p == null)
                {
                    throw new InvalidOperationException("Could not start Java to download rclone and playit.");
                }
                Task<string> stdOutTask = p.StandardOutput.ReadToEndAsync();
                Task<string> stdErrTask = p.StandardError.ReadToEndAsync();
                if (!p.WaitForExit(180000))
                {
                    try { p.Kill(); } catch (InvalidOperationException) { }
                    p.WaitForExit();
                    throw new TimeoutException("Downloading rclone and playit timed out.");
                }
                string stdOut = stdOutTask.Result;
                string stdErr = stdErrTask.Result;
                if (p.ExitCode != 0)
                {
                    string detail = !string.IsNullOrEmpty(stdErr) ? stdErr.Trim() : stdOut.Trim();
                    throw new InvalidOperationException("Failed to fetch verified rclone/playit binaries (exit " + p.ExitCode + "): " + detail);
                }
                int noticeStart = stdOut.IndexOf("[Playit optional]", StringComparison.Ordinal);
                return noticeStart >= 0 ? stdOut.Substring(noticeStart).Trim() : null;
            }
        }

        private string ResolveJava25Executable(out int highestVersion)
        {
            int pathVersion = GetJavaMajorVersion("java");
            highestVersion = pathVersion;
            if (pathVersion >= 25) return "java";

            string[] commonRoots = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Eclipse Adoptium"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Eclipse Adoptium"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Java")
            };
            string bestPath = pathVersion > 0 ? "java" : null;
            foreach (string root in commonRoots)
            {
                if (!Directory.Exists(root)) continue;
                try
                {
                    foreach (string directory in Directory.GetDirectories(root))
                    {
                        string javaPath = Path.Combine(directory, "bin", "java.exe");
                        if (File.Exists(javaPath))
                        {
                            int ver = GetJavaMajorVersion(javaPath);
                            if (ver > highestVersion)
                            {
                                highestVersion = ver;
                                bestPath = javaPath;
                            }
                        }
                    }
                }
                catch (Exception)
                {
                    // Continue probing other known Java locations.
                }
            }
            return bestPath;
        }

        private int GetJavaMajorVersion(string javaCommand)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo
                {
                    FileName = javaCommand,
                    Arguments = "-version",
                    RedirectStandardError = true,
                    UseShellExecute = false,
                    CreateNoWindow = true
                };
                using (Process p = Process.Start(psi))
                {
                    if (p == null) return 0;
                    string output = p.StandardError.ReadToEnd();
                    p.WaitForExit(4000);

                    Match m = Regex.Match(output, "version \"([^\"]+)\"");
                    if (m.Success)
                    {
                        string ver = m.Groups[1].Value;
                        string[] parts = ver.Split('.');
                        if (parts.Length > 0)
                        {
                            if (parts[0] == "1" && parts.Length > 1) return int.Parse(parts[1]);
                            return int.Parse(parts[0]);
                        }
                    }
                }
            }
            catch (Exception) { }
            return 0;
        }

        private void DeployApplicationBundle()
        {
            string currentDir = AppDomain.CurrentDomain.BaseDirectory;
            string localJar = Path.Combine(currentDir, "MinecraftCluster.jar");
            string localExe = Path.Combine(currentDir, "MinecraftCluster.exe");
            string localZip = Path.Combine(currentDir, "Minecraft-Cluster-Windows-Portable.zip");

            // Local Mode 1: If installer is adjacent to MinecraftCluster.jar and MinecraftCluster.exe, copy local files directly
            if (File.Exists(localJar) && File.Exists(localExe))
            {
                UpdateStatus("[3/4] Copying files from local package...", 60);
                CopyDirectoryRecursive(currentDir, targetDirectory);
                return;
            }

            // Local Mode 2: If installer is adjacent to a locally built portable release ZIP (e.g. out\release\), extract it cleanly
            if (File.Exists(localZip))
            {
                UpdateStatus("[3/4] Extracting local release package...", 70);
                ExtractZipWithOverwrite(localZip, targetDirectory);
                return;
            }

            // Standalone Mode: Fetch from GitHub Releases
            UpdateStatus("[3/4] Downloading latest release from GitHub...", 55);
            string tempZip = Path.Combine(Path.GetTempPath(), "cohost-windows-" + Guid.NewGuid().ToString().Substring(0, 8) + ".zip");

            try
            {
                string downloadUrl = ResolveGitHubReleaseAssetUrl();
                using (WebClient wc = new WebClient())
                {
                    wc.Headers.Add("User-Agent", "MC-Cluster-Installer");
                    wc.DownloadProgressChanged += (s, e) =>
                    {
                        int mappedProgress = 55 + (int)(e.ProgressPercentage * 0.25);
                        UpdateStatus(string.Format("[3/4] Downloading platform assets ({0}%)...", e.ProgressPercentage), mappedProgress);
                    };
                    wc.DownloadFileTaskAsync(new Uri(downloadUrl), tempZip).Wait();
                }

                UpdateStatus("[3/4] Extracting platform assets...", 80);
                ExtractZipWithOverwrite(tempZip, targetDirectory);
            }
            finally
            {
                if (File.Exists(tempZip))
                {
                    try { File.Delete(tempZip); } catch { }
                }
            }
        }

        private void ExtractZipWithOverwrite(string zipPath, string destinationDir)
        {
            string extractTemp = Path.Combine(Path.GetTempPath(), "mc-extract-" + Guid.NewGuid().ToString("N").Substring(0, 8));
            Directory.CreateDirectory(extractTemp);
            try
            {
                ZipFile.ExtractToDirectory(zipPath, extractTemp);
                FlattenNestedFolder(extractTemp);
                CopyDirectoryRecursive(extractTemp, destinationDir);
            }
            finally
            {
                if (Directory.Exists(extractTemp))
                {
                    try { Directory.Delete(extractTemp, true); } catch { }
                }
            }
        }

        private string ResolveGitHubReleaseAssetUrl()
        {
            try
            {
                string apiUrl = "https://api.github.com/repos/" + GITHUB_REPO + "/releases/latest";
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(apiUrl);
                req.UserAgent = "MC-Cluster-Installer";
                req.Accept = "application/vnd.github.v3+json";

                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream()))
                {
                    string json = sr.ReadToEnd();
                    Match m = Regex.Match(json, "\"browser_download_url\":\\s*\"(https://[^\"]+(?:cohost-windows|Minecraft-Cluster-Windows(?:-Portable)?)\\.zip)\"");
                    if (m.Success)
                    {
                        return m.Groups[1].Value;
                    }
                }
            }
            catch { }

            // Direct fallback URL
            return "https://github.com/" + GITHUB_REPO + "/releases/latest/download/Minecraft-Cluster-Windows-Portable.zip";
        }

        private void CreateShortcuts()
        {
            string desktopDir = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
            string startMenuDir = Environment.GetFolderPath(Environment.SpecialFolder.Programs);
            string targetExe = Path.Combine(targetDirectory, "MinecraftCluster.exe");
            string iconPath = Path.Combine(targetDirectory, "bin\\icon.ico");
            string finalTarget = File.Exists(targetExe) ? targetExe : Path.Combine(targetDirectory, "MinecraftCluster.jar");
            bool isExe = File.Exists(targetExe);

            string script = string.Format(@"
$wsh = New-Object -ComObject WScript.Shell
$desktop = '{0}'
$programs = '{1}'
$target = '{2}'
$dir = '{3}'
$icon = '{4}'
$isExe = {5}

# 1. Desktop
$s1 = $wsh.CreateShortcut((Join-Path $desktop 'Minecraft Cluster Server.lnk'))
if ($isExe) {{
    $s1.TargetPath = $target
    $s1.Arguments = ''
    $s1.IconLocation = ""$target,0""
}} else {{
    $s1.TargetPath = 'javaw.exe'
    $s1.Arguments = '-jar ""' + $target + '""'
    if (Test-Path $icon) {{ $s1.IconLocation = ""$icon,0"" }}
}}
$s1.WorkingDirectory = $dir
$s1.WindowStyle = 7
$s1.Description = 'Open Minecraft Cluster Orchestrator'
$s1.Save()

# 2. Start Menu
$s2 = $wsh.CreateShortcut((Join-Path $programs 'Minecraft Cluster Server.lnk'))
if ($isExe) {{
    $s2.TargetPath = $target
    $s2.Arguments = ''
    $s2.IconLocation = ""$target,0""
}} else {{
    $s2.TargetPath = 'javaw.exe'
    $s2.Arguments = '-jar ""' + $target + '""'
    if (Test-Path $icon) {{ $s2.IconLocation = ""$icon,0"" }}
}}
$s2.WorkingDirectory = $dir
$s2.WindowStyle = 7
$s2.Description = 'Open Minecraft Cluster Orchestrator'
$s2.Save()
", desktopDir.Replace("'", "''"), startMenuDir.Replace("'", "''"), finalTarget.Replace("'", "''"), targetDirectory.Replace("'", "''"), iconPath.Replace("'", "''"), isExe ? "$true" : "$false");

            ProcessStartInfo psi = new ProcessStartInfo
            {
                FileName = "powershell.exe",
                Arguments = "-NoProfile -ExecutionPolicy Bypass -Command \"" + script.Replace("\"", "\\\"") + "\"",
                CreateNoWindow = true,
                UseShellExecute = false
            };
            Process p = Process.Start(psi);
            if (p != null) p.WaitForExit(5000);
        }

        private void FlattenNestedFolder(string targetDir)
        {
            try
            {
                string nested = Path.Combine(targetDir, "minecraft-server");
                if (Directory.Exists(nested))
                {
                    CopyDirectoryRecursive(nested, targetDir);
                    try { Directory.Delete(nested, true); } catch { }
                }
            }
            catch { }
        }

        private void CopyDirectoryRecursive(string source, string target)
        {
            foreach (string dir in Directory.GetDirectories(source, "*", SearchOption.AllDirectories))
            {
                string rel = dir.Substring(source.Length).TrimStart('\\');
                string destDir = Path.Combine(target, rel);
                if (!Directory.Exists(destDir)) Directory.CreateDirectory(destDir);
            }
            foreach (string file in Directory.GetFiles(source, "*", SearchOption.AllDirectories))
            {
                string name = Path.GetFileName(file);
                if (name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) && name.Contains("Setup")) continue;
                string rel = file.Substring(source.Length).TrimStart('\\');
                string destFile = Path.Combine(target, rel);
                File.Copy(file, destFile, true);
            }
        }
    }
}
