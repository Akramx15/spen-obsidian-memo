#!/system/bin/sh
# udfps-ignore-bridge.sh — Zero-CPU bridge for Samsung QBT2608 ultrasonic UDFPS
# Galaxy S23 Ultra (dm3q) Samsung AIDL fingerprint HAL stubs ISession::setIgnoreDisplayTouches.
# When an activity (e.g. MemoActivity) occludes Keyguard, Android's FingerprintProvider logs
# "setIgnoreDisplayTouches set to true", but QBT2608 keeps its WUHB hardware IRQ armed, causing
# spurious "Press firmly on the sensor" chipbars while typing. This bridge blocks in logd socket
# read (0% CPU) and mirrors setIgnoreDisplayTouches true/false to QBT2000_DISABLE_WUHB/ENABLE_WUHB.
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

export PATH="/system/bin:/system/xbin:/vendor/bin:$PATH"

MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P) || MODDIR="/data/adb/modules/spen_obsidian_memo"
CTL="$MODDIR/qbt-wuhb-ctl"
TMPDIR="/data/local/tmp"
PIDFILE="$TMPDIR/spen_udfps_bridge.pid"
CHILDFILE="$TMPDIR/spen_udfps_bridge.children"
FIFO_LOG="$TMPDIR/spen_udfps_bridge.log.fifo"
LOGFILE="$TMPDIR/spen_obsidian_memo.log"
HAL_PROC="android.hardware.biometrics.fingerprint-service.samsung"
QBT_DEV="/dev/qbt2000_fd"
CMD_ENABLE_WUHB=26
CMD_DISABLE_WUHB=27

LOGCAT_PID=""
RUNNING=1
CLEANED=0
MUTED=0

log_msg() {
    ts=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo "0000-00-00 00:00:00")
    printf '%s [udfps-bridge] %s\n' "$ts" "$1" >> "$LOGFILE" 2>/dev/null
}

is_pid_ours() {
    p="$1"
    case "$p" in
        ''|*[!0-9]*) return 1 ;;
    esac
    [ -r "/proc/$p/cmdline" ] || return 1
    cmd=$(tr '\000' ' ' < "/proc/$p/cmdline" 2>/dev/null)
    case "$cmd" in
        *udfps-ignore-bridge.sh*) return 0 ;;
        *) return 1 ;;
    esac
}

find_qbt_fd() {
    p="$1"
    for l in "/proc/$p/fd/"*; do
        t=$(/system/bin/readlink "$l" 2>/dev/null)
        if [ "$t" = "$QBT_DEV" ]; then
            echo "${l##*/}"
            return 0
        fi
    done
    return 1
}

call_wuhb() {
    cmd_code="$1"
    [ -x "$CTL" ] || return 1
    fp_pid=$(/system/bin/pidof "$HAL_PROC" 2>/dev/null)
    fp_pid="${fp_pid%% *}"
    case "$fp_pid" in
        ''|*[!0-9]*) return 1 ;;
    esac
    fp_fd=$(find_qbt_fd "$fp_pid") || return 1
    "$CTL" "$fp_pid" "$fp_fd" "$cmd_code" </dev/null >/dev/null 2>&1
    return $?
}

stop_children() {
    if [ -n "$LOGCAT_PID" ]; then
        kill "$LOGCAT_PID" 2>/dev/null
        LOGCAT_PID=""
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
    rm -f "$FIFO_LOG"
}

cleanup() {
    [ "$CLEANED" -eq 1 ] && return 0
    CLEANED=1
    RUNNING=0
    if [ "$MUTED" -eq 1 ]; then
        call_wuhb "$CMD_ENABLE_WUHB"
        MUTED=0
    fi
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

module_enabled() {
    [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]
}

# Only run on devices with QBT2608 /dev/qbt2000_fd and executable qbt-wuhb-ctl
if [ ! -x "$CTL" ]; then
    chmod 755 "$CTL" 2>/dev/null
fi
if [ ! -c "$QBT_DEV" ] || [ ! -x "$CTL" ]; then
    log_msg "skip: $QBT_DEV or $CTL unavailable"
    exit 0
fi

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

log_msg "started (pid=$$, dev=$QBT_DEV)"

while [ "$RUNNING" -eq 1 ] && module_enabled; do
    stop_children
    if ! /system/bin/mkfifo "$FIFO_LOG" 2>/dev/null; then
        log_msg "error: mkfifo failed; retrying in 5s"
        sleep 5
        continue
    fi

    since_ts=$(date '+%m-%d %H:%M:%S.000' 2>/dev/null)
    if [ -n "$since_ts" ]; then
        /system/bin/logcat -b system -T "$since_ts" -v tag -s "FingerprintProvider/default:D" </dev/null > "$FIFO_LOG" 2>/dev/null &
    else
        /system/bin/logcat -b system -T 1 -v tag -s "FingerprintProvider/default:D" </dev/null > "$FIFO_LOG" 2>/dev/null &
    fi
    LOGCAT_PID=$!
    printf '%s\n' "$LOGCAT_PID" > "$CHILDFILE"

    while IFS= read -r line; do
        module_enabled || break
        case "$line" in
            *"setIgnoreDisplayTouches set to true"*)
                call_wuhb "$CMD_DISABLE_WUHB"
                rc=$?
                if [ "$rc" -eq 0 ]; then
                    MUTED=1
                    log_msg "setIgnoreDisplayTouches=true -> QBT2000_DISABLE_WUHB (rc=0)"
                elif [ "$rc" -eq 1 ] || [ "$rc" -eq 5 ]; then
                    # Normal during screen-off / idle transitions when HAL is not holding active WUHB
                    MUTED=0
                else
                    log_msg "warn: QBT2000_DISABLE_WUHB failed (rc=$rc)"
                fi
                ;;
            *"setIgnoreDisplayTouches set to false"*)
                if [ "$MUTED" -eq 1 ]; then
                    call_wuhb "$CMD_ENABLE_WUHB"
                    rc=$?
                    if [ "$rc" -eq 0 ]; then
                        MUTED=0
                        log_msg "setIgnoreDisplayTouches=false -> QBT2000_ENABLE_WUHB (rc=0)"
                    elif [ "$rc" -eq 1 ] || [ "$rc" -eq 5 ]; then
                        MUTED=0
                    else
                        log_msg "warn: QBT2000_ENABLE_WUHB failed (rc=$rc)"
                    fi
                fi
                ;;
        esac
    done < "$FIFO_LOG"

    stop_children
    if [ "$RUNNING" -eq 1 ] && module_enabled; then
        sleep 3
    fi
done
