# SpenObsidianMemo

A zero-bloat, **120Hz Jetpack Ink 1.0** S Pen quick-memo app and **KernelSU hardware bridge** for Samsung Galaxy S23 Ultra running **Evolution X / AOSP (Android 14–17)** — built to capture lockscreen handwritten sketches and quick text notes straight into an **Obsidian Vault** without unlocking your device.

## Highlights

- **120Hz Low-Latency Ink Canvas:** Powered by Jetpack Ink 1.0 (`InProgressStrokesView` + `CanvasStrokeRenderer.create(true)` + `MotionEventPredictor`) with pressure-sensitive pen, translucent highlighter, and precision stroke eraser.
- **Eraser Hover Cursor & Size Control:** S Pen hover renders a crisp circle cursor at exact erase radius (both in Eraser mode and while holding the S Pen side button `BUTTON_STYLUS_PRIMARY`), with compact `S / M / L` presets (`14dp / 26dp / 44dp`) and live canvas preview.
- **Lockscreen Quick Memo (`ROLE_NOTES`) — No PIN Required:** Launches directly over keyguard via Android's `CREATE_NOTE` lockscreen shortcut or S Pen detach while staying strictly **write-only** (never reads, lists, or exposes existing vault notes while locked).
- **Smart Launch Routing:**
  - **S Pen detach** (`EXTRA_FROM_SPEN_DETACH=true`) → opens directly in **Ink Mode** (stylus-only palm rejection).
  - **Lockscreen button / app shortcut** → opens in **Text Mode** with keyboard ready and one-tap switch to Ink Mode.
- **Clean Obsidian Exports (Markdown + Slim SVG / Excalidraw v2):**
  - Human-friendly filenames: `YYYY-MM-DD - <Title>.md` (Arabic & English supported, automatic collision suffix `(2)`, `(3)`) or sequential `YYYY-MM-DD - Memo 1.md` for pure ink drawings.
  - Slim SVG output with 1.2 px point thinning and 1-decimal coordinates for fast Obsidian Mobile rendering.
  - Optional `.excalidraw.md` v2 export format.
  - Session deduplication: saving multiple times or auto-saving on S Pen reinsertion updates the same note cleanly.
- **Zero-Battery KernelSU Hardware Bridge (`ksu-module/`):**
  - `spen-sw-watch` (344-byte static AArch64 syscall binary) blocks in kernel `read()` on `/dev/input/event*` (`sec_e-pen`) with **0% idle CPU**, **zero stdio buffering**, and **zero wakelocks**, while `spen-watch.sh` mirrors Android `screen_toggled` display OFF/ON events to Samsung's Wacom W9020 driver (`/sys/class/sec/sec_epen/enabled`: `"1,0"` / `"2,1"`).
  - **Screen-Off Deep Sleep Wake & Battery Optimization:** Forces Wacom W9020 (`wez02.ko`) into **garage-only LPM (`0x3B`, EMR digitizer array OFF, AOP scanning disabled)** with `epen_saving_mode=1` and arms `sec_epen_pdct` (`IRQ 383`, `msmgpio 137`) as a hardware SoC wakeup source only when `wake_screen_on_pen_detach` is enabled (default ON) — keeping SoC Deep Sleep 100% intact and actually *saving* battery over stock Evolution X (which otherwise leaves the Wacom digitizer in active `lcd on` normal mode during sleep).
  - `udfps-ignore-bridge.sh` + `qbt-wuhb-ctl` bridges Android's `setIgnoreDisplayTouches` to Qualcomm/Samsung `QBT2608` ultrasonic fingerprint WUHB hardware ioctls (`DISABLE_WUHB=27` / `ENABLE_WUHB=26`), eliminating spurious lockscreen fingerprint chipbars while typing over keyguard.

## Project Layout

```text
spen-obsidian-memo/
├── app/                     # Android app (Kotlin, Jetpack Ink 1.0, compileSdk 36, minSdk 34)
│   └── src/main/java/com/akram/spenmemo/
│       ├── MemoActivity.kt          # Write-only lockscreen-safe Ink + Text canvas
│       ├── DryInkView.kt            # Software-mesh dry ink + hover/eraser cursor overlay
│       ├── SettingsActivity.kt      # Vault path, format, palm rejection, auto-save, wake toggle
│       ├── MemoPrefs.kt             # SharedPreferences wrapper (spen_memo_prefs.xml)
│       ├── VaultWriter.kt           # Clean naming, session dedup, direct fs / SAF writer
│       ├── SvgExporter.kt           # Compact 1.2px-thinned 1-decimal SVG generator
│       ├── ExcalidrawExporter.kt    # Obsidian Excalidraw v2 JSON/Markdown generator
│       └── MemoModels.kt            # ToolKind, ExportFormat, CapturedPoint, CapturedStroke, ExportResult
├── ksu-module/              # KernelSU / Magisk module (spen_obsidian_memo v1.2.1)
│   ├── module.prop
│   ├── service.sh           # Boot-time overlay, ROLE_NOTES, MANAGE_EXTERNAL_STORAGE, Wacom policy, daemons
│   ├── spen-watch.sh        # S Pen detach/insert dispatcher + Wacom W9020 sleep/wake & Deep Sleep IRQ bridge
│   ├── spen-sw-watch        # Unbuffered static ARM64 evdev EV_SW/SW_PEN_INSERTED filter
│   ├── udfps-ignore-bridge.sh # Logd-blocking bridge for QBT2608 WUHB mute/unmute
│   ├── qbt-wuhb-ctl         # Static ARM64 pidfd_getfd + ioctl helper for /dev/qbt2000_fd
│   ├── action.sh            # KSU Manager action & CLI control (status/start/stop/restart/apply)
│   ├── status.sh            # Read-only health & integration diagnostic
│   └── uninstall.sh         # Clean daemon shutdown & runtime file cleanup
├── AGENTS.md                # Developer & AI agent handbook (build, deploy, verified hardware traps)
└── README.md
```

## Build Instructions

### Prerequisites
- JDK 17 (or 21)
- Android SDK with `platforms;android-36` and `build-tools;36.0.0` (or compatible)
- Set `sdk.dir` in `local.properties` (excluded from git)

### Unit Tests & Release APK
```bash
# Run unit tests
./gradlew testDebugUnitTest --rerun-tasks

# Build unsigned or signed release APK
# (For signed release, place keystore at keystore/spenmemo-release.jks and export
#  SPENMEMO_STORE_PASSWORD, SPENMEMO_KEY_ALIAS, SPENMEMO_KEY_PASSWORD)
./gradlew assembleRelease
```

Verify 16-KiB page alignment (Android 15+ requirement) and APK signature:
```bash
zipalign -c -P 16 -v 4 app/build/outputs/apk/release/app-release.apk
apksigner verify --verbose app/build/outputs/apk/release/app-release.apk
```

## KernelSU Module Setup (Galaxy S23 Ultra — Evolution X / AOSP)

1. Install `app-release.apk` on the device and open **SpenObsidianMemo** once to configure your Obsidian Vault folder (default `/storage/emulated/0/Documents/Obsidian`, subfolder `SPen_Inbox`) and grant **All Files Access** (`MANAGE_EXTERNAL_STORAGE`).
2. Copy `ksu-module/` to `/data/adb/modules/spen_obsidian_memo/` (or zip its contents and flash via KernelSU Manager).
3. Ensure scripts and helper binaries are executable (`chmod 755 *.sh spen-sw-watch qbt-wuhb-ctl`), then run:
   ```sh
   /system/bin/sh /data/adb/modules/spen_obsidian_memo/action.sh apply
   ```
4. Check status at any time:
   ```sh
   /system/bin/sh /data/adb/modules/spen_obsidian_memo/status.sh
   ```

## Security Model

- `MemoActivity` is **strictly write-only** when invoked over the lockscreen (`android:showWhenLocked="true"`): it never reads, searches, or displays existing notes from your Obsidian Vault.
- Pure-ink sequential numbering (`YYYY-MM-DD - Memo N`) performs filename existence probes only (`File.exists()`), never reading file contents.
- `SettingsActivity` is never shown over keyguard (`showWhenLocked` is false).

## License

MIT
