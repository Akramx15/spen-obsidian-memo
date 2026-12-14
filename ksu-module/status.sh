#!/system/bin/sh
# status.sh — Read-only status diagnostic for spen_obsidian_memo v2.1.0
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P) || MODDIR="/data/adb/modules/spen_obsidian_memo"
PIDFILE="/data/local/tmp/spen_obsidian_memo.pid"
CHILDFILE="/data/local/tmp/spen_obsidian_memo.children"
LOGFILE="/data/local/tmp/spen_obsidian_memo.log"
SYSFS_INSERT="/sys/class/sec/sec_epen/epen_insert"
SYSFS_CHG="/sys/class/sec/sec_epen/epen_ble_charging_mode"
EFS_SPEN_MAC="/mnt/vendor/efs/spen/blespen_addr"
PKG="com.akram.spenmemo"
STOCK_SPEN_PKG="org.lineageos.spenactions"
OVERLAY="com.android.role.notes.enabled"
ROLE="android.app.role.NOTES"

echo "=== S Pen Obsidian Quick Memo & BLE Remote Status ==="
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

[ -r "$EFS_SPEN_MAC" ] && echo "spen_efs_mac: $(cat "$EFS_SPEN_MAC" 2>/dev/null)"
[ -r "$SYSFS_CHG" ] && echo "epen_ble_charging_mode: $(cat "$SYSFS_CHG" 2>/dev/null)"

PREFS_XML="/data/data/com.akram.spenmemo/shared_prefs/spen_memo_prefs.xml"
if [ -r "$PREFS_XML" ] && /system/bin/grep -q 'name="open_memo_on_detach_screen_on" value="false"' "$PREFS_XML" 2>/dev/null; then
    echo "open_memo_on_detach_screen_on: false"
elif [ -r "$PREFS_XML" ] && /system/bin/grep -q 'name="open_memo_on_detach_screen_on" value="true"' "$PREFS_XML" 2>/dev/null; then
    echo "open_memo_on_detach_screen_on: true"
elif [ -r "$PREFS_XML" ] && /system/bin/grep -q 'name="open_memo_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null; then
    echo "open_memo_on_detach_screen_on: false (legacy fallback)"
else
    echo "open_memo_on_detach_screen_on: true (default)"
fi

if [ -r "$PREFS_XML" ] && /system/bin/grep -q '<string name="screen_off_detach_mode">tap_screen</string>' "$PREFS_XML" 2>/dev/null; then
    echo "screen_off_detach_mode: tap_screen"
elif [ -r "$PREFS_XML" ] && /system/bin/grep -q '<string name="screen_off_detach_mode">off</string>' "$PREFS_XML" 2>/dev/null; then
    echo "screen_off_detach_mode: off"
elif [ -r "$PREFS_XML" ] && /system/bin/grep -q '<string name="screen_off_detach_mode">instant</string>' "$PREFS_XML" 2>/dev/null; then
    echo "screen_off_detach_mode: instant"
elif [ -r "$PREFS_XML" ] && (/system/bin/grep -q 'name="wake_screen_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null || /system/bin/grep -q 'name="open_memo_on_pen_detach" value="false"' "$PREFS_XML" 2>/dev/null); then
    echo "screen_off_detach_mode: off (legacy fallback)"
else
    echo "screen_off_detach_mode: instant (default)"
fi

if [ -r "$PREFS_XML" ]; then
    ble_to_line=$(/system/bin/grep -m1 'name="ble_screen_off_timeout_min"' "$PREFS_XML" 2>/dev/null)
    if [ -n "$ble_to_line" ]; then
        ble_to="${ble_to_line#*value=\"}"
        ble_to="${ble_to%%\"*}"
        echo "ble_screen_off_timeout_min: ${ble_to:-25}"
    else
        echo "ble_screen_off_timeout_min: 25 (default)"
    fi
else
    echo "ble_screen_off_timeout_min: 25 (default)"
fi

for pref_key in spen_remote_enabled spen_air_gestures_enabled; do
    if [ -r "$PREFS_XML" ] && /system/bin/grep -q "name=\"$pref_key\" value=\"false\"" "$PREFS_XML" 2>/dev/null; then
        echo "$pref_key: false"
    else
        echo "$pref_key: true (default)"
    fi
done

EPEN_EN="/sys/class/sec/sec_epen/enabled"
EPEN_WK="/sys/class/sec/sec_epen/input/device/power/wakeup"
[ -r "$EPEN_EN" ] && echo "wacom_enabled: $(cat "$EPEN_EN" 2>/dev/null)"
[ -r "$EPEN_WK" ] && echo "wacom_power_wakeup: $(cat "$EPEN_WK" 2>/dev/null)"
for irqdir in /sys/kernel/irq/*; do
    [ -r "$irqdir/actions" ] || continue
    IFS= read -r act < "$irqdir/actions" 2>/dev/null || continue
    case "$act" in
        sec_epen_irq)
            echo "epen_irq: irq=${irqdir##*/} wakeup=$(cat "$irqdir/wakeup" 2>/dev/null)"
            ;;
        sec_epen_pdct)
            echo "pdct_irq: irq=${irqdir##*/} wakeup=$(cat "$irqdir/wakeup" 2>/dev/null)"
            ;;
    esac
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

echo "--- Android & BLE Integration ---"
ov=$(/system/bin/cmd overlay list 2>/dev/null | grep "$OVERLAY")
echo "overlay: ${ov:-missing}"
holders=$(/system/bin/cmd role get-role-holders --user 0 "$ROLE" 2>/dev/null)
echo "notes_role_holders: ${holders:-<none>}"
pkg_path=$(/system/bin/pm path "$PKG" 2>/dev/null)
echo "app_installed: ${pkg_path:-NO}"
if [ -n "$pkg_path" ]; then
    op=$(/system/bin/appops get --user 0 "$PKG" MANAGE_EXTERNAL_STORAGE 2>/dev/null | tr '\n' ' ')
    echo "manage_external_storage: ${op:-unknown}"
    bt_perm=$(/system/bin/dumpsys package "$PKG" 2>/dev/null | grep -m1 'android.permission.BLUETOOTH_CONNECT:')
    echo "bluetooth_connect_perm: ${bt_perm:-unknown}"
fi

if /system/bin/pm path "$STOCK_SPEN_PKG" >/dev/null 2>&1; then
    dis=$(/system/bin/pm list packages -d "$STOCK_SPEN_PKG" 2>/dev/null)
    svc=$(/system/bin/dumpsys activity services "$STOCK_SPEN_PKG" 2>/dev/null | grep -m1 'ServiceRecord{')
    case "$dis" in
        *"$STOCK_SPEN_PKG"*) echo "stock_spenactions: DISABLED (svc=${svc:-STOPPED})" ;;
        *) echo "stock_spenactions: ENABLED (svc=${svc:-STOPPED})" ;;
    esac
else
    echo "stock_spenactions: not_present"
fi

ble_svc=$(/system/bin/dumpsys activity services "$PKG/.spen.SpenBleService" 2>/dev/null | grep -m1 'ServiceRecord{')
echo "spen_ble_service: ${ble_svc:-STOPPED (zero-drain)}"

aff=$(/system/bin/content query --uri content://com.android.systemui.customization/lockscreen_quickaffordance/selections 2>/dev/null)
if [ -n "$aff" ]; then
    echo "lockscreen_affordances:"
    printf '%s\n' "$aff"
fi

echo "--- Recent Log ($LOGFILE) ---"
if [ -f "$LOGFILE" ]; then
    tail -n 12 "$LOGFILE"
else
    echo "(no log yet)"
fi
