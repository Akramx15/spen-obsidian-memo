#!/system/bin/sh
# uninstall.sh — Cleanly stops S Pen watcher daemon and removes runtime files
if [ -z "${KSH_VERSION:-}" ] && [ -x /system/bin/sh ]; then
    exec /system/bin/sh "$0" "$@"
fi

TMPDIR="/data/local/tmp"
PIDFILE="$TMPDIR/spen_obsidian_memo.pid"
CHILDFILE="$TMPDIR/spen_obsidian_memo.children"
LOGFILE="$TMPDIR/spen_obsidian_memo.log"
FIFO_RAW="$TMPDIR/spen_obsidian_memo.raw.fifo"
FIFO_SW="$TMPDIR/spen_obsidian_memo.sw.fifo"

if [ -f "$PIDFILE" ]; then
    IFS= read -r pid < "$PIDFILE" 2>/dev/null
    case "$pid" in
        ''|*[!0-9]*) ;;
        *)
            kill "$pid" 2>/dev/null
            sleep 1
            kill -9 "$pid" 2>/dev/null
            ;;
    esac
fi

if [ -f "$CHILDFILE" ]; then
    while IFS= read -r cp; do
        case "$cp" in
            ''|*[!0-9]*) continue ;;
        esac
        kill "$cp" 2>/dev/null
        kill -9 "$cp" 2>/dev/null
    done < "$CHILDFILE"
fi

# Fallback sweep for any stray spen-watch.sh / udfps-ignore-bridge.sh process
for proc in /proc/[0-9]*; do
    p="${proc#/proc/}"
    [ "$p" = "$$" ] && continue
    [ -r "$proc/cmdline" ] || continue
    cmd=$(tr '\000' ' ' < "$proc/cmdline" 2>/dev/null)
    case "$cmd" in
        *spen-watch.sh*|*udfps-ignore-bridge.sh*|*spen-sw-watch*) kill "$p" 2>/dev/null ;;
    esac
done

rm -f "$PIDFILE" "$CHILDFILE" "$LOGFILE" "$LOGFILE.tmp" "$FIFO_RAW" "$FIFO_SW" \
      "$TMPDIR/spen_udfps_bridge.pid" "$TMPDIR/spen_udfps_bridge.children" "$TMPDIR/spen_udfps_bridge.log.fifo"
exit 0
