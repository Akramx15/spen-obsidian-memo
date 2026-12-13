#!/system/bin/sh
# action.sh — KernelSU Manager Action button & CLI control helper
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

export PATH="/system/bin:/system/xbin:/vendor/bin:$PATH"

MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P) || MODDIR="/data/adb/modules/spen_obsidian_memo"
PIDFILE="/data/local/tmp/spen_obsidian_memo.pid"
CHILDFILE="/data/local/tmp/spen_obsidian_memo.children"
FIFO_RAW="/data/local/tmp/spen_obsidian_memo.raw.fifo"
FIFO_SW="/data/local/tmp/spen_obsidian_memo.sw.fifo"
UDFPS_PIDFILE="/data/local/tmp/spen_udfps_bridge.pid"
UDFPS_CHILDFILE="/data/local/tmp/spen_udfps_bridge.children"
UDFPS_FIFO="/data/local/tmp/spen_udfps_bridge.log.fifo"
PKG="com.akram.spenmemo"
STOCK_SPEN_PKG="org.lineageos.spenactions"
BB="/data/adb/ksu/bin/busybox"

stop_one_daemon() {
    pfile="$1"
    cfile="$2"
    if [ -f "$cfile" ]; then
        while IFS= read -r cp; do
            case "$cp" in
                ''|*[!0-9]*) continue ;;
            esac
            kill "$cp" 2>/dev/null
        done < "$cfile"
    fi
    pid=""
    if [ -f "$pfile" ]; then
        IFS= read -r pid < "$pfile" 2>/dev/null
        case "$pid" in
            ''|*[!0-9]*) pid="" ;;
            *) kill "$pid" 2>/dev/null ;;
        esac
    fi
    if [ -n "$pid" ]; then
        sleep 1
        if [ -d "/proc/$pid" ]; then
            kill -9 "$pid" 2>/dev/null
        fi
    fi
}

stop_daemon() {
    stop_one_daemon "$PIDFILE" "$CHILDFILE"
    stop_one_daemon "$UDFPS_PIDFILE" "$UDFPS_CHILDFILE"
    rm -f "$PIDFILE" "$CHILDFILE" "$FIFO_RAW" "$FIFO_SW" "$UDFPS_PIDFILE" "$UDFPS_CHILDFILE" "$UDFPS_FIFO"
}

start_daemon() {
    if [ -x "$BB" ]; then
        "$BB" setsid /system/bin/sh "$MODDIR/spen-watch.sh" </dev/null >/dev/null 2>&1 &
        "$BB" setsid /system/bin/sh "$MODDIR/udfps-ignore-bridge.sh" </dev/null >/dev/null 2>&1 &
    else
        /system/bin/nohup /system/bin/sh "$MODDIR/spen-watch.sh" </dev/null >/dev/null 2>&1 &
        /system/bin/nohup /system/bin/sh "$MODDIR/udfps-ignore-bridge.sh" </dev/null >/dev/null 2>&1 &
    fi
    sleep 1
}

case "${1:-status}" in
    stop)
        stop_daemon
        /system/bin/cmd activity broadcast --user 0 -a com.akram.spenmemo.ACTION_PEN_DOCKED -p "$PKG" </dev/null >/dev/null 2>&1
        echo "spen-watch & SpenBleService stopped."
        ;;
    start)
        start_daemon
        /system/bin/sh "$MODDIR/status.sh"
        ;;
    restart)
        stop_daemon
        start_daemon
        /system/bin/sh "$MODDIR/status.sh"
        ;;
    apply)
        stop_daemon
        /system/bin/sh "$MODDIR/service.sh"
        sleep 1
        /system/bin/sh "$MODDIR/status.sh"
        ;;
    restore-stock)
        stop_daemon
        /system/bin/cmd activity broadcast --user 0 -a com.akram.spenmemo.ACTION_PEN_DOCKED -p "$PKG" </dev/null >/dev/null 2>&1
        if /system/bin/pm path "$STOCK_SPEN_PKG" >/dev/null 2>&1; then
            /system/bin/pm enable --user 0 "$STOCK_SPEN_PKG" >/dev/null 2>&1
            /system/bin/pm enable --user 0 "$STOCK_SPEN_PKG/.BootReceiver" >/dev/null 2>&1
            /system/bin/pm enable --user 0 "$STOCK_SPEN_PKG/.SPenActionsService" >/dev/null 2>&1
            echo "Restored stock $STOCK_SPEN_PKG (rc=$?)."
        fi
        ;;
    test-launch)
        /system/bin/cmd activity start-activity --user 0 \
            -a android.intent.action.CREATE_NOTE \
            --ez android.intent.extra.USE_STYLUS_MODE true \
            --ez com.akram.spenmemo.EXTRA_FROM_SPEN_DETACH true \
            -n com.akram.spenmemo/.MemoActivity \
            -f 0x30000000 </dev/null
        ;;
    status|*)
        # If invoked with no args (KSU Manager button), ensure daemon is running then print status
        if [ -z "${1:-}" ]; then
            need_start=1
            if [ -f "$PIDFILE" ]; then
                IFS= read -r pid < "$PIDFILE" 2>/dev/null
                if [ -n "$pid" ] && [ -r "/proc/$pid/cmdline" ]; then
                    need_start=0
                fi
            fi
            if [ "$need_start" -eq 1 ]; then
                /system/bin/sh "$MODDIR/service.sh"
                sleep 1
            fi
        fi
        /system/bin/sh "$MODDIR/status.sh"
        ;;
esac
