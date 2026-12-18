using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Security.Cryptography;
using System.Text;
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
                        string javawBin = "javaw.exe";
                        if (!string.IsNullOrEmpty(javaExe) && javaExe.EndsWith("java.exe", StringComparison.OrdinalIgnoreCase))
                        {
                            string candidate = javaExe.Substring(0, javaExe.Length - 8) + "javaw.exe";
                            if (File.Exists(candidate)) javawBin = candidate;
                        }
                        ProcessStartInfo psi = new ProcessStartInfo
                        {
                            FileName = javawBin,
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
                Action showErr = () => MessageBox.Show(this, "Installation failed:\n" + displayEx.Message, "Setup Error", MessageBoxButtons.OK, MessageBoxIcon.Error);
                if (this.InvokeRequired) this.Invoke(showErr);
                else showErr();
                Action reenable = () =>
                {
                    installBtn.Enabled = true;
                    browseBtn.Enabled = true;
                    pathBox.Enabled = true;
                };
                if (this.InvokeRequired) this.Invoke(reenable);
                else reenable();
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

            string bestPath = pathVersion > 0 ? "java" : null;
            string javaHome = Environment.GetEnvironmentVariable("JAVA_HOME");
            if (!string.IsNullOrEmpty(javaHome))
            {
                string homeJava = Path.Combine(javaHome, "bin", "java.exe");
                if (File.Exists(homeJava))
                {
                    int ver = GetJavaMajorVersion(homeJava);
                    if (ver >= 25)
                    {
                        highestVersion = ver;
                        return homeJava;
                    }
                    if (ver > highestVersion)
                    {
                        highestVersion = ver;
                        bestPath = homeJava;
                    }
                }
            }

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
                            int parsedVer;
                            if (parts[0] == "1" && parts.Length > 1 && int.TryParse(parts[1], out parsedVer)) return parsedVer;
                            if (int.TryParse(parts[0], out parsedVer)) return parsedVer;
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
                UpdateStatus("[3/5] Copying files from local package...", 60);
                CopyDirectoryRecursive(currentDir, targetDirectory);
                return;
            }

            // Local Mode 2: If installer is adjacent to a locally built portable release ZIP (e.g. out\release\), extract it cleanly
            if (File.Exists(localZip))
            {
                UpdateStatus("[3/5] Extracting local release package...", 70);
                ExtractZipWithOverwrite(localZip, targetDirectory);
                return;
            }

            // Standalone Mode: Fetch from GitHub Releases
            UpdateStatus("[3/5] Downloading latest release from GitHub...", 55);
            string tempZip = Path.Combine(Path.GetTempPath(), "cohost-windows-" + Guid.NewGuid().ToString().Substring(0, 8) + ".zip");

            try
            {
                string expectedSha256;
                string downloadUrl = ResolveGitHubReleaseAssetUrl(out expectedSha256);
                using (WebClient wc = new WebClient())
                {
                    wc.Headers.Add("User-Agent", "MC-Cluster-Installer");
                    wc.DownloadProgressChanged += (s, e) =>
                    {
                        int mappedProgress = 55 + (int)(e.ProgressPercentage * 0.25);
                        UpdateStatus(string.Format("[3/5] Downloading platform assets ({0}%)...", e.ProgressPercentage), mappedProgress);
                    };
                    wc.DownloadFileTaskAsync(new Uri(downloadUrl), tempZip).Wait();
                }

                if (!string.IsNullOrEmpty(expectedSha256))
                {
                    string actualSha256 = ComputeFileSha256Hex(tempZip);
                    if (!string.Equals(expectedSha256, actualSha256, StringComparison.OrdinalIgnoreCase))
                    {
                        throw new InvalidOperationException("Downloaded installer package failed SHA-256 verification.");
                    }
                }

                UpdateStatus("[3/5] Extracting platform assets...", 80);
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

        private string ComputeFileSha256Hex(string filePath)
        {
            using (FileStream fs = File.OpenRead(filePath))
            using (SHA256 sha = SHA256.Create())
            {
                byte[] hash = sha.ComputeHash(fs);
                StringBuilder sb = new StringBuilder(hash.Length * 2);
                foreach (byte b in hash)
                {
                    sb.Append(b.ToString("x2"));
                }
                return sb.ToString();
            }
        }

        private void ExtractZipWithOverwrite(string zipPath, string destinationDir)
        {
            string extractTemp = Path.Combine(Path.GetTempPath(), "mc-extract-" + Guid.NewGuid().ToString("N").Substring(0, 8));
            Directory.CreateDirectory(extractTemp);
            try
            {
                string fullTempRoot = Path.GetFullPath(extractTemp);
                if (!fullTempRoot.EndsWith(Path.DirectorySeparatorChar.ToString()))
                {
                    fullTempRoot += Path.DirectorySeparatorChar;
                }
                using (ZipArchive archive = ZipFile.OpenRead(zipPath))
                {
                    foreach (ZipArchiveEntry entry in archive.Entries)
                    {
                        string relPath = entry.FullName.Replace('/', Path.DirectorySeparatorChar);
                        string destPath = Path.GetFullPath(Path.Combine(extractTemp, relPath));
                        if (!destPath.StartsWith(fullTempRoot, StringComparison.OrdinalIgnoreCase))
                        {
                            throw new IOException("Unsafe ZIP entry outside extraction root: " + entry.FullName);
                        }
                        if (string.IsNullOrEmpty(entry.Name))
                        {
                            Directory.CreateDirectory(destPath);
                        }
                        else
                        {
                            string parentDir = Path.GetDirectoryName(destPath);
                            if (!string.IsNullOrEmpty(parentDir))
                            {
                                Directory.CreateDirectory(parentDir);
                            }
                            entry.ExtractToFile(destPath, true);
                        }
                    }
                }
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

        private string ResolveGitHubReleaseAssetUrl(out string expectedSha256)
        {
            expectedSha256 = null;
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
                    MatchCollection assetMatches = Regex.Matches(json, "\\{[^{}]*\"browser_download_url\"\\s*:\\s*\"[^\"]+\"[^{}]*\\}");
                    string checksumUrl = null;
                    string foundUrl = null;
                    string foundName = null;
                    foreach (Match am in assetMatches)
                    {
                        string block = am.Value;
                        Match urlM = Regex.Match(block, "\"browser_download_url\"\\s*:\\s*\"(https://[^\"]+)\"");
                        if (!urlM.Success) continue;
                        string dl = urlM.Groups[1].Value;
                        if (dl.EndsWith("/SHA256SUMS.txt", StringComparison.OrdinalIgnoreCase))
                        {
                            checksumUrl = dl;
                            continue;
                        }
                        if (Regex.IsMatch(dl, "(?:cohost-windows|Minecraft-Cluster-Windows(?:-Portable)?)\\.zip$", RegexOptions.IgnoreCase))
                        {
                            foundUrl = dl;
                            foundName = Path.GetFileName(new Uri(dl).AbsolutePath);
                            Match digM = Regex.Match(block, "\"digest\"\\s*:\\s*\"sha256:([0-9a-fA-F]{64})\"");
                            if (digM.Success)
                            {
                                expectedSha256 = digM.Groups[1].Value.ToLowerInvariant();
                            }
                        }
                    }
                    if (!string.IsNullOrEmpty(foundUrl))
                    {
                        if (string.IsNullOrEmpty(expectedSha256) && !string.IsNullOrEmpty(checksumUrl) && !string.IsNullOrEmpty(foundName))
                        {
                            expectedSha256 = FetchSha256FromChecksums(checksumUrl, foundName);
                        }
                        return foundUrl;
                    }
                }
            }
            catch { }

            // Direct fallback URL
            return "https://github.com/" + GITHUB_REPO + "/releases/latest/download/Minecraft-Cluster-Windows-Portable.zip";
        }

        private string FetchSha256FromChecksums(string checksumsUrl, string assetName)
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(checksumsUrl);
                req.UserAgent = "MC-Cluster-Installer";
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream()))
                {
                    string line;
                    while ((line = sr.ReadLine()) != null)
                    {
                        string trimmed = line.Trim();
                        if (trimmed.Length == 0 || trimmed.StartsWith("#")) continue;
                        Match lm = Regex.Match(trimmed, "^([0-9a-fA-F]{64})\\s+\\*?(.+)$");
                        if (lm.Success)
                        {
                            string file = lm.Groups[2].Value.Trim();
                            if (string.Equals(file, assetName, StringComparison.OrdinalIgnoreCase)
                                || file.EndsWith("/" + assetName, StringComparison.OrdinalIgnoreCase))
                            {
                                return lm.Groups[1].Value.ToLowerInvariant();
                            }
                        }
                    }
                }
            }
            catch { }
            return null;
        }

        private void CreateShortcuts()
        {
            string desktopDir = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
            string startMenuDir = Environment.GetFolderPath(Environment.SpecialFolder.Programs);
            string targetExe = Path.Combine(targetDirectory, "MinecraftCluster.exe");
            string iconPath = Path.Combine(targetDirectory, "bin\\icon.ico");
            string finalTarget = File.Exists(targetExe) ? targetExe : Path.Combine(targetDirectory, "MinecraftCluster.jar");
            bool isExe = File.Exists(targetExe);

            string script = @"
$wsh = New-Object -ComObject WScript.Shell
$desktop = $env:MC_DESKTOP
$programs = $env:MC_PROGRAMS
$target = $env:MC_TARGET
$dir = $env:MC_DIR
$icon = $env:MC_ICON
$isExe = ($env:MC_IS_EXE -eq 'true')

# 1. Desktop
$s1 = $wsh.CreateShortcut((Join-Path $desktop 'Minecraft Cluster Server.lnk'))
if ($isExe) {
    $s1.TargetPath = $target
    $s1.Arguments = ''
    $s1.IconLocation = ""$target,0""
} else {
    $s1.TargetPath = 'javaw.exe'
    $s1.Arguments = '-jar ""' + $target + '""'
    if (Test-Path -LiteralPath $icon) { $s1.IconLocation = ""$icon,0"" }
}
$s1.WorkingDirectory = $dir
$s1.WindowStyle = 7
$s1.Description = 'Open Minecraft Cluster Orchestrator'
$s1.Save()

# 2. Start Menu
$s2 = $wsh.CreateShortcut((Join-Path $programs 'Minecraft Cluster Server.lnk'))
if ($isExe) {
    $s2.TargetPath = $target
    $s2.Arguments = ''
    $s2.IconLocation = ""$target,0""
} else {
    $s2.TargetPath = 'javaw.exe'
    $s2.Arguments = '-jar ""' + $target + '""'
    if (Test-Path -LiteralPath $icon) { $s2.IconLocation = ""$icon,0"" }
}
$s2.WorkingDirectory = $dir
$s2.WindowStyle = 7
$s2.Description = 'Open Minecraft Cluster Orchestrator'
$s2.Save()
";

            ProcessStartInfo psi = new ProcessStartInfo
            {
                FileName = "powershell.exe",
                Arguments = "-NoProfile -ExecutionPolicy Bypass -Command -",
                RedirectStandardInput = true,
                CreateNoWindow = true,
                UseShellExecute = false
            };
            psi.EnvironmentVariables["MC_DESKTOP"] = desktopDir;
            psi.EnvironmentVariables["MC_PROGRAMS"] = startMenuDir;
            psi.EnvironmentVariables["MC_TARGET"] = finalTarget;
            psi.EnvironmentVariables["MC_DIR"] = targetDirectory;
            psi.EnvironmentVariables["MC_ICON"] = iconPath;
            psi.EnvironmentVariables["MC_IS_EXE"] = isExe ? "true" : "false";
            using (Process p = Process.Start(psi))
            {
                if (p != null)
                {
                    p.StandardInput.Write(script);
                    p.StandardInput.Close();
                    p.WaitForExit(5000);
                }
            }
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
            if ((File.GetAttributes(source) & FileAttributes.ReparsePoint) != 0)
            {
                throw new IOException("Refusing to copy reparse/symlink directory: " + source);
            }
            foreach (string dir in Directory.GetDirectories(source, "*", SearchOption.AllDirectories))
            {
                if ((File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
                {
                    throw new IOException("Refusing to traverse reparse/symlink directory: " + dir);
                }
                string rel = dir.Substring(source.Length).TrimStart('\\');
                string destDir = Path.Combine(target, rel);
                if (Directory.Exists(destDir) && (File.GetAttributes(destDir) & FileAttributes.ReparsePoint) != 0)
                {
                    throw new IOException("Destination directory is a reparse/symlink point: " + destDir);
                }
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
