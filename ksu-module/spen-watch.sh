#!/system/bin/sh
# spen-watch.sh — Zero-battery, zero-latency S Pen evdev switch watcher (mksh compatible)
# Blocks in kernel read() via unbuffered spen-sw-watch (0% CPU, zero stdio buffering, zero wakelocks).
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
ACTION_PEN_INSERTED="com.akram.spenmemo.ACTION_PEN_INSERTED"
PREFS_XML="/data/data/com.akram.spenmemo/shared_prefs/spen_memo_prefs.xml"
SYSFS_INSERT="/sys/class/sec/sec_epen/epen_insert"
MAX_LOG_BYTES=65536

WATCH_PID=""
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

cleanup() {
    [ "$CLEANED" -eq 1 ] && return 0
    CLEANED=1
    RUNNING=0
    stop_children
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

should_wake_on_detach() {
    # Default ON (return 0) unless explicitly disabled in app SharedPreferences
    if [ -r "$PREFS_XML" ]; then
        if /system/bin/grep -q 'name="wake_screen_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null; then
            return 1
        fi
    fi
    return 0
}

get_wakefulness() {
    /system/bin/dumpsys power </dev/null 2>/dev/null | /system/bin/grep -m1 'mWakefulness='
}

handle_pen_detach() {
    wake_line=$(get_wakefulness)
    case "$wake_line" in
        *Awake*)
            log_msg "event: PEN DETACHED (Awake) -> launching $ACTIVITY"
            ;;
        *)
            if ! should_wake_on_detach; then
                log_msg "event: PEN DETACHED (${wake_line:-unknown}) & wake_screen_on_pen_detach=false -> skipping"
                return 0
            fi
            log_msg "event: PEN DETACHED (${wake_line:-unknown}) -> sending KEYCODE_WAKEUP & launching $ACTIVITY"
            /system/bin/input keyevent KEYCODE_WAKEUP </dev/null >/dev/null 2>&1
            /system/bin/sleep 0.15
            ;;
    esac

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
    case "$wake_line" in
        *Awake*) ;;
        *)
            after_wake=$(get_wakefulness)
            case "$after_wake" in
                *Awake*) ;;
                *)
                    log_msg "post-launch still not awake (${after_wake:-unknown}) -> retry KEYCODE_WAKEUP"
                    /system/bin/input keyevent KEYCODE_WAKEUP </dev/null >/dev/null 2>&1
                    ;;
            esac
            ;;
    esac
}

handle_pen_insert() {
    log_msg "event: PEN INSERTED -> broadcasting $ACTION_PEN_INSERTED"
    out=$(/system/bin/cmd activity broadcast --user 0 \
        -a "$ACTION_PEN_INSERTED" \
        -p "$PKG" </dev/null 2>&1)
    rc=$?
    if [ "$rc" -ne 0 ]; then
        err_one=$(printf '%s' "$out" | tr '\r\n' '  ')
        log_msg "warn: cmd activity broadcast returned rc=$rc out=$err_one"
    else
        log_msg "ok: broadcast $ACTION_PEN_INSERTED (rc=0)"
    fi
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

LAST_STATE=$(read_pen_insert_sysfs)
[ -n "$LAST_STATE" ] || LAST_STATE="unknown"
log_msg "started (pid=$$, dev=$DEV, watcher=spen-sw-watch, initial_epen_insert=$LAST_STATE)"

while [ "$RUNNING" -eq 1 ] && module_enabled; do
    stop_children
    if ! /system/bin/mkfifo "$FIFO_SW" 2>/dev/null; then
        log_msg "error: mkfifo failed; retrying in 5s"
        sleep 5
        continue
    fi

    # Kernel-blocking, zero-stdio-buffering evdev switch filter (EV_SW / SW_PEN_INSERTED)
    "$WATCHER" "$DEV" </dev/null > "$FIFO_SW" 2>/dev/null &
    WATCH_PID=$!
    printf '%s\n' "$WATCH_PID" > "$CHILDFILE"

    while IFS= read -r ev_val; do
        case "$ev_val" in
            0|1) ;;
            *) continue ;;
        esac
        module_enabled || break

        # Authoritative polarity check: /sys/class/sec/sec_epen/epen_insert
        # (1 = pen IN garage, 0 = pen OUT/detached).
        # Samsung wacom_w90xx uses inverted SW_PEN_INSERTED polarity vs standard Linux
        # (raw 1 = OUT, raw 0 = IN), so sysfs is ground truth.
        cur_state=$(read_pen_insert_sysfs)
        if [ -z "$cur_state" ]; then
            case "$ev_val" in
                1) cur_state="0" ;;
                0) cur_state="1" ;;
                *) continue ;;
            esac
        fi

        log_msg "sw_event raw=$ev_val epen_insert=$cur_state prev=$LAST_STATE"

        if [ "$cur_state" = "0" ] && [ "$LAST_STATE" != "0" ]; then
            LAST_STATE="0"
            handle_pen_detach
        elif [ "$cur_state" = "1" ] && [ "$LAST_STATE" != "1" ]; then
            LAST_STATE="1"
            handle_pen_insert
        fi
    done < "$FIFO_SW"

    stop_children
    if [ "$RUNNING" -eq 1 ] && module_enabled; then
        log_msg "warn: spen-sw-watch stream ended; re-acquiring sec_e-pen in 3s"
        sleep 3
        new_dev=$(find_spen_device)
        [ -n "$new_dev" ] && [ -c "$new_dev" ] && DEV="$new_dev"
    fi
done
