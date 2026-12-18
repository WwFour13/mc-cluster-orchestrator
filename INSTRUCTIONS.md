# Minecraft Cluster Orchestrator: Setup & Running Instructions

This guide provides step-by-step instructions for **Co-Hosts (Friends)** joining an existing cluster and **Administrators** setting up a brand-new cluster from scratch.

For architectural capabilities, concurrency models, and technical specifications, see [README.md](README.md).

---

## Table of Contents
1. [For Co-Hosts & Friends (Quick Start)](#1-for-co-hosts--friends-quick-start)
   * [Method A: Joining via Invite Key (mc-cluster://...)](#method-a-joining-via-invite-key-mc-cluster)
   * [Method B: Joining via Zero-Egress Starter Pack (.zip)](#method-b-joining-via-zero-egress-starter-pack-zip)
2. [For Cluster Administrators (Initial Setup)](#2-for-cluster-administrators-initial-setup)
   * [Step 1: Set Up Free Backblaze B2 Storage](#step-1-set-up-free-backblaze-b2-storage)
   * [Step 2: Run the Admin Setup Wizard](#step-2-run-the-admin-setup-wizard)
   * [Step 3: Generate & Share Invite Keys](#step-3-generate--share-invite-keys)
3. [Operational Runbook (Daily Management)](#3-operational-runbook-daily-management)
   * [Distributing Plugins, Configs & Engine Updates](#distributing-plugins-configs--engine-updates)
   * [Ordering a Graceful Remote Stop](#ordering-a-graceful-remote-stop)
   * [Releasing a Stuck Cloud Lock (Force Unlock) & Offline Recovery](#releasing-a-stuck-cloud-lock-force-unlock--offline-recovery)
   * [Purging Dead Chunk Revisions (Freeing Storage)](#purging-dead-chunk-revisions-freeing-storage)
   * [Packaging a Zero-Egress Starter Pack](#packaging-a-zero-egress-starter-pack)
4. [Command-Line & Headless Reference](#4-command-line--headless-reference)

---

## 1. For Co-Hosts & Friends (Quick Start)

Co-hosts do **not** need a Backblaze account, do **not** configure port forwarding, and do **not** touch raw JSON configuration files.

### Step 1: Install the Launcher
Download the installer for your operating system from [GitHub Releases](https://github.com/WwFour13/mc-cluster-orchestrator/releases/latest):

* **Windows**: Download and run `MinecraftClusterSetup.exe`.
  * *Features*: Automatically configures Java 25 LTS if missing, downloads SHA-256 verified `rclone`, attempts to download Playit, and creates Desktop and Start Menu shortcuts with the native cluster icon. If Playit is unavailable, setup continues and displays manual download instructions.
  * *Portable Alternative*: Download `Minecraft-Cluster-Windows-Portable.zip`, extract to any folder, and double-click `MinecraftCluster.exe` (first launch auto-fetches verified `rclone` and attempts to fetch Playit).
* **macOS**: Download and extract `Minecraft-Cluster-macOS.zip`, then run `Setup_Mac_App.command` to create the `Minecraft Cluster Server.app` on your Desktop.
* **Linux**: Open terminal and run the one-line bootstrap installer:
  ```bash
  curl -fsSL https://raw.githubusercontent.com/WwFour13/mc-cluster-orchestrator/master/install.sh | bash
  ```
  On apt-based systems, the installer configures the official Eclipse Temurin repository to install Java 25. Playit is optional; if its download fails, the installer prints the official release asset, destination path, and Linux executable-permission command. The official assets are also available from [Playit v0.15.26](https://github.com/playit-cloud/playit-agent/releases/tag/v0.15.26).

  For manual installation, place the matching Windows/Linux asset in the installed app's `bin` directory beside `MinecraftCluster.jar`, naming it `playit.exe` on Windows or `playit` on Linux. Linux users must run `chmod +x` on the binary. The installer prints the exact asset and path for the detected architecture.

---

### Method A: Joining via Invite Key (`mc-cluster://...`)
Use this method when your cluster admin sends you a cluster invite key string.

1. Launch **Minecraft Cluster Server** from your desktop or application menu.
2. On first launch (or after clicking **`+`**), click **Enter Invite Key (Cohost)**.
3. Paste the `mc-cluster://...` key provided by your admin into the token field.
4. Select a local folder on your computer where the Minecraft server files will be stored.
5. Click **Connect & Join Cluster**.
6. On the Dashboard, click **▶ START CLUSTER SERVER**. The orchestrator will download the world, acquire the cloud lease, and launch the server!

---

### Method B: Joining via Zero-Egress Starter Pack (`.zip`)
Use this method if your admin sent you a `YYYY-MM-DD-cohost-files-gen-#.zip` sync pack (e.g. over Discord, Google Drive, or USB drive). This onboards or updates you with **zero cloud bandwidth consumption**.

1. Launch **Minecraft Cluster Server**.
2. Click **Import Co-Host File (.zip)** (or **IMPORT COHOST FILES (.zip)** under **Cluster Admin**).
3. Browse and select the `YYYY-MM-DD-cohost-files-gen-#.zip` file provided by your admin.
4. Choose a cluster workspace (or opt to create a new cluster profile) and confirm the import.
5. Once extraction finishes, click **▶ START CLUSTER SERVER**. You are immediately synchronized and ready to host!

---

## 2. For Cluster Administrators (Initial Setup)

### Step 1: Set Up Free Backblaze B2 Storage
Backblaze B2 provides 10 GB of free cloud storage and 1 GB of daily free download bandwidth, making it ideal for hosting a shared Minecraft cluster with zero recurring costs.

1. Create a free account at [Backblaze B2](https://www.backblaze.com/b2/cloud-storage.html).
2. Go to **Buckets $\rightarrow$ Create a Bucket**:
   * **Bucket Unique Name**: Choose a unique identifier (e.g. `my-dorm-smp-cluster`).
   * **Files in Bucket are**: Select **Private**.
   * **Default Encryption**: Enabled (SSE-B2).
   * **Object Lock**: **Disabled**.
   * Click **Create a Bucket**.
3. **Configure Lifecycle Rules (Recommended)**:
   * In your new bucket's settings, click **Lifecycle Rules**.
   * Select **"Keep only the last version of the file"** (or custom rule: *Days from hiding to deleting = 1*).
   * *Why*: Minecraft autosaves write chunks frequently. This rule ensures older superseded revisions are cleaned up automatically.
4. **Generate Application Keys**:
   * Navigate to **Account $\rightarrow$ Application Keys $\rightarrow$ Add a New Application Key**.
   * **Key Name**: `mc-cluster-admin`
   * **Bucket**: Restrict access to your Minecraft bucket.
   * **Type of Access**: **Read and Write**.
   * Click **Create New Key**.
   * Copy and save your **`keyID`** and **`applicationKey`** (the application key is only shown once).

---

### Step 2: Run the Admin Setup Wizard
1. Launch **Minecraft Cluster Server** on your computer.
2. Click **Set Up Cluster (Admin)**.
3. Choose your installation method:
   * **Fresh Paper Server (Recommended)**: Let the orchestrator download, configure, and optimize the latest verified PaperMC Minecraft engine. Select your Minecraft version (e.g. 1.20.4). New setups write `white-list=false` and `enforce-whitelist=false` in `server.properties` by default so players can join immediately unless you choose to enable whitelisting.
   * **Adopt Existing Server**: Select an existing local Minecraft server folder on your PC. The orchestrator will verify `core.dat` and preserve your existing world, plugins, and configs.
   * *Note*: Each cluster keeps its own isolated `playit.toml` inside that cluster folder, and the orchestrator automatically provisions `plugins/ClusterGuard.jar` from GitHub Releases (or its local install fallback when offline) before launch.
4. Enter your **Bucket Name**, **Application Key ID**, and **Application Key**.
5. Click **Initialize Cluster**.

The orchestrator will connect to Backblaze, establish the cloud channel, and configure your local runtime.

---

### Step 3: Generate & Share Invite Keys
1. Open the **Cluster Admin** tab in the top navigation.
2. In the top card, click **[ COPY KEY ]** next to your cluster invite token (`mc-cluster://...`).
3. Send this key to your trusted friends/co-hosts.
4. When they paste this token into their launcher, their machine is configured automatically with zero manual setup.

---

## 3. Operational Runbook (Daily Management)

All day-to-day cluster operations can be performed directly from the **Cluster Admin** panel in the desktop GUI:

### Distributing Plugins, Configs & Engine Updates
Whenever you install new plugins (e.g. Dynmap, Essentials, DiscordSRV), tweak `server.properties`, modify Paper YAML files, or upgrade the orchestrator:

1. Open the **Cluster Admin** tab.
2. Click **`SYNC CONFIGS & PLUGINS`** (Blue Button).
3. Confirm the prompt.
4. **What Happens Behind the Scenes**:
   * Uploads all third-party `plugins/`, server configs, filter definitions, and custom non-Paper server binaries (`bin/core.dat` when `core_source != "paper"`) to `/dist` (orchestrator-managed `ClusterGuard.jar` is excluded from `/dist` and provisioned directly from GitHub Releases on launch and app updates).
   * Enforces `min_orchestrator_version` and pinned core metadata in cloud `manifest.json` (`MinecraftCluster.jar` launcher updates travel via GitHub Releases).
   * All co-hosts will automatically synchronize these files and verify their server core prior to their next boot!

---

### Ordering a Graceful Remote Stop
If another co-host is actively hosting the server and you need them to hand over control or perform maintenance:

1. In the **Cluster Admin** tab, click **`⛔ REQUEST REMOTE STOP`** (Red Button).
2. Enter an optional reason (e.g., *"Admin maintenance in 5 minutes"*).
3. The active host's server detects the signal on its next 60-second poll and cleanly:
   * Broadcast a 30-second countdown in-game to all online players.
   * Execute `save-all flush` to ensure zero lost progress.
   * Stop the Paper server process gracefully.
   * Sync the final world generation to Backblaze B2.
   * Release the distributed cloud lock.

---

### Releasing a Stuck Cloud Lock (Force Unlock) & Offline Recovery
If a co-host suffers a power blackout, blue screen of death, unexpected hard crash, or loses internet during shutdown:

1. **Offline / Outage Resilience**: An already-running host rides through temporary internet/B2 outages. If you stop while offline, your local progress stays safely marked unpushed in `.cluster_session` and your cloud lock remains held until you click **`PUSH & UNLOCK`** or **▶ `RESUME / PUSH LOCAL SAVE`** once B2 is reachable again.
2. **Persistent Locks (No Auto-Reclaim)**: Cloud locks never expire automatically on a timer. If a host crashed and left the cluster locked, confirm the previous host's PC/Playit process is completely closed, then go to **Cluster Admin** and click **`EMERGENCY FORCE UNLOCK`** (or **`unlock`** in CLI).
3. **Safety Preflight**: Force Unlock refuses to run if the server/Playit tunnel still responds to a live ping, and displays the lock holder's name and the age of the last confirmed cloud save (`manifest.json`) before asking you to confirm.
4. **Recovering a Force-Unlocked Host**: When the old host later restarts and sees its local save was superseded, it will either quarantine `world/` and pull the newer cloud world (**`Stash Local Save & Pull Cloud`**) or, if no other host advanced the cloud `(generation, incremental_gen)` tuple, allow resuming the local save under a newly acquired lock (**`Resume This Local Save`**).

---

### Purging Dead Chunk Revisions (Freeing Storage)
When Minecraft saves world chunks, older superseded chunk versions can accumulate on Backblaze B2 over weeks of continuous hosting:

1. In **Cluster Admin**, click **`🧹 CLEAN CLOUD STORAGE`** (Purple Button).
2. The orchestrator triggers an immediate B2 garbage collection sweep.
3. *Safety Guarantee*: Only hidden, superseded file revisions are purged. The current active world save, player inventories, and server binaries remain 100% untouched.

---

### Packaging a Zero-Egress Starter Pack
To onboard a new co-host with a large world without consuming Backblaze download quotas:

1. In **Cluster Admin**, look at the **CO-HOST SYNC PACK (ZERO CLOUD EGRESS)** card.
2. Click **`EXPORT COHOST FILES (.zip)`** (Green Button).
3. The orchestrator packages your local world save, third-party plugins, configurations, and per-cluster `playit.toml` (if present) into `YYYY-MM-DD-cohost-files-gen-#.zip` — omitting `config.json` secrets and release-managed `ClusterGuard.jar`.
4. Share this zip file with your new co-host via local network, USB, or Google Drive. They can import it via **Method B** above with zero cloud egress; `ClusterGuard.jar` is fetched automatically from GitHub Releases (or local app fallback) on first start.

---

## 4. Command-Line & Headless Reference

For advanced users, headless Linux VPS hosting, or automated CI/CD pipelines, `MinecraftCluster.jar` provides full command-line control:

| Command | Action |
| :--- | :--- |
| `java -jar MinecraftCluster.jar` | Launches the graphical desktop interface (GUI mode). |
| `java -jar MinecraftCluster.jar --cli` | Boots the server in headless CLI mode with console logging. |
| `java -jar MinecraftCluster.jar status` | Inspects live cloud lock, active host name, world generation number, and Anycast tunnel status. |
| `java -jar MinecraftCluster.jar pull` | Pulls the latest world generation from Backblaze B2 with anti-collision checks. |
| `java -jar MinecraftCluster.jar push` | Flushes local world saves, increments the generation counter, and syncs to B2. |
| `java -jar MinecraftCluster.jar publish-update` | Uploads third-party plugins, configs, and custom server cores (`core.dat`) to `/dist` and pins `min_orchestrator_version`. |
| `java -jar MinecraftCluster.jar publish-version-gate` | Updates `min_orchestrator_version` in cloud `manifest.json` without bumping world generation. |
| `java -jar MinecraftCluster.jar push-launcher` | Displays the GitHub Releases distribution channel URL for orchestrator upgrades. |
| `java -jar MinecraftCluster.jar install-tools` | Downloads and SHA-256 verifies missing `rclone` (`v1.75.2`) and attempts `playit` (`v0.15.26`) in `bin/`. Rclone failure stops setup; Playit failure is non-fatal and prints manual installation instructions. |
| `java -jar MinecraftCluster.jar cleanup` | Executes an immediate cloud storage sweep, purging dead historical chunk revisions. |
| `java -jar MinecraftCluster.jar unlock` | Releases stranded local and distributed cloud locks (preflight-guarded). |
| `java -jar MinecraftCluster.jar remote-stop [reason]` | Dispatches a remote stop signal to the active host. |
| `java -jar MinecraftCluster.jar export-starterpack [path]` | Exports an offline `YYYY-MM-DD-cohost-files-gen-#.zip` sync pack. |
| `java -jar MinecraftCluster.jar import-starterpack <zip> [dir]` | Imports an offline starter pack into a new cluster workspace. |

### Finding Orchestrator Runtime Logs

The orchestrator writes its infrastructure history centrally to `~/.minecraft-cluster/logs/cluster-orchestrator.log` (on Windows: `%USERPROFILE%\.minecraft-cluster\logs\cluster-orchestrator.log`), alongside `clusters.json`. It records launch requests and abort reasons, cluster switches, lock reads and decisions, exact escaped cloud lock payloads, candidate publication/quiescence/read-back, lock release verification, heartbeat checks, world pull/push results, incremental checkpoints, fail-stop reasons, and shutdown outcomes (each tagged with `cluster=<workspace>`). Minecraft/Paper server console output remains per-cluster in `<clusterRoot>/logs/latest.log`; these are separate files. The orchestrator log rotates at 2 MB and keeps four older files (`cluster-orchestrator.log.1` through `.4`).

When diagnosing a host that stopped unexpectedly or a launch blocked by an existing host, ask the host to send `cluster-orchestrator.log` (or click **Open Logs** in Cluster Admin) and any rotated copies from `~/.minecraft-cluster/logs/`, plus `<clusterRoot>/logs/latest.log` if Paper itself failed. Lock diagnostics include the full cloud lock payload (including host names and lock IDs), so share logs privately and review/redact them before posting publicly.

---

## Need Further Help?
* **Bug Reports & Issues**: [GitHub Issues](https://github.com/WwFour13/mc-cluster-orchestrator/issues)
* **Architecture & Theory**: See [README.md](README.md)
