#!/system/bin/sh
# status.sh — Read-only status diagnostic for spen_obsidian_memo
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P) || MODDIR="/data/adb/modules/spen_obsidian_memo"
PIDFILE="/data/local/tmp/spen_obsidian_memo.pid"
CHILDFILE="/data/local/tmp/spen_obsidian_memo.children"
LOGFILE="/data/local/tmp/spen_obsidian_memo.log"
SYSFS_INSERT="/sys/class/sec/sec_epen/epen_insert"
PKG="com.akram.spenmemo"
OVERLAY="com.android.role.notes.enabled"
ROLE="android.app.role.NOTES"

echo "=== S Pen Obsidian Quick Memo Status ==="
if [ -f "$MODDIR/module.prop" ]; then
    grep -E '^(id|name|version)=' "$MODDIR/module.prop"
fi

if [ -e "$MODDIR/disable" ]; then
    echo "module_state: DISABLED"
elif [ -e "$MODDIR/remove" ]; then
    echo "module_state: PENDING_REMOVE"
else
    echo "module_state: ENABLED"
fi

# Detect sec_e-pen device
DEV="not_found"
for d in /sys/class/input/event*; do
    [ -r "$d/device/name" ] || continue
    IFS= read -r devname < "$d/device/name" 2>/dev/null || continue
    if [ "$devname" = "sec_e-pen" ]; then
        DEV="/dev/input/${d##*/}"
        break
    fi
done
echo "spen_evdev: $DEV"

if [ -r "$SYSFS_INSERT" ]; then
    IFS= read -r ins < "$SYSFS_INSERT" 2>/dev/null
    if [ "$ins" = "1" ]; then
        echo "spen_garage: IN (epen_insert=1)"
    elif [ "$ins" = "0" ]; then
        echo "spen_garage: OUT (epen_insert=0)"
    else
        echo "spen_garage: UNKNOWN ($ins)"
    fi
else
    echo "spen_garage: sysfs_unreadable"
fi

PREFS_XML="/data/data/com.akram.spenmemo/shared_prefs/spen_memo_prefs.xml"
if [ -r "$PREFS_XML" ] && /system/bin/grep -q 'name="wake_screen_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null; then
    echo "wake_screen_on_pen_detach: false"
else
    echo "wake_screen_on_pen_detach: true (default)"
fi

EPEN_EN="/sys/class/sec/sec_epen/enabled"
EPEN_WK="/sys/class/sec/sec_epen/input/device/power/wakeup"
[ -r "$EPEN_EN" ] && echo "wacom_enabled: $(cat "$EPEN_EN" 2>/dev/null)"
[ -r "$EPEN_WK" ] && echo "wacom_power_wakeup: $(cat "$EPEN_WK" 2>/dev/null)"
for irqdir in /sys/kernel/irq/*; do
    [ -r "$irqdir/actions" ] || continue
    IFS= read -r act < "$irqdir/actions" 2>/dev/null || continue
    if [ "$act" = "sec_epen_pdct" ]; then
        echo "pdct_irq: irq=${irqdir##*/} wakeup=$(cat "$irqdir/wakeup" 2>/dev/null)"
        break
    fi
done
[ -r /sys/power/wake_lock ] && echo "kernel_wake_lock: $(cat /sys/power/wake_lock 2>/dev/null)"

# Daemon status
if [ -f "$PIDFILE" ]; then
    IFS= read -r pid < "$PIDFILE" 2>/dev/null
    if [ -n "$pid" ] && [ -r "/proc/$pid/cmdline" ]; then
        echo "daemon: RUNNING (pid=$pid)"
        ps -o pid,ppid,pcpu,rss,args -p "$pid" 2>/dev/null | tail -n +2
    else
        echo "daemon: STALE_PIDFILE ($pid)"
    fi
else
    echo "daemon: STOPPED"
fi

if [ -f "$CHILDFILE" ]; then
    while IFS= read -r cp; do
        [ -n "$cp" ] && [ -r "/proc/$cp/cmdline" ] && ps -o pid,ppid,pcpu,rss,args -p "$cp" 2>/dev/null | tail -n +2
    done < "$CHILDFILE"
fi

UDFPS_PIDFILE="/data/local/tmp/spen_udfps_bridge.pid"
UDFPS_CHILDFILE="/data/local/tmp/spen_udfps_bridge.children"
if [ -f "$UDFPS_PIDFILE" ]; then
    IFS= read -r upid < "$UDFPS_PIDFILE" 2>/dev/null
    if [ -n "$upid" ] && [ -r "/proc/$upid/cmdline" ]; then
        echo "udfps_bridge: RUNNING (pid=$upid)"
        ps -o pid,ppid,pcpu,rss,args -p "$upid" 2>/dev/null | tail -n +2
    else
        echo "udfps_bridge: STALE_PIDFILE ($upid)"
    fi
else
    echo "udfps_bridge: STOPPED"
fi
if [ -f "$UDFPS_CHILDFILE" ]; then
    while IFS= read -r cp; do
        [ -n "$cp" ] && [ -r "/proc/$cp/cmdline" ] && ps -o pid,ppid,pcpu,rss,args -p "$cp" 2>/dev/null | tail -n +2
    done < "$UDFPS_CHILDFILE"
fi

echo "--- Android Integration ---"
ov=$(/system/bin/cmd overlay list 2>/dev/null | grep "$OVERLAY")
echo "overlay: ${ov:-missing}"
holders=$(/system/bin/cmd role get-role-holders --user 0 "$ROLE" 2>/dev/null)
echo "notes_role_holders: ${holders:-<none>}"
pkg_path=$(/system/bin/pm path "$PKG" 2>/dev/null)
echo "app_installed: ${pkg_path:-NO}"
if [ -n "$pkg_path" ]; then
    op=$(/system/bin/appops get --user 0 "$PKG" MANAGE_EXTERNAL_STORAGE 2>/dev/null | tr '\n' ' ')
    echo "manage_external_storage: ${op:-unknown}"
fi

aff=$(/system/bin/content query --uri content://com.android.systemui.customization/lockscreen_quickaffordance/selections 2>/dev/null)
if [ -n "$aff" ]; then
    echo "lockscreen_affordances:"
    printf '%s\n' "$aff"
fi

echo "--- Recent Log ($LOGFILE) ---"
if [ -f "$LOGFILE" ]; then
    tail -n 10 "$LOGFILE"
else
    echo "(no log yet)"
fi
