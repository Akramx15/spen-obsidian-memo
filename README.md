# SpenObsidianMemo

A zero-bloat, **120Hz Jetpack Ink 1.0** S Pen quick-memo app, **Zero-Drain S Pen BLE Remote & Air Actions Engine**, and **KernelSU hardware bridge** for Samsung Galaxy S23 Ultra running **Evolution X / AOSP (Android 14–17)** — built to capture lockscreen handwritten sketches and quick text notes straight into an **Obsidian Vault** without unlocking your device, plus reliable single-shot S Pen media & air controls with zero idle battery drain.

## Highlights

### Lockscreen Quick Memo & Ink Engine
- **120Hz Low-Latency Ink Canvas:** Powered by Jetpack Ink 1.0 (`InProgressStrokesView` + `CanvasStrokeRenderer.create(true)` + `MotionEventPredictor`) with pressure-sensitive pen, translucent highlighter, and precision stroke eraser.
- **Eraser Hover Cursor & Size Control:** S Pen hover renders a crisp circle cursor at exact erase radius (both in Eraser mode and while holding the S Pen side button `BUTTON_STYLUS_PRIMARY`), with compact `S / M / L` presets (`14dp / 26dp / 44dp`) and live canvas preview.
- **Lockscreen Quick Memo (`ROLE_NOTES`) — No PIN Required:** Launches directly over keyguard via Android's `CREATE_NOTE` lockscreen shortcut or S Pen detach while staying strictly **write-only** (never reads, lists, or exposes existing vault notes while locked).
- **Granular Smart Launch Routing (v2.1.0):**
  - **Screen ON toggle (`open_memo_on_detach_screen_on`, default `true`):** Choose whether detaching the S Pen while awake opens Quick Memo (**Ink Mode**, stylus-only palm rejection) or quietly starts the BLE remote without interrupting your current app.
  - **Screen OFF 3-way mode (`screen_off_detach_mode`, default `instant`):**
    - **`instant`:** Wakes screen and opens Quick Memo immediately on detach.
    - **`tap_screen` (Samsung Screen-Off Memo tap style):** Keeps screen OFF on detach, quietly connects BLE remote, and arms Wacom W9020 AOP tap detection (`screen_off_memo_enable=1` **strictly while pen is OUT & screen is OFF**) so holding the S Pen side button and tapping the black screen ONCE (`KEY_BLACK_UI_GESTURE` `0x00fd`) wakes the screen straight into Quick Memo; docking resets `screen_off_memo_enable=0` back to zero-drain `0x3B` garage-only Deep Sleep.
    - **`off`:** Keeps screen OFF on detach (BLE remote only, no Memo auto-open).
  - **Lockscreen button / app shortcut** → opens in **Text Mode** with keyboard ready and one-tap switch to Ink Mode.
- **Clean Obsidian Exports (Markdown + Slim SVG / Excalidraw v2):**
  - Human-friendly filenames: `YYYY-MM-DD - <Title>.md` (Arabic & English supported, automatic collision suffix `(2)`, `(3)`) or sequential `YYYY-MM-DD - Memo 1.md` for pure ink drawings.
  - Slim SVG output with 1.2 px point thinning and 1-decimal coordinates for fast Obsidian Mobile rendering.
  - Optional `.excalidraw.md` v2 export format with session deduplication.

### Zero-Drain S Pen BLE Remote & Air Actions Engine (v2.1.0)
- **Garage-Aware Zero-Drain BLE Lifecycle:**
  - **Docked (`epen_insert=1`):** Immediately closes `BluetoothGatt` and stops `SpenBleService` → **0% BT Rx/Tx and 0 mAh/h idle drain** (eliminating stock `org.lineageos.spenactions`'s 24/7 docked link ~28 mAh/day baseline).
  - **Undocked (`epen_insert=0`):** Connects a single identity-guarded `BluetoothGatt` (`0xFD6C`) with a 3 s op-queue watchdog and full Samsung One UI low-power GATT setup (**`MODE = 0xFC`** auto connection interval + **`MODE = 0x11`** standby), plus capped exponential backoff (`1s, 2s, 4s, 8s`, max 4).
  - **Configurable Screen-Off BLE Timeout (`ble_screen_off_timeout_min`, default `25 min`):** Choose `5 / 15 / 25 / 60 min` or **`Always On (0)`** while undocked (automatically extended in 60 s steps while `AudioManager.isMusicActive` is true; always disconnects immediately on `ACTION_PEN_DOCKED`).
- **Single-Shot Multi-Click, Air Actions & Continuous Volume Hold:**
  - Pure-Kotlin packet decoder (`0xF0` batches, `0x03`, `0x00`, `0x0F`/`0x8F`; ignores `0x0E`/`0x8E` post-release tail & `0xFF` debug frames) and path-accumulating gesture engine emitting **at most 1 gesture per press-release** for all non-volume actions.
  - **Continuous Volume Hold (v2.1.0):** Holding the S Pen button and flicking **Up / Down** (when mapped to `VOLUME_UP` / `VOLUME_DOWN`) immediately emits step 1 mid-hold and ramps volume smoothly every `220 ms` while held (supporting mid-hold Up ↔ Down reversal), stopping the instant the button is released with zero trailing step or double-fire.
  - Host-side multi-click & long-press: **`1x`** Play/Pause, **`2x`** Next Track, **`3x`** Previous Track (immediate emit on 3rd release), **`Long Press`** Open Quick Memo; configurable Swipes (`Up/Down` Volume, `Left/Right` Prev/Next) and Circles (`CW/CCW`) with straightness/turn-angle guards.
  - **`MemoActivity` Foreground Guard:** Automatically suppresses BLE button/air actions while `MemoActivity` is resumed on screen so holding the S Pen side button to erase ink never pauses music or fires gestures.
  - **Zero `su` / Zero AccessibilityService:** Media & volume dispatch natively via `AudioManager`; optional system keys (`BACK`, `HOME`, `RECENTS`, `CAMERA_SHUTTER`, `SCREENSHOT`) route through a `logd` `--uid`-authenticated, strictly whitelisted 5-keycode bridge in `spen-watch.sh`.

### Zero-Battery KernelSU Hardware Bridge (`ksu-module/` v2.1.0)
- `spen-sw-watch` (394-byte static AArch64 syscall binary) blocks in kernel `read()` on `/dev/input/event*` (`sec_e-pen`) with **0% idle CPU**, **8 KB RSS**, **zero stdio buffering**, and **zero wakelocks**, emitting both `EV_SW / SW_PEN_INSERTED` (`0`/`1`) and `EV_KEY / KEY_BLACK_UI_GESTURE` (`0x00fd` press -> `T`) while `spen-watch.sh` mirrors Android `screen_toggled` display OFF/ON events to Samsung's Wacom W9020 driver (`/sys/class/sec/sec_epen/enabled`: `"1,0"` / `"2,1"`).
- **Screen-Off Deep Sleep Wake, On-Demand Tap-Screen AOP & Battery Optimization:** Keeps Wacom W9020 (`wez02.ko`) in **garage-only LPM (`0x3B`, EMR digitizer array OFF, `screen_off_memo_enable=0`)** with `epen_saving_mode=1` whenever the pen is docked or mode != `tap_screen`, and arms `sec_epen_irq` (`IRQ 382`) + `sec_epen_pdct` (`IRQ 383`, `msmgpio 137`) as hardware SoC wakeup sources. In `tap_screen` mode, `screen_off_memo_enable=1` (`mode=4`, `cmd 0x2B`) is enabled **exclusively** while the pen is OUT and the screen is OFF, and reset to `0` immediately on dock, wake, `cleanup()`, or uninstall.
- **Clean Stock `SPenActions` Handoff & `f9bc08af`-Safe Charging:** `service.sh` disables `org.lineageos.spenactions` while `spen_remote_enabled` is ON (cleanly restored by `uninstall.sh`) to guarantee a single GATT client, grants `BLUETOOTH_CONNECT`, and touches `epen_ble_charging_mode` **only** once at boot if `DISCHARGE` (never triggering `f9bc08af` reset storms).
- `udfps-ignore-bridge.sh` + `qbt-wuhb-ctl` bridges Android's `setIgnoreDisplayTouches` to Qualcomm/Samsung `QBT2608` ultrasonic fingerprint WUHB hardware ioctls (`DISABLE_WUHB=27` / `ENABLE_WUHB=26`).

## Upstream Evolution X `dm3q` Maintainer Report

Hardware-verified kernel, HAL, and `SPenActions` root causes and minimal upstream patch specs for Evolution X `dm3q` are documented in [`docs/UPSTREAM_EVOX_DM3Q_REPORT.md`](docs/UPSTREAM_EVOX_DM3Q_REPORT.md).

## Project Layout

```text
spen-obsidian-memo/
├── app/                     # Android app (Kotlin, Jetpack Ink 1.0, compileSdk 36, minSdk 34, v2.1.0)
│   └── src/main/java/com/akram/spenmemo/
│       ├── MemoActivity.kt          # Write-only lockscreen-safe Ink + Text canvas + foreground BLE guard
│       ├── DryInkView.kt            # Software-mesh dry ink + hover/eraser cursor overlay
│       ├── SettingsActivity.kt      # Vault settings, detach modes, BLE timeout presets, Air Actions controls
│       ├── MemoPrefs.kt             # SharedPreferences wrapper (spen_memo_prefs.xml)
│       ├── VaultWriter.kt           # Clean naming, session dedup, direct fs / SAF writer
│       ├── SvgExporter.kt           # Compact 1.2px-thinned 1-decimal SVG generator
│       ├── ExcalidrawExporter.kt    # Obsidian Excalidraw v2 JSON/Markdown generator
│       ├── MemoModels.kt            # ToolKind, ExportFormat, CapturedPoint, CapturedStroke, ExportResult
│       └── spen/                    # Zero-Drain S Pen BLE Remote & Air Actions Engine
│           ├── SpenGattConstants.kt # 0xFD6C UUIDs, MODE 0xFC/0x11 bytes, IPC action constants
│           ├── SpenPacketDecoder.kt # Pure Kotlin single & 0xF0 batch packet decoder
│           ├── SpenGestureEngine.kt # Path accumulator, 1x/2x/3x/Long, single-shot gestures + continuous volume hold
│           ├── SpenGattClient.kt    # Identity-guarded GATT client, 3s op watchdog, One UI setup, backoff
│           ├── SpenBleService.kt    # Undocked-only connectedDevice FGS + configurable/Always-On screen-off timeout
│           ├── SpenBleStateStore.kt # Live connection state, battery %, firmware version observable state
│           ├── SpenAction.kt        # Action enum & defaults
│           └── SpenActionDispatcher.kt # Native AudioManager media/volume + whitelisted SYSKEY logger
├── ksu-module/              # KernelSU / Magisk module (spen_obsidian_memo v2.1.0)
│   ├── module.prop
│   ├── service.sh           # Boot-time overlay, ROLE_NOTES, perms, SPenActions handoff, Wacom policy, daemons
│   ├── spen-watch.sh        # Evdev detach/insert + tap-screen AOP + Wacom LPM/IRQ + BLE IPC + SYSKEY bridge
│   ├── spen-sw-watch        # Unbuffered 394B static ARM64 EV_SW/SW_PEN_INSERTED + EV_KEY/KEY_BLACK_UI_GESTURE filter
│   ├── udfps-ignore-bridge.sh # Logd-blocking bridge for QBT2608 WUHB mute/unmute
│   ├── qbt-wuhb-ctl         # Static ARM64 pidfd_getfd + ioctl helper for /dev/qbt2000_fd
│   ├── action.sh            # KSU Manager action & CLI control (status/start/stop/restart/apply/restore-stock)
│   ├── status.sh            # Read-only health, detach mode, Wacom/IRQs, BLE handoff & integration diagnostic
│   └── uninstall.sh         # Clean teardown, Wacom awake/AOP-off restore & org.lineageos.spenactions re-enable
├── docs/
│   └── UPSTREAM_EVOX_DM3Q_REPORT.md # Upstream bug report & patch specs for Evolution X dm3q maintainer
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
# Run unit tests (ExportersTest + SpenBleEngineTest)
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

1. Install `app-release.apk` on the device and open **SpenObsidianMemo** once to configure your Obsidian Vault folder (default `/storage/emulated/0/Documents/Obsidian`, subfolder `SPen_Inbox`) and grant **All Files Access** (`MANAGE_EXTERNAL_STORAGE`) + **Nearby Devices** (`BLUETOOTH_CONNECT`).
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
- `SpenBleService` is `android:exported="false"`, never spawns `su`, and the optional system-key bridge in `spen-watch.sh` is authenticated via `logcat --uid=<APP_UID>` (`SO_PEERCRED`) and strictly whitelisted to 5 literal keycodes.

## License

MIT
