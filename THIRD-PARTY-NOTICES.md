# Third-Party Services, Integrations & Non-Affiliation Notices

Minecraft Cluster Orchestrator is original orchestration software licensed under the [MIT License](LICENSE).

**Source Repository vs. Pre-Built Release Bundles:**
* **Source Repository (Git)**: Tracks only original source code, build/packaging scripts, and templates; no third-party service backends, Minecraft game assets, or external runtime binaries are committed to Git.
* **Release Archives**: Release ZIPs contain **zero third-party binaries** (`LICENSE`, `THIRD-PARTY-NOTICES.md`, templates, and first-party launchers/plugins only). External helper binaries (`rclone` / `rclone.exe`, and `playit` / `playit.exe` on Windows/Linux) plus `core.dat` (PaperMC / Minecraft server core) are fetched dynamically on demand with SHA-256 verification during installation / first launch (`playit` on macOS resolves from `bin/` or system `PATH`).
* **Local Co-Host Sync Packs**: Lean peer-to-peer sync ZIPs exported via `StarterPackArchive` (`exportStarterPack`) never bundle `rclone`, `playit`, `MinecraftCluster.jar`, `ServerLauncher.jar`, or official Paper `core.dat`; they bundle `bin/core.dat` only for custom non-Paper cores.
* **No Re-Licensing**: Provisioning, bundling custom server cores, or invoking external binaries or APIs does **not** re-license them under this project's MIT License. Every third-party tool, runtime core, and cloud/tunnel service remains governed exclusively by its own upstream license and Terms of Service, provided on an "AS-IS" basis without warranty from this project.

---

## 1. Playit.gg (L4 Anycast Tunneling)
* **Integration Scope**: The orchestrator automatically downloads unmodified `playit` / `playit.exe` binaries from official `playit-cloud/playit-agent` (`v0.15.26`) releases with SHA-256 verification on Windows and Linux during installation/startup (or resolves existing binaries in `bin/` / system `PATH`), and reads Playit-issued tunnel metadata (`playit.toml` / `playit tunnels list`) solely on the operator's host machine. Zero Playit binaries are committed in Git or bundled in GitHub Release archives.
* **Service Terms & Upstream License**: The Playit agent binary (`playit` / `playit.exe`), Anycast relays, tunnel claims, and service availability remain solely subject to [Playit.gg](https://playit.gg)'s own Terms of Service and the upstream **BSD 2-Clause License** below. No Playit software or uptime is guaranteed or warranted by this project.
* **Non-Affiliation**: This project is an independent open-source tool and is **not** affiliated with, endorsed by, or sponsored by Playit.gg or Developed Methods LLC.

```text
BSD 2-Clause License (playit-cloud/playit-agent)
Copyright 2022 Developed Methods LLC

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

---

## 2. Backblaze B2 Cloud Storage & S3-Compatible API
* **Integration Scope**: The orchestrator interacts with user-owned Backblaze B2 buckets solely via user-supplied credentials (`b2_bucket`, `b2_key_id`, `b2_application_key`, S3/native B2 endpoints) to synchronize server files and metadata objects (`cluster.lock`, `manifest.json`).
* **Provider Quotas, Pricing & Limitations**:
  - Backblaze B2 free-tier quotas (including daily download/egress limits and Class B/C transaction caps) and paid overage behavior are determined exclusively by Backblaze Inc.'s Terms of Service and pricing schedules. Users remain solely responsible for configuring bucket permissions, lifecycle rules, and account caps.
  - Because Backblaze B2 does not guarantee storage-layer conditional `PutObject` atomics (`If-Match` / `If-None-Match`), coordination mechanisms in this software operate strictly best-effort on an "AS-IS" basis with zero warranty against concurrent write races or third-party cloud outages.
* **Non-Affiliation**: Not affiliated with, endorsed by, or sponsored by Backblaze, Inc.

---

## 3. Rclone (External Transfer Binary)
* **Integration Scope**: File transfers and cloud queries execute by invoking `rclone` / `rclone.exe` (`https://rclone.org/`, `v1.75.2`, MIT License), which the orchestrator fetches dynamically with SHA-256 verification from official upstream releases on installation/startup (or resolves from local `bin/` / system `PATH`). Zero Rclone binaries are committed in Git or bundled in GitHub Release archives or lean Co-Host Sync Packs.
* **Upstream License & Usage Boundary**: Rclone remains a separate open-source project governed by its own upstream **MIT License** below; B2 credentials are passed exclusively via process environment variables (`RCLONE_CONFIG_*`) rather than source-bundled secrets.

```text
MIT License (rclone/rclone)
Copyright (C) 2012 by Nick Craig-Wood http://www.craig-wood.com/nick/

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

---

## 4. Minecraft & PaperMC
* **EULA & Server Core (`core.dat`)**: Operating the Minecraft server core automatically requires acceptance of and compliance with the **Minecraft End User License Agreement (EULA)** (`https://aka.ms/MinecraftEULA`). No Mojang, Microsoft, or PaperMC binaries are committed in Git or bundled in GitHub Release archives.
* **PaperMC Dynamic Provisioning**: Server cores are downloaded dynamically on demand from the official PaperMC Fill v3 API (`https://fill.papermc.io/v3`) with SHA-256 verification (or adopted locally / distributed across cluster peers via `/dist/bin/core.dat` and local Co-Host Sync Packs). PaperMC and any server/plugin components remain governed by their respective upstream open-source licenses and the Minecraft EULA.
* **Non-Affiliation**: "Minecraft" is a trademark of Mojang AB / Microsoft Corporation. This project is not an official Minecraft product and is not approved by or associated with Mojang AB, Microsoft Corporation, or PaperMC.
