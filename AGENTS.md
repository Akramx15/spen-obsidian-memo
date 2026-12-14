# AGENTS.md — SpenObsidianMemo Maintenance & Hardware Handbook

This document is the authoritative engineering handbook for AI agents and developers maintaining **SpenObsidianMemo** (`com.akram.spenmemo`, `v2.1.0` / `versionCode=5`) and its Galaxy S23 Ultra (`dm3q`) KernelSU bridge (`spen_obsidian_memo`, `v2.1.0` / `versionCode=210`).

---

## 1. Architecture & File Map

### Android App (`app/`)
- **Package:** `com.akram.spenmemo` (`minSdk = 34`, `compileSdk = 36`, `targetSdk = 36`, AGP `9.4.1` with built-in Kotlin).
- `app/src/main/java/com/akram/spenmemo/`:
  - `MemoActivity.kt`: Lockscreen-safe (`setShowWhenLocked(true)`, `setTurnScreenOn(true)`) write-only memo activity handling `ACTION_CREATE_NOTE`. Manages dual Ink/Text modes, Jetpack Ink 1.0 `InProgressStrokesView`, `MotionEventPredictor`, S Pen hover + eraser cursor, compact `S/M/L` eraser popover, `ACTION_PEN_INSERTED` auto-save receiver, session deduplication, and `MemoActivity.isForegroundActive` (`AtomicBoolean`) to suppress BLE remote actions while actively drawing/erasing.
  - `DryInkView.kt`: Renders finished Jetpack Ink `Stroke`s using `CanvasStrokeRenderer.create(true)` (mandatory on Adreno 740 — see Trap #1) plus the live S Pen hover / eraser circle overlay and 900 ms centered eraser-size preview ring.
  - `SettingsActivity.kt`: Vault path picker/input, subfolder, export format (`SVG_MARKDOWN` vs `EXCALIDRAW`), palm rejection (`allow_finger_drawing`), auto-save on reinsert (`auto_save_on_pen_insert`), granular detach controls (`open_memo_on_detach_screen_on` boolean default `true`, 3-way `screen_off_detach_mode` string `"instant"` | `"tap_screen"` | `"off"` with atomic legacy sync for `wake_screen_on_pen_detach` & `open_memo_on_pen_detach`), and the **S Pen Remote & Air Actions** card (live BLE connection + battery % pill, `BLUETOOTH_CONNECT` status, `spen_remote_enabled`, `spen_air_gestures_enabled`, `ble_screen_off_timeout_min` presets `5 / 15 / 25 [default] / 60 / 0 [Always On]`, 10 gesture pickers + reset). Never shown on lockscreen.
  - `MemoPrefs.kt`: SharedPreferences wrapper backed by `/data/data/com.akram.spenmemo/shared_prefs/spen_memo_prefs.xml`. Generic fallback `DEFAULT_VAULT_PATH = "/storage/emulated/0/Documents/Obsidian"`.
  - `VaultWriter.kt`: Clean Obsidian naming (`YYYY-MM-DD - <Title>` for text notes with `(2)/(3)` collision handling; `YYYY-MM-DD - Memo N` for pure ink), session overwrite via `existingBaseName`, and direct filesystem / SAF writing.
  - `SvgExporter.kt`: Slim SVG exporter using 1.2 px Euclidean point thinning (preserving start/end), 1-decimal (`%.1f`) coordinate & width formatting, and omitting default `opacity="1.00"`.
  - `ExcalidrawExporter.kt`: Obsidian Excalidraw v2 format exporter.
  - `MemoModels.kt`: Data models (`ToolKind`, `ExportFormat`, `CapturedPoint`, `CapturedStroke`, `ExportResult`). Launch routing lives in `MemoActivity.resolveOpenInInkMode(...)`.
  - `TestExportReceiver.kt`: Debug/QA broadcast receiver (`com.akram.spenmemo.ACTION_TEST_EXPORT`) for deterministic live export testing.
  - `spen/` (**Zero-Drain S Pen BLE Remote & Air Actions Engine**):
    - `SpenGattConstants.kt`: Exact `0xFD6C` service UUID, characteristics (`BUTTON_EVENT`, `BATTERY_LEVEL`, `BATTERY_LEVEL_RAW`, `FIRMWARE_VERSION`, `MODE` [`0xFC`, `0x11`], `CHARGE_STATUS`, CCCD `0x2902`), and KSU IPC action constants.
    - `SpenPacketDecoder.kt`: Pure Kotlin decoder handling single frames & `0xF0 <count>` batches (`0x03` down, `0x00` up, `0x0F`/`0x8F` held motion), ignoring `0x0E`/`0x8E` post-release tails & `0xFF` debug frames.
    - `SpenGestureEngine.kt`: Pure Kotlin state machine accumulating full `(dx, dy)` paths from `0x03` to `0x00` (single-shot on release for all non-volume gestures, preserving D015), plus **Continuous Volume Hold** when `SWIPE_UP`/`SWIPE_DOWN` is mapped to `VOLUME_UP`/`VOLUME_DOWN` (`|netY|>=110`, `|netY|>|netX|*1.35`, `straightness>=0.55` emits step 1 immediately mid-hold, repeats every `220ms`, reverses `UP<->DOWN` on `>=120f` opposite flick, stops instantly on `0x00`/`reset()` with zero trailing click/step), plus `1x` (`380ms`), `2x` (`380ms`), `3x` (immediate on 3rd release), `Long Press` (`>=550ms`), Swipes (`net>=120 && straightness>=0.55`), and Circles (`|turn|>=270° && straightness<=0.50`).
    - `SpenGattClient.kt`: Strict `gatt !== activeGatt` identity guard, serialized `GattOpQueue` with `3000ms` watchdog timeout, One UI setup sequence (`BATTERY_LEVEL` notify → `BUTTON_EVENT` notify → read `FIRMWARE_VERSION` → read `BATTERY_LEVEL` → **write `MODE=0xFC`** → `CHARGE_STATUS` notify → **write `MODE=0x11` STANDBY**), capped fresh-GATT exponential backoff (`1s, 2s, 4s, 8s`, max 4), logs under tag `SpenBle`.
    - `SpenBleService.kt` + `SpenBleStateStore.kt`: Undocked-only `connectedDevice` foreground service (`android:exported="false"`, `START_NOT_STICKY`) with `RECEIVER_EXPORTED` dynamic receiver for `ACTION_PEN_DOCKED` (immediate disconnect + `stopSelf()`) and `ACTION_SCREEN_OFF` (honors `ble_screen_off_timeout_min` default `25 min`, `0` = Always On while undocked, 60s extension while `AudioManager.isMusicActive`; also arms timeout when undocked with `!isInteractive()` in `tap_screen`/`off` modes). `ACTION_PEN_UNDOCKED` & `ACTION_SCREEN_ON` start/wake the service cleanly. Resolves MAC from `spen_mac` extra → bonded `SPEN` device → cached pref (**zero `su` calls**).
    - `SpenAction.kt` + `SpenActionDispatcher.kt`: Native `AudioManager` media/volume dispatch, `OPEN_MEMO`, `LAUNCH_CAMERA`, and strictly whitelisted `Log.i("SpenMemoAction", "SYSKEY:<TOKEN>")` for `BACK`, `HOME`, `RECENTS`, `CAMERA_SHUTTER`, `SCREENSHOT`.
- `app/src/test/java/com/akram/spenmemo/`:
  - `ExportersTest.kt` (8 tests): naming, sanitization, collisions, sequential `Memo N`, slim SVG XML, Excalidraw v2, launch routing.
  - `SpenBleEngineTest.kt` (24 tests): real `0xF0`/`0x0F`/`0x8F`/`0x00` hex packets, `0x0E`/`0x8E`/`0xFF` filtering, FW LE decode, 1x/2x/3x/long-press timing, 18-sample single-shot swipe regression, continuous volume hold (immediate emit, 220ms repeats, instant stop on `ButtonUp`, mid-hold reversal, `reset()`), straightness/circle classification, timeout presets (`5/15/25/60/0`), detach mode migration, MAC normalization.

### KernelSU Module (`ksu-module/`)
Deployed on device to `/data/adb/modules/spen_obsidian_memo/`:
- `module.prop`: Module metadata (`id=spen_obsidian_memo`, `version=2.1.0`, `versionCode=210`).
- `service.sh`: Runs at `sys.boot_completed=1`. Enables `com.android.role.notes.enabled` overlay, sets `stylus_ever_used=1`, grants `MANAGE_EXTERNAL_STORAGE`, `BLUETOOTH_CONNECT`, and `POST_NOTIFICATIONS`, assigns `android.app.role.NOTES` to `com.akram.spenmemo`, disables & stops `org.lineageos.spenactions` when `spen_remote_enabled != false` (clean single-GATT handoff), applies Wacom W9020 low-power policy (`screen_off_memo_enable=0`, `aod_enable=0`, `aot_enable=0`, `epen_saving_mode=1`), checks `epen_ble_charging_mode` and ONLY writes `1` once if `DISCHARGE` (`f9bc08af`-safe — see Trap #9), and starts `spen-watch.sh` + `udfps-ignore-bridge.sh` detached via `busybox setsid`.
- `spen-sw-watch`: **394-byte static AArch64 ELF binary** (no libc). Reads `struct input_event` directly from `/dev/input/event*` (`sec_e-pen`), filtering `EV_SW (5)` / `SW_PEN_INSERTED (15)` (`0\n`/`1\n`) AND `EV_KEY (1)` / `KEY_BLACK_UI_GESTURE (0x00fd=253)` press (`val=1` -> `T\n`) with **0% idle CPU, 8 KB RSS, zero wakelocks, and zero stdio buffering** (see Trap #4).
- `spen-watch.sh`: Single-instance `mksh` watcher reading `spen-sw-watch`, `logcat -b events -s screen_toggled:I`, and `logcat -b main --uid="$APP_UID" -s SpenMemoAction:I` over ONE FIFO (`/data/local/tmp/spen_obsidian_memo.sw.fifo`). Mirrors display OFF/ON to `/sys/class/sec/sec_epen/enabled` (`"1,0"` / `"2,1"`), manages on-demand Samsung-style `tap_screen` AOP (`screen_off_memo_enable=1` strictly when `mode==tap_screen && pen OUT && screen OFF`, immediately reset to `0` on dock / wake / `cleanup()`), reads `/mnt/vendor/efs/spen/blespen_addr` once (validated `XX:XX:XX:XX:XX:XX`), drives `SpenBleService` (`ACTION_PEN_UNDOCKED`, `ACTION_SCREEN_ON`, `ACTION_SCREEN_OFF`, `ACTION_PEN_DOCKED`), respects `open_memo_on_detach_screen_on`, `screen_off_detach_mode` (`instant` | `tap_screen` | `off`, with v2.0.0 legacy fallback), and `spen_remote_enabled`, and dispatches the 5 strictly whitelisted literal keycodes (`4`, `3`, `187`, `27`, `120`) authenticated by `logd --uid`.
- `qbt-wuhb-ctl`: **420-byte static AArch64 ELF binary** (no libc). Uses `pidfd_open` + `pidfd_getfd` + `ioctl` to invoke `QBT2000_ENABLE_WUHB (26)` / `QBT2000_DISABLE_WUHB (27)` on `/dev/qbt2000_fd`.
- `udfps-ignore-bridge.sh`: Single-instance `mksh` daemon blocking in `logcat -b system -s FingerprintProvider/default:D`.
- `action.sh` / `status.sh` / `uninstall.sh`: Control (`status|start|stop|restart|apply|restore-stock|test-launch`), diagnostics (including detach mode, timeout, IRQ 382/383 wakeup, BLE handoff & charging mode), and clean teardown (**`uninstall.sh` always stops `SpenBleService`, re-enables `org.lineageos.spenactions`, clears `screen_off_memo_enable=0`/`aod_enable=0`/`aot_enable=0`, and restores Wacom `enabled="2,1"`**).

### Upstream Maintainer Documentation (`docs/`)
- `docs/UPSTREAM_EVOX_DM3Q_REPORT.md`: Clean, hardware-verified upstream report and C/C++/Java patch specs for Evolution X `dm3q` covering `wez02.ko`, QBT2608 fingerprint HAL, `packages/SPenActions`, and `ROLE_NOTES` overlay.

---

## 2. Build, Align & Sign Commands (Windows PowerShell)

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.15.6-hotspot"  # or installed JDK 17+
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# 1. Unit tests + release build
.\gradlew.bat testDebugUnitTest --rerun-tasks assembleRelease

# 2. Verify 16-KiB alignment (Android 15+ requirement)
& "$env:ANDROID_HOME\build-tools\36.0.0\zipalign.exe" -c -P 16 -v 4 app\build\outputs\apk\release\app-release.apk

# 3. Verify APK signature
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --verbose app\build\outputs\apk\release\app-release.apk
```

**Signing secrets:** Release signing reads `keystore/spenmemo-release.jks` (gitignored) with credentials supplied strictly via env vars (`SPENMEMO_STORE_PASSWORD`, `SPENMEMO_KEY_ALIAS`, `SPENMEMO_KEY_PASSWORD`) or gitignored `keystore/signing.properties` (zero literals in tracked files). **NEVER commit `keystore/`, `*.jks`, `local.properties`, or `*.apk`.**

---

## 3. Live Deployment & Testing (VD Dropbear SSH ONLY — NEVER ADB)

Always connect to the Galaxy S23 Ultra via **VD Dropbear SSH** (`ssh phone`, port `2222`, key-only auth). Never use `adb` (it exposes `adb_enabled` / `development_settings_enabled`).

If `ssh phone` times out because the phone IP changed, auto-resolve first:
```powershell
powershell -ExecutionPolicy Bypass -File "C:\Users\A\.gemini\antigravity\scratch\phone-mount\resolve-phone.ps1" -UpdateConfig
```

Deploy APK + KSU module (stop running daemons first so `spen-sw-watch` / `qbt-wuhb-ctl` aren't busy on overwrite):
```powershell
# Stop running daemons before uploading helper binaries
ssh -n phone "/system/bin/sh /data/adb/modules/spen_obsidian_memo/action.sh stop"

# Upload & install APK
scp app\build\outputs\apk\release\app-release.apk phone:/data/local/tmp/spenmemo.apk
ssh -n phone "pm install -r /data/local/tmp/spenmemo.apk && rm -f /data/local/tmp/spenmemo.apk"

# Upload KSU module (ensure LF-only line endings on all *.sh and module.prop!)
scp ksu-module\* phone:/data/adb/modules/spen_obsidian_memo/
ssh -n phone "chmod 755 /data/adb/modules/spen_obsidian_memo/*.sh /data/adb/modules/spen_obsidian_memo/spen-sw-watch /data/adb/modules/spen_obsidian_memo/qbt-wuhb-ctl"
ssh -n phone "for f in /data/adb/modules/spen_obsidian_memo/*.sh; do /system/bin/sh -n \$f || exit 1; done"
ssh -n phone "/system/bin/sh /data/adb/modules/spen_obsidian_memo/action.sh apply"
```

Diagnostics & live verification:
```powershell
# Full health check (daemons, CPU/RSS, Wacom, BLE handoff, stock SPenActions state, recent logs)
ssh -n phone "/system/bin/sh /data/adb/modules/spen_obsidian_memo/status.sh"

# Inspect live S Pen BLE lifecycle logs
ssh -n phone "logcat -d -s SpenBle:* SpenMemoAction:* | tail -n 40"

# Verify zero active GATT link when pen is docked
ssh -n phone "dumpsys bluetooth_manager | grep -A 8 -E 'GATT|Spen|SPEN'"

# Check idle wakelocks (should be empty for our daemons)
ssh -n phone "cat /sys/power/wake_lock"
```

> **PowerShell 5.1 Quoting Note:** When invoking `ssh phone '...'` from Windows PowerShell 5.1, PowerShell strips embedded double quotes before passing arguments to OpenSSH. Prefer single-quoted PowerShell strings or upload an LF-normalized `.sh` script to `/data/local/tmp/`, run it, and delete it.

---

## 4. Verified Hardware & OS Traps (DO NOT REGRESS!)

1. **Adreno 740 / Android 17 `Canvas.drawMesh` Blank Dry Ink:**
   - Default `CanvasStrokeRenderer.create()` uses hardware `Canvas.drawMesh`, which renders invisible strokes after drying on Adreno 740 / Evolution X Android 17.
   - **Fix:** ALWAYS use `CanvasStrokeRenderer.create(forcePathRendering = true)` in `DryInkView.kt` paired with `runAfterNextDraw`.

2. **AOSP SystemUI `NoteTaskController` Forces `EXTRA_USE_STYLUS_MODE=true`:**
   - Tapping the lockscreen quick-affordance note button sends `EXTRA_USE_STYLUS_MODE=true` with `FLAG_ACTIVITY_NEW_DOCUMENT (0x18880000)`.
   - **Fix:** Distinguish S Pen detach exclusively via `com.akram.spenmemo.EXTRA_FROM_SPEN_DETACH=true` in `MemoActivity.resolveOpenInInkMode(...)`.

3. **Android `cmd` Fails with `rc=2` (`Failed transaction`) When stdin Is a FIFO:**
   - **Fix:** ALWAYS redirect `</dev/null` on every `cmd`, `pm`, `am`, `dumpsys`, `input`, and `qbt-wuhb-ctl` call inside daemon loops, and explicitly export `PATH="/system/bin:/system/xbin:/vendor/bin:$PATH"`.

4. **Samsung `wacom_w90xx` (`wez02.ko`) Inverted Polarity & `getevent` 4 KB Stdio Buffering Trap:**
   - **Inverted Polarity:** `wez02` reports `SW_PEN_INSERTED` inverted (`raw 1` = pen OUT, `raw 0` = pen IN). Always treat `/sys/class/sec/sec_epen/epen_insert` (`0` = OUT, `1` = IN) as ground truth.
   - **Buffering Trap:** NEVER pipe `toolbox getevent` in `spen-watch.sh`. Always use `spen-sw-watch` (unbuffered `write(1, ..., 2)`).

5. **S23 Ultra Samsung Fingerprint AIDL HAL Stubs `setIgnoreDisplayTouches`:**
   - `udfps-ignore-bridge.sh` + `qbt-wuhb-ctl` bridges `FingerprintProvider/default:D` logs to `QBT2000_DISABLE_WUHB (27)` / `ENABLE_WUHB (26)` on `/dev/qbt2000_fd`, treating `rc=1`/`rc=5` during screen-off transitions as normal no-ops.

6. **Lockscreen Write-Only Security Invariant:**
   - `MemoActivity` MUST remain strictly **write-only** (never read, search, or list vault contents; `File.exists()` only for sequential `Memo N` naming).

7. **Samsung `wez02.ko` Missing Panel Notifier, Screen-Off `sec_epen_pdct` Wakeup & On-Demand `tap_screen` AOP Trap:**
   - `wez02.ko` has NO DRM panel notifier; `wacom_sleep_sequence()` (`0x3B` garage-only LPM + `enable_irq_wake` on both `IRQ 382` `sec_epen_irq` and `IRQ 383` `sec_epen_pdct`) ONLY runs when userspace writes `"1,0"` to `/sys/class/sec/sec_epen/enabled` (`"2,1"` to wake).
   - Keep `screen_off_memo_enable=0`, `aod_enable=0`, `aot_enable=0`, `epen_saving_mode=1` by default (NEVER enable AOP scanning while docked or screen-on). In `tap_screen` mode, `wacom_pdct_survey_mode()` keeps `0x3B` on screen-off detach, whereas writing `1` to `screen_off_memo_enable` while `enabled==0 && pen OUT` immediately invokes `wacom_select_survey_mode(0)` → AOP `mode=4` (`cmd 0x2B`, emitting `EV_KEY 0x00fd` `KEY_BLACK_UI_GESTURE` on side-button + screen tap); always write `"2,1"` **before** `screen_off_memo_enable=0` on wake (avoids a 300 ms survey `msleep`), and always reset `screen_off_memo_enable=0` on pen dock, `cleanup()`, and `uninstall.sh`. Only modify `input/device/power/wakeup` while `enabled == 1` to keep `irq_set_irq_wake` refcounts balanced.

8. **Stock `org.lineageos.spenactions` Platform-Key Constraint, Dual-GATT Collision & 24/7 Idle Drain:**
   - Stock `SPenActions.apk` uses `sharedUserId="android.uid.system"` signed with the ROM maintainer's private platform key — it cannot be replaced in-place via a KSU APK overlay without breaking PackageManager signature verification.
   - Running a second GATT client alongside stock `org.lineageos.spenactions` causes dual notification delivery (double-fire), and leaving stock `SPenActions` enabled holds a 24/7 docked GATT link without One UI `MODE = 0xFC`/`0x11` standby (~28 mAh/day BT radio drain).
   - **Fix:** `service.sh` disables `org.lineageos.spenactions` + its `.SPenActionsService`/`.BootReceiver` components AND calls `am stopservice --user 0 org.lineageos.spenactions/.SPenActionsService` (mandatory because `android:persistent="true"` ignores `am force-stop` and stays alive until stopped or rebooted; `uninstall.sh` cleanly re-enables all three), then restores `epen_ble_charging_mode=1` once if teardown left it `DISCHARGE`. `SpenGattClient` enforces `@Volatile activeGatt` + writes `MODE = 0xFC` and `0x11`, and `SpenBleService` runs **ONLY while undocked** (closing GATT immediately on `ACTION_PEN_DOCKED`).

9. **Evolution X `kernel_samsung_sm8550` Commit `f9bc08af` Boolean `epen_ble_charging_mode` Trap:**
   - Commit `f9bc08af` (`2026-08-10`) changed `/sys/class/sec/sec_epen/epen_ble_charging_mode` to a boolean (`wac_i2c->charging = !!retval`): **any** non-zero write (`1`, `2`, `3`, `5`, `8`) runs 5 I2C commands + ~1.2 s sleep (`RESET -> DSPX [exits survey LPM!] -> ENABLE -> START -> KEEP_ON`), resetting the S Pen BLE radio. `wez02.ko` already auto-charges on every dock via `wacom_interrupt_pdct()` and auto-stops on `GCF_PACKET`.
   - **Fix:** NEVER send raw `5`/`3`/`8` writes or write `1` on reconnect. At boot in `service.sh`, read `epen_ble_charging_mode` first and write `1` **ONCE** strictly if it reads `DISCHARGE`.
