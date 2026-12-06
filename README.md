# Minecraft Btrfs Snapshot (`mcbtrfs`)

A server-side Fabric mod for **Minecraft 26.3+** that uses Linux Btrfs subvolume snapshots for instant world backups and atomic rollbacks.

[简体中文](#简体中文)

---

<a id="english"></a>

## English

### 1. Overview & Requirements

`mcbtrfs` takes advantage of Btrfs copy-on-write subvolumes to create world snapshots in milliseconds and roll back the world atomically on restart—without duplicating unchanged files or requiring root privileges.

- **OS & Filesystem:** Linux (`x86_64` or `aarch64`). Both the world directory and the snapshot directory must reside on the **same Btrfs filesystem**.
- **Minecraft & Loader:**
  - **Minecraft Server:** `26.3`
  - **Fabric Loader:** `>=0.20.1`
  - **Dependencies:** `fabric-api` and `fabric-language-kotlin`
- **Java Runtime:** **Java 25+**, started with the **`--enable-native-access=ALL-UNNAMED`** JVM flag (the mod uses Java's Foreign Function & Memory API to invoke filesystem operations directly).
- **Privileges:** Runs entirely as a regular, unprivileged user (`root`, `sudo`, and `CAP_SYS_ADMIN` are not required).
- **No Client Mod Required:** All chat notifications, hover tooltips, and clickable buttons are rendered server-side (`en_us` / `zh_cn`) using standard Minecraft text components. Vanilla clients can use every feature out of the box.
- **Prerequisite Knowledge:** Server administrators should have a basic working knowledge of Linux administration and Btrfs subvolumes.

---

### 2. Installation & Setup

#### Step 1: Prepare the Btrfs Subvolume Layout

For data safety, the mod verifies your directory layout before the server starts and will **not** automatically convert existing folders or create the world subvolume for you. If the layout does not meet the requirements below, the server will refuse to start and print fix instructions in the log.

Your directory layout must look like this:

```text
/srv/minecraft/                  # Any directory on a Btrfs filesystem, writable by the MC server user
├── world/                       # MUST be an inline Btrfs subvolume (NOT a mountpoint)
│   ├── dimensions/              # Regular directories (must NOT contain nested Btrfs subvolumes!)
│   └── ...
└── snapshots/                   # Snapshot storage directory, outside world/ on the same filesystem
    └── world/                   # Automatically created per world (<level-name>)
        ├── latest -> entries/000042_20261125-180500_auto/subvol
        ├── entries/
        ├── .staging/
        ├── .trash/
        └── state/
```

**For a brand-new server (new world):**

```bash
# Replace /srv/minecraft with your actual server directory.
# Make sure it is on a Btrfs filesystem and owned by the user running the server.
btrfs subvolume create /srv/minecraft/world
mkdir -p /srv/minecraft/snapshots
```

**For an existing server (converting an existing `world/` folder into a Btrfs subvolume):**

1. Stop the Minecraft server completely.
2. Convert the plain world directory into an inline Btrfs subvolume:
   ```bash
   cd /srv/minecraft
   # Replace "world" with your actual level-name if different
   mv world world.bak
   btrfs subvolume create world
   cp -a --reflink=auto world.bak/. world/
   ```
3. Make sure ownership belongs to your Minecraft server user (e.g., `chown -R minecraft:minecraft /srv/minecraft/world /srv/minecraft/snapshots`).
4. Ensure there are no nested subvolumes or `NOCOW` (`chattr +C`) attributes inside `world/`.
5. Start the server and verify everything works before deleting `world.bak`.

> [!CAUTION]
> 
> Do **not** mount a Btrfs subvolume directly onto `/srv/minecraft/world` in `/etc/fstab`. Linux does not allow atomic directory exchanges (`renameat2` with `RENAME_EXCHANGE`) across mountpoints and will fail with `EBUSY`, breaking world restores. Instead, mount the parent directory (such as `/srv/minecraft`) and create `world` inside it with `btrfs subvolume create`.

#### Step 2: Install the Mod & Dependencies

Download the mod or build it from source (see [Building & Architecture](#building-en)), then place the following JARs into `<server-dir>/mods/`:

- `mcbtrfs-<version>.jar`
- `fabric-api`
- `fabric-language-kotlin`

#### Step 3: JVM Startup Flags & First Boot

Pass `--enable-native-access=ALL-UNNAMED` when starting the server:

```bash
java --enable-native-access=ALL-UNNAMED -Xms4G -Xmx4G -jar fabric-server-launch.jar nogui
```

- **First-boot EULA handling:** If `eula.txt` does not exist yet or does not contain `eula=true` (or when passing `--help`, `--version`, or `--initSettings`), the preflight check automatically steps aside so the server can generate its initial files normally.
- **Path resolution:** `world/` is resolved relative to the process working directory, whereas `config/mcbtrfs.jsonc` and relative `snapshotDir` paths are resolved relative to Fabric's `gameDir` (in standard setups, these are the same directory).
- Once `eula=true` is set, the mod automatically generates `config/mcbtrfs.jsonc` on first startup.

#### Step 4: Configure Auto-Restart on Restore (`systemd` or Wrapper Script)

When a restore countdown finishes and the server stops cleanly, the mod exits the JVM with `restore.restartExitCode` (default `42`). Normal shutdowns (`/stop` or `SIGTERM`) still exit with `0`.

Recommended `systemd` unit configuration:

```ini
[Service]
User=minecraft
WorkingDirectory=/srv/minecraft
ExecStart=/usr/bin/java --enable-native-access=ALL-UNNAMED -Xms4G -Xmx4G -jar /srv/minecraft/fabric-server-launch.jar nogui
Restart=on-failure
SuccessExitStatus=42
RestartForceExitStatus=42
TimeoutStopSec=90s
```

- **Custom wrapper scripts:** If you run the server inside a custom shell loop instead of `systemd`, you can either restart when the exit code is `42`, or set `"restartExitCode": null` (or `0`) in `config/mcbtrfs.jsonc` and check whether `snapshots/<level-name>/state/restore-journal.json` exists after the JVM exits.

---

### 3. Configuration

The configuration file is located at `config/mcbtrfs.jsonc` and supports comments. After editing it, run `/snap reload` in-game or from the console to apply changes live (**Note:** changing `snapshotDir` requires a server restart).

If the config file contains syntax errors, the server will refuse to start on boot; if syntax errors are introduced before running `/snap reload`, the mod logs the error and keeps the previous valid configuration active.

Default configuration:

```jsonc
{
  // Server message language: "en_us" or "zh_cn" (falls back to "en_us")
  "language": "en_us",

  // Root directory for snapshots (relative to gameDir or absolute path).
  // Must be outside world/ and on the same Btrfs filesystem.
  // Note: Changing this path requires a server restart to take effect.
  "snapshotDir": "snapshots",

  "schedule": {
    "enabled": true,
    "intervalMinutes": 30,          // Minimum: 1
    // Skip scheduled snapshots if no players have been online since the last snapshot
    "pauseWhenEmpty": true,
    // Reset the scheduled timer to "now + intervalMinutes" after a manual snapshot succeeds
    "resetTimerOnManual": true,
    "snapshotOnStartup": false,     // Take a STARTUP snapshot automatically after the server finishes starting
    "snapshotOnShutdown": true     // Take a SHUTDOWN snapshot automatically after the world closes on clean stop
  },

  "retention": {
    // Set to false to avoid cleanup I/O right after creating a snapshot during active hours
    // (recommended if your filesystem is mounted without user_subvol_rm_allowed)
    "pruneAfterCreate": true,
    // Daily scheduled cleanup time in 24-hour "HH:mm" or "H:mm" format (set to null or "" to disable)
    "dailyPruneTime": "04:00",
    // "SYSTEM" or an IANA time zone ID (e.g., "UTC", "Asia/Shanghai") for retention buckets, daily prune, and chat timestamps
    "bucketTimeZone": "SYSTEM",
    // Retention policy for automatic snapshots (SCHEDULED, STARTUP, SHUTDOWN)
    "auto": {
      "unlimited": false,
      "keepLast": 12,
      "keepHourly": 24,
      "keepDaily": 7,
      "keepWeekly": 4,
      "keepMonthly": 6
    },
    // Retention policy for PRE_RESTORE safety snapshots (count-based only)
    "preRestore": {
      "unlimited": false,
      "keepLast": 10
    },
    // Retention policy for unpinned MANUAL snapshots
    "manual": {
      "unlimited": true,
      "keepLast": 20,
      "keepHourly": 48,
      "keepDaily": 14,
      "keepWeekly": 8,
      "keepMonthly": 12
    }
  },

  "storage": {
    "warnFreeSpaceGiB": 10.0,       // Low disk space warning threshold
    "minFreeSpaceGiB": 5.0,         // >= 0.0; pauses new snapshots and blocks restores below this threshold
    "minMetadataHeadroomMiB": 512,  // >= 0; blocks operations when Btrfs metadata space is critically low
    "slowIoctlWarnMs": 500          // >= 1; logs a warning if a Btrfs ioctl call takes longer than this
  },

  "restore": {
    "countdownSeconds": 10,             // Shutdown countdown after confirming a restore (0 - 600)
    "confirmationTimeoutSeconds": 30,   // Time window to confirm a restore request (5 - 600)
    "keepPreRestoreSnapshots": true,    // Save the replaced world as a read-only PRE_RESTORE snapshot after rollback
    // JVM exit code on clean restore shutdown (1 - 255; set to null or 0 to disable exit code override)
    "restartExitCode": 42
  },

  "worker": {
    "unlinkBatchSize": 128,             // (1 - 10000) Files deleted per batch during fallback recursive deletion
    "shutdownDrainTimeoutSeconds": 60   // (1 - 3600) Max seconds to wait for pending background tasks on server stop
  },

  "notifications": {
    "broadcastManualSnapshots": true,
    "broadcastScheduledSnapshots": false
  }
}
```

#### Notable Configuration Behaviors

- **Idle server sleep (`pauseWhenEmpty: true`):** Whenever players are online, the world is marked as active. After the last player leaves, the scheduler takes **one** final snapshot at the next scheduled interval, then pauses further scheduled snapshots until someone joins again. This prevents an empty server from gradually overwriting your history with identical snapshots.
- **Retention isolation:** Pinned snapshots (`pinned`) and any snapshot currently staged for a restore are never pruned automatically and do not count toward your retention limits.

---

### 4. Usage Guide

#### Commands (`/snapshot` or `/snap`) & Permissions

Permissions integrate with `fabric-permission-api-v1` (supporting LuckPerms and other permission managers) and fall back to standard vanilla OP levels when no permission mod is installed:

| Command | Permission Node | Default OP Level | Description |
| :--- | :--- | :--- | :--- |
| `/snap` / `/snap help` | *(Any `/snap` permission)* | `ADMINS` (3) | Show the interactive help menu |
| `/snap list [filter] [page]` | `mcbtrfs:view` | `ADMINS` (3) | List snapshots with hover details and action buttons. Filters: `auto`, `scheduled`, `startup`, `shutdown`, `manual`, `pre-restore`, `pinned`, `by <creator>` |
| `/snap search [--page <n>] <query>` | `mcbtrfs:view` | `ADMINS` (3) | Search snapshots by note keywords (up to 128 chars and 6 keywords) |
| `/snap info <id>` | `mcbtrfs:view` | `ADMINS` (3) | View detailed information and available actions for a snapshot |
| `/snap status` | `mcbtrfs:view` | `ADMINS` (3) | View service status, snapshot counts, latest snapshot, next scheduled run, and quick actions (`admin` permission also shows disk space details) |
| `/snap create [--pinned] [note]` | `mcbtrfs:create` *(`--pinned` also requires `pin`)* | `OWNERS` (4) | Create a snapshot immediately (`--pinned` must come before `[note]`; max 128 chars) |
| `/snap note <id> <note>` | `mcbtrfs:note` | `OWNERS` (4) | Set or update a snapshot's note |
| `/snap note clear <id>` | `mcbtrfs:note` | `OWNERS` (4) | Clear a snapshot's note |
| `/snap pin <id>` / `/snap unpin <id>` | `mcbtrfs:pin` | `OWNERS` (4) | Pin or unpin a snapshot to protect it from deletion and automatic cleanup |
| `/snap delete <id>` | `mcbtrfs:delete` | `OWNERS` (4) | Delete an unpinned snapshot that is not staged for restore |
| `/snap restore <id>` | `mcbtrfs:restore` | `OWNERS` (4) | Request a world rollback to snapshot `<id>` |
| `/snap restore confirm <id>` | `mcbtrfs:restore` | `OWNERS` (4) | Confirm the rollback, record the restore task, and start the shutdown countdown |
| `/snap restore cancel` | `mcbtrfs:restore` | `OWNERS` (4) | Cancel a pending restore request or active shutdown countdown |
| `/snap prune` | `mcbtrfs:admin` | `OWNERS` (4) | Run retention cleanup immediately |
| `/snap dismiss` | `mcbtrfs:admin` | `OWNERS` (4) | Dismiss active system alerts |
| `/snap reload` | `mcbtrfs:admin` | `OWNERS` (4) | Reload `config/mcbtrfs.jsonc` |

> [!TIP]
> 
> When filtering by a creator whose name contains spaces or non-ASCII characters, wrap the name in quotes—for example, `/snap list by "Cmd Block"`. Using Tab auto-completion handles quoting automatically.

#### How World Restore Works

1. Run `/snap restore <id>` (or click the restore button in `/snap list` or `/snap info <id>` to pre-fill the command).
2. Within the confirmation window (default 30 seconds), **the same person who initiated the request** must run `/snap restore confirm <id>` (or click `[Confirm]` in chat).
3. Once confirmed, the mod writes the restore task to `state/restore-journal.json` and starts a server-wide countdown broadcast (default 10 seconds). Before the countdown reaches zero, any administrator with `restore` permission can abort it with `/snap restore cancel`.
4. When the countdown finishes, players are disconnected, the server saves and stops cleanly, and exits with `restore.restartExitCode` (default `42`). If you configured `systemd` or a wrapper script as shown above, the server restarts automatically.
5. On the next startup—before Minecraft loads the world—the mod clones the target snapshot into a writable subvolume and atomically swaps it with `world/`. By default (`keepPreRestoreSnapshots: true`), the previous world is archived as a `PRE_RESTORE` snapshot so you can undo the rollback if needed. The `latest` symlink is then updated and the server boots normally.

#### Off-Site Backups via the `latest` Symlink

The mod maintains a relative symlink pointing to the newest regular snapshot (excluding `PRE_RESTORE` backups), updating it atomically whenever a snapshot is created or restored:

```text
<snapshotDir>/<level-name>/latest -> entries/000042_20261125-180500_auto/subvol
```

You can point external backup tools (`rsync`, `restic`, `borg`, `btrfs send`, etc.) directly at `<snapshotDir>/<level-name>/latest/` without needing to parse snapshot directory names or worry about files changing mid-transfer.

---

### 5. Caveats & Data Safety

#### Filesystem & Performance Tuning

- **Mount with `-o user_subvol_rm_allowed`:** Without this mount option, unprivileged users cannot use Btrfs's fast subvolume deletion ioctl, so the mod falls back to deleting files one by one. On large worlds, fallback deletion takes longer and generates more metadata I/O (you can soften the impact by setting `retention.pruneAfterCreate: false` and relying on `dailyPruneTime`). When enabled, unprivileged users can delete an entire subvolume in one shot via the kernel ioctl with minimal time and I/O overhead, though this carries a security risk (the operation does not recursively check file permissions inside the subvolume, so as long as the current user has permissions on the subvolume itself and its parent directory, they can delete all files inside it, even if they belong to other users). Weigh this trade-off according to your own setup.
- **Avoid Btrfs `qgroup` quotas:** Enabling Btrfs quota groups (`qgroups`) can cause the kernel to spend significant time accounting extents during snapshot creation and deletion.
- **Do not set `chattr +C` (`NOCOW`) on `world/`:** Once a Btrfs snapshot exists, the kernel enforces copy-on-write on shared extents anyway. Enabling `NOCOW` provides no benefit while disabling Btrfs data checksums and compression.
- **Disable synchronous chunk writes:** Before creating a snapshot, this mod (and similar mods) temporarily disables auto-saving and immediately saves the current world; the "save the current world" step blocks the server's main thread. Under vanilla Minecraft's default synchronous chunk-write mode, every chunk file write forces the OS to flush the file to disk immediately, causing massive I/O overhead and prolonging save times—which can lead to several seconds of tick drops on active multiplayer servers. Setting `sync-chunk-writes` to `false` in `server.properties` stops the server from waiting for new data to be flushed to disk, drastically reducing main-thread blocking time. **In the vast majority of cases, this does not reduce data safety:** even if the Minecraft server crashes unexpectedly, the OS will still flush the files to disk; data loss is only a risk in the event of an unexpected power loss. If your server is hosted on a reliable commercial cloud provider, this risk is negligible; you only need to consider trading performance for safety if you are hosting on a home machine without a UPS.

#### Data Safety & Restore Edge Cases

- **Local snapshots are not a substitute for off-site backups:** Btrfs snapshots live on the same filesystem and share data blocks with `world/`. They protect against griefing, bad configurations, and logical corruption, but **cannot protect against drive failure, array loss, or filesystem corruption**. Always copy backups to another drive or machine (for example, using the `latest` symlink).
- **Do not manually edit files inside `snapshots/`:** Snapshot subvolumes under `entries/` are marked read-only. Do not make them writable or manually modify `entries/`, `.staging/`, `.trash/`, or `state/` while the server is running.
- **Stopping the server manually during a restore countdown:** As soon as `/snap restore confirm <id>` is run, the restore task is saved to `snapshots/<level-name>/state/restore-journal.json`. If you stop the server with `/stop` or `SIGTERM` during the countdown without running `/snap restore cancel`, the server will not trigger the auto-restart exit code, **but the queued restore will still execute the next time you start the server**. To cancel it while the server is offline, delete `snapshots/<level-name>/state/restore-journal.json` before starting.
- **What happens if a restore fails:**
  - *Before the world swap:* If the target snapshot is missing or disk space is too low, the restore is safely aborted, `restore-journal.json` is cleaned up, and your existing `world/` is left untouched.
  - *After the world swap:* Once the new world is swapped into place, the mod never rolls back the swap. If archiving the old world as a `PRE_RESTORE` snapshot fails (e.g., disk full), the old world is **never deleted**—it is kept alongside `world/` as `.world.unarchived_<timestamp>` (or `.world.restore_staging_*`) so you can recover it manually.
  - *Unexpected external modifications:* If the server crashes mid-restore and you manually replace `world/` with a different subvolume before booting again, the mod will halt startup to avoid overwriting your files.
- **Keep an eye on Btrfs free space and metadata:** Btrfs can run out of metadata space (`ENOSPC`) even when `df` reports plenty of free data space. Keep `storage.minFreeSpaceGiB` and `storage.minMetadataHeadroomMiB` enabled, and ensure automatic snapshots have a bounded retention limit (`retention.auto.unlimited: false`). When free space hits critical thresholds, the mod pauses new snapshots and blocks restores rather than deleting snapshots outside your retention rules.

---

<a id="building-en"></a>

### 6. Building & Architecture

```bash
./gradlew build
```

- Runs unit tests and Linux header struct layout checks (when `gcc` and `<linux/btrfs.h>` are installed). Real Btrfs kernel integration tests run automatically when `BTRFS_TEST_DIR` (or `build/`) is on a Btrfs filesystem and are skipped elsewhere.
- **Technical Architecture & Internals:** See [DESIGN.md](DESIGN.md) for the full technical design and crash-recovery state machine.
- **License:** [AGPL-v3](LICENSE)

---

<a id="简体中文"></a>

## 简体中文

### 1. 简介与运行环境要求

`mcbtrfs` 是一个面向 **Minecraft 26.3+** 服务端的 Fabric 模组，利用 Linux Btrfs 的子卷快照实现高速的世界备份与原子回档。

- **操作系统与文件系统：** Linux（`x86_64` 或 `aarch64`），且存档目录与快照目录必须位于**同一个 Btrfs 文件系统**内。
- **Minecraft 与加载器：**
  - **Minecraft 服务端：** `26.3`
  - **Fabric Loader：** `>=0.20.1`
  - **前置依赖：** `fabric-api` 和 `fabric-language-kotlin`
- **Java 运行时：** **Java 25+**，且必须在服务端 JVM 启动参数中添加 **`--enable-native-access=ALL-UNNAMED`**（模组需要通过 Java FFM API 进行底层文件系统操作）。
- **运行权限：** 全程以普通非特权用户运行（无需 `root`、`sudo` 或 `CAP_SYS_ADMIN` 权限）。
- **无需客户端模组：** 所有聊天提示、悬浮详情卡片和可点击按钮均在服务端按配置语言（`en_us` / `zh_cn`）渲染为原版文本组件，原版客户端即可直接显示与交互。
- **前置知识要求：** 服务器运维人员需要对 Linux 基本操作与 Btrfs 子卷概念有基本的了解。

---

### 2. 安装与部署

#### 第一步：准备 Btrfs 子卷目录结构

出于数据安全考虑，模组会在服务端启动前执行自检，但**不会**自动新建存档子卷或转换现有的普通存档目录。若目录结构不符合要求，模组会阻止服务端启动并在日志中给出修复提示。

目录结构必须满足以下要求：

```text
/srv/minecraft/                  # 任意位于 Btrfs 文件系统内的目录，保证 MC 运行用户可写即可
├── world/                       # 必须是内联 Btrfs 子卷，不能是独立挂载点
│   ├── dimensions/              # 普通子目录（内部不能包含任何嵌套 Btrfs 子卷！）
│   └── ...
└── snapshots/                   # 存储快照的目录，位于 world/ 之外且与 world/ 处于同一个文件系统
    └── world/                   # 自动按存档名（<level-name>）创建的子目录
        ├── latest -> entries/000042_20261125-180500_auto/subvol
        ├── entries/
        ├── .staging/
        ├── .trash/
        └── state/
```

**全新开服（创建新存档）：**

```bash
# 将 /srv/minecraft 替换为你打算用于存放 MC 服务端的位置
# 确保它位于 Btrfs 文件系统，且属于 MC 服务端的运行用户
btrfs subvolume create /srv/minecraft/world
mkdir -p /srv/minecraft/snapshots
```

**已有存档迁移（将现有普通 `world/` 目录转换为 Btrfs 子卷）：**

1. 完全停止 Minecraft 服务端。
2. 将普通目录转换为内联 Btrfs 子卷：
   ```bash
   cd /srv/minecraft
   # 若你的存档名不是 world，请替换为实际的 level-name
   mv world world.bak
   btrfs subvolume create world
   cp -a --reflink=auto world.bak/. world/
   ```
3. 确认文件权限归属于 MC 服务端运行用户（例如 `chown -R minecraft:minecraft /srv/minecraft/world /srv/minecraft/snapshots`）。
4. 确认 `world/` 内部不存在嵌套子卷或 `NOCOW` 属性。
5. 启动服务端并确认一切正常后，再删除 `world.bak`。

> [!CAUTION]
> 
> 切勿在 `/etc/fstab` 中将 Btrfs 子卷**直接挂载**到 `/srv/minecraft/world`。Linux 内核禁止对挂载点执行 `renameat2(..., RENAME_EXCHANGE)`（会返回 `EBUSY`），这会导致模组无法原子替换存档回档。请改为挂载父目录（如 `/srv/minecraft`），再在其中使用 `btrfs subvolume create world` 创建子卷。

#### 第二步：安装模组与前置依赖

下载模组或从源码构建（见[源码构建与架构文档](#building-zh)），并将以下 JAR 放入 `<服务端目录>/mods/`：

- `mcbtrfs-<version>.jar`
- `fabric-api`
- `fabric-language-kotlin`

#### 第三步：JVM 启动参数与首次启动

启动服务端时必须添加 `--enable-native-access=ALL-UNNAMED`：

```bash
java --enable-native-access=ALL-UNNAMED -Xms4G -Xmx4G -jar fabric-server-launch.jar nogui
```

- **首次开服 EULA 处理：** 当工作目录中的 `eula.txt` 尚未生成或未设置 `eula=true` 时（或传入 `--help`、`--version`、`--initSettings` 参数时），启动自检会自动跳过，以便原版服务端正常生成初始文件。
- **路径解析说明：** `world/` 的路径按**进程工作目录**解析；而 `config/mcbtrfs.jsonc` 及相对路径形式的 `snapshotDir` 按 Fabric 的 `gameDir` 解析（常规部署下两者为同一目录）。
- 设置 `eula=true` 后首次启动时，模组会自动生成默认配置文件 `config/mcbtrfs.jsonc`。

#### 第四步：配置 `systemd` 或启动脚本以实现回档自动重启

当 `/snap restore confirm <id>` 倒计时结束且服务端正常停机后，模组会以 `restore.restartExitCode`（默认 `42`）退出 JVM；而日常执行 `/stop` 或收到 `SIGTERM` 时仍保持正常退出码 `0`。

`systemd` 服务单元推荐配置：

```ini
[Service]
User=minecraft
WorkingDirectory=/srv/minecraft
ExecStart=/usr/bin/java --enable-native-access=ALL-UNNAMED -Xms4G -Xmx4G -jar /srv/minecraft/fabric-server-launch.jar nogui
Restart=on-failure
SuccessExitStatus=42
RestartForceExitStatus=42
TimeoutStopSec=90s
```

- **自定义启动脚本方案：** 如果你使用自定义的循环脚本启动服务端，既可以根据退出码 `42` 触发重启，也可以将 `config/mcbtrfs.jsonc` 中的 `"restartExitCode"` 设为 `null`（或 `0`），在 JVM 退出后通过检测 `snapshots/<level-name>/state/restore-journal.json` 是否存在来决定是否自动重启。

---

### 3. 配置说明

配置文件位于 `config/mcbtrfs.jsonc`，支持注释。修改后可在游戏内或控制台执行 `/snap reload` 实时热重载（**注意：** 修改 `snapshotDir` 需重启服务端后生效）。

若配置文件存在语法错误，开服自检阶段会阻止启动；运行中执行 `/snap reload` 则会记录错误日志并保留当前配置继续运行。

默认配置如下：

```jsonc
{
  // 服务端消息语言："en_us" 或 "zh_cn"（未知语言回退至 "en_us"）
  "language": "en_us",

  // 快照根目录（相对 gameDir 或绝对路径；必须位于 world/ 之外且与 world/ 在同一 Btrfs 文件系统上）
  // 注意：修改此路径需重启服务端才生效
  "snapshotDir": "snapshots",

  "schedule": {
    "enabled": true,
    "intervalMinutes": 30,          // 最小为 1
    // 自上次快照以来若始终无玩家上线，则跳过定时快照（防止空服反复刷快照覆盖有效历史）
    "pauseWhenEmpty": true,
    // 手动创建快照成功后，将下次定时快照推迟到“当前时间 + intervalMinutes”
    "resetTimerOnManual": true,
    "snapshotOnStartup": false,     // 是否在开服完成后自动创建一个 STARTUP 快照
    "snapshotOnShutdown": true     // 是否在正常关服存档完全关闭后创建一个 SHUTDOWN 快照
  },

  "retention": {
    // 设为 false 可避免在创建快照后立即触发清理，以降低平时游戏的 I/O 压力（未挂载 user_subvol_rm_allowed 时推荐设为 false）
    "pruneAfterCreate": true,
    // 每日定时清理时间（24 小时制 "HH:mm" 或 "H:mm"；设为 null 或 "" 可关闭）
    "dailyPruneTime": "04:00",
    // "SYSTEM" 或标准 IANA 时区 ID（如 "Asia/Shanghai"、"UTC"），用于保留策略时间分桶、每日清理与聊天时间显示
    "bucketTimeZone": "SYSTEM",
    // 自动快照保留规则（作用于 SCHEDULED、STARTUP、SHUTDOWN）
    "auto": {
      "unlimited": false,
      "keepLast": 12,
      "keepHourly": 24,
      "keepDaily": 7,
      "keepWeekly": 4,
      "keepMonthly": 6
    },
    // 回档保护快照保留规则（作用于 PRE_RESTORE，仅按最近数量保留）
    "preRestore": {
      "unlimited": false,
      "keepLast": 10
    },
    // 手动快照保留规则（作用于未固定的 MANUAL 快照）
    "manual": {
      "unlimited": true,
      "keepLast": 20,
      "keepHourly": 48,
      "keepDaily": 14,
      "keepWeekly": 8,
      "keepMonthly": 12
    }
  },

  "storage": {
    "warnFreeSpaceGiB": 10.0,       // 低空间告警阈值
    "minFreeSpaceGiB": 5.0,         // >= 0.0；可用空间低于此值时将暂停创建新快照并阻止回档
    "minMetadataHeadroomMiB": 512,  // >= 0；Btrfs 元数据余量过低且磁盘余量紧张时触发保护阻断
    "slowIoctlWarnMs": 500          // >= 1；Btrfs ioctl 操作过慢告警阈值
  },

  "restore": {
    "countdownSeconds": 10,             // 确认回档后的关服倒计时秒数（范围 0 - 600）
    "confirmationTimeoutSeconds": 30,   // 回档确认有效期秒数（范围 5 - 600）
    "keepPreRestoreSnapshots": true,    // 回档后是否将替换下来的旧存档保留为 PRE_RESTORE 快照
    // 回档关服时返回的退出码（1 - 255；设为 null 或 0 则不修改退出码）
    "restartExitCode": 42
  },

  "worker": {
    "unlinkBatchSize": 128,             // 范围 1 - 10000；回退逐文件删除时每批清理的文件数
    "shutdownDrainTimeoutSeconds": 60   // 范围 1 - 3600；关服时等待后台任务完成的最长秒数
  },

  "notifications": {
    "broadcastManualSnapshots": true,
    "broadcastScheduledSnapshots": false
  }
}
```

#### 配置要点说明

- **空服休眠策略（`pauseWhenEmpty: true`）：** 有玩家在线时存档会被标记为活跃状态；当最后一名玩家下线后，模组会在**下一个定时周期**补做**一次**收尾快照，随后暂停定时快照直到再次有玩家进服，避免空服期间反复创建雷同快照挤占历史记录。
- **保留配额隔离：** 已固定（`pinned`）的快照以及当前待回档的目标快照永远不会被自动清理，也不会占用任何类别的保留配额。

---

### 4. 使用指南

#### 命令列表（`/snapshot` 或 `/snap`）与权限节点

权限系统接入了 `fabric-permission-api-v1`（支持 LuckPerms 等权限管理模组），未安装权限模组时默认按原版 OP 等级控制：

| 命令 | 权限节点 | 默认权限等级 | 功能说明 |
| :--- | :--- | :--- | :--- |
| `/snap` / `/snap help` | *(任意 `/snap` 权限)* | `ADMINS` (3) | 显示帮助菜单 |
| `/snap list [筛选] [页码]` | `mcbtrfs:view` | `ADMINS` (3) | 查看快照列表（带悬浮详情卡片和行内操作按钮）。支持筛选：`auto`、`scheduled`、`startup`、`shutdown`、`manual`、`pre-restore`、`pinned`、`by <创建者>` |
| `/snap search [--page <页>] <关键词>` | `mcbtrfs:view` | `ADMINS` (3) | 按备注关键词搜索快照（最长 128 字符，最多 6 个关键词） |
| `/snap info <id>` | `mcbtrfs:view` | `ADMINS` (3) | 查看指定快照的详细信息及可执行的操作 |
| `/snap status` | `mcbtrfs:view` | `ADMINS` (3) | 查看服务状态、分类统计、最新快照、下次定时倒计时及快捷操作（拥有 `admin` 权限还可查看磁盘剩余空间） |
| `/snap create [--pinned] [备注]` | `mcbtrfs:create` *(使用 `--pinned` 还需 `pin` 权限)* | `OWNERS` (4) | 立即创建快照（`--pinned` 必须放在 `[备注]` 之前；备注最长 128 字符） |
| `/snap note <id> <备注>` | `mcbtrfs:note` | `OWNERS` (4) | 设置或修改快照备注 |
| `/snap note clear <id>` | `mcbtrfs:note` | `OWNERS` (4) | 清除快照备注 |
| `/snap pin <id>` / `/snap unpin <id>` | `mcbtrfs:pin` | `OWNERS` (4) | 固定或解除固定快照，防止被手动删除或自动清理 |
| `/snap delete <id>` | `mcbtrfs:delete` | `OWNERS` (4) | 删除未固定且非待回档目标的快照 |
| `/snap restore <id>` | `mcbtrfs:restore` | `OWNERS` (4) | 发起世界回档请求 |
| `/snap restore confirm <id>` | `mcbtrfs:restore` | `OWNERS` (4) | 确认回档，写入回档任务并开始关服倒计时 |
| `/snap restore cancel` | `mcbtrfs:restore` | `OWNERS` (4) | 取消待确认或倒计时中的回档任务 |
| `/snap prune` | `mcbtrfs:admin` | `OWNERS` (4) | 立即清理过期快照 |
| `/snap dismiss` | `mcbtrfs:admin` | `OWNERS` (4) | 清除当前的系统告警提示 |
| `/snap reload` | `mcbtrfs:admin` | `OWNERS` (4) | 重新加载配置文件 |

> [!TIP]
> 
> 按创建者筛选时，如果名称包含空格或中文等非 ASCII 字符，请用引号包裹，例如 `/snap list by "Cmd Block"`。使用 Tab 键自动补全会自动处理引号。

#### 回档操作流程

1. 执行 `/snap restore <id>`（或在 `/snap list`、`/snap info <id>` 中点击回档按钮自动填入命令）。
2. 在确认有效期内（默认 30 秒），**由同一发起人**执行 `/snap restore confirm <id>`（或点击聊天栏中的 `[确认]` 按钮）。
3. 确认后，模组会将回档任务记录写入 `state/restore-journal.json`，并开始全服关服倒计时广播（默认 10 秒）。在倒计时结束前，任何拥有 `restore` 权限的管理员均可执行 `/snap restore cancel` 取消。
4. 倒计时归零后，服务端断开玩家连接、正常保存停机，并以 `restore.restartExitCode`（默认 `42`）退出。若已配置 `systemd` 或外层启动脚本，服务端将自动重启。
5. 下次启动加载世界前，模组会将目标快照克隆为可写子卷并与 `world/` 原子替换；同时默认将替换下来的旧存档保存为 `PRE_RESTORE` 快照（以便误回档后恢复），更新 `latest` 软链接后正常开服。

#### 配合外部工具进行异地备份（`latest` 软链接）

模组会在 `<snapshotDir>/<level-name>/latest` 维护一个指向最新常规快照（不含 `PRE_RESTORE`）的相对路径软链接，并在每次创建快照或回档后原子更新：

```text
<snapshotDir>/<level-name>/latest -> entries/000042_20261125-180500_auto/subvol
```

你可以使用 `rsync`、`restic`、`borg` 或 `btrfs send` 等外部工具直接读取 `<snapshotDir>/<level-name>/latest/` 进行异地备份，无需自行解析快照目录名，也不会受到快照创建或清理过程的干扰。

---

### 5. 注意事项与数据安全

#### 文件系统与性能调优

- **挂载 `-o user_subvol_rm_allowed`：** 未挂载该参数时，普通用户无法直接调用内核接口删除子卷，只能回退到逐个删除文件。对于文件极多的大型存档，回退删除耗时更长且会产生较多元数据 I/O（可通过设置 `retention.pruneAfterCreate: false` 将清理推迟到凌晨 `dailyPruneTime` 来缓解）。打开该参数后，普通用户则能直接使用内核接口一次性删除整个子卷，耗时和 I/O 压力都极低，但存在一定的安全风险（该操作不会递归检查子卷内部的文件权限，所以只要当前用户拥有子卷本身及其父目录的权限，就可以删除内部所有文件，即使它们可能属于其他用户），请根据自己的实际情况取舍。
- **避免开启 Btrfs `qgroup` 配额：** 开启 Btrfs 配额组（`qgroup`）可能会导致内核在创建和删除快照时耗费大量时间计算空间账目，明显拖慢快照操作。
- **不要对 `world/` 设置 `chattr +C`（`NOCOW`）：** 一旦对子卷创建了快照，Btrfs 仍会对共享数据块强制执行写时复制；设置 `+C` 不仅无法跳过 CoW，还会禁用 Btrfs 的数据校验和与透明压缩。
- **关闭同步区块写入：** 本模组（及其他同类模组）在创建快照前会临时关闭自动保存并立即保存当前的存档，其中“保存当前的存档”这一步会阻塞服务端主线程。在原版 MC 默认的同步区块写入模式下，每次写入区块文件时，服务端都会强制操作系统将文件立即刷写到磁盘，从而带来极大的 I/O 开销并且延长保存耗时，在多人在线的服务器上可能导致数秒的掉刻。将 `server.properties` 中的 `sync-chunk-writes` 设为 `false` 后，服务端将不再强制等待新数据落盘，从而极大减少主线程被阻塞的时间。**绝大多数情况下，这并不会降低数据的安全性**：即使 MC 服务端异常崩溃，操作系统仍会负责将文件同步到磁盘，当且仅当异常断电时才有数据丢失的风险。而如果你的服务器托管在可靠的商业云服务上，这个风险可以忽略不计；仅当你在没有 UPS 的家用电脑上开服时，你才需要考虑牺牲性能换取安全性。

#### 数据安全与回档异常情况说明

- **本地快照不能替代异地备份：** Btrfs 快照与 `world/` 位于同一文件系统并共享底层数据块，只能防范熊孩子破坏、配置失误或逻辑层面的坏档，**无法抵御硬盘物理损坏、阵列崩溃或文件系统级损坏**。请务必配合 `latest` 软链接定期将备份同步到其他硬盘或异地服务器。
- **切勿在运行期间手动修改 `snapshots/` 内部文件：** `entries/` 下的快照子卷处于只读保护状态，请勿在服务端运行时强行将其改为可写，或手动增删改 `entries/`、`.staging/`、`.trash/`、`state/` 中的文件。
- **回档倒计时期间手动关服的注意事项：** 执行 `/snap restore confirm <id>` 后，回档任务会**立即**写入 `snapshots/<level-name>/state/restore-journal.json`。如果在倒计时期间你直接执行 `/stop` 或发送 `SIGTERM` 关服而没有先执行 `/snap restore cancel`，服务端虽然不会触发自动重启退出码，**但下次开服时仍会继续执行该回档任务**。若想在关服状态下取消回档，请在开服前手动删除 `snapshots/<level-name>/state/restore-journal.json`。
- **回档失败时的保护机制：**
  - *替换前出错：* 若在替换存档前发现目标快照缺失或磁盘空间不足，模组会直接中止回档并清理 `restore-journal.json`，原 `world/` 保持原样不受影响。
  - *替换后归档出错：* 一旦新存档子卷替换生效，模组不会再将存档退回。若此后将旧存档归档为 `PRE_RESTORE` 快照失败（例如磁盘空间刚好耗尽），被替换下来的旧世界**不会被删除**，而是会保留在 `world/` 同级目录下的 `.world.unarchived_<时间戳>`（或 `.world.restore_staging_*`）中，供管理员手动取回。
  - *检测到外部替换时阻止启动：* 若回档中途发生崩溃，且你在重启前手动将 `world/` 替换成了其他未知子卷，模组会拒绝启动以防误覆盖数据。
- **留足 Btrfs 可用空间与元数据余量：** 当 Btrfs 未分配空间耗尽时，即使 `df` 显示仍有可用数据空间，也可能因**元数据（Metadata）空间不足**而报错 `ENOSPC` 甚至触发只读保护。建议保持默认的 `storage.minFreeSpaceGiB`（`5.0 GiB`）与 `storage.minMetadataHeadroomMiB`（`512 MiB`），并确保自动快照开启了数量上限（`retention.auto.unlimited: false`）。当剩余空间低于安全底线时，模组会暂停创建新快照并阻止回档，但不会强制删除历史快照。

---

<a id="building-zh"></a>

### 6. 源码构建与架构文档

```bash
./gradlew build
```

- 默认执行编译、单元测试及 Linux UAPI 结构体对齐校验（当系统安装有 `gcc` 与 `<linux/btrfs.h>` 时）。当 `BTRFS_TEST_DIR`（或 `build/`）位于 Btrfs 文件系统上时会自动执行真实内核子卷集成测试，非 Btrfs 环境下自动跳过。
- **底层架构与实现细节：** 请参阅 [DESIGN.md](DESIGN.md)。
- **开源协议：** [AGPL-v3](LICENSE)
