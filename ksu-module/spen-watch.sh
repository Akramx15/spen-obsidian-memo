#!/system/bin/sh
# spen-watch.sh — Zero-battery S Pen evdev watcher, Wacom W9020 LPM/IRQ bridge,
# zero-drain BLE lifecycle notifier & UID-authenticated whitelisted system-key bridge (mksh).
# Blocks in kernel read() via unbuffered spen-sw-watch + logd sockets (0% CPU, zero wakelocks).
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

export PATH="/system/bin:/system/xbin:/vendor/bin:$PATH"

MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P) || MODDIR="/data/adb/modules/spen_obsidian_memo"
WATCHER="$MODDIR/spen-sw-watch"
TMPDIR="/data/local/tmp"
PIDFILE="$TMPDIR/spen_obsidian_memo.pid"
CHILDFILE="$TMPDIR/spen_obsidian_memo.children"
LOGFILE="$TMPDIR/spen_obsidian_memo.log"
FIFO_RAW="$TMPDIR/spen_obsidian_memo.raw.fifo"
FIFO_SW="$TMPDIR/spen_obsidian_memo.sw.fifo"

PKG="com.akram.spenmemo"
ACTIVITY="com.akram.spenmemo/.MemoActivity"
BLE_SERVICE="com.akram.spenmemo/.spen.SpenBleService"
ACTION_PEN_INSERTED="com.akram.spenmemo.ACTION_PEN_INSERTED"
ACTION_PEN_UNDOCKED="com.akram.spenmemo.ACTION_PEN_UNDOCKED"
ACTION_PEN_DOCKED="com.akram.spenmemo.ACTION_PEN_DOCKED"
ACTION_SCREEN_OFF="com.akram.spenmemo.ACTION_SCREEN_OFF"
ACTION_SCREEN_ON="com.akram.spenmemo.ACTION_SCREEN_ON"
PREFS_XML="/data/data/com.akram.spenmemo/shared_prefs/spen_memo_prefs.xml"

EFS_SPEN_MAC="/mnt/vendor/efs/spen/blespen_addr"
EFS_SPEN_MAC_FALLBACK="/efs/spen/blespen_addr"

SYSFS_EPEN_DIR="/sys/class/sec/sec_epen"
SYSFS_INSERT="$SYSFS_EPEN_DIR/epen_insert"
SYSFS_ENABLED="$SYSFS_EPEN_DIR/enabled"
SYSFS_SAVING="$SYSFS_EPEN_DIR/epen_saving_mode"
SYSFS_SOM="$SYSFS_EPEN_DIR/screen_off_memo_enable"
SYSFS_AOD="$SYSFS_EPEN_DIR/aod_enable"
SYSFS_AOT="$SYSFS_EPEN_DIR/aot_enable"
SYSFS_WAKEUP="$SYSFS_EPEN_DIR/input/device/power/wakeup"
MAX_LOG_BYTES=65536

WATCH_PID=""
SCREEN_PID=""
ACTION_PID=""
SPEN_MAC=""
APP_UID=""
RUNNING=1
CLEANED=0

log_msg() {
    ts=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo "0000-00-00 00:00:00")
    if [ -f "$LOGFILE" ]; then
        sz=$(wc -c < "$LOGFILE" 2>/dev/null)
        case "$sz" in
            ''|*[!0-9]*) sz=0 ;;
        esac
        if [ "$sz" -gt "$MAX_LOG_BYTES" ]; then
            tail -n 100 "$LOGFILE" > "$LOGFILE.tmp" 2>/dev/null && mv "$LOGFILE.tmp" "$LOGFILE" 2>/dev/null
        fi
    fi
    printf '%s [spen-watch] %s\n' "$ts" "$1" >> "$LOGFILE" 2>/dev/null
}

is_pid_ours() {
    p="$1"
    case "$p" in
        ''|*[!0-9]*) return 1 ;;
    esac
    [ -r "/proc/$p/cmdline" ] || return 1
    cmd=$(tr '\000' ' ' < "/proc/$p/cmdline" 2>/dev/null)
    case "$cmd" in
        *spen-watch.sh*) return 0 ;;
        *) return 1 ;;
    esac
}

stop_children() {
    if [ -n "$WATCH_PID" ]; then
        kill "$WATCH_PID" 2>/dev/null
        WATCH_PID=""
    fi
    if [ -n "$SCREEN_PID" ]; then
        kill "$SCREEN_PID" 2>/dev/null
        SCREEN_PID=""
    fi
    if [ -n "$ACTION_PID" ]; then
        kill "$ACTION_PID" 2>/dev/null
        ACTION_PID=""
    fi
    if [ -f "$CHILDFILE" ]; then
        while IFS= read -r cp; do
            case "$cp" in
                ''|*[!0-9]*) continue ;;
            esac
            kill "$cp" 2>/dev/null
        done < "$CHILDFILE"
        rm -f "$CHILDFILE"
    fi
    rm -f "$FIFO_RAW" "$FIFO_SW"
}

read_wacom_enabled() {
    if [ -r "$SYSFS_ENABLED" ]; then
        IFS= read -r val < "$SYSFS_ENABLED" 2>/dev/null
        case "$val" in
            0|1) echo "$val"; return 0 ;;
        esac
    fi
    return 1
}

validate_mac() {
    m=$(printf '%s' "$1" | tr -d '\r\n ' | tr '[:lower:]' '[:upper:]')
    case "$m" in
        00:00:00:00:00:00|FF:FF:FF:FF:FF:FF) return 1 ;;
        [0-9A-F][0-9A-F]:[0-9A-F][0-9A-F]:[0-9A-F][0-9A-F]:[0-9A-F][0-9A-F]:[0-9A-F][0-9A-F]:[0-9A-F][0-9A-F])
            printf '%s\n' "$m"
            return 0
            ;;
        *) return 1 ;;
    esac
}

read_spen_mac() {
    for p in "$EFS_SPEN_MAC" "$EFS_SPEN_MAC_FALLBACK"; do
        if [ -r "$p" ]; then
            IFS= read -r raw_mac < "$p" 2>/dev/null
            if clean_mac=$(validate_mac "$raw_mac"); then
                printf '%s\n' "$clean_mac"
                return 0
            fi
        fi
    done
    return 1
}

resolve_app_uid() {
    line=$(/system/bin/cmd package list packages -U "$PKG" </dev/null 2>/dev/null | /system/bin/grep -m1 "package:${PKG} ")
    uid="${line##*uid:}"
    uid="${uid%% *}"
    uid=$(printf '%s' "$uid" | tr -d '\r\n')
    case "$uid" in
        ''|*[!0-9]*) return 1 ;;
        *) printf '%s\n' "$uid"; return 0 ;;
    esac
}

should_wake_on_detach() {
    # Default ON (return 0) unless explicitly disabled in app SharedPreferences
    if [ -r "$PREFS_XML" ]; then
        if /system/bin/grep -q 'name="wake_screen_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null; then
            return 1
        fi
    fi
    return 0
}

should_open_memo_on_detach() {
    # Default ON (return 0) unless explicitly disabled in app SharedPreferences
    if [ -r "$PREFS_XML" ]; then
        if /system/bin/grep -q 'name="open_memo_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null; then
            return 1
        fi
    fi
    return 0
}

should_enable_remote() {
    # Default ON (return 0) unless explicitly disabled in app SharedPreferences
    if [ -r "$PREFS_XML" ]; then
        if /system/bin/grep -q 'name="spen_remote_enabled" value="false"' "$PREFS_XML" 2>/dev/null; then
            return 1
        fi
    fi
    return 0
}

wacom_init_policy() {
    # Disable AOP EMR scanning during screen-off; enable native garage-only power saving (0x3B)
    [ -w "$SYSFS_SOM" ] && echo 0 > "$SYSFS_SOM" 2>/dev/null
    [ -w "$SYSFS_AOD" ] && echo 0 > "$SYSFS_AOD" 2>/dev/null
    [ -w "$SYSFS_AOT" ] && echo 0 > "$SYSFS_AOT" 2>/dev/null
    [ -w "$SYSFS_SAVING" ] && echo 1 > "$SYSFS_SAVING" 2>/dev/null
}

wacom_enter_sleep() {
    [ -w "$SYSFS_ENABLED" ] || return 0
    cur_en=$(read_wacom_enabled)
    # Never alter power/wakeup while already in sleep_sequence (keeps irq_set_irq_wake balanced)
    [ "$cur_en" = "0" ] && return 0

    if should_wake_on_detach; then
        [ -w "$SYSFS_WAKEUP" ] && echo enabled > "$SYSFS_WAKEUP" 2>/dev/null
        wake_mode="enabled"
    else
        [ -w "$SYSFS_WAKEUP" ] && echo disabled > "$SYSFS_WAKEUP" 2>/dev/null
        wake_mode="disabled"
    fi

    # Triggers wacom_i2c_input_close -> wacom_sleep_sequence:
    # garage-only LPM (0x3B) + enable_irq_wake(sec_epen_pdct) iff power/wakeup=enabled
    echo "1,0" > "$SYSFS_ENABLED" 2>/dev/null
    log_msg "wacom_sleep: enabled=0 power_wakeup=$wake_mode"
}

wacom_enter_wake() {
    [ -w "$SYSFS_ENABLED" ] || return 0
    cur_en=$(read_wacom_enabled)
    [ "$cur_en" = "1" ] && return 0

    # Triggers wacom_i2c_input_open -> wacom_wakeup_sequence:
    # balanced disable_irq_wake + normal mode (0x2D) when pen OUT / garage-only (0x3B) when pen IN
    echo "2,1" > "$SYSFS_ENABLED" 2>/dev/null
    log_msg "wacom_wake: enabled=1"
}

cleanup() {
    [ "$CLEANED" -eq 1 ] && return 0
    CLEANED=1
    RUNNING=0
    stop_children
    # Always restore Wacom awake state so stopping/disabling module never leaves digitizer asleep
    wacom_enter_wake
    [ -w "$SYSFS_WAKEUP" ] && echo enabled > "$SYSFS_WAKEUP" 2>/dev/null
    if [ -f "$PIDFILE" ]; then
        IFS= read -r cur_pid < "$PIDFILE" 2>/dev/null
        if [ "$cur_pid" = "$$" ]; then
            rm -f "$PIDFILE"
        fi
    fi
    log_msg "stopped (pid=$$)"
}

on_signal() {
    trap - EXIT
    cleanup
    exit 0
}

# Single-instance guard
if [ -f "$PIDFILE" ]; then
    IFS= read -r old_pid < "$PIDFILE" 2>/dev/null
    if [ -n "$old_pid" ] && [ "$old_pid" != "$$" ] && is_pid_ours "$old_pid"; then
        exit 0
    fi
    rm -f "$PIDFILE"
fi
printf '%s\n' "$$" > "$PIDFILE" || exit 1

trap 'on_signal' INT TERM HUP
trap 'cleanup' EXIT

find_spen_device() {
    for d in /sys/class/input/event*; do
        [ -r "$d/device/name" ] || continue
        IFS= read -r devname < "$d/device/name" 2>/dev/null || continue
        if [ "$devname" = "sec_e-pen" ]; then
            echo "/dev/input/${d##*/}"
            return 0
        fi
    done
    return 1
}

read_pen_insert_sysfs() {
    if [ -r "$SYSFS_INSERT" ]; then
        IFS= read -r val < "$SYSFS_INSERT" 2>/dev/null
        case "$val" in
            0|1) echo "$val"; return 0 ;;
        esac
    fi
    return 1
}

get_wakefulness() {
    /system/bin/dumpsys power </dev/null 2>/dev/null | /system/bin/grep -m1 'mWakefulness='
}

wacom_sync_initial_state() {
    wacom_init_policy
    init_wake=$(get_wakefulness)
    case "$init_wake" in
        *Awake*)
            wacom_enter_wake
            ;;
        *)
            wacom_enter_sleep
            ;;
    esac
}

notify_ble_service() {
    act="$1"
    should_enable_remote || return 0
    [ -n "$SPEN_MAC" ] || SPEN_MAC=$(read_spen_mac)
    if [ -n "$SPEN_MAC" ]; then
        out=$(/system/bin/cmd activity start-foreground-service --user 0 \
            -n "$BLE_SERVICE" \
            -a "$act" \
            --es spen_mac "$SPEN_MAC" </dev/null 2>&1)
    else
        out=$(/system/bin/cmd activity start-foreground-service --user 0 \
            -n "$BLE_SERVICE" \
            -a "$act" </dev/null 2>&1)
    fi
    rc=$?
    if [ "$rc" -ne 0 ]; then
        err_one=$(printf '%s' "$out" | tr '\r\n' '  ')
        log_msg "warn: start-foreground-service $act rc=$rc out=$err_one"
    else
        log_msg "ok: started $BLE_SERVICE ($act mac=${SPEN_MAC:-auto})"
    fi
}

broadcast_pkg_action() {
    act="$1"
    out=$(/system/bin/cmd activity broadcast --user 0 \
        -a "$act" \
        -p "$PKG" </dev/null 2>&1)
    rc=$?
    if [ "$rc" -ne 0 ]; then
        err_one=$(printf '%s' "$out" | tr '\r\n' '  ')
        log_msg "warn: broadcast $act rc=$rc out=$err_one"
    else
        log_msg "ok: broadcast $act (rc=0)"
    fi
}

handle_pen_detach() {
    wake_line=$(get_wakefulness)
    is_awake=0
    case "$wake_line" in
        *Awake*) is_awake=1 ;;
    esac

    open_memo=0
    should_open_memo_on_detach && open_memo=1

    if [ "$open_memo" -eq 1 ]; then
        if [ "$is_awake" -eq 1 ]; then
            wacom_enter_wake
            log_msg "event: PEN DETACHED (Awake) -> launching $ACTIVITY"
        else
            if ! should_wake_on_detach; then
                log_msg "event: PEN DETACHED (${wake_line:-unknown}) & wake_screen_on_pen_detach=false -> skipping Memo launch"
                notify_ble_service "$ACTION_PEN_UNDOCKED"
                return 0
            fi
            # Wake Wacom digitizer immediately into normal mode (0x2D) in parallel with display wakeup
            wacom_enter_wake
            log_msg "event: PEN DETACHED (${wake_line:-unknown}) -> sending KEYCODE_WAKEUP & launching $ACTIVITY"
            /system/bin/input keyevent KEYCODE_WAKEUP </dev/null >/dev/null 2>&1
            /system/bin/sleep 0.15
        fi

        out=$(/system/bin/cmd activity start-activity --user 0 \
            -a android.intent.action.CREATE_NOTE \
            --ez android.intent.extra.USE_STYLUS_MODE true \
            --ez com.akram.spenmemo.EXTRA_FROM_SPEN_DETACH true \
            -n "$ACTIVITY" \
            -f 0x30000000 </dev/null 2>&1)
        rc=$?
        if [ "$rc" -ne 0 ]; then
            err_one=$(printf '%s' "$out" | tr '\r\n' '  ')
            log_msg "warn: cmd activity start-activity returned rc=$rc out=$err_one"
        else
            log_msg "ok: launched $ACTIVITY (rc=0)"
        fi

        # Safety check: if awakened from deep sleep and PowerManager hadn't settled yet, nudge KEYCODE_WAKEUP once
        if [ "$is_awake" -eq 0 ]; then
            after_wake=$(get_wakefulness)
            case "$after_wake" in
                *Awake*) ;;
                *)
                    log_msg "post-launch still not awake (${after_wake:-unknown}) -> retry KEYCODE_WAKEUP"
                    /system/bin/input keyevent KEYCODE_WAKEUP </dev/null >/dev/null 2>&1
                    ;;
            esac
        fi
    else
        # open_memo_on_pen_detach=false: allow pure remote / pen use without popping Quick Memo
        if [ "$is_awake" -eq 1 ]; then
            wacom_enter_wake
        fi
        log_msg "event: PEN DETACHED (${wake_line:-unknown}) & open_memo_on_pen_detach=false -> skipping Memo launch"
    fi

    # Start/notify zero-drain S Pen BLE Remote service (runs ONLY while undocked)
    notify_ble_service "$ACTION_PEN_UNDOCKED"
}

handle_pen_insert() {
    log_msg "event: PEN INSERTED -> broadcasting $ACTION_PEN_INSERTED + $ACTION_PEN_DOCKED"
    broadcast_pkg_action "$ACTION_PEN_INSERTED"
    broadcast_pkg_action "$ACTION_PEN_DOCKED"
}

module_enabled() {
    [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]
}

if [ ! -x "$WATCHER" ]; then
    chmod 755 "$WATCHER" 2>/dev/null
fi
if [ ! -x "$WATCHER" ]; then
    log_msg "error: unbuffered watcher $WATCHER missing or non-executable; exiting"
    exit 1
fi

# Locate sec_e-pen evdev node (retry briefly at early boot if needed)
DEV=""
tries=0
while [ "$tries" -lt 30 ] && [ "$RUNNING" -eq 1 ]; do
    DEV=$(find_spen_device)
    if [ -n "$DEV" ] && [ -c "$DEV" ]; then
        break
    fi
    tries=$((tries + 1))
    sleep 2
done

if [ -z "$DEV" ] || [ ! -c "$DEV" ]; then
    log_msg "error: sec_e-pen input device not found after $tries attempts; exiting"
    exit 1
fi

SPEN_MAC=$(read_spen_mac)
APP_UID=$(resolve_app_uid)
LAST_STATE=$(read_pen_insert_sysfs)
[ -n "$LAST_STATE" ] || LAST_STATE="unknown"
wacom_sync_initial_state
log_msg "started (pid=$$, dev=$DEV, mac=${SPEN_MAC:-none}, app_uid=${APP_UID:-none}, initial_epen_insert=$LAST_STATE)"

# Sync initial BLE service state once on daemon start (zero-drain: docked -> stop; undocked & awake -> connect)
if [ "$LAST_STATE" = "0" ]; then
    init_wake=$(get_wakefulness)
    case "$init_wake" in
        *Awake*)
            notify_ble_service "$ACTION_PEN_UNDOCKED"
            ;;
    esac
elif [ "$LAST_STATE" = "1" ]; then
    broadcast_pkg_action "$ACTION_PEN_DOCKED"
fi

while [ "$RUNNING" -eq 1 ] && module_enabled; do
    stop_children
    if ! /system/bin/mkfifo "$FIFO_SW" 2>/dev/null; then
        log_msg "error: mkfifo failed; retrying in 5s"
        sleep 5
        continue
    fi

    [ -n "$APP_UID" ] || APP_UID=$(resolve_app_uid)

    # 1. Kernel-blocking, zero-stdio-buffering evdev switch filter (EV_SW / SW_PEN_INSERTED)
    "$WATCHER" "$DEV" </dev/null > "$FIFO_SW" 2>/dev/null &
    WATCH_PID=$!

    # 2. Zero-CPU logd socket watcher for Android display OFF/ON (mirrors to wez02.ko sleep/wake + BLE grace)
    since_ts=$(date '+%m-%d %H:%M:%S.000' 2>/dev/null)
    if [ -n "$since_ts" ]; then
        /system/bin/logcat -b events -T "$since_ts" -v tag -s "screen_toggled:I" </dev/null > "$FIFO_SW" 2>/dev/null &
    else
        /system/bin/logcat -b events -T 1 -v tag -s "screen_toggled:I" </dev/null > "$FIFO_SW" 2>/dev/null &
    fi
    SCREEN_PID=$!

    # 3. UID-authenticated logd socket watcher for whitelisted system keys (logd filters by --uid -> 0% CPU)
    if [ -n "$APP_UID" ]; then
        if [ -n "$since_ts" ]; then
            /system/bin/logcat -b main --uid="$APP_UID" -T "$since_ts" -v tag -s "SpenMemoAction:I" </dev/null > "$FIFO_SW" 2>/dev/null &
        else
            /system/bin/logcat -b main --uid="$APP_UID" -T 1 -v tag -s "SpenMemoAction:I" </dev/null > "$FIFO_SW" 2>/dev/null &
        fi
        ACTION_PID=$!
        printf '%s\n%s\n%s\n' "$WATCH_PID" "$SCREEN_PID" "$ACTION_PID" > "$CHILDFILE"
    else
        ACTION_PID=""
        printf '%s\n%s\n' "$WATCH_PID" "$SCREEN_PID" > "$CHILDFILE"
    fi

    while IFS= read -r ev_line; do
        module_enabled || break
        case "$ev_line" in
            *"screen_toggled: 0"*)
                wacom_enter_sleep
                cur_pen=$(read_pen_insert_sysfs)
                if [ "$cur_pen" = "0" ] && should_enable_remote; then
                    broadcast_pkg_action "$ACTION_SCREEN_OFF"
                fi
                continue
                ;;
            *"screen_toggled: 1"*)
                wacom_enter_wake
                cur_pen=$(read_pen_insert_sysfs)
                if [ "$cur_pen" = "0" ] && should_enable_remote; then
                    notify_ble_service "$ACTION_SCREEN_ON"
                fi
                continue
                ;;
            "I/SpenMemoAction: SYSKEY:BACK")
                /system/bin/input keyevent 4 </dev/null >/dev/null 2>&1
                log_msg "syskey: BACK (4)"
                continue
                ;;
            "I/SpenMemoAction: SYSKEY:HOME")
                /system/bin/input keyevent 3 </dev/null >/dev/null 2>&1
                log_msg "syskey: HOME (3)"
                continue
                ;;
            "I/SpenMemoAction: SYSKEY:RECENTS")
                /system/bin/input keyevent 187 </dev/null >/dev/null 2>&1
                log_msg "syskey: RECENTS (187)"
                continue
                ;;
            "I/SpenMemoAction: SYSKEY:CAMERA"|"I/SpenMemoAction: SYSKEY:CAMERA_SHUTTER")
                /system/bin/input keyevent 27 </dev/null >/dev/null 2>&1
                log_msg "syskey: CAMERA (27)"
                continue
                ;;
            "I/SpenMemoAction: SYSKEY:SCREENSHOT")
                /system/bin/input keyevent 120 </dev/null >/dev/null 2>&1
                log_msg "syskey: SCREENSHOT (120)"
                continue
                ;;
            0|1)
                ;;
            *)
                continue
                ;;
        esac

        # Authoritative polarity check: /sys/class/sec/sec_epen/epen_insert
        # (1 = pen IN garage, 0 = pen OUT/detached).
        # Samsung wacom_w90xx uses inverted SW_PEN_INSERTED polarity vs standard Linux
        # (raw 1 = OUT, raw 0 = IN), so sysfs is ground truth.
        cur_state=$(read_pen_insert_sysfs)
        if [ -z "$cur_state" ]; then
            case "$ev_line" in
                1) cur_state="0" ;;
                0) cur_state="1" ;;
                *) continue ;;
            esac
        fi

        log_msg "sw_event raw=$ev_line epen_insert=$cur_state prev=$LAST_STATE"

        if [ "$cur_state" = "0" ] && [ "$LAST_STATE" != "0" ]; then
            LAST_STATE="0"
            handle_pen_detach
        elif [ "$cur_state" = "1" ] && [ "$LAST_STATE" != "1" ]; then
            LAST_STATE="1"
            handle_pen_insert
        fi

        # Self-heal if logcat ever exited (e.g. logd restart)
        if [ -n "$SCREEN_PID" ] && ! kill -0 "$SCREEN_PID" 2>/dev/null; then
            log_msg "warn: screen_toggled watcher exited; respawning watchers"
            break
        fi
        if [ -n "$ACTION_PID" ] && ! kill -0 "$ACTION_PID" 2>/dev/null; then
            log_msg "warn: SpenMemoAction watcher exited; respawning watchers"
            break
        fi
    done < "$FIFO_SW"

    stop_children
    if [ "$RUNNING" -eq 1 ] && module_enabled; then
        log_msg "warn: watcher stream ended; re-acquiring sec_e-pen in 3s"
        sleep 3
        new_dev=$(find_spen_device)
        [ -n "$new_dev" ] && [ -c "$new_dev" ] && DEV="$new_dev"
        wacom_sync_initial_state
    fi
done
