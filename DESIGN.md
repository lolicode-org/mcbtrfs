# Btrfs Snapshot Mod — Architecture & Design Specification

> **Status:** Design Specification v2 (Aligned & Locked)  
> **Target Runtime:** Minecraft `26.3` Dedicated Server (`"environment": "server"`), Fabric Loader `>=0.20.1`, Fabric API `0.166.2+26.3`, Kotlin `2.4.21`, **Java 25 LTS**  
> **Default Package Namespace:** `org.lolicode.mcbtrfs` *(configurable prior to implementation)*

---

## 1. Overview, Goals & Design Principles

`mcbtrfs` is a Linux dedicated-server Fabric mod that leverages Btrfs copy-on-write (CoW) subvolume snapshots to back up, manage, and roll back Minecraft world save data in milliseconds with minimal tick impact and zero external CLI runtime dependencies.

### Core Design Principles

1. **Zero Privilege Escalation:**  
   The Minecraft server process runs strictly as an unprivileged user (never `root`, never `CAP_SYS_ADMIN`, no `setuid`/`sudo` helpers). Btrfs snapshot creation (`BTRFS_IOC_SNAP_CREATE_V2`), subvolume inspection (`BTRFS_IOC_GET_SUBVOL_INFO`, `BTRFS_IOC_FS_INFO`, `BTRFS_IOC_SPACE_INFO`), and toggling owned subvolumes between `ro` and `rw` (`BTRFS_IOC_SUBVOL_SETFLAGS`) require only standard filesystem ownership/write permissions on modern Linux kernels. When mounted with `-o user_subvol_rm_allowed`, deletion uses $O(1)$ `BTRFS_IOC_SNAP_DESTROY_V2`; otherwise, it falls back transparently to symlink-safe recursive `unlinkat` + `rmdir()`.
2. **Self-Contained Java 25 FFM Kernel Layer:**  
   All Linux/Btrfs syscalls and `ioctl`s are invoked directly in-process via Java 25 Foreign Function & Memory (`java.lang.foreign`), removing any runtime dependency on `btrfs-progs` or GNU `coreutils` (`mv --exchange`) and avoiding `fork`/`posix_spawn` overhead from a large JVM heap.
3. **Admin-First Fail-Fast Startup Preflight:**  
   The mod **never** silently creates or migrates `world/` into a Btrfs subvolume. On startup (inside `PreLaunchEntrypoint`, before any mod initializes), it validates the filesystem topology and blocks server boot with clear sysadmin remediation instructions if misconfigured.
4. **Crash-Consistent Metadata, Monotonic Numeric IDs & Atomic Transitions:**  
   User commands address snapshots strictly by monotonic positive integers (`1, 2, 3, ...`), eliminating path-traversal input risks and simplifying UX. Snapshots live in self-contained envelope directories promoted via atomic `rename(2)` + `fsync(2)`, with an atomic `latest` symlink exposing the newest world snapshot to external sync tools. Restore swaps use `renameat2(..., RENAME_EXCHANGE)` backed by a subvolume-UUID journal (`state/restore-journal.json`).
5. **Audience-Appropriate Messaging & Server-Side i18n:**  
   In-game messages are rendered server-side into localized `Component.literal(...)` text (`en_us` and `zh_cn`, requiring no client mod) written concisely for server moderators without Linux/filesystem jargon, while detailed kernel/storage diagnostics go to server logs and console.

---

## 2. Filesystem Topology, Early-Boot Hook & `systemd` Lifecycle

### 2.1 Required On-Disk Topology

```text
<server_root>/                     # Btrfs mount or parent directory (writable by MC UID)
├── world/                         # MUST be an inline Btrfs subvolume (ino == 256), NOT a mountpoint
│   ├── region/
│   ├── DIM-1/                     # Plain directories inside world/ (NO nested subvolumes!)
│   ├── carpet.conf / ledger.db    # World-scoped mod data captured atomically with chunks
│   └── ...
└── snapshots/                     # Configurable snapshot root, OUTSIDE world/ on the SAME Btrfs fsid
    └── <level-name>/              # Auto-created directory (or subvolume) owned by MC UID
        ├── latest -> entries/000042_20261125-180500_auto/subvol
        ├── entries/
        ├── .staging/
        ├── .trash/
        └── state/
```

**Why `world/` must be an inline child subvolume (not an `/etc/fstab` mountpoint):**  
Linux VFS rejects `renameat2(..., RENAME_EXCHANGE)` with `-EBUSY` if either target is an active VFS mount root. Mounting a subvolume directly onto `<server_root>/world` breaks atomic restore swaps. Instead, `<server_root>` (or a parent worlds directory) is mounted, and `world/` is created inside it via `btrfs subvolume create world`.

### 2.2 Early-Boot Hook: `PreLaunchEntrypoint` Only (Maximum Mod Compatibility)

All early-boot preflight checks and staged restore swaps execute exclusively in Fabric's **`PreLaunchEntrypoint`** (`onPreLaunch()`):
- **Why `PreLaunchEntrypoint` (and no `Main` head Mixin):** In Fabric's boot sequence, `PreLaunchEntrypoint` executes *before* Minecraft `Bootstrap` and *before* every mod's `ModInitializer.onInitialize()`. World-touching mods such as Ledger (`SERVER_STARTING`) or Carpet (`loadLevel`) have not been initialized or opened any files inside `world/`.
- **Resolving `world/` before Minecraft boots:**
  1. Inspect `FabricLoader.getInstance().getLaunchArguments(true)`: if `--help`/`-help`, `--version`/`-version`, or `--initSettings`/`-initSettings` is present, return immediately without running preflight.
  2. Resolve relative to the process working directory (`Path.of("")`, matching Vanilla `net.minecraft.server.Main` rather than `FabricLoader.gameDir`). Check `<workingDir>/eula.txt`: if `eula=true` is not yet set (fresh server setup), skip preflight so Vanilla can generate initial files cleanly.
  3. Resolve universe directory from `--universe`/`-universe` (default `<workingDir>`) and world name from `--world`/`-world`, falling back to `level-name` in `<workingDir>/server.properties` (default `"world"`).

### 2.3 Early-Boot Preflight Checks

| # | Check | Method | On Failure |
| :-: | :--- | :--- | :--- |
| 1 | Paths exist & `world/` is directory | `Files.isDirectory(worldDir, NOFOLLOW_LINKS)` | **Block startup** (log sysadmin setup guide) |
| 2 | Both `world/` and `<snapshot_dir>` reside on Btrfs | `FileStore.type() == "btrfs"` **and** `BTRFS_IOC_FS_INFO` ioctl succeeds | **Block startup** |
| 3 | Same Btrfs filesystem (`fsid` equality) | `BTRFS_IOC_FS_INFO` 16-byte `fsid` match *(never compare `st_dev`: Btrfs assigns distinct synthetic `st_dev` per subvolume)* | **Block startup** |
| 4 | `world/` is a Btrfs subvolume root | `Files.readAttributes(world, "unix:ino", NOFOLLOW_LINKS)` == `256L` (`BTRFS_FIRST_FREE_OBJECTID`) **and** `BTRFS_IOC_GET_SUBVOL_INFO` succeeds | **Block startup** |
| 5 | `world/` is not a VFS mount root | Parse `/proc/self/mountinfo` canonical mount points | **Block startup** (explain `RENAME_EXCHANGE` `-EBUSY` conflict) |
| 6 | `<snapshot_dir>` outside `world/` & `level-name` contained | Canonical real paths: `!snapshotDir.startsWith(worldRealDir)` and `levelSnapDir.startsWith(snapshotRoot)` | **Block startup** |
| 7 | Write/exec permissions | Verify MC UID can write/create inside `<world_parent>` and `<snapshot_dir>` | **Block startup** |
| 8 | Zero nested subvolumes inside `world/` | Walk `world/` with `NOFOLLOW_LINKS`; fail if any child directory has `unix:ino == 256L` | **Block startup** *(Btrfs snapshots silently skip nested subvolumes)* |
| 9 | `FS_NOCOW_FL` (`chattr +C`) audit | `FS_IOC_GETFLAGS` check for `FS_NOCOW_FL` (`0x00800000`) on `world/`, `world/dimensions/<ns>/<dim>/region` (26.1+), and legacy `region`/`DIM-1/region`/`DIM1/region` if present | **Non-blocking `WARN` in console** *(snapshots force CoW on shared extents anyway while `+C` disables data checksums & compression)* |

### 2.4 `systemd` Restore-Restart Signaling vs. Normal `/stop`

Production `systemd` units typically set `Restart=on-failure` so in-game `/stop` (exit code `0`) leaves the server stopped rather than looping back up. To trigger an automatic restart for a staged restore while keeping normal `/stop` working—and without swallowing real crash exit codes:

1. **Composable Shutdown Exit Hook (`DedicatedServerMixin` on `onServerExit`):**  
   `DedicatedServer.onServerExit()` runs at the very end of `MinecraftServer.runServer()`'s `finally` block—**after** `stopServer()` has saved worlds/closed `session.lock` and **after** `ServerLifecycleEvents.SERVER_STOPPED` has finished for all mods. In Minecraft 26.3, `onServerExit()` returns normally without calling `System.exit`, while `Main$1` ("Server Shutdown Thread") calls `dedicatedServer.halt(true)` $\rightarrow$ `serverThread.join()`.
   - Config field `restore.restartExitCode: Int?` defaults to `42`. Setting `null` or `0` disables exit-code override completely so external wrapper scripts can inspect `state/restore-journal.json` on their own.
   - **Deadlock-free non-clobber guard:** At `@At("TAIL")` of `DedicatedServer.onServerExit()` (priority `2000`), if `cleanRestoreHaltArmed == true`, `!serverCrashed` (tracked via `MinecraftServerMixin` on `onServerCrash`), and `restartExitCode` is `1..255`, the mod spawns a non-daemon `mcbtrfs-exit` helper thread that calls `serverThread.join()` first (so `Main$1` never deadlocks waiting on `"Server thread"`) and then invokes `System.exit(restartExitCode)`.
2. **Recommended `systemd` Unit Snippet (Zero Wrapper Script):**
   ```ini
   [Service]
   Restart=on-failure
   SuccessExitStatus=42
   RestartForceExitStatus=42
   TimeoutStopSec=90s
   ```
   *(Works out-of-the-box even with plain `Restart=on-failure`; adding `SuccessExitStatus=42` + `RestartForceExitStatus=42` records the restore restart as a clean status in `systemctl`.)*
3. **External Wrapper Script Alternative (`"restartExitCode": null`):**  
   Admins using custom launch loops can set `"restartExitCode": null` and check `[ -f snapshots/<world>/state/restore-journal.json ]` after the JVM exits.

---

## 3. On-Disk Envelope Layout, Monotonic IDs & `latest` Symlink

```text
<snapshot_dir>/<level-name>/
├── latest -> entries/000042_20261125-180500_auto/subvol
├── entries/
│   └── 000042_20261125-180500_auto/   # Envelope directory (<zeroPad6Id>_<yyyyMMdd-HHmmss>_<trigger>)
│       ├── subvol/                    # Read-only Btrfs snapshot (BTRFS_SUBVOL_RDONLY)
│       └── meta.json                  # Immutable creation metadata + mutable {pinned, note}
├── .staging/
│   └── 000043_20261125-183500_auto/   # Transient build dir during CREATE (swept on crash)
├── .trash/
│   └── 000010_20261124-120000_auto/   # Logically deleted envelopes awaiting physical reclaim
└── state/
    ├── id-counter.json                # Monotonic numeric ID watermark
    └── restore-journal.json           # Single-restore swap journal (present only when staged)
```

### 3.1 Pure Numeric Monotonic Snapshot IDs (`1, 2, 3, ...`)
- Every snapshot receives a strictly increasing positive integer ID (`id: Long >= 1`). **Deleted or pruned IDs are never reused or shifted**, ensuring a moderator running `/snap delete 12` can never hit a different snapshot if auto-prune runs concurrently.
- All commands parse snapshot IDs strictly via Brigadier `LongArgumentType.longArg(1)`. User input is **never** interpolated into filesystem paths, eliminating path-traversal risks by construction.
- **Crash-Safe ID Allocation (`state/id-counter.json`):**  
  Stores `{"lastId": 42}`. On startup, the coordinator computes:
  `nextId = max(counter.lastId, maxIdAcross(entries, .staging, .trash)) + 1`
  so even power loss before updating `id-counter.json` can never produce duplicate IDs.
- **Internal Directory Mapping:**  
  Envelope directories are named `<paddedId>_<yyyyMMdd-HHmmss>_<trigger>` using `id.toString().padStart(6, '0')` (minimum 6 digits, e.g. `000042_20261125-180500_auto`, expanding naturally without truncation to `1000000_...` and beyond once IDs pass `999999`). All internal lookup and ordering use the numeric `id: Long` in `meta.json` rather than string length or lexical sort (`ls -v` also sorts natural numeric prefixes past 6 digits cleanly).

### 3.2 Atomic `latest` Symlink Lifecycle
To let external sub-server sync or off-site backup tools (`rsync`, `btrfs send`) locate the newest snapshot without scanning or risking `ENOENT` races:
- **Location & Relative Target:** `<snapshot_dir>/<level-name>/latest` points via **relative path** to `entries/<dirName>/subvol` (directly exposing `level.dat`, `region/`, etc., and surviving container bind-mounts at differing host paths).
- **Zero-Window Atomic Update:** Never `unlink` `latest` before recreating it. Instead:
  1. `unlinkIfExists(".latest.tmp")`
  2. `Files.createSymbolicLink(".latest.tmp", Path.of("entries", dirName, "subvol"))`
  3. POSIX atomic `rename(".latest.tmp", "latest")` + `fsync(<level-dir>)`
- **Repoint / Cleanup Rules:**
  - Updated on every committed normal `CREATE` (`SCHEDULED`, `MANUAL`, `STARTUP`, `SHUTDOWN`).
  - After a **restore**, `PRE_RESTORE` archival does *not* claim `latest`; instead, `latest` atomically points to the **restored target snapshot** so external sync tools immediately reflect the restored world rather than the displaced pre-restore backup.
  - Reconciled on startup and **before** moving to `.trash/` in `DELETE` / `PRUNE` Phase A (eliminating any dangling-symlink window, with rollback of `latest` if the move fails): an existing valid `latest` target is preserved as-is; if `latest` is missing, dangling, or its target is being deleted/pruned, `latest` atomically repoints to the newest remaining **non-`PRE_RESTORE`** snapshot (or is `unlink`ed if none remain).

### 3.3 `meta.json` Envelope Schema

```json
{
  "schemaVersion": 1,
  "id": 42,
  "dirName": "000042_20261125-180500_auto",
  "createdAtEpochMs": 1795601100000,
  "trigger": "SCHEDULED",
  "pinned": false,
  "note": "",
  "restoreTargetId": null,
  "mcVersion": "26.3",
  "levelName": "world",
  "subvolId": 312,
  "subvolUuid": "f47ac10b-58cc-4372-a567-0e02b2c3d479",
  "parentSubvolUuid": "9a1b2c3d-4e5f-6789-0123-456789abcdef",
  "initiatorUuid": null,
  "initiatorName": "Scheduler",
  "saveDurationMs": 42,
  "ioctlDurationMs": 6
}
```

- `trigger` enum: `SCHEDULED`, `MANUAL`, `PRE_RESTORE`, `STARTUP`, `SHUTDOWN`.
- **Editing `pinned` or `note`:** Writes `meta.json.tmp` $\rightarrow$ `FileChannel.force(true)` $\rightarrow$ atomic `rename` to `meta.json` $\rightarrow$ `fsync(entries/<dirName>)`. `subvol/` remains untouched and strictly `ro=true`.

### 3.4 `state/restore-journal.json` Schema

```json
{
  "schemaVersion": 1,
  "phase": "STAGED",
  "targetId": 42,
  "targetDirName": "000042_20261125-180500_auto",
  "targetSubvolUuid": "f47ac10b-58cc-4372-a567-0e02b2c3d479",
  "preRestoreId": 43,
  "preRestoreDirName": "000043_20261125-182011_pre-restore",
  "originalWorldUuid": null,
  "newWorldUuid": null,
  "stagingSubvolName": ".world.restore_staging_43",
  "initiatorUuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5",
  "initiatorName": "AdminPlayer",
  "requestedAtEpochMs": 1795602011000
}
```

`phase` transitions: `STAGED` $\rightarrow$ `PREPARING` $\rightarrow$ `READY_TO_SWAP` $\rightarrow$ `SWAPPED_PENDING_ARCHIVE` $\rightarrow$ *(deleted on completion)*.

---

## 4. Portable Java 25 FFM Kernel Layer (`x86_64` & `aarch64`)

All kernel calls are isolated behind a `BtrfsOps` interface with a production `NativeBtrfsOps` implementation using `java.lang.foreign.Linker` and `MemoryLayout.structLayout(...)` (enabling mock implementations in non-Btrfs unit tests). Server launch scripts pass `--enable-native-access=ALL-UNNAMED` to suppress JVM restricted-call warnings.

### 4.1 Avoiding the 3 Classic `x86_64` vs. `aarch64` Linux ABI Traps

| Trap | Why Naive FFM Breaks on `aarch64` | Design Mitigation |
| :--- | :--- | :--- |
| **`<fcntl.h>` flag mismatch** | `O_DIRECTORY` (`0200000` vs `040000`) and `O_NOFOLLOW` (`0400000` vs `0100000`) have **swapped bit values** between `x86_64` and `aarch64`. | **Never pass `O_DIRECTORY`/`O_NOFOLLOW` to `open()`.** Open directory FDs via POSIX `opendir(const char*)` $\rightarrow$ `dirfd(DIR*)` $\rightarrow$ `closedir(DIR*)` after `NOFOLLOW_LINKS` checks. |
| **`libc` `struct stat` divergence** | `struct stat` has different field order, sizes, and padding on `x86_64` vs `aarch64`. | **Never bind `stat`/`fstat`.** Use JDK `Files.readAttributes(path, "unix:ino,mode,uid", NOFOLLOW_LINKS)` + kernel UAPI `BTRFS_IOC_GET_SUBVOL_INFO`. |
| **Variadic `ioctl` ABI** | `ioctl(int fd, unsigned long request, ...)` is variadic in C; omitting variadic metadata violates AAPCS64 rules on `arm64`. | Bind `ioctl` with `Linker.Option.firstVariadicArg(2)` and `Linker.Option.captureCallState("errno")`. |

### 4.2 Linux UAPI Fixed-Width Structs & Computed `_IOC` Constants

Every struct in `<linux/btrfs.h>` uses fixed-width `__u8`, `__u16`, `__u32`, `__u64`, `__s64` fields with explicit padding, making layouts identical on `x86_64` and `aarch64`:

- **Computed `_IOC` Request Numbers (`<asm-generic/ioctl.h>`, identical on `x86_64` & `aarch64`):**
  ```kotlin
  private fun ioc(dir: Long, type: Char, nr: Long, size: Long): Long =
      (dir shl 30) or (type.code.toLong() shl 8) or nr or (size shl 16)
  ```
  - `BTRFS_IOC_SNAP_CREATE_V2 = _IOW(0x94, 23, VOL_ARGS_V2.byteSize())` (`4096` bytes)
  - `BTRFS_IOC_SUBVOL_GETFLAGS = _IOR(0x94, 25, JAVA_LONG.byteSize())` (`8` bytes)
  - `BTRFS_IOC_SUBVOL_SETFLAGS = _IOW(0x94, 26, JAVA_LONG.byteSize())` (`8` bytes)
  - `BTRFS_IOC_FS_INFO = _IOR(0x94, 31, FS_INFO_ARGS.byteSize())` (`1024` bytes)
  - `BTRFS_IOC_SPACE_INFO = _IOWR(0x94, 20, SPACE_ARGS_HEADER.byteSize())` (`16` bytes header + $N \times 24$ bytes `btrfs_ioctl_space_info`, queried in a 2-pass slot-count call)
  - `BTRFS_IOC_GET_SUBVOL_INFO = _IOR(0x94, 60, GET_SUBVOL_INFO_ARGS.byteSize())` (`504` bytes — `btrfs_ioctl_timespec` has `__u64 sec` + `__u32 nsec` + `4` bytes explicit trailing alignment padding = `16` bytes)
  - `BTRFS_IOC_SNAP_DESTROY_V2 = _IOW(0x94, 63, VOL_ARGS_V2.byteSize())` (`4096` bytes)
  - `FS_IOC_GETFLAGS = _IOR('f', 1, JAVA_LONG.byteSize())` *(8-byte zeroed segment; read `JAVA_INT` at offset `0`)*
- **Additional `libc` bindings:** `opendir`, `dirfd`, `closedir`, `fsync`, `syncfs`, `rmdir`, `rename`, and `renameat2(AT_FDCWD = -100, ..., RENAME_EXCHANGE = 2)`.

---

## 5. Operation Lifecycles, World Quiescing & Recovery State Machines

### 5.1 Snapshot Creation & Deterministic Allocation-Free `noSave` Restoration

```mermaid
sequenceDiagram
    participant SW as "SnapshotWorker Thread"
    participant ST as "ServerThread (Main Tick)"
    participant FS as "Btrfs Kernel"

    Note over SW: 1. Check disk/metadata space headroom & allocate monotonic ID
    SW->>FS: Create .staging/<dirName>/ + fsync
    SW->>ST: Schedule synchronous ServerThread quiesce task
    Note over ST: 2. Pre-allocate levels[] & priorNoSave[] arrays
    ST->>ST: try: Set ServerLevel.noSave = true (all loaded levels)
    ST->>ST: server.saveEverything(suppressLog, flush=true, force=true)
    ST->>FS: BTRFS_IOC_SNAP_CREATE_V2 (BTRFS_SUBVOL_RDONLY) -> .staging/<dirName>/subvol
    ST->>ST: finally: Indexed loop restoring exact priorNoSave[i] (zero heap allocation!)
    ST-->>SW: Return (saveMs, ioctlMs) or Throwable
    Note over SW: 3. Post-snapshot commit
    SW->>FS: BTRFS_IOC_GET_SUBVOL_INFO -> subvolUuid
    SW->>FS: Write meta.json.tmp -> fsync -> rename to meta.json
    SW->>FS: Atomic rename .staging/<dirName> -> entries/<dirName> + fsync(entries)
    SW->>FS: Atomic rename .latest.tmp -> latest
    SW->>SW: Refresh volatile catalog, optionally reset schedule timer & enqueue prune
```

**Why Allocation-Free `try / finally` Needs No Tick Watchdog:**
- Because `noSave` mutation, `saveEverything(flush=true, force=true)`, and `BTRFS_IOC_SNAP_CREATE_V2` run **synchronously inside a single `ServerThread` invocation** (never split across asynchronous multi-tick callbacks), the JVM guarantees `finally` executes on normal return, any `Exception`, and any `Error`.
- By pre-allocating `val levels: Array<ServerLevel>` and `val priorNoSave: BooleanArray` *before* the `try` block and restoring via a plain indexed `for` loop inside `finally`:
  - Even an `OutOfMemoryError` cannot abort `finally` partway through.
  - Pre-existing `/save-off` states set manually by an admin on any dimension are preserved verbatim.
  - Hard process death (`SIGKILL` / power cut) requires no cleanup because `ServerLevel.noSave` is purely an in-memory field (never persisted to `level.dat`).
  - No `END_SERVER_TICK` watchdog is needed (avoiding false interference when an admin runs `/save-off` manually).
- **Slow `ioctl` Diagnostic:** If `ioctlDurationMs > slowIoctlWarnMs` (default `500ms`), log a console `WARN` noting possible legacy Btrfs `qgroup` overhead.

### 5.2 Two-Phase Deletion & Yielding `.trash/` Sweeper

```mermaid
stateDiagram-v2
    [*] --> Committed : "entries/<dirName>"
    Committed --> Trashed : "Phase A: atomic rename to .trash/<dirName> + repoint latest (~2ms)"
    Trashed --> RwFlipped : "Phase B1: BTRFS_IOC_SUBVOL_SETFLAGS(ro=false)"
    RwFlipped --> Reclaimed : "Phase B2: BTRFS_IOC_SNAP_DESTROY_V2 succeeds (user_subvol_rm_allowed)"
    RwFlipped --> BatchUnlink : "Phase B2 returns -EPERM / -EOPNOTSUPP"
    BatchUnlink --> YieldPaused : "Priority op (CREATE/DELETE/PIN) pending -> yield between batches"
    YieldPaused --> BatchUnlink : "Priority op done -> resume SecureDirectoryStream unlinkat"
    BatchUnlink --> Reclaimed : "Empty subvol -> rmdir(subvol) + rm meta.json + rmdir(.trash/<dirName>)"
    Reclaimed --> [*]
```

1. **Phase A (Instant Logical Delete, <2ms):** Verifies snapshot `<id>` exists, `pinned == false`, and `targetId != id` in `restore-journal.json`. Atomically `rename`s `entries/<dirName>` $\rightarrow$ `.trash/<dirName>`, updates `latest` symlink if needed, `fsync`s parent dirs, and refreshes the in-memory catalog.
2. **Phase B (Physical Reclaim on `SnapshotWorker`):**
   - Flip `.trash/<dirName>/subvol` to `rw` (`flags = 0`) via `BTRFS_IOC_SUBVOL_SETFLAGS`.
   - Try `BTRFS_IOC_SNAP_DESTROY_V2` ($O(1)$ kernel drop when `user_subvol_rm_allowed` is mounted).
   - On `-EPERM` / `-EOPNOTSUPP`, recursively delete contents via `java.nio.file.SecureDirectoryStream` (`openat`/`unlinkat`, **never following symlinks**, immune to symlink escapes and TOCTOU races) in batches of `unlinkBatchSize` (default `128`), pausing between batches whenever a priority op (`CREATE`, `DELETE` Phase A, or `PIN`/`UNPIN`) arrives so `unlink()` metadata writes never contend with `btrfs_commit_transaction()`. Finish with `rmdir(subvol)`, unlink `meta.json`, and `rmdir(.trash/<dirName>)`.

### 5.3 Staged Restore, Shutdown Countdown & Early-Boot Swap

#### In-Game Staging & Countdown
1. `/snap restore <id>` validates `<id>` and opens a 30-second confirmation window tied to the initiator's UUID (or console).
2. `/snap restore confirm <id>` (must match `<id>` and be run by the same initiator; any authorized operator may `/snap restore cancel`) writes `state/restore-journal.json` (`phase = STAGED`) immediately, transitions lifecycle state to `DRAINING_RESTORE` (orthogonal to active worker activity), broadcasts a localized ~10-second countdown to players and console, and halts the server when the countdown reaches `0`. If an external `SIGTERM` or manual `/stop` interrupts before `0`, `restore-journal.json` remains staged for the next manual start, but `restartExitCode` is **not** armed so `systemd` stays stopped.
3. On clean `SERVER_STOPPED` (late phase, strictly after `stopServer()` flushes all worlds without throwing), `RestoreShutdownController` arms `restartExitCode` only if the countdown itself triggered the halt.

#### Early-Boot Execution (`PreLaunchEntrypoint`)

```mermaid
flowchart TD
    A["PreLaunch: state/restore-journal.json exists?"] -->|No| Z["Queue .staging/.trash sweep & continue boot"]
    A -->|Yes| B{"Inspect phase & live world/ subvolUuid"}

    B -->|"STAGED or PREPARING"| C["Validate target subvol, UUID & free space"]
    C -->|"ANY ERROR (Fail-Open)"| FO["Log ERROR banner + store in-memory RestoreFailureAlert + cleanup staging + delete journal"]
    FO --> Z
    C -->|OK| D["Create RW snapshot clone at <world_parent>/.world.restore_staging_<preRestoreId>"]
    D -->|Error| FO
    D -->|OK| E["Record originalWorldUuid, newWorldUuid, phase=READY_TO_SWAP + fsync"]

    E --> F["renameat2(world, .world.restore_staging_<preRestoreId>, RENAME_EXCHANGE) + fsync"]
    B -->|"READY_TO_SWAP & worldUuid == originalWorldUuid"| F
    B -->|"READY_TO_SWAP & worldUuid == newWorldUuid"| G["Swap already committed! Set SWAPPED_PENDING_ARCHIVE"]
    B -->|"READY_TO_SWAP & worldUuid == NEITHER"| FC["FAIL-CLOSED: External world tampering detected; block boot with recovery instructions"]

    F -->|"Error before swap"| FO
    F -->|OK| G
    B -->|"SWAPPED_PENDING_ARCHIVE"| G

    G --> H["Create RO snapshot of .world.restore_staging_<preRestoreId> -> .staging/<preRestoreDir>/subvol"]
    H --> I["Write meta.json (PRE_RESTORE) + promote to entries/ + point latest -> target"]
    I --> J["Delete .world.restore_staging_<preRestoreId> + remove restore-journal.json"]
    J --> Z
```

- **Point-of-No-Return & Unique Staging Subvolume:** Every staged restore receives a unique `stagingSubvolName = .world.restore_staging_<preRestoreId>`, and `PREPARING` never deletes a pre-existing directory unless `getSubvolInfo` verifies it is an unswapped clone of `targetSubvolUuid`. Once `renameat2(..., RENAME_EXCHANGE)` returns normally, `failOpen` is never invoked: post-swap `fsync` or journal-update errors log warnings and proceed straight to archival (on power loss, `READY_TO_SWAP` + `liveWorldUuid == newWorldUuid` recovers cleanly).
- **Cross-Subvolume Safe Archival:** Taking a `RO` snapshot (`SNAP_CREATE_V2`) from the staging subvolume into `entries/<preRestoreDir>/subvol` avoids `-EXDEV` even if `<snapshot_dir>` is a separate subvolume on the same Btrfs `fsid`. If archival fails after the swap has committed, the displaced world is renamed to a unique `.world.unarchived_<epoch>` preservation path in `<world_parent>` (and even if that rename fails, its unique `.world.restore_staging_<preRestoreId>` name prevents future restores from overwriting it) while the restored world still boots with a `PRE_RESTORE_ARCHIVE_FAILED` session alert.
- **One-Time Session-Scoped Alerts (In Memory):**  
  If a restore fails open *before* `RENAME_EXCHANGE` or post-swap archival fails:
  1. Detailed technical failure reasons are logged as an `ERROR` banner on the server console.
  2. An in-memory `RestoreFailureAlert` + `notifiedPlayers: MutableSet<UUID>` is held for the current server run (no `alerts.json` persisted across restarts).
  3. On `ServerPlayConnectionEvents.JOIN`, any player with `mcbtrfs:restore` or `mcbtrfs:admin` (`PermissionLevel.OWNERS` fallback) **or** `player.uuid == initiatorUuid` receives a clean, operator-friendly notice **once** (`notifiedPlayers.add(uuid)`).
  4. `/snap dismiss` (`mcbtrfs:admin`) clears the session alert early for anyone who has not logged in yet.

---

## 6. Concurrency, Queueing & Shutdown Drain Model

- **`ServerThread`:** Runs world quiesce (`noSave` + `saveEverything` + `SNAP_CREATE_V2`), commands, and shutdown hook.
- **`mcbtrfs-timer` (Daemon `ScheduledExecutorService`):** Polls scheduler and restore countdown every 500 ms and dispatches onto `server.execute(...)` (instead of `END_SERVER_TICK`, so restore countdowns, post-session snapshots, and nightly `dailyPruneTime` cleanups continue firing reliably even when Minecraft 26.3 enters `pause-when-empty-seconds` pause mode).
- **`SnapshotWorker` (`mcbtrfs-worker`):** Single serialized worker handling catalog commits, `latest` symlink updates, `.trash/` reclaim, space checks, and GFS pruning.
- **Lock-Free Pre-Indexed Read View:** Commands like `/snap list`, `/snap search`, `info`, and `status` read an immutable `volatile` `SnapshotCatalogView` rebuilt once on catalog mutations with zero lock contention. Category/trigger/pinned slices, `notedEntries`, case-insensitive creator indexes (`MANUAL` + `PRE_RESTORE` only), and deduplicated creator suggestion lists are pre-built on the worker thread so filtered lists and creator tab-completion run in $O(1)$ / bounded work on `ServerThread` with zero disk/network I/O.

| Incoming Operation | When `IDLE` | When `CREATING` | When `TRASH_RECLAIMING` | When `DRAINING_FOR_RESTORE` / `STOPPING` |
| :--- | :--- | :--- | :--- | :--- |
| **Scheduled `CREATE`** | Runs immediately | **Drop duplicate** *(max 1)* | **Pause `.trash/` batch unlink** & run `CREATE` immediately | **Drop** |
| **Manual `/snap create`** | Runs immediately | **Fail-fast** | **Pause `.trash/` batch unlink** & run `CREATE` immediately | **Fail-fast** |
| **Manual `/snap delete` / `pin` / `note`** | Phase A (<2ms) -> Phase B | **Fail-fast** | **Pause `.trash/` batch unlink** & run Phase A (<2ms) | **Fail-fast** |
| **Auto-prune** (post-create or nightly) | Runs Phase A -> Phase B | **Coalesce max 1** after `CREATE` | Coalesced behind active job | **Drop** |
| **Manual `/snap prune`** | Runs Phase A -> Phase B | **Fail-fast** | **Fail-fast** | **Fail-fast** |
| **`/snap restore confirm <id>`** | Stage + countdown | Stage + countdown, drain active job | Stage + countdown, drain active job | **Fail-fast** |

- **Two-Phase Shutdown (`SERVER_STOPPING` + Late `SERVER_STOPPED`):**
  1. In `SERVER_STOPPING` (`HEAD` of `stopServer()`), the coordinator stops the poll timer, transitions to `STOPPING`, immediately cancels any in-flight `WorldQuiescer` future (preventing a 60s deadlock because `runServer()` no longer drains `server.execute(...)`), and drains/joins `mcbtrfs-worker` up to `shutdownDrainTimeoutSeconds` (default `60s`). Unfinished `.trash/` batches safely resume on next boot.
  2. In a late phase of `SERVER_STOPPED` (`TAIL` of `stopServer()`, after all worlds are saved/closed and other mods' `SERVER_STOPPED` handlers have completed), if the restore countdown halted the server cleanly it arms `restartExitCode`; otherwise, if `snapshotOnShutdown == true`, no restore is staged, the server did **not** exit via `onServerCrash()`, and `mcbtrfs-worker` terminated cleanly, it takes a closed-world shutdown snapshot directly with zero worker contention.

---

## 7. Disk Space Telemetry & GFS Retention Policy

### 7.1 Dual Space Telemetry & Strict Block Policy
- Queries both `FileStore.usableSpace` (`statvfs`) and `BTRFS_IOC_SPACE_INFO` (`DATA`, `METADATA`, `GLOBAL_RSV`). Estimates allocatable unallocated headroom as `(usableBytes - dataFreeBytes).coerceAtLeast(0)`—which matches Linux `btrfs_statfs`'s own `btrfs_calc_avail_data_space()` across all single-disk and multi-device RAID profiles (`SINGLE`, `DUP`, `RAID0`, `RAID1`, `RAID10`, `RAID1C3`, `RAID1C4`, `RAID5`, `RAID6`, and asymmetric arrays) without requiring privileged `BTRFS_IOC_DEV_INFO` (`CAP_SYS_ADMIN`).
- **Strict Block + Alert Only:** Never deletes snapshots beyond configured retention rules. Below `warnFreeSpaceGiB` (default `10`), logs a warning and notifies online ops once per cycle; below `minFreeSpaceGiB` (default `5`) **or** when metadata free space inside allocated chunks is below `minMetadataHeadroomMiB` (default `512`) alongside `< 1 GiB` allocatable unallocated space or active global-reserve usage (regardless of how much free space sits inside `DATA` chunks; skipped on `mixed-bg`), blocks new snapshot creation with a clean moderator message, detailed console error, and one-time join alert for admins when booting into `CRITICAL` space.

### 7.2 Per-Category Retention Policy (`auto`, `preRestore`, `manual`)
- **Independent Category Pools:** Each category evaluates its own retention rule strictly among unpinned, unprotected snapshots of that category (`pinned == true` and any currently staged restore target are always immune and never consume quota slots):
  - **`retention.auto` (`SCHEDULED`, `STARTUP`, `SHUTDOWN`):** Full GFS policy (`unlimited = false` default, `keepLast = 12`, `keepHourly = 24`, `keepDaily = 7`, `keepWeekly = 4`, `keepMonthly = 6`).
  - **`retention.preRestore` (`PRE_RESTORE`):** Count-based policy (`unlimited = false` default, `keepLast = 10`), since GFS calendar buckets rarely fit pre-restore safety backups.
  - **`retention.manual` (`MANUAL`):** Full GFS policy (`unlimited = true` default, `keepLast = 20`, `keepHourly = 48`, `keepDaily = 14`, `keepWeekly = 8`, `keepMonthly = 12`).
- Setting `"unlimited": true` on any category completely bypasses automatic pruning for that category.
- GFS buckets are evaluated in `retention.bucketTimeZone` (`yyyy-MM-dd HH`, `yyyy-MM-dd`, ISO `YYYY-Www`, `yyyy-MM`, keeping newest snapshot per bucket).
- **Configurable Prune Execution Triggers:**
  - `retention.pruneAfterCreate: Boolean` (default `true`; set `false` on I/O-sensitive servers without `user_subvol_rm_allowed` to avoid daytime unlink churn).
  - `retention.dailyPruneTime: String?` (default `"04:00"` in `HH:mm` format, or `null`/`""` to disable off-peak nightly prune).

---

## 8. Scheduler, Manual Reset & Idle-Server Dirty Tracking

1. **Idle-Server Dirty Flag (`dirtySinceLastScheduledSnapshot`):**  
   Set `true` whenever a player joins or `playerCount > 0`. Evaluated **only** when the scheduled timer elapses (never on player disconnect, preventing relog spam):
   - `playerCount > 0` $\rightarrow$ take snapshot, keep `dirty = true`.
   - `playerCount == 0 && dirty == true` $\rightarrow$ take **one** post-session snapshot, set `dirty = false`.
   - `playerCount == 0 && dirty == false` $\rightarrow$ skip (preserving pre-grief history overnight).
2. **Delay Timer After Manual Snapshot (`schedule.resetTimerOnManual = true` default):**  
   When a manual `/snap create` succeeds at `T`, `nextScheduledRun` is pushed out to `T + intervalMinutes` (and `dirtySinceLastScheduledSnapshot` is updated to `playerCount > 0`), maximizing time coverage across retained snapshots.
3. **Optional Lifecycle Snapshots:** `snapshotOnStartup` (`false`) and `snapshotOnShutdown` (`true`).

---

## 9. Server-Side Localization, Commands, Permissions & Configuration

### 9.1 Server-Side Localization (`en_us` & `zh_cn`) & Copy Guidelines
- Bundled translation tables: `assets/mcbtrfs/lang/en_us.json` and `zh_cn.json`.
- Configured globally via `"language": "en_us"` (case/hyphen insensitive, e.g. `zh-cn` $\rightarrow$ `zh_cn`; unknown locale logs a config `WARN` and falls back to `en_us`; missing individual keys fall back to `en_us`).
- **Server-Side Rendering:** Because Vanilla clients lack server-only mod language files and would display raw translation keys for `Component.translatable(...)`, `ServerTranslator` formats messages server-side into styled `Component.literal(...)` trees (preserving colors, hover tooltips, and click-to-run commands).
- **Tone Split & Capability Isolation:** Player-facing chat messages stay concise and free of kernel/Btrfs internals (`errno`, `fsid`, `subvolUuid`, raw byte counts), which are written exclusively to SLF4J server logs. Host storage telemetry (free/total GiB, Btrfs metadata headroom, and low-space/metadata-exhaustion alerts) is strictly gated behind `mcbtrfs:admin`.

### 9.2 Command Tree (`/snapshot`, alias `/snap`) & 7-Node Capability Permissions

Uses `fabric-permission-api-v1` (`PermissionNode<Boolean>` + `PermissionEvents.ON_REQUEST` with Vanilla `PermissionLevel` fallbacks), consolidated into **7 orthogonal capability nodes**:

| Command | Permission Node | Vanilla Fallback | Description |
| :--- | :--- | :--- | :--- |
| `/snap` / `/snap help` | *(Any `/snap` permission)* | `PermissionLevel.ADMINS` | Permission-filtered interactive usage help (`/snap dismiss` shown only when an alert is active). |
| `/snap list [filter] [page]` | `mcbtrfs:view` | `PermissionLevel.ADMINS` | Paginated 10-line list (header + 8 entries + action footer with `[Filter]`/`[Search]`). Supports presets `auto`, `scheduled`, `startup`, `shutdown`, `manual`, `pre-restore`, `pinned`, and `by <creator>` (case-insensitive $O(1)$ lookup with bounded dynamic creator completion). |
| `/snap search [--page <n>] <query>` | `mcbtrfs:view` | `PermissionLevel.ADMINS` | Multi-term case-insensitive substring search over noted snapshots (no regex, max 128 chars, max 6 deduplicated terms), with match-centered preview snippets, term highlighting, and filter-preserving pagination. |
| `/snap info <id>` | `mcbtrfs:view` | `PermissionLevel.ADMINS` | Detailed summary of snapshot `#id` (`LongArgumentType.longArg(1)`) with clickable type/creator filter links, duration breakdown, and action bar. |
| `/snap status` | `mcbtrfs:view` | `PermissionLevel.ADMINS` | Worker status, clickable category/pinned counts, latest snapshot, next scheduled run, and quick actions (storage GiB/metadata gated by `admin`). |
| `/snap create [--pinned] [note]` | `mcbtrfs:create` *(+ `pin` for `--pinned`)* | `PermissionLevel.OWNERS` | Create manual snapshot; optional `--pinned` literal requires `mcbtrfs:pin` and precedes greedy `[note]`. |
| `/snap note <id> <note>` | `mcbtrfs:note` | `PermissionLevel.OWNERS` | Set or update note on snapshot `#id` (rejects blank notes; suggests `/snap note clear <id>`). |
| `/snap note clear <id>` | `mcbtrfs:note` | `PermissionLevel.OWNERS` | Explicitly clear note on snapshot `#id` (with one-click `[Undo]`). |
| `/snap pin <id>` / `unpin <id>` | `mcbtrfs:pin` | `PermissionLevel.OWNERS` | Pin or unpin snapshot `#id` (context-filtered ID completion). |
| `/snap delete <id>` | `mcbtrfs:delete` | `PermissionLevel.OWNERS` | Immediately delete unpinned snapshot `#id` (refuses pinned or staged restore). |
| `/snap restore <id>` | `mcbtrfs:restore` | `PermissionLevel.OWNERS` | Start 30s restore confirmation window for `#id` (also receives session restore-failure notices). |
| `/snap restore confirm <id>` | `mcbtrfs:restore` | `PermissionLevel.OWNERS` | Verify `<id>` & initiator, stage journal, broadcast ~10s countdown, drain worker, halt server. |
| `/snap restore cancel` | `mcbtrfs:restore` | `PermissionLevel.OWNERS` | Abort pending confirmation or active restore countdown. |
| `/snap prune` | `mcbtrfs:admin` | `PermissionLevel.OWNERS` | Trigger immediate GFS retention cleanup. |
| `/snap dismiss` | `mcbtrfs:admin` | `PermissionLevel.OWNERS` | Clear active in-memory session alert early. |
| `/snap reload` | `mcbtrfs:admin` | `PermissionLevel.OWNERS` | Reload `config/mcbtrfs.jsonc` and active locale (`admin` also controls storage GiB/metadata visibility and low-space alerts). |

**Verified Brigadier Coexistence for `/snap create [--pinned] [note]` & `/snap search [--page <n>] <query>`:**  
Under `literal("create")`, `literal("--pinned")` (with optional child `argument("note", greedyString())`) and sibling `argument("note", greedyString())` coexist cleanly in Brigadier: `CommandNode.getRelevantNodes` checks `literals` before `arguments` on the first token while `getCompletionSuggestions` suggests `--pinned`. Note that `--pinned` must precede `[note]` since `greedyString()` consumes to end-of-line. `/snap search [--page <n>] <query>` uses the same literal-before-`greedyString()` coexistence pattern so interactive pagination buttons preserve multi-word queries verbatim.

### 9.3 Zero-Extra-Dependency JSONC Configuration (`config/mcbtrfs.jsonc`)

Parsed and serialized via `kotlinx-serialization-json` (bundled inside `fabric-language-kotlin`, with `allowComments = true` and `allowTrailingComma = true`; zero Gson dependency).

```jsonc
{
  // Server-side message language: "en_us" or "zh_cn" (falls back to "en_us")
  "language": "en_us",

  // Snapshot root directory (MUST be on the same Btrfs filesystem as world/, and outside world/)
  "snapshotDir": "snapshots",

  "schedule": {
    "enabled": true,
    "intervalMinutes": 30,
    "pauseWhenEmpty": true,
    "resetTimerOnManual": true,
    "snapshotOnStartup": false,
    "snapshotOnShutdown": true
  },

  "retention": {
    "pruneAfterCreate": true,
    // Optional daily cleanup time in 24h "HH:mm" format (set to null or "" to disable)
    "dailyPruneTime": "04:00",
    "bucketTimeZone": "SYSTEM",
    // Applies independently to automatic snapshots (SCHEDULED, STARTUP, SHUTDOWN)
    "auto": {
      "unlimited": false,
      "keepLast": 12,
      "keepHourly": 24,
      "keepDaily": 7,
      "keepWeekly": 4,
      "keepMonthly": 6
    },
    // Applies independently to PRE_RESTORE safety snapshots
    "preRestore": {
      "unlimited": false,
      "keepLast": 10
    },
    // Applies independently to unpinned MANUAL snapshots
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
    "warnFreeSpaceGiB": 10.0,
    "minFreeSpaceGiB": 5.0,
    "minMetadataHeadroomMiB": 512,
    "slowIoctlWarnMs": 500
  },

  "restore": {
    "countdownSeconds": 10,
    "confirmationTimeoutSeconds": 30,
    "keepPreRestoreSnapshots": true,
    // Exit code returned on clean restore shutdown for systemd (set to null or 0 for external wrapper scripts)
    "restartExitCode": 42
  },

  "worker": {
    "unlinkBatchSize": 128,
    "shutdownDrainTimeoutSeconds": 60
  },

  "notifications": {
    "broadcastManualSnapshots": true,
    "broadcastScheduledSnapshots": false
  }
}
```

---

## 10. Verification, CI Compatibility & Test Strategy

1. **Non-Btrfs CI & Developer Machine Compatibility (`./gradlew test`):**
   - **Pure Unit Suite (Always Runs Everywhere — `ext4`, macOS, Containers):**  
     Tests per-category GFS/count retention (`auto`, `preRestore`, `manual`, `unlimited` bypass, `keepMonthly`), scheduler `dirty` + `resetTimerOnManual` timing, `pruneAfterCreate` / `dailyPruneTime` triggers, monotonic ID allocation, `en_us`/`zh_cn` server-side `ServerTranslator` rendering & fallback, Brigadier `/snap create [--pinned] [note]` parsing, JSONC config parsing, and restore/crash state machines against a mock `BtrfsOps`.
   - **FFM Struct & `_IOC` Parity Test (`gcc` Assumption-Guarded):**  
     Runs on any Linux machine with `gcc` and `<linux/btrfs.h>` headers (no Btrfs mount needed!) to assert exact `sizeof`, `offsetof`, and `_IOR`/`_IOW`/`_IOWR` parity.
   - **Live Btrfs Integration Suite (Guarded by JUnit 5 `Assumptions`):**  
     Reads `BTRFS_TEST_DIR` (falling back to build temp dir) and checks `BTRFS_SUPER_MAGIC`; automatically skips rather than fails when run on non-Btrfs filesystems.
2. **GitHub Actions Full Btrfs Coverage via Loopback Sparse Image (`x86_64` & `aarch64`):**  
   In `.github/workflows/build.yml` across `[ubuntu-24.04, ubuntu-24.04-arm]` runners, a workflow step mounts a 2 GiB loopback Btrfs image:
   ```bash
   truncate -s 2G /tmp/btrfs-ci.img
   mkfs.btrfs -f /tmp/btrfs-ci.img
   sudo mkdir -p /mnt/btrfs-ci
   sudo mount -o loop /tmp/btrfs-ci.img /mnt/btrfs-ci
   sudo chown -R "$USER:$USER" /mnt/btrfs-ci
   ```
   and executes `BTRFS_TEST_DIR=/mnt/btrfs-ci ./gradlew test --rerun` across three passes:
   - Pass 1 (default mount): verifies iterative `SecureDirectoryStream` batch `unlinkat` + symlink-safety + `0555` directory reclaim + `rmdir()`, `latest` atomic symlink repointing, preflight checks, and `RENAME_EXCHANGE` restore swap recovery.
   - Pass 2 (`sudo mount -o remount,user_subvol_rm_allowed /mnt/btrfs-ci` with `BTRFS_EXPECT_FAST_DELETE=1`): asserts directly that the $O(1)$ `BTRFS_IOC_SUBVOL_SETFLAGS(ro=false)` + `BTRFS_IOC_SNAP_DESTROY_V2` fast path succeeds without fallback.
   - Pass 3 (2-loopback `mkfs.btrfs -d raid1 -m raid1` >55% allocated with `BTRFS_EXPECT_RAID1_HEALTHY=1`): verifies `SpaceMonitor` reports `HEALTHY` on a >50%-allocated RAID1 array with >1 GiB unallocated headroom.
