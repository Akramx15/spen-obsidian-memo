# Evolution X `dm3q` (Galaxy S23 Ultra) — Upstream S Pen, Wacom W9020 & QBT2608 Engineering Report

> **Target Maintainer:** `hana` (Evolution X `dm3q` / `sm8550`)
> **Tested Device:** Samsung Galaxy S23 Ultra (`dm3q` / `SM-S918B`, `SM8550`)
> **Tested Build:** `EvolutionX-17.0-20261212-dm3q-12.5-Vanilla-Unofficial` (`v12.5-Vanilla-20261212`, Android 17 / API 37, `CP2A.260605.016`, `2026-12-12`)
> **Kernel & Drivers:** `5.15.223-gd240d3d29577`, `/vendor_dlkm/lib/modules/wez02.ko` (`i2c:wacom_w90xx` `60-0056`, FW `47024105`, `/dev/input/event12`), `vendor.samsung.hardware.spen-service` (`ISPen/default` V2), `android.hardware.biometrics.fingerprint-service.samsung` (`IFingerprint/default` V4)

This report packages **four hardware-verified findings and minimal upstream patch specifications** collected directly on a physical Galaxy S23 Ultra so `dm3q` can ship clean fixes without requiring local hardware to reproduce them.

---

## Summary Table

| # | Repository / Component | Severity | Root Cause | User-Visible Impact |
|---|---|---|---|---|
| 1 | `kernel/samsung/sm8550` (`wez02.ko` Wacom W9020) | High | Missing DRM panel notifier (`wacom_sleep_sequence()` never runs) + `f9bc08af` `start_epen_ble_charging()` suspend race | W9020 stays in active `lcd on` scan mode during sleep; S Pen detach cannot wake from Deep Sleep; PDCT I2C suspend race |
| 2 | `hardware/samsung/aidl/fingerprint` (QBT2608) | Medium | `ISession::setIgnoreDisplayTouches()` is a no-op | Ultrasonic sensor fires `"Press firmly on the sensor"` under `showWhenLocked` apps (Notes / Camera) |
| 3 | `hardware/samsung/packages/SPenActions` (`org.lineageos.spenactions`) | High | Multi-fire per swipe, missing `0x8F`, missing One UI `MODE` `0xFC`/`0x11` standby, 24/7 docked GATT link, `setCharging(true)` reset storm | ~28 mAh/day idle BT drain, 3–10x duplicate swipe keys, reconnect drops under `f9bc08af`, single-click only |
| 4 | `device/samsung/dm3q` (overlay / defaults) | Enhancement | `com.android.role.notes.enabled` disabled by default | Native AOSP `ROLE_NOTES` & lockscreen `Note-taking` quick affordance hidden by default on a stylus flagship |

---

## Bug 1: `kernel/samsung/sm8550` — Wacom W9020 (`wez02.ko`) Missing Panel Notifier & `f9bc08af` Suspend Race

### 1A. Missing DRM Panel Notifier (Active EMR During Sleep + Disabled `sec_epen_pdct` Wakeup IRQ)

#### Root Cause (Verified via `/vendor_dlkm/lib/modules/wez02.ko` Disassembly & Live Sysfs)
Unlike the touchscreen driver (`stm_ts_spi`), which registers a DRM panel blank/unblank notifier, `wez02.ko` (`drivers/input/wacom/wacom_i2c.c`) has **no display panel notifier**:
- `wacom_sleep_sequence()` is reachable **exclusively** through `wacom_i2c_input_close()` when userspace writes `"1,0"` to `/sys/class/sec/sec_epen/enabled` (or `"0"` to `input*/enabled`).
- `irq_set_irq_wake(wac_i2c->irq_pdct, 1)` — which arms `IRQ 383` (`msmgpio 137`, `sec_epen_pdct`) as a Qualcomm PDC/TLMM SoC wakeup source — is called **exclusively** inside `wacom_sleep_sequence()` (`0x2d74`) and balanced with `irq_set_irq_wake(..., 0)` inside `wacom_wakeup_sequence()` (`0x28ac`).
- On Evolution X / AOSP, no framework service writes `/sys/class/sec/sec_epen/enabled` on screen OFF/ON.

#### Observed Impact on Hardware
1. **Unnecessary screen-off digitizer power draw:** `/sys/class/sec/sec_epen/enabled` remains `1` (`survey_mode=0`, active `lcd on` normal mode) throughout screen-off and suspend instead of entering garage-only Low Power Mode (`cmd 0x3B`, EMR array OFF).
2. **Broken S Pen detach wake from Deep Sleep:** `/sys/kernel/irq/383/wakeup` stays `disabled` forever; detaching the S Pen during SoC Deep Sleep generates zero wakeups until the user presses the power button.

#### Empirical Proof on S23 Ultra
When screen OFF/ON is mirrored to `/sys/class/sec/sec_epen/enabled` (`"1,0"` on blank, `"2,1"` on unblank) with AOP scanning disabled (`screen_off_memo_enable=0`, `aod_enable=0`, `aot_enable=0`, `epen_saving_mode=1`):
- W9020 cleanly enters **garage-only LPM (`mode=2`, `cmd 0x3B`, EMR digitizer array OFF)** and sets `/sys/kernel/irq/383/wakeup` to `enabled`.
- `/sys/power/suspend_stats/success` increments normally during screen-off (`615 -> 618`, `626 -> 628`), `/sys/power/wake_lock` remains empty, and `IRQ 382` (`sec_epen_irq`) records `0` spurious interrupts during Deep Sleep.
- Pulling the S Pen out of the garage during Deep Sleep immediately fires `IRQ 383` (`sec_epen_pdct`), resumes the SoC, and emits `SW_PEN_INSERTED`.
- Setting `/sys/class/sec/sec_epen/input/device/power/wakeup` to `disabled` **before** `"1,0"` (while `enabled == 1`) keeps `enable_irq_wake`/`disable_irq_wake` refcounts balanced and keeps Deep Sleep uninterrupted when detach-wake is disabled.

> **Important:** Do **not** set `screen_off_memo_enable=1` (or `aod_enable=1` / `aot_enable=1`) by default — those set bit `0x04` (`aop on`) in `function_set` and force `wacom_select_survey_mode(0)` into continuous AOP EMR screen scanning (`0x2b`/`0x2e`) instead of garage-only `0x3B`.

#### Upstream C Fix Sketch (`drivers/input/wacom/wacom_i2c.c`)
Mirror `stm_ts_spi`'s panel event notifier registration in `wacom_i2c_probe()` / `wacom_i2c_remove()`:

```c
static void wacom_panel_notifier_cb(enum panel_event_notifier_tag tag,
                                    struct panel_event_notification *notif,
                                    void *client_data)
{
    struct wacom_i2c *wac_i2c = client_data;

    if (!notif || !wac_i2c || !wac_i2c->input_dev)
        return;

    switch (notif->notif_type) {
    case DRM_PANEL_EVENT_BLANK:
    case DRM_PANEL_EVENT_BLANK_LP:
        if (!notif->notif_data.early_trigger)
            wacom_i2c_input_close(wac_i2c->input_dev);
        break;
    case DRM_PANEL_EVENT_UNBLANK:
        if (!notif->notif_data.early_trigger)
            wacom_i2c_input_open(wac_i2c->input_dev);
        break;
    default:
        break;
    }
}
```

Ensure `epen_saving_mode` defaults to `1` and `screen_off_memo_enable` / `aod_enable` / `aot_enable` default to `0` so screen-off always enters garage-only `0x3B` LPM unless a user/ROM explicitly enables AOP Screen-Off Memo.

---

### 1B. `f9bc08af` (`2026-08-10`) `start_epen_ble_charging()` Suspend Race in `wacom_interrupt_pdct()`

#### Root Cause (`drivers/input/wacom/wacom_i2c.c` & `wacom_i2c_sec.c`)
In `kernel_samsung_sm8550` commit `f9bc08af` (`2026-08-10`):
1. `wacom_interrupt_pdct()` calls `start_epen_ble_charging()` (which performs 3 I2C writes + ~400 ms stepped delays: `01,E9 -> 03,EB -> 04,EC`) **before** the `if (wac_i2c->pm_suspend) wait_for_completion_interruptible_timeout(&wac_i2c->resume_done, ...)` barrier and before `input_report_switch()` / `input_sync()`.
   - When `sec_epen_pdct` fires as a wakeup IRQ during suspend/resume, `start_epen_ble_charging()` races against an unresumed I2C bus controller and adds ~400 ms latency to `SW_PEN_INSERTED` delivery.
2. In `wacom_i2c_sec.c`, `epen_ble_charging_mode_store()` converts the sysfs write to a boolean (`wac_i2c->charging = !!retval`): **any** non-zero write (`1`, `2`, `3`, `5`, `8`) runs 5 I2C commands + ~1.2 s sleep (`RESET -> DSPX -> ENABLE -> START -> KEEP_ON`), exiting W9020 survey LPM and resetting the S Pen BLE radio. (Raw enum values `0..8` remain exposed only via `/sys/class/sec/sec_epen/cmd` `"epen_ble_charging_mode,<N>"`.)

#### Upstream C Fix Sketch (`drivers/input/wacom/wacom_i2c.c:1687-1730`)
Move `start_epen_ble_charging()` **after** the `resume_done` (`1000 ms`) completion wait, `SW_PEN_INSERT` / `input_sync()`, and `wacom_pdct_survey_mode()`. Note that in Samsung's `wez02` driver, `wac_i2c->pen_pdct == 1` means the pen is **IN** the garage (`function_result &= ~EPEN_EVENT_PEN_OUT`) and `0` means **OUT** (`function_result |= EPEN_EVENT_PEN_OUT`):

```c
static irqreturn_t wacom_interrupt_pdct(int irq, void *dev_id)
{
    struct wacom_i2c *wac_i2c = dev_id;
    int ret;

    if (wac_i2c->pm_suspend) {
        ret = wait_for_completion_interruptible_timeout(
                &wac_i2c->resume_done, msecs_to_jiffies(1000));
        if (ret <= 0) {
            input_err(true, &wac_i2c->client->dev,
                      "%s: resume_done timeout (%d)\n", __func__, ret);
            return IRQ_HANDLED;
        }
    }

    wac_i2c->pen_pdct = gpio_get_value(wac_i2c->pdata->pdct_gpio);
    if (wac_i2c->pen_pdct)
        wac_i2c->function_result &= ~EPEN_EVENT_PEN_OUT;
    else
        wac_i2c->function_result |= EPEN_EVENT_PEN_OUT;

    input_report_switch(wac_i2c->input_dev, SW_PEN_INSERT,
                        (wac_i2c->function_result & EPEN_EVENT_PEN_OUT));
    input_sync(wac_i2c->input_dev);

    wacom_pdct_survey_mode(wac_i2c);

    /* Run coil charging sequence ONLY after I2C bus is resumed, switch event is sent,
     * and survey mode is updated (pen_pdct == 1 => pen IN garage). */
    if (wac_i2c->pen_pdct && wac_i2c->charging)
        start_epen_ble_charging(wac_i2c);

    return IRQ_HANDLED;
}
```

---

## Bug 2: `hardware/samsung/aidl/fingerprint` — QBT2608 `setIgnoreDisplayTouches()` Is a No-Op

### Root Cause
In `android.hardware.biometrics.fingerprint-service.samsung` (`IFingerprint/default` V4, `/dev/qbt2000_fd`), `ISession::setIgnoreDisplayTouches(bool shouldIgnore)` is stubbed out.
- When any `showWhenLocked="true"` activity (Quick Notes, Camera, etc.) occludes Keyguard, Android's `FingerprintProvider/default` logs `setIgnoreDisplayTouches set to true`, expecting the HAL to mute the ultrasonic sensor's touch wakeup.
- Because the HAL ignores the call, Qualcomm/Samsung QBT2608 keeps its **Wake-Up-Host-Back (WUHB)** hardware IRQ armed, triggering continuous `"Press firmly on the sensor"` SystemUI chipbars whenever a palm or finger touches the lower display area while typing or writing over Keyguard.

### Empirical Proof on S23 Ultra
Verified live on `dm3q` using `/dev/qbt2000_fd` ioctls (via a 420-byte `pidfd_getfd` bridge listening to `FingerprintProvider/default:D`):
- Issuing `ioctl(qbt_fd, QBT2000_DISABLE_WUHB, 0)` (`27`) on `setIgnoreDisplayTouches=true` immediately mutes spurious lockscreen ultrasonic chipbars.
- Issuing `ioctl(qbt_fd, QBT2000_ENABLE_WUHB, 0)` (`26`) on `setIgnoreDisplayTouches=false` cleanly restores instant AOD / lockscreen fingerprint unlock.
- During screen-off transitions when the HAL has already powered down QBT2608, the ioctl returns non-zero harmlessly and can be treated as a no-op.

### Upstream C++ Fix Sketch (`hardware/samsung/aidl/fingerprint/Session.cpp:271-273`)

In `hardware/samsung/aidl/fingerprint`, `Session` wraps `LegacyHAL mHal` (`dlopen("libbauthserver.so")`), and `libbauthserver.so` owns the single-open `/dev/qbt2000_fd` file descriptor inside the same HAL process (there is no direct `mQbtFd` member on `Session`). Inside `Session::setIgnoreDisplayTouches(bool shouldIgnore)`, either invoke a vendor `mHal.request(...)` command if exposed, or locate the HAL process's own `/dev/qbt2000_fd` descriptor via `/proc/self/fd` and issue the WUHB ioctl directly:

```cpp
#include <dirent.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <cstring>
#include <string>

// Command IDs in Samsung/Qualcomm qbt2000 driver (/dev/qbt2000_fd)
static constexpr unsigned int kQbt2000EnableWuhb  = 26; // QBT2000_ENABLE_WUHB
static constexpr unsigned int kQbt2000DisableWuhb = 27; // QBT2000_DISABLE_WUHB

static int findQbtFdInSelf() {
    DIR* dir = opendir("/proc/self/fd");
    if (!dir) return -1;
    int found = -1;
    char linkPath[64];
    char target[128];
    struct dirent* ent;
    while ((ent = readdir(dir)) != nullptr) {
        if (ent->d_name[0] < '0' || ent->d_name[0] > '9') continue;
        snprintf(linkPath, sizeof(linkPath), "/proc/self/fd/%s", ent->d_name);
        ssize_t n = readlink(linkPath, target, sizeof(target) - 1);
        if (n > 0) {
            target[n] = '\0';
            if (strcmp(target, "/dev/qbt2000_fd") == 0) {
                found = atoi(ent->d_name);
                break;
            }
        }
    }
    closedir(dir);
    return found;
}

ndk::ScopedAStatus Session::setIgnoreDisplayTouches(bool shouldIgnore) {
    int qbtFd = findQbtFdInSelf();
    if (qbtFd < 0) {
        return ndk::ScopedAStatus::ok();
    }
    unsigned int cmd = shouldIgnore ? kQbt2000DisableWuhb : kQbt2000EnableWuhb;
    if (ioctl(qbtFd, cmd, 0) != 0) {
        // Expected when sensor is powered off during screen-off transitions
        LOG(DEBUG) << "setIgnoreDisplayTouches(" << shouldIgnore
                   << ") ioctl(" << cmd << ") errno=" << errno;
    }
    return ndk::ScopedAStatus::ok();
}
```

---

## Bug 3: `hardware/samsung/packages/SPenActions` (`org.lineageos.spenactions`) — Multi-Fire Swipes, Idle BLE Drain & Reconnect Storm

Verified directly against the shipped `/system_ext/priv-app/SPenActions/SPenActions.apk` (`compileSdk=37`) and live S23 Ultra BLE telemetry (`dumpsys bluetooth_manager` + `dumpsys batterystats`).

### 3A. Structural Multi-Fire Per Swipe & Missing `0x8F` Packets
- **`SPenGattCallback.java` (`handleButtonEvent` & `handleGesture`):**
  - Loops through `0xF0 <count>` batched notifications (`offset = 2; offset + 5 < len; offset += 6`) and calls `handleGesture()` on **every** 6-byte chunk where `Math.abs(dx) > 100 || Math.abs(dy) > 100` (`MOTION_THRESHOLD = 100`).
  - Has **no path accumulator and no one-shot latch** — calls `sendEvent(ACTION_DOWN, key)` + `sendEvent(ACTION_UP, key)` repeatedly on every chunk. Live S Pen BLE captures show a single physical swipe produces ~18 `0x0F` motion frames before `0x00` (`ButtonUp`), causing **3–10+ duplicate key events per swipe**.
- **`MotionEvent.java` (`fromData`):**
  - Rejects any header `!= 0x0F`, dropping valid `0x8F` held-motion frames emitted by newer S Pen firmware (`0043`).

### 3B. Missing Samsung One UI `MODE` Low-Power Standby Writes + 24/7 Docked GATT Link (~28 mAh/day Drain)
- **`SPenGattCallback.java`:**
  - Declares only `BATTERY_LEVEL`, `BUTTON_EVENT`, `CHARGE_STATUS`, `PEN_LOG`, `RAW_SENSOR_DATA`, `SELF_TEST` — omits the `MODE` characteristic (`aca1ab48-08ba-e79e-ab48-a9b9e6429293`) and `FIRMWARE_VERSION` (`a1a6932a-2f2e-1c03-2e1c-03ac2e1c03ac`).
  - Only subscribes to `BATTERY_LEVEL` and `BUTTON_EVENT` and **never writes `0xFC` (`CONNECTION_INTERVAL_AUTO / SENSOR_LOW_POWER_ON`) or `0x11` (`STANDBY`) to `MODE`**.
- **`SPenConnectionManager.java` & `SPenActionsService.java`:**
  - Calls `connectGatt(ctx, false, cb, TRANSPORT_LE)` at boot and holds the LE ACL/GATT link **24/7** regardless of whether the S Pen is docked (`epen_insert=1`) or the display is OFF / Deep Sleep.
  - **Empirical S23 Ultra Baseline (`dumpsys batterystats`, 3h00m on battery, 52m37s screen-off, S Pen as ONLY BT device):**
    - Bluetooth radio drain: **`3.46 mAh` in 3h (~1.15 mAh/h, ~28 mAh/day)**
    - Radio active duty: **`Rx: 7m19s (4.0%)`**, **`Tx: 2m37s (1.4%)`**, `Idle: 3m28s (1.9%)`, `0` disconnects across `9h09m` uptime.
- **`setCharging(true)` Reconnect Storm under `f9bc08af` & Resource Leaks:**
  - `SPenConnectionManager.connect()` checks `if (!mSPenHAL.isCharging()) mSPenHAL.setCharging(true);` on every reconnect. Because `wez02.ko` auto-stops charging on `GCF_PACKET` (pen full) and `f9bc08af` makes `setCharging(true)` execute `RESET + DSPX + ENABLE + START + KEEP_ON`, reconnecting resets the S Pen BLE radio and triggers an immediate zero-delay `onDisconnected() -> connect()` loop!
  - `SPenConnectionManager.onDisconnected(BluetoothGatt)` drops `mGatt = null` without calling `gatt.close()` (leaking GATT client handles) and calls `connect()` immediately with zero backoff or dock check.
  - `SPenActionsService.onDestroy()` never unregisters its `BluetoothReceiver`; `SPenConnectionManager` never unregisters its `ACTION_PAIRING_REQUEST` receiver.

### 3C. Recommended Upstream Fixes for `packages/SPenActions`
1. **Path-Accumulating One-Shot Gesture Engine + Multi-Click (`SPenGattCallback.java`, `MotionEvent.java`):**
   - Accept both `0x0F` and `0x8F` as held motion; explicitly ignore `0x0E`/`0x8E` (post-release tail) and `0xFF` (debug).
   - Accumulate `(sumDx, sumDy, pathLen)` between `0x03` (`ButtonDown`) and `0x00` (`ButtonUp`); classify **at most 1 gesture** on `ButtonUp` requiring `net >= 120` AND straightness `net / pathLen >= 0.55f` (discarding ambiguous jitter).
   - Add host-side click counter (`1x`, `2x`, `3x` immediate emit on 3rd up, `Long Press >= 550ms`), cancelling any pending click timer on motion or long-press.
2. **One UI GATT Setup Sequence (Serialized Queue with 3s Watchdog):**
   - `BATTERY_LEVEL` CCCD -> `BUTTON_EVENT` CCCD -> Read `FIRMWARE_VERSION` -> Read `BATTERY_LEVEL` -> **Write `0xFC` to `MODE`** -> `CHARGE_STATUS` CCCD -> **Write `0x11` (`STANDBY`) to `MODE`**.
   - Guard all callbacks with `if (gatt != activeGatt) return;` to eliminate stale duplicate GATT delivery.
3. **Garage-Aware Zero-Drain Lifecycle (`SPenConnectionManager.java` & `SPenActionsService.java`):**
   - Watch `/sys/class/sec/sec_epen/epen_insert` (or `SW_PEN_INSERTED` via `InputManager` / `UEvent`): **disconnect and `close()` `BluetoothGatt` immediately when docked (`epen_insert=1`)** and reconnect only when undocked (`epen_insert=0`).
   - Add a screen-off grace timer (e.g. 5 min, paused while `AudioManager.isMusicActive()`) so leaving the pen undocked overnight does not drain battery.
   - Replace immediate `onDisconnected() -> connect()` with capped exponential backoff (`1s, 2s, 4s, 8s`, max 4 attempts) while undocked, always calling `gatt.close()` first.
   - Remove `mSPenHAL.setCharging(true)` from `connect()` — only enable charging once at boot if `isCharging()` is false (and let `wez02.ko` auto-charge on dock).
   - Unregister `BluetoothReceiver` and `ACTION_PAIRING_REQUEST` receiver cleanly on teardown.

---

## Enhancement 4: `device/samsung/dm3q` — Enable Native AOSP `ROLE_NOTES` Lockscreen Shortcut

Android 14–17 ships a built-in lockscreen `Note-taking` quick affordance (`android.app.role.NOTES` / `ACTION_CREATE_NOTE`) controlled by the `com.android.role.notes.enabled` RRO / `config_enableDefaultNotes` resource. On `dm3q`, enabling this overlay immediately unlocks native lockscreen stylus note-taking (with any `ROLE_NOTES`-compatible app) without root or third-party hacks.

### Suggested Device Tree Overlay (`device/samsung/dm3q`)
1. Enable `com.android.role.notes.enabled` (or overlay `config_enableDefaultNotes` = `true` in `frameworks/base/core/res/res/values/config.xml` and `PermissionController` notes role config).
2. Optional `PRODUCT_PROPERTY_OVERRIDES` / `Settings` default: mark `stylus_ever_used=1` on first boot (or upon first `sec_e-pen` event) so SystemUI displays the lockscreen `Note-taking` shortcut option immediately in Wallpaper & Style settings.

---

## Reference Implementation

A working, hardware-verified end-to-end reference of all workarounds (Wacom W9020 screen-off `0x3B` LPM/IRQ bridge, QBT2608 WUHB `ioctl` bridge, and the zero-drain S Pen BLE GATT engine with `MODE 0xFC`/`0x11`, single-shot gestures, and 1x/2x/3x/long-press click handling) is maintained in this repository (`app/src/main/java/com/akram/spenmemo/spen/` and `ksu-module/`).
