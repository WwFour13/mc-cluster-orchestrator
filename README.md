# Minecraft Cluster Orchestrator (v2.2.0)

[![Version](https://img.shields.io/badge/Version-v2.2.0-emerald.svg)](https://github.com/WwFour13/mc-cluster-orchestrator/releases)
[![Compiler](https://img.shields.io/badge/Build-Java%2021%20Zero--Deps%20Core-blue.svg)](pom.xml)
[![Runtime](https://img.shields.io/badge/Server%20Runtime-Java%2025%20LTS-blue.svg)](https://adoptium.net/temurin/releases/?version=25)
[![Tests](https://img.shields.io/badge/Test%20Suites-25%2F25%20Offline%20Pass-brightgreen.svg)](tests/run_tests.bat)
[![Storage](https://img.shields.io/badge/Backend-Backblaze%20B2%20Free%20Tier-purple.svg)]()
[![Tunnel](https://img.shields.io/badge/Network-Playit.gg%20Anycast%20L4-red.svg)]()
[![License](https://img.shields.io/badge/License-MIT-lightgrey.svg)](LICENSE)

A **decentralized, fail-closed peer orchestration engine** for co-hosting stateful Minecraft Paper servers across friends' Windows, macOS, and Linux machines — engineered to run at **$0/month with zero credit card requirements**, **zero router port-forwarding or player VPNs**, and **fail-closed lease guards that narrow split-brain races** over commodity object storage (`Backblaze B2`, with residual no-CAS race boundaries documented below) and Anycast L4 tunneling (`Playit.gg`).

> **Documentation**: For setup and operator runbooks see [**INSTRUCTIONS.md**](INSTRUCTIONS.md). For the finite strict-inclusion file inventory across workspaces, Backblaze B2, Co-Host Sync ZIPs, and Releases see [**STRUCTURE.md**](STRUCTURE.md).
>
> **License & Binary Distribution Transparency**: Both the Git repository and GitHub Release ZIPs contain **zero third-party binaries** ([LICENSE](LICENSE), [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md), templates, and first-party binaries/scripts only). Helper executables (`rclone` `v1.75.2` and `playit` `v0.15.26` on Windows/Linux) and **PaperMC (`core.dat`)** are fetched dynamically with fail-closed SHA-256 verification during installation / first run rather than bundled inside Release archives. Rclone is required for cloud hosting; Playit is optional, and setup provides official download and placement instructions if its tunnel binary is unavailable.

---

## Core Mission & Architectural Philosophy

Community multiplayer servers traditionally force a compromise: pay monthly VPS hosting fees, or leave one member's desktop running continuously. **Minecraft Cluster Orchestrator** removes both bottlenecks by turning trusted friends' PCs into a single-writer, fault-tolerant hosting cluster anchored on Backblaze B2's free tier (10 GB storage, 1 GB/day egress, 2,500 daily Class B/C transactions) and Playit.gg's free Anycast tunnel.

Designing reliable distributed state synchronization on Backblaze B2 presents hard systems constraints:
* **No Storage-Layer Compare-and-Swap (CAS)**: Backblaze B2's S3-compatible API does not support conditional writes (`If-Match` / `If-None-Match` headers) on `PutObject`.
* **Asymmetric Network & Quota Limits**: Free plans enforce a strict 1 GB/day download cap and 2,500 Class B/C request caps (resetting at 00:00 GMT). Naive polling (`404` `GET`s or unfiltered syncs) can lock a cluster out for 24 hours.
* **Non-Technical Operator Base**: Friends connecting as players or co-hosts must never manually edit JSON locks, manage SSH/VPN tunnels, or risk silently corrupting world chunks after a crash.

To solve these constraints without external cloud databases or third-party Java libraries, the orchestrator adheres to five core design principles:
1. **Fail-Closed by Default**: Any indeterminate state on lock acquisition, fresh start/resume, or Force Unlock preflight aborts safely rather than guessing; an already-running host treats transient network/quota outages as unverified ownership (pausing all cloud writes while keeping gameplay alive) and fail-stops immediately on definitive supersession or malformed lock payloads.
2. **Persistent Locks & Outage Resilience**: Hosting claims a non-expiring `cluster.lock` (`released: false`) rather than an auto-expiring lease, preventing split-brain after temporary outages while requiring guarded operator Force Unlock for truly crashed peers.
3. **Zero-Class-B Telemetry & Egress Discipline**: Runtime polling relies on direct TCP Minecraft Server List Ping (SLP) probes and cached Class-C (`lsf`) checks rather than cloud file reads, and Zero-Egress bypass checks the full `(generation, incremental_gen)` tuple.
4. **Defense-in-Depth Secret & Filesystem Isolation**: Credentials reside only in child-process environment maps (`RCLONE_ENV`) and hardcoded `--exclude` guards; archive extraction blocks Zip-Slip and NTFS junction traversal via `.toRealPath()`.
5. **100% Hermetic Offline Verification**: All distributed lock races, quota caps, stale-host fail-stops, recovery flows, core/tool/ClusterGuard SHA-256 sync, and leak checks execute deterministically in memory across **25 automated test suites** with zero external network calls.

---

## System Topology & Control Plane

```mermaid
flowchart TB
    subgraph Node["Peer Host Node (Windows / macOS / Linux)"]
        UI["ClusterGUI (Swing HUD)<br/>Live Radar, Cloud Cache, Control Deck"]
        Engine["MinecraftCluster.jar<br/>State Machine, Lease Loop, SLP Telemetry, MiniJson"]
        Guard["ClusterGuard.jar (Paper Plugin)<br/>Safe-Launch Gate & Restart Interception"]
        MC["PaperMC Engine (Java 25 LTS)<br/>server.properties + /world chunks"]
        Sidecar["Playit.gg Sidecar Daemon<br/>L4 Anycast Tunnel + Noise Filter"]

        UI <--> Engine
        Engine -->|Spawns & Stdin/Stdout| MC
        MC <--> Guard
        Engine -->|Lifecycle & Logs| Sidecar
    end

    subgraph Cloud["Backblaze B2 Object Store (Zero-CC Tier)"]
        Lock["cluster.lock<br/>Fenced Lease / Tombstone / Emergency Lock"]
        Manifest["manifest.json<br/>Authoritative Generation & Min Version"]
        World["/world<br/>Differential Region Chunks (.mca)"]
        Dist["/dist<br/>Plugins, Server Configs & Custom Core Fallback"]
        Signal["remote_stop.signal<br/>Coordinated Shutdown Broadcast"]
    end

    subgraph Network["Network & Players"]
        Tunnel["Playit.gg Anycast Edge"]
        Players["Minecraft Clients (Zero VPN)"]
        Players <--> Tunnel <--> Sidecar <--> MC
        Engine -. "Direct TCP SLP Ping (12s Telemetry / Pre-Boot Gate)" .-> Tunnel
    end

    Engine <-->|"rclone CLI + RCLONE_ENV Secrets"| Cloud
```

### Core Components (Zero Third-Party Runtime JARs)

| Component | Path | Responsibility |
| :--- | :--- | :--- |
| **Orchestrator Engine & CLI** | [LauncherApp.java](src/com/cluster/app/LauncherApp.java), [ServerStarter.java](src/com/cluster/app/ServerStarter.java), [ServerKiller.java](src/com/cluster/app/ServerKiller.java) | Application entry/CLI router, single-session launch orchestration, fail-stop & cleanup teardown. |
| **Cloud Lock & Sync** | [CloudLockManager.java](src/com/cluster/cloud/lock/CloudLockManager.java), [CloudLockLease.java](src/com/cluster/cloud/lock/CloudLockLease.java), [CloudSyncService.java](src/com/cluster/cloud/sync/CloudSyncService.java), [EmergencyHosting.java](src/com/cluster/cloud/lock/EmergencyHosting.java) | Distributed consensus, monotonic session leases, rclone sync orchestration, and persistent emergency reservations. |
| **Server Runtime & Tunnel** | [PaperDownloader.java](src/com/cluster/server/PaperDownloader.java), [ClusterGuardUpdater.java](src/com/cluster/server/ClusterGuardUpdater.java), [MinecraftServerPinger.java](src/com/cluster/server/MinecraftServerPinger.java), [PlayitService.java](src/com/cluster/server/PlayitService.java), [PlayitOutputFilter.java](src/com/cluster/server/PlayitOutputFilter.java), [HostMotd.java](src/com/cluster/server/HostMotd.java) | PaperMC Fill v3 core pinning & `white-list=false` fresh defaults, GitHub Release `ClusterGuard.jar` provisioning/upgrades, TCP SLP telemetry ping engine, per-cluster Playit Anycast tunnel & noise filtering, and dynamic MOTD guard. |
| **Desktop Control Plane** | [ClusterGUI.java](src/com/cluster/ui/ClusterGUI.java) | Modular Swing HUD (`ui`, `ui/panel`, `ui/dialog`, `ui/component`), 5-milestone launch pipeline, 12s live player/latency radar, 60s cached cloud radar, emergency recovery banner, and interactive console. |
| **RFC 8259 JSON Engine** | [MiniJson.java](src/com/cluster/util/MiniJson.java) | Zero-dependency strict/lenient JSON parser enforcing exact type contracts (`getStrictInt()`, `getStrictLong()`, `getStrictBoolean()`). |
| **Paper Fail-Safe Plugin** | [ClusterGuard.java](cluster-guard/src/main/java/com/cluster/guard/ClusterGuard.java) | Enforces `-Dcluster.safe_launch=true` on server boot (`onLoad` -> `Bukkit.shutdown()`) and cancels uncoordinated `/restart`, `/reset`, `/reload`, `/rl` commands. |
| **Cluster Invite & Registry** | [ClusterToken.java](src/com/cluster/cluster/ClusterToken.java), [ClusterRegistry.java](src/com/cluster/cluster/ClusterRegistry.java), [StarterPackArchive.java](src/com/cluster/cluster/StarterPackArchive.java) | URL-safe Base64 `mc-cluster://...` invite tokens, `~/.minecraft-cluster/clusters.json` profile registry, and offline Co-Host Sync ZIP packaging. |
| **Updater & Tool Fetchers** | [GitHubUpdateChecker.java](src/com/cluster/util/GitHubUpdateChecker.java), [ToolDownloader.java](src/com/cluster/util/ToolDownloader.java) | Polls GitHub Releases SemVer tags and fetches pinned `rclone` / `playit` binaries with SHA-256 verification on installation/startup. |

---

## Distributed Consensus & Fault-Tolerance Architecture

### 1. Fenced Mutual Exclusion & Quiescence Protocol

Because Backblaze B2 lacks conditional `PutObject` atomics, `acquireCloudLock()` narrows concurrent claim races using UUID fencing tokens, a jittered distributed quiescence delay, and read-back verification:

```mermaid
sequenceDiagram
    autonumber
    participant A as Peer Host A
    participant B2 as Backblaze B2 (cluster.lock)
    participant B as Competing Peer B

    A->>B2: Class-C pre-check (rclone lsf cluster.lock)
    alt Active Lock (released=false) or Emergency Reservation
        A-->>A: Fail closed -> Abort launch (Direct to Force Unlock if orphaned)
    else Released Tombstone / 404 Missing
        Note over A: Generate candidate UUID (lock_id)
        A->>B2: rcat cluster.lock (candidate lock_id, released=false)
        Note over A: Observe randomized quiescence window (2500-3500ms)
        B->>B2: (Concurrent race) writes competing lock_id
        A->>B2: Authoritative Read-Back Verification (cat cluster.lock)
        A->>A: Parse strictly & check lock_id == candidate && host == ours
        Note over A: Mismatch detected -> Stand down cleanly
    end
```

* **Mandatory Schema Validation**: Lock verification parses payloads strictly via `MiniJson.parseObjectStrict()`. Empty payloads, unparseable JSON, missing keys (`released`, `host`, `timestamp`), string-typed booleans (`"false"`), or unowned empty hosts cause `isCloudLocked()` / `acquireCloudLock()` to **fail closed** (treat cluster as locked).
* **Residual Provider Race Transparency**: As explicitly documented in [CloudLockManager.java](src/com/cluster/cloud/lock/CloudLockManager.java), B2's lack of hardware CAS means two simultaneously starting nodes outside quiescence timing cannot achieve 100% linearizability at the storage layer alone; read-back narrows rather than mathematically closes an adversarial race.
* **Pre-Launch Lease Coverage**: `heartbeatScheduler` is initialized immediately after `acquireCloudLock()` succeeds—*before* Step 4 inbound world downloads—preventing slow world pulls from letting the lease lapse mid-startup.

---

### 2. Persistent Locks, Outage Resilience & Guarded Recovery

Active sessions hold a persistent `cluster.lock` (`released: false`) backed by unified `.cluster_session` dirty tracking rather than time-expiring leases:

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : Lock Verified (unpushed_changes = true before Paper boot)
    ACTIVE --> ACTIVE : Liveness Check Match -> Refresh Timestamp + Read-Back
    ACTIVE --> UNVERIFIED : Transient Network/Quota Error -> Keep Server Alive, Pause Cloud Writes
    UNVERIFIED --> ACTIVE : Connectivity Restored & Same lock_id Verified
    ACTIVE --> STOPPING : Normal User / Remote Stop
    STOPPING --> STOPPED : Push Verified -> Tombstone Released & Dirty State Cleared
    STOPPING --> DIRTY_HOLD : Offline/Quota Push Failure -> Keep Lock & Dirty .cluster_session

    ACTIVE --> SUPERSEDED : Force-Unlocked (released=true or Foreign lock_id) or Corrupt Lock
    UNVERIFIED --> SUPERSEDED : Force-Unlocked on Reconnect
    SUPERSEDED --> SUPERSEDED : Immediate Fail-Stop (Zero pushes, zero tombstones)
```

* **Outage Resilience for Running Hosts**: Transient read/write/quota errors during liveness checks (`renewHostingLease`) pause heartbeats and incremental pushes while letting Playit + PaperMC continue running seamlessly. When connectivity returns, normal **Stop** pushes and releases; an offline **Stop** retains `cluster.lock` and keeps `.cluster_session.unpushed_changes = true` so the dashboard offers **PUSH & UNLOCK** (`PUSH & RELEASE` / `STOP, PUSH & RELEASE` in Emergency Mode) or **`▶  RESUME / PUSH LOCAL SAVE`** / **`⚠  RECOVERY REQUIRED`** once B2 is reachable (normal sessions never resume without positive cloud verification).
* **Immediate Fail-Stop on Force Unlock**: If a liveness check or pre-upload check observes `released: true` or a foreign `lock_id` (or a missing/malformed lock payload), `.cluster_session` records `superseded_by_force_unlock = true` (preserving `unpushed_changes = true`), immediately calls `destroyForcibly()` on `activePlayitProcess`, sends `kick @a` + `stop` to PaperMC (escalating to `destroyForcibly()` after 15s), and blocks all further cloud writes or releases under the old lock ID.
* **Guarded Force Unlock & Recovery**: Force Unlock refuses execution if `pingMinecraftServer()` reports the server/Playit tunnel live, reads and validates both `cluster.lock` and `manifest.json` before displaying the last confirmed `last_save_timestamp` age and Zombie Playit warning, and revalidates both objects before writing a tombstone. On the next start of an unowned/superseded dirty host (including legacy `.lost_host_recovery.json`), Case C offers **`Resume This Local Save`** only after acquiring a fresh lock and verifying exact `(generation, incremental_gen)` equality with B2; otherwise **`Stash Local Save & Pull Cloud`** quarantines `world/` into `backups/recovery-world-*` before pulling cloud state.

---

### 3. Class-A Tombstone Release Protocol

Deleting `cluster.lock` would force polling clients into Backblaze Class B `404 Not Found` errors. Instead, clean shutdown overwrites `cluster.lock` with a tombstone payload:

```json
{"host":"","lock_id":"","released":true,"timestamp":"1970-01-01T00:00:00Z"}
```

Before writing a tombstone, `releaseCloudLock()` enforces:
1. Session is not marked `superseded_by_force_unlock` or `LOST`.
2. Remote lock still holds our matching `lock_id` (foreign locks are never released unless an operator invokes `forceReleaseCloudLock()`).
3. Emergency reservations require `allowEmergencyRelease` (granted only after a verified final push).
4. Post-write read-back verifies `released: true` with empty `host` and `lock_id`, returning `false` if a competing write interleaved.

---

### 4. Dual-Persistence Tuple Lineage & Conflict Guard

World versioning separates **public cluster state** from **private node ancestry**:

| File | Scope & Replication | Purpose |
| :--- | :--- | :--- |
| **`manifest.json`** | **Cloud & Local Synced** | Authoritative cluster state: `generation`, `incremental_gen`, `last_save_timestamp`, `last_host`, `timestamp`, `orchestrator_version`, `min_orchestrator_version`, plus core pinning (`core_source`, `mc_version`, `paper_build`, `core_sha256`). |
| **`.cluster_session`** | **Node-Private (Never Synced)** | Unified local state tracking `base_generation`, `base_incremental_gen`, `unpushed_changes`, `active_lock_id`, `dirty_since`, `superseded_by_force_unlock`, `emergency_mode`, `quota_reset_at`, `playit_pid`, and `playit_started_at` (migrating legacy `.emergency_host.json` and `.lost_host_recovery.json`). |

* **Conflict Guard**: Before `pushToB2()` uploads chunks, it verifies `min_orchestrator_version`, remote `active_lock_id` ownership, and `(generation, incremental_gen)` alignment. If local base is behind cloud, upload aborts immediately to prevent rolling back newer peer progress.
* **Confirmed-Flush Checkpoints & Honest Shutdown Timestamps**: `triggerIncrementalPush()` issues `save-off` + `save-all flush`, waits for Paper's `Saved the game` acknowledgment before capturing `last_save_timestamp`, resumes `save-on` in `finally`, uploads dimensions, re-verifies lock ownership, and bumps only `incremental_gen` in `manifest.json` + `.cluster_session.base_incremental_gen`. A normal shutdown also requests a flush and waits for confirmation before `stop`; if Paper does not confirm, the final push uses an offline-world timestamp instead of claiming a confirmed flush. Final `pushToB2()` advances `nextGen = max(cloudGen, localGen) + 1`, resets `incremental_gen = 0`, and clears `unpushed_changes` only after read-back verification. Zero-Egress bypass activates only when BOTH `generation` and `incremental_gen` match cleanly.
* **Safe Recovery Pulls & Admin Publishing**: `pull --force` can replace this machine's local world only while the cloud lock is verified free (or held by this process); it never overrides another active host. Recovery pulls stop for a fresh confirmation if the cloud save number changes after the initial check. Admin runtime/configuration publishing is blocked while the local hosting lock file exists, because publishing advances the shared world generation.
* **Playit Orphan Safety**: Before starting a tunnel, the launcher must identify any saved Playit process by PID, command, and matching OS start time. If that identity cannot be verified, it leaves the process untouched and blocks the new launch for manual resolution.
* **Mandatory Server Core Pinning & Forced Co-Host Sync (`ensureCoreBinarySynchronized`)**: Whenever `manifest.json` pins `core_sha256` / `mc_version` / `paper_build`, every launching node checks local `bin/core.dat` SHA-256 before booting Paper (even during zero-egress world bypasses). Missing or mismatched JARs are forcibly replaced atomically via PaperMC Fill v3 API (when `core_source == "paper"`, costing zero B2 bandwidth) or pulled/verified from `b2Target/dist/bin/core.dat` (for adopted/custom cores), failing closed if SHA-256 verification fails. Fresh Paper setups explicitly initialize `white-list=false` and `enforce-whitelist=false` in `server.properties` so friends can join without extra whitelist steps unless an admin enables them.
* **Release-Distributed Fail-Safe Plugin (`ClusterGuardUpdater`)**: `plugins/ClusterGuard.jar` is excluded from Backblaze B2 `/dist` (`admin-dist-filter.txt`) and Co-Host Sync ZIPs (`StarterPackArchive`), matching `MinecraftCluster.jar` delivery. On server start and orchestrator updates (including cross-cluster startup lag checks), `ClusterGuardUpdater` resolves `ClusterGuard.jar` from GitHub Releases—walking backward through prior non-draft releases if omitted from the target release—verifies `PK` archive headers and SHA-256 digests, writes `bin/.cluster_guard_state.json`, and updates every registered cluster workspace (`ClusterRegistry`), falling back to `<installDir>/plugins/ClusterGuard.jar` only when offline.

---

### 5. Persistent Emergency Offline Hosting Mode

When Backblaze B2's daily transaction/egress quota (`QUOTA_EXCEEDED`) blocks normal synchronization during shutdown recovery or startup, operators can enter **Persistent Emergency Mode**:

* **Verified Persistent Reservation (`acquireEmergencyCloudLock`)**: Before hosting locally, the node publishes and read-back-verifies `cluster.lock` with `"emergency": true`, `"quota_reset_at"` (next `00:00 GMT`), and sentinel timestamp `"9999-12-31T23:59:59Z"`.
* **No Heartbeats & Local-Only Saves**: Normal heartbeats, stop-signal polling, cloud pulls, and incremental autosaves are suppressed while emergency mode is active in `.cluster_session`.
* **Pre-Reset Restart Exception**: If an emergency host stops while B2 quota is still exhausted and `.cluster_session` holds the previously verified reservation ID, host, and a future `quota_reset_at`, it may resume emergency hosting locally before reset without cloud reads/writes. Once `quota_reset_at` arrives, fresh cloud verification is required.
* **Deterministic GMT + Local-Time Reset Guidance**: `getEmergencyQuotaResetInstructions()` calculates both `00:00 GMT` and the host's local timezone equivalent; reaching reset time restores sync opportunity without releasing the lock automatically.
* **Unified Recovery Banner & Quarantine Path**: Dashboard polling surfaces **`PUSH & UNLOCK`** / **`▶  RESUME / PUSH LOCAL SAVE`** when dirty or emergency state is active. If an operator must **Force Unlock** an emergency reservation before final push, the local world is quarantined to `backups/` and marked superseded.

---

## Live Telemetry, Zero-B2 Polling & Operator UX

### Raw TCP Minecraft Server List Ping (SLP) Radar
Rather than burning Backblaze API transactions to check if a friend's server is online, [MinecraftServerPinger.pingMinecraftServer()](src/com/cluster/server/MinecraftServerPinger.java) implements the native Minecraft binary TCP handshake & status protocol from scratch (VarInt framing + `_minecraft._tcp.` DNS SRV lookup via JNDI):

* **Zero-B2 Polling Loop (`liveRadarTimer`)**: Polls `127.0.0.1:25565` (when local) or the resolved Playit/DuckDNS tunnel address every **12 seconds** (`2500ms` socket timeout).
* **Telemetry HUD Badges**: Displays live player counts (`X / Y Online`), connected player names in tooltips, and color-coded RTT latency (`<75 ms` Emerald, `<180 ms` Amber, `>=180 ms` Rose).
* **Dual-Layer Collision Guard & Priority Gate**: Boot checks both `cluster.lock` and live TCP SLP ping responses—blocking concurrent starts if any server responds live on the public tunnel and displaying the active connection address.

### Dynamic Hoster MOTD Injection & Leak Guard
At launch, `applyHosterMotd()` temporarily appends `"Currently hosted by: <hostname>"` to the `motd` key in `server.properties` so players see which friend is hosting right in their Minecraft multiplayer list:
* **Local-Port Ready Probe**: `awaitLocalServerReadyAndRestoreHosterMotd()` reads `server-port` from `server.properties` and polls loopback TCP every second until Paper finishes loading, then restores the exact original `server.properties` bytes (`TemporaryHosterMotdOverride`).
* **Transfer Gate (`ensureHosterMotdSafeForTransfer`)**: Outbound cloud syncs, admin config publishes, and Co-Host Sync Pack exports explicitly block if a temporary MOTD override has not been cleanly restored.

### Cloud Radar Caching, Single-Pass Cleanup & Playit Filtering
* **60s Metadata Cache & 15s Cooldown**: `ClusterGUI` caches cloud lock/manifest checks for `CLOUD_STATUS_TTL_MS = 60_000L` and applies a 15-second cooldown timer on manual refreshes under single-flight `AtomicBoolean` locks (`isPollingCloud`, `isPollingEmergencyReservation`).
* **Playit Isolation, Orphan Reaping & Conflict Detection (`PlayitService` / `PlayitOutputFilter`)**: Runs the standalone `playit --secret_path <clusterRoot>/playit.toml -s start` daemon per cluster, persists `playit_pid` and `playit_started_at` in `.cluster_session` to reap orphaned Playit processes across startups/crashes (verifying executable and start instant to avoid OS PID-reuse collisions), suppresses benign `ReqPingGet TooManyRequests` and routine `udp_session` telemetry, and detects duplicate-agent session stealing (`control session expired`, `SessionNotSetup`) in real time.
* **Single-Pass `CleanupResult` Reporting**: An `AtomicBoolean cleanupExecuted` barrier prevents CLI `main()` cleanup and JVM `shutdownHookThread` from running twice (fixing lockless double-push hazards). `cleanup()` deregisters the shutdown hook, stops Playit gracefully (falling back to `destroyForcibly()` after 5s), and returns `LOCAL_ONLY`, `CLOUD_SYNCED`, `CLOUD_RELEASED_WITHOUT_PUSH`, or `FAILED` so the UI never prints false cloud-save confirmations.

---

## Cloud Storage Economics (Zero-Class-B Engineering)

| Mechanism | Cost Problem Solved | Implementation Detail |
| :--- | :--- | :--- |
| **Class-C Pre-Checks (`lsf`)** | Reading missing `cluster.lock` or `remote_stop.signal` via `cat` generates B2 Class B `404` charges | `readCloudLock()` and `checkRemoteStopSignal()` issue `--files-only --include` `lsf` listings first (exit code `4` synthesized cleanly on absence) |
| **Headerless S3 Transfer Flags** | Default S3 `HEAD` and bucket checks burn extra Class B calls per file | Sets `RCLONE_CONFIG_CLUSTER_NO_CHECK_BUCKET=true` & `NO_HEAD=true` (preserving single-object `cat`), plus CLI `--fast-list`, `--use-server-modtime`, `--update`, `--s3-no-head`, `--s3-no-head-object` |
| **Tuple Short-Circuit** | Re-scanning unchanged worlds on startup wastes read transactions & time | If clean (`!recoveryPull && !unpushed && localGen == cloudGen && localInc == cloudInc && !isWorldEmpty()`), `pullFromB2()` skips cloud transfer with `0 MB` egress |
| **Pre-Flight Egress Estimator** | New co-hosts or outdated worlds can wipe out the 1 GB/day bucket quota | `estimateEgressMb()` runs `--dry-run`; blocks full pulls into empty worlds (including `< 50 MB`), warns interactively at `>= 350 MB`, and hard-blocks `> 600 MB` |
| **Rate-Limited Remote Stop Poller** | High-frequency stop-signal polling drains daily Class C calls | `AtomicLong lastStopSignalCheckMs` enforces a strict 60-second cadence (disabled completely in Emergency Mode) |
| **Upload Bandwidth Shaping** | Unthrottled mid-game `.mca` uploads spike in-game player ping | Enforces `--bwlimit 10M` (configurable) strictly on mid-game incremental pushes; uncapped on final shutdown pushes (`isNormalTeardown`) to minimize exit duration and lease-expiry risk |
| **Native B2 Revision GC** | Repeated autosaves accumulate hidden historical B2 file versions | `purgeDeadRevisions()` converts the S3 remote into native `:b2` (`convertToNativeB2Target`) to run `rclone cleanup`, purging superseded versions without touching live files |

---

## Security, Parsing & Filesystem Hardening

* **Process-Isolated Secrets (`RCLONE_ENV`)**: B2 key IDs, application keys, and S3 endpoints are never passed on `rclone` CLI argument strings (preventing OS process-list exposure); they are injected solely via `ProcessBuilder.environment()`.
* **Strict Default-Deny Cloud & Starter-Pack Filtering**: `rclone-filter.txt` enforces a verified allow-list ending in `- *` (`+ /manifest.json`, `+ /world*/**`, `+ /plugins/**`, `+ /config/**`, server configs, and filter definitions) with credential, lock, `.toml`, script, archive, cache, and legacy Playit exclusions evaluated first; `admin-dist-filter.txt` and `StarterPackArchive` additionally exclude `plugins/ClusterGuard.jar` and `plugins/ClusterGuard-*.jar` so ClusterGuard updates travel strictly via GitHub Releases rather than B2 or Co-Host ZIPs. Sensitive files (`config.json`, `[template]config.json`, `*.template.json`, `playit.toml`, `*.toml`, `.cluster_session`, `.emergency_host.json`, `.lost_host_recovery.json`, `.server_active.lock`, archives, `cohost-files*`, `*-cohost-files*`, `/backups/**`) are also passed as hardcoded `--exclude` CLI arguments across `pullFromB2`, `pushToB2`, and `estimateEgressMb`. `ensureFilterIntegrity()` auto-migrates legacy permissive (`+ /**`) or retired `+ /START_SERVER.*` rules to the canonical strict allow-list and blocks startup/transfers if the filter contains unapproved includes or cannot be written and verified.
* **Strict Zero-Dependency JSON Validation (`MiniJson`)**: Control-plane reads (`cluster.lock`, `manifest.json`, `.emergency_host.json`) use `parseObjectStrict()`, rejecting trailing commas, invalid escapes, non-lowercase literals, leading zeros, fractional ints (`26.5`), or string-encoded booleans (`"false"`).
* **Zip-Slip, Symlink & Windows NTFS Junction Defense**: Co-Host Sync Packs (`YYYY-MM-DD-cohost-files-gen-#.zip`) scrub `config.json` on export and derive local generation solely from unpacked `manifest.json` on import. `ensureZipDestinationWithinRoot()` verifies lexical bounds *and* traverses every ancestor path component up to `targetRoot`, asserting `!Files.isSymbolicLink()` and real-path prefix containment via `.toRealPath()`.
* **Staged Windows Self-Updating**: To bypass Windows file locks on running binaries, updates write `MinecraftCluster.jar.update` (plus legacy `ServerLauncher.jar.update` handling during transition), spawn an external handoff helper on relaunch to swap the JAR atomically, and preserve running `MinecraftCluster.exe` / `MinecraftCluster.jar` safely during in-place sync-pack updates.

---

## Hermetic Verification & Quality Assurance

Every commit is validated offline using an in-memory command & fault-injection test harness ([MockRcloneHarness.java](tests/common/MockRcloneHarness.java)) without external network traffic or live B2 credentials. All **25 domain-separated unit test suites** execute cleanly via `tests\run_tests.bat --no-pause`:

| Domain | Suites | Key Verification Invariants |
| :--- | :---: | :--- |
| **Local, Packaging & Security** ([tests/local/](tests/local/)) | **13** | Dynamic repo secret leak audit (`TestSecretLeakSanitizer`), starter pack credential scrubbing & MOTD guards, strict RFC 8259 JSON parsing, SemVer comparisons, world/chunk emptiness sniffer, dual persistence guards, Zip-Slip & symlink/junction rejection (`TestZipDestinationSafety`), truthful `CleanupResult` reporting (`TestCleanupReporting`), runtime telemetry & titled test logs (`TestRuntimeLogging`), admin adoption, dynamic PaperMC Fill v3 / SHA-256 forced core sync (`TestPaperCoreLifecycle`), release-backed ClusterGuard provisioning/upgrades (`TestClusterGuardUpdater`), and third-party tool SHA-256 / Zip-Slip provisioning (`TestToolDownloader`). |
| **Backblaze B2 & Concurrency** ([tests/backblaze/](tests/backblaze/)) | **11** | `RCLONE_ENV` isolation & auto-region endpoints (`003`/`004`/`005`), hardcoded `--exclude` & zero-Class-B flag integrity (`TestRcloneFlagIntegrity`), tombstone compatibility, 60s stop-signal throttling, persistent emergency reservations, fail-closed lock retention & read-back checks, egress quota guards, distributed lock quiescence races (`TestDirectLockProtocol`), monotonic `CloudLockLease` fail-stop lockout (`TestStaleHostLifecycle`), persistent recovery/Case A-D/Force Unlock preflight (`TestPersistentRecoveryProtocol`), and outage/flush/Playit process safety (`TestOutageAndFlushInvariants`). |
| **Anycast Tunneling** ([tests/playit/](tests/playit/)) | **1** | Playit binary lookup and tunnel claim domain parsing (`TestPlayitTunnelParsing`). |

---

## Building & Running Tests from Source

### Prerequisites
* **Compiler**: JDK 21+ (`javac` targeting `--release 21` bytecode; core `MinecraftCluster.jar` has zero external runtime JAR dependencies, and `ClusterGuard.jar` builds against `io.papermc.paper:paper-api` via local `cluster-guard/lib/paper-api-1.20.4.jar` or Maven).
* **Minecraft Server Runtime**: [Java 25 LTS](https://adoptium.net/temurin/releases/?version=25) (auto-located or prompted at runtime by `resolveJava25Binary()`).
* **Windows Native Exe (Optional)**: .NET Framework 4.x `csc.exe` (included natively in Windows) for compiling `MinecraftCluster.exe` and `MinecraftClusterSetup.exe`.

### Build, Test & Packaging Commands

```cmd
:: Compile MinecraftCluster.jar, ClusterGuard.jar, and deploy templates into dist\
windows\build.bat

:: Execute all 25 hermetic unit test suites (Domain 1 Local, Domain 2 B2/Concurrency, Domain 3 Playit)
tests\run_tests.bat --no-pause

:: Assemble Windows release assets and shared Java artifacts into out\release\
powershell -ExecutionPolicy Bypass -File "windows\package_release_assets.ps1"
```

The `Build release packages` GitHub Actions workflow runs all 25 offline unit suites and builds platform packages on pull requests, manual dispatches, and `v*` tags, and automatically publishes GitHub Release assets on `refs/tags/v*` (using `contents: write` in the release job).

---

## License

Released under the [MIT License](LICENSE). See [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) for external service terms, compatibility boundaries, and non-affiliation notices covering **Playit.gg**, **Backblaze B2**, **Rclone**, and **PaperMC / Minecraft**.
