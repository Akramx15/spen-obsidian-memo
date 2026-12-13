# AGENTS.md — SpenObsidianMemo Maintenance & Hardware Handbook

This document is the authoritative engineering handbook for AI agents and developers maintaining **SpenObsidianMemo** (`com.akram.spenmemo`) and its Galaxy S23 Ultra (`dm3q`) KernelSU bridge (`spen_obsidian_memo`).

---

## 1. Architecture & File Map

### Android App (`app/`)
- **Package:** `com.akram.spenmemo` (`minSdk = 34`, `compileSdk = 36`, `targetSdk = 36`, AGP `9.4.1` with built-in Kotlin).
- `app/src/main/java/com/akram/spenmemo/`:
  - `MemoActivity.kt`: Lockscreen-safe (`setShowWhenLocked(true)`, `setTurnScreenOn(true)`) write-only memo activity handling `ACTION_CREATE_NOTE`. Manages dual Ink/Text modes, Jetpack Ink 1.0 `InProgressStrokesView`, `MotionEventPredictor`, S Pen hover + eraser cursor, compact `S/M/L` eraser popover, `ACTION_PEN_INSERTED` auto-save receiver, and session deduplication.
  - `DryInkView.kt`: Renders finished Jetpack Ink `Stroke`s using `CanvasStrokeRenderer.create(true)` (mandatory on Adreno 740 — see Trap #1) plus the live S Pen hover / eraser circle overlay and 900 ms centered eraser-size preview ring.
  - `SettingsActivity.kt`: Vault path picker/input, subfolder, export format (`SVG_MARKDOWN` vs `EXCALIDRAW`), palm rejection (`allow_finger_drawing`), auto-save on reinsert (`auto_save_on_pen_insert`), and screen-off wake toggle (`wake_screen_on_pen_detach`). Never shown on lockscreen.
  - `MemoPrefs.kt`: SharedPreferences wrapper backed by `/data/data/com.akram.spenmemo/shared_prefs/spen_memo_prefs.xml`. Generic fallback `DEFAULT_VAULT_PATH = "/storage/emulated/0/Documents/Obsidian"`.
  - `VaultWriter.kt`: Clean Obsidian naming (`YYYY-MM-DD - <Title>` for text notes with `(2)/(3)` collision handling; `YYYY-MM-DD - Memo N` for pure ink), session overwrite via `existingBaseName`, and direct filesystem / SAF writing.
  - `SvgExporter.kt`: Slim SVG exporter using 1.2 px Euclidean point thinning (preserving start/end), 1-decimal (`%.1f`) coordinate & width formatting, and omitting default `opacity="1.00"`.
  - `ExcalidrawExporter.kt`: Obsidian Excalidraw v2 format exporter.
  - `MemoModels.kt`: Data models (`ToolKind`, `ExportFormat`, `CapturedPoint`, `CapturedStroke`, `ExportResult`). Launch routing lives in `MemoActivity.resolveOpenInInkMode(...)` (`MemoActivity.kt`).
  - `TestExportReceiver.kt`: Debug/QA broadcast receiver (`com.akram.spenmemo.ACTION_TEST_EXPORT`) for deterministic live export testing.
- `app/src/test/java/com/akram/spenmemo/ExportersTest.kt`: JUnit 4 unit tests for naming, sanitization, collisions, sequential `Memo N`, slim SVG XML, Excalidraw v2, and launch routing.

### KernelSU Module (`ksu-module/`)
Deployed on device to `/data/adb/modules/spen_obsidian_memo/`:
- `module.prop`: Module metadata (`id=spen_obsidian_memo`, `version=1.2.1`, `versionCode=121`).
- `service.sh`: Runs at `sys.boot_completed=1`. Enables `com.android.role.notes.enabled` overlay, sets `stylus_ever_used=1`, grants `MANAGE_EXTERNAL_STORAGE` appop, assigns `android.app.role.NOTES` to `com.akram.spenmemo`, applies Wacom W9020 low-power policy (`screen_off_memo_enable=0`, `aod_enable=0`, `aot_enable=0`, `epen_saving_mode=1`), sets `chmod 755` on helper binaries, and starts `spen-watch.sh` + `udfps-ignore-bridge.sh` detached via `busybox setsid`.
- `spen-sw-watch`: **344-byte static AArch64 ELF binary** (no libc). Uses raw Linux syscalls (`openat`, `read(384)`, `write(1, "0\n"|"1\n", 2)`, `exit_group`) to read `struct input_event` (24 bytes) directly from `/dev/input/event*` (`sec_e-pen`), filtering `EV_SW (5)` / `SW_PEN_INSERTED (15)` with **0% idle CPU, 8 KB RSS, zero wakelocks, and zero stdio buffering** (see Trap #4).
- `spen-watch.sh`: Single-instance `mksh` watcher reading both `spen-sw-watch` and `logcat -b events -v tag -s screen_toggled:I` over a single FIFO (`/data/local/tmp/spen_obsidian_memo.sw.fifo`). Mirrors Android display OFF/ON to `/sys/class/sec/sec_epen/enabled` (`"1,0"` / `"2,1"`) so `wez02.ko` executes `wacom_sleep_sequence()` (garage-only LPM `0x3B` + `enable_irq_wake(sec_epen_pdct)` when `wake_screen_on_pen_detach=true`, or `power/wakeup=disabled` when `false` — see Trap #7) and `wacom_wakeup_sequence()` on wake. Verifies ground-truth pen state via `/sys/class/sec/sec_epen/epen_insert` (`0`=OUT, `1`=IN), immediately wakes Wacom (`"2,1"`) + display (`KEYCODE_WAKEUP` + `0.15s` settle) on detach from sleep, launches `MemoActivity` with `EXTRA_FROM_SPEN_DETACH=true`, broadcasts `ACTION_PEN_INSERTED` on reinsert, and always restores `enabled=1` on stop/uninstall.
- `qbt-wuhb-ctl`: **420-byte static AArch64 ELF binary** (no libc). Uses `pidfd_open` (434) + `pidfd_getfd` (438) + `ioctl` (29) to borrow `/dev/qbt2000_fd` from `android.hardware.biometrics.fingerprint-service.samsung` and issue `QBT2000_ENABLE_WUHB (26)` or `QBT2000_DISABLE_WUHB (27)`. Exit codes: `0`=ok, `1`=argc, `2`=bad cmd, `3`=pidfd_open fail, `4`=pidfd_getfd fail, `5`=ioctl non-zero.
- `udfps-ignore-bridge.sh`: Single-instance `mksh` daemon blocking in `logcat -b system -s FingerprintProvider/default:D`. Mirrors `setIgnoreDisplayTouches set to true/false` to `QBT2000_DISABLE_WUHB`/`ENABLE_WUHB`, quietly ignoring transient `rc=1`/`rc=5` during screen-off/idle HAL transitions.
- `action.sh` / `status.sh` / `uninstall.sh`: Control (`status|start|stop|restart|apply|test-launch`), diagnostics, and clean teardown.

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

Deploy APK + KSU module:
```powershell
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
# Full health check (daemons, CPU/RSS, overlay, ROLE_NOTES, appops, wake toggle, recent logs)
ssh -n phone "/system/bin/sh /data/adb/modules/spen_obsidian_memo/status.sh"

# Test lockscreen launch
ssh -n phone "/system/bin/sh /data/adb/modules/spen_obsidian_memo/action.sh test-launch"

# Check idle wakelocks (should be empty for our daemons)
ssh -n phone "cat /sys/power/wake_lock"
```

> **PowerShell 5.1 Quoting Note:** When invoking `ssh phone '...'` from Windows PowerShell 5.1, PowerShell strips embedded double quotes before passing arguments to OpenSSH. For multi-line or quoted remote scripts, write an LF-normalized `.sh` file locally, `scp` it to `/data/local/tmp/`, run it, and delete it.

---

## 4. Verified Hardware & OS Traps (DO NOT REGRESS!)

1. **Adreno 740 / Android 17 `Canvas.drawMesh` Blank Dry Ink:**
   - Default `CanvasStrokeRenderer.create()` uses hardware `Canvas.drawMesh`, which renders completely invisible/blank strokes after ink dries on Adreno 740 / Evolution X Android 17.
   - **Fix:** ALWAYS use `CanvasStrokeRenderer.create(forcePathRendering = true)` in `DryInkView.kt` AND pair handoff from `InProgressStrokesView` with `runAfterNextDraw` so wet ink never flickers or disappears before dry ink commits.

2. **AOSP SystemUI `NoteTaskController` Forces `EXTRA_USE_STYLUS_MODE=true`:**
   - Tapping the lockscreen quick-affordance note button causes AOSP `NoteTaskController` to launch `ACTION_CREATE_NOTE` with `android.intent.extra.USE_STYLUS_MODE=true` and flags `0x18880000` (`FLAG_ACTIVITY_NEW_DOCUMENT`).
   - **Fix:** Do NOT rely on `EXTRA_USE_STYLUS_MODE` to distinguish S Pen detach from the lockscreen button. `spen-watch.sh` explicitly passes `--ez com.akram.spenmemo.EXTRA_FROM_SPEN_DETACH true`, and `MemoActivity.resolveOpenInInkMode(...)` opens Ink Mode only when `EXTRA_FROM_SPEN_DETACH=true` (and Text Mode for lockscreen button / launcher).

3. **Android `cmd` Fails with `rc=2` (`Failed transaction`) When stdin Is a FIFO:**
   - Running `/system/bin/cmd activity ...` inside a `while read ... < "$FIFO"` loop inherits the FIFO as fd 0, causing Binder transactions to fail with `rc=2`.
   - **Fix:** ALWAYS redirect `</dev/null` on every `cmd`, `dumpsys`, `input`, and `qbt-wuhb-ctl` call inside daemon loops, and explicitly export `PATH="/system/bin:/system/xbin:/vendor/bin:$PATH"`.

4. **Samsung `wacom_w90xx` (`wez02.ko`) Inverted Polarity & `getevent` 4 KB Stdio Buffering Trap:**
   - **Inverted Polarity:** Samsung's `wez02` driver reports `SW_PEN_INSERTED` with inverted polarity vs standard Linux (`raw 1` = pen OUT, `raw 0` = pen IN). Always treat `/sys/class/sec/sec_epen/epen_insert` (`0` = OUT, `1` = IN) as ground truth.
   - **Screen-Off Wakeup Bug (`toolbox getevent`):** Android's `/system/bin/getevent` (`toolbox`) calls `printf()` without `fflush(stdout)` or `setvbuf()`. When piped to a FIFO/pipe (`!isatty(1)`), bionic libc switches `stdout` to 4096-byte block buffering. Pulling out the S Pen while the screen is OFF emits only 38 bytes (`EV_SW` + `EV_SYN`) with zero hover/touch traffic — trapping the event in `getevent`'s buffer until the user manually wakes the screen!
   - **Fix:** NEVER pipe `getevent` in `spen-watch.sh`. Always use our unbuffered static syscall binary `spen-sw-watch`, which writes `"0\n"` / `"1\n"` via raw `write(1, ..., 2)` in < 0.1 ms, then `spen-watch.sh` sends `KEYCODE_WAKEUP` + `0.15s` settle + `cmd activity start-activity` (with a post-launch `mWakefulness` retry check) when `wake_screen_on_pen_detach` is enabled (default `true`).

5. **S23 Ultra Samsung Fingerprint AIDL HAL Stubs `setIgnoreDisplayTouches`:**
   - On Evolution X for `dm3q`, `android.hardware.biometrics.fingerprint-service.samsung` stubs `ISession::setIgnoreDisplayTouches`, leaving the `QBT2608` ultrasonic sensor's Wake-Up-Host-Back (WUHB) hardware IRQ armed while `MemoActivity` occludes Keyguard — causing constant "Press firmly on the sensor" chipbars while typing.
   - **Fix:** `udfps-ignore-bridge.sh` blocks on `logcat -b system -s FingerprintProvider/default:D` and uses `qbt-wuhb-ctl` (`pidfd_open` + `pidfd_getfd` + `ioctl`) to invoke `QBT2000_DISABLE_WUHB (27)` when `setIgnoreDisplayTouches=true` and `QBT2000_ENABLE_WUHB (26)` when `false`. Treat `rc=1` (HAL fd closed) and `rc=5` (QBT2608 already powered off during screen-off transitions) as normal no-ops without warning spam.

6. **Lockscreen Write-Only Security Invariant:**
   - `MemoActivity` runs above keyguard (`showWhenLocked=true`) with `MANAGE_EXTERNAL_STORAGE`.
   - **Rule:** `MemoActivity` MUST remain strictly **write-only**. Never add file browsers, recent-note lists, vault content readers, or search UI to `MemoActivity`. Sequential pure-ink naming (`YYYY-MM-DD - Memo N`) is allowed to call `File.exists()` only.

7. **Samsung `wez02.ko` (`wacom_w90xx`) Missing Panel Notifier & Screen-Off `sec_epen_pdct` Deep Sleep Wakeup Trap (CRITICAL):**
   - **Root Cause (Verified from `/vendor_dlkm/lib/modules/wez02.ko` disassembly):** Unlike the touchscreen (`stm_ts_spi`, which hooks a DRM panel notifier), `wez02.ko` has **NO display/panel notifier** — its `wacom_sleep_sequence()` is called **exclusively** via `wacom_i2c_input_close()` when userspace writes `"1,0"` to `/sys/class/sec/sec_epen/enabled` (or `"0"` to `input*/enabled`), and `irq_set_irq_wake(irq_pdct, 1)` (arming `IRQ 383` / `msmgpio 137` `sec_epen_pdct` as a SoC wakeup source) is called **exclusively** inside `wacom_sleep_sequence()` (and disarmed inside `wacom_wakeup_sequence()`).
   - On Evolution X / AOSP, nothing in userspace writes `/sys/class/sec/sec_epen/enabled` on screen OFF/ON. As a result: (a) `/sys/kernel/irq/383/wakeup` stayed `disabled` forever, so Qualcomm PDC/TLMM masked `sec_epen_pdct` during SoC Deep Sleep and pulling out the S Pen produced **zero** interrupts/events; and (b) the Wacom W9020 digitizer remained in active `lcd on` normal mode (`survey_mode=0`) even while the screen was OFF!
   - **Battery & Deep Sleep Policy (NEVER enable `screen_off_memo_enable=1`!):** Setting `screen_off_memo_enable=1` (or `aod_enable=1` / `aot_enable=1`) sets bit `0x04` (`aop on`) in `function_set`, forcing `wacom_select_survey_mode(0)` into AOP EMR screen-scanning mode (`0x2b`/`0x2e`). Keeping AOP OFF (`0`) + `epen_saving_mode=1` + mirroring `screen_toggled: 0` → `echo "1,0" > /sys/class/sec/sec_epen/enabled` puts W9020 into **garage-only LPM (`mode=2`, `cmd 0x3B`, EMR digitizer array OFF)** AND arms `IRQ 383` (`sec_epen_pdct`) for Deep Sleep wakeup (`suspend_stats/success` increments normally, `/sys/power/wake_lock` stays empty, `0` spurious `irq 382` interrupts during sleep).
   - **Balanced `irq_set_irq_wake` Invariant:** When `wake_screen_on_pen_detach=false`, set `/sys/class/sec/sec_epen/input/device/power/wakeup` to `disabled` **only while `enabled == 1`** (before writing `"1,0"`), and NEVER modify `power/wakeup` while `enabled == 0` so `wacom_sleep_sequence()` and `wacom_wakeup_sequence()` always keep `enable_irq_wake`/`disable_irq_wake` refcounts balanced. Always restore `"2,1"` in `cleanup()` and `uninstall.sh`.
