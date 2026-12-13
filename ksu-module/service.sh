#!/system/bin/sh
# service.sh — Boot-time integration & zero-battery S Pen watcher starter
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

export PATH="/system/bin:/system/xbin:/vendor/bin:$PATH"

MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P) || MODDIR="/data/adb/modules/spen_obsidian_memo"
LOGFILE="/data/local/tmp/spen_obsidian_memo.log"
PKG="com.akram.spenmemo"
OVERLAY="com.android.role.notes.enabled"
ROLE="android.app.role.NOTES"
BB="/data/adb/ksu/bin/busybox"

log_msg() {
    ts=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo "0000-00-00 00:00:00")
    printf '%s [service] %s\n' "$ts" "$1" >> "$LOGFILE" 2>/dev/null
}

module_enabled() {
    [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]
}

# Wait cleanly for Android boot completion
boot_wait=0
while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ]; do
    module_enabled || exit 0
    boot_wait=$((boot_wait + 1))
    [ "$boot_wait" -gt 180 ] && break
    sleep 2
done

module_enabled || exit 0

# Give PackageManager / OverlayManager / RoleManager a moment to settle
sleep 3

# 1. Ensure Android Notes Role framework overlay & stylus flag are enabled
/system/bin/cmd overlay enable "$OVERLAY" >/dev/null 2>&1
log_msg "overlay enable $OVERLAY (rc=$?)"
if [ "$(/system/bin/settings get global stylus_ever_used 2>/dev/null)" != "1" ]; then
    /system/bin/settings put global stylus_ever_used 1 >/dev/null 2>&1
    log_msg "settings put global stylus_ever_used 1 (rc=$?)"
fi

# 2. If SpenMemo app is installed, ensure MANAGE_EXTERNAL_STORAGE + NOTES role
if /system/bin/pm path "$PKG" >/dev/null 2>&1; then
    /system/bin/appops set --user 0 "$PKG" MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
    log_msg "appops MANAGE_EXTERNAL_STORAGE allow for $PKG (rc=$?)"

    holders=$(/system/bin/cmd role get-role-holders --user 0 "$ROLE" 2>/dev/null)
    case "$holders" in
        *"$PKG"*)
            log_msg "role $ROLE already held by $PKG"
            ;;
        *)
            /system/bin/cmd role add-role-holder --user 0 "$ROLE" "$PKG" >/dev/null 2>&1
            log_msg "role add-role-holder $ROLE -> $PKG (rc=$?)"
            ;;
    esac
else
    log_msg "warn: package $PKG not installed yet; skipping appops/role"
fi

# 3. Configure Wacom W9020 (wez02.ko) low-power garage-only policy (no AOP screen scanning)
EPEN_DIR="/sys/class/sec/sec_epen"
if [ -d "$EPEN_DIR" ]; then
    [ -w "$EPEN_DIR/screen_off_memo_enable" ] && echo 0 > "$EPEN_DIR/screen_off_memo_enable" 2>/dev/null
    [ -w "$EPEN_DIR/aod_enable" ] && echo 0 > "$EPEN_DIR/aod_enable" 2>/dev/null
    [ -w "$EPEN_DIR/aot_enable" ] && echo 0 > "$EPEN_DIR/aot_enable" 2>/dev/null
    [ -w "$EPEN_DIR/epen_saving_mode" ] && echo 1 > "$EPEN_DIR/epen_saving_mode" 2>/dev/null
    log_msg "configured sec_epen policy (aop=0, epen_saving_mode=1)"
fi

# 4. Ensure helper binaries are executable & launch daemons cleanly detached
chmod 755 "$MODDIR/spen-sw-watch" "$MODDIR/qbt-wuhb-ctl" 2>/dev/null
if [ -x "$BB" ]; then
    "$BB" setsid /system/bin/sh "$MODDIR/spen-watch.sh" </dev/null >/dev/null 2>&1 &
    "$BB" setsid /system/bin/sh "$MODDIR/udfps-ignore-bridge.sh" </dev/null >/dev/null 2>&1 &
else
    /system/bin/nohup /system/bin/sh "$MODDIR/spen-watch.sh" </dev/null >/dev/null 2>&1 &
    /system/bin/nohup /system/bin/sh "$MODDIR/udfps-ignore-bridge.sh" </dev/null >/dev/null 2>&1 &
fi
log_msg "dispatched spen-watch.sh + udfps-ignore-bridge.sh daemons"
exit 0
