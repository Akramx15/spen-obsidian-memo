package com.akram.spenmemo

import android.content.Context
import android.content.SharedPreferences
import com.akram.spenmemo.spen.SpenAction
import com.akram.spenmemo.spen.SpenGesture

/**
 * Behavior when pulling out the S Pen while the screen is OFF.
 * Persisted verbatim to `spen_memo_prefs.xml` (`screen_off_detach_mode`) and read by `spen-watch.sh`.
 */
enum class ScreenOffDetachMode(val prefValue: String) {
    INSTANT("instant"),
    TAP_SCREEN("tap_screen"),
    OFF("off");

    companion object {
        fun fromPref(raw: String?): ScreenOffDetachMode =
            entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) } ?: INSTANT
    }
}

class MemoPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var vaultPath: String
        get() = prefs.getString(KEY_VAULT_PATH, DEFAULT_VAULT_PATH) ?: DEFAULT_VAULT_PATH
        set(value) {
            prefs.edit().putString(KEY_VAULT_PATH, value.trim().ifEmpty { DEFAULT_VAULT_PATH }).apply()
        }

    var subfolder: String
        get() = prefs.getString(KEY_SUBFOLDER, DEFAULT_SUBFOLDER) ?: DEFAULT_SUBFOLDER
        set(value) {
            prefs.edit().putString(KEY_SUBFOLDER, value.trim().trim('/')).apply()
        }

    var safTreeUri: String?
        get() = prefs.getString(KEY_SAF_TREE_URI, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_SAF_TREE_URI, value).apply()
        }

    var exportFormat: ExportFormat
        get() = ExportFormat.fromPref(prefs.getString(KEY_EXPORT_FORMAT, ExportFormat.SVG_MARKDOWN.prefValue))
        set(value) {
            prefs.edit().putString(KEY_EXPORT_FORMAT, value.prefValue).apply()
        }

    /** Default OFF = stylus-only for 100% palm rejection. */
    var allowFingerDrawing: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_FINGER, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ALLOW_FINGER, value).apply()
        }

    /** Default ON = auto-save and close when S Pen is reinserted. */
    var autoSaveOnPenInsert: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SAVE_ON_INSERT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_SAVE_ON_INSERT, value).apply()
        }

    /** Text Mode font size preset: "S", "M" (default), or "L". */
    var textFontSizePreset: String
        get() = prefs.getString(KEY_TEXT_FONT_SIZE, "M") ?: "M"
        set(value) {
            prefs.edit().putString(KEY_TEXT_FONT_SIZE, value).apply()
        }

    /** Eraser radius preset: "S", "M" (default), or "L". */
    var eraserSizePreset: String
        get() = prefs.getString(KEY_ERASER_SIZE_PRESET, "M") ?: "M"
        set(value) {
            prefs.edit().putString(KEY_ERASER_SIZE_PRESET, value).apply()
        }

    /**
     * Default ON = open Quick Memo when S Pen is detached while screen is ON.
     * Turn OFF to connect the BLE remote quietly without interrupting the current app.
     */
    var openMemoOnDetachScreenOn: Boolean
        get() = resolveOpenMemoOnDetachScreenOn(
            explicitValue = if (prefs.contains(KEY_OPEN_MEMO_ON_DETACH_SCREEN_ON)) {
                prefs.getBoolean(KEY_OPEN_MEMO_ON_DETACH_SCREEN_ON, true)
            } else {
                null
            },
            legacyOpenMemo = if (prefs.contains(KEY_OPEN_MEMO_ON_PEN_DETACH)) {
                prefs.getBoolean(KEY_OPEN_MEMO_ON_PEN_DETACH, true)
            } else {
                null
            }
        )
        set(value) {
            val currentScreenOff = screenOffDetachMode
            val (legacyWake, legacyOpen) = computeLegacyDetachFlags(value, currentScreenOff)
            prefs.edit()
                .putBoolean(KEY_OPEN_MEMO_ON_DETACH_SCREEN_ON, value)
                .putString(KEY_SCREEN_OFF_DETACH_MODE, currentScreenOff.prefValue)
                .putBoolean(KEY_WAKE_SCREEN_ON_PEN_DETACH, legacyWake)
                .putBoolean(KEY_OPEN_MEMO_ON_PEN_DETACH, legacyOpen)
                .apply()
        }

    /**
     * Behavior when pulling out the S Pen while the screen is OFF:
     * - [ScreenOffDetachMode.INSTANT] ("instant", default): wake display & open ink canvas immediately.
     * - [ScreenOffDetachMode.TAP_SCREEN] ("tap_screen"): keep screen off; hold pen button & tap black screen once.
     * - [ScreenOffDetachMode.OFF] ("off"): keep screen off (BLE remote only).
     */
    var screenOffDetachMode: ScreenOffDetachMode
        get() = resolveScreenOffDetachMode(
            explicitRaw = if (prefs.contains(KEY_SCREEN_OFF_DETACH_MODE)) {
                prefs.getString(KEY_SCREEN_OFF_DETACH_MODE, ScreenOffDetachMode.INSTANT.prefValue)
            } else {
                null
            },
            legacyWakeScreen = if (prefs.contains(KEY_WAKE_SCREEN_ON_PEN_DETACH)) {
                prefs.getBoolean(KEY_WAKE_SCREEN_ON_PEN_DETACH, true)
            } else {
                null
            },
            legacyOpenMemo = if (prefs.contains(KEY_OPEN_MEMO_ON_PEN_DETACH)) {
                prefs.getBoolean(KEY_OPEN_MEMO_ON_PEN_DETACH, true)
            } else {
                null
            }
        )
        set(value) {
            val currentScreenOn = openMemoOnDetachScreenOn
            val (legacyWake, legacyOpen) = computeLegacyDetachFlags(currentScreenOn, value)
            prefs.edit()
                .putString(KEY_SCREEN_OFF_DETACH_MODE, value.prefValue)
                .putBoolean(KEY_OPEN_MEMO_ON_DETACH_SCREEN_ON, currentScreenOn)
                .putBoolean(KEY_WAKE_SCREEN_ON_PEN_DETACH, legacyWake)
                .putBoolean(KEY_OPEN_MEMO_ON_PEN_DETACH, legacyOpen)
                .apply()
        }

    /** Legacy mirror (`screen_off_detach_mode != "off"`), preserved for backward compatibility. */
    var wakeScreenOnPenDetach: Boolean
        get() = screenOffDetachMode != ScreenOffDetachMode.OFF
        set(value) {
            screenOffDetachMode = if (value) ScreenOffDetachMode.INSTANT else ScreenOffDetachMode.OFF
        }

    /** Legacy mirror, preserved for backward compatibility. */
    var openMemoOnPenDetach: Boolean
        get() = openMemoOnDetachScreenOn || screenOffDetachMode != ScreenOffDetachMode.OFF
        set(value) {
            openMemoOnDetachScreenOn = value
        }

    /** Default ON = connect to S Pen BLE remote while undocked (0% drain when docked). */
    var spenRemoteEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPEN_REMOTE_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SPEN_REMOTE_ENABLED, value).apply()
        }

    /** Default ON = enable Air Actions (swipes & circles) in addition to 1x/2x/3x/long button presses. */
    var spenAirGesturesEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPEN_AIR_GESTURES_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SPEN_AIR_GESTURES_ENABLED, value).apply()
        }

    /**
     * Screen-off BLE disconnect timeout in minutes while S Pen remains undocked.
     * Default = `25` min. `0` = Always On (never disconnect while undocked; still disconnects immediately on dock).
     */
    var bleScreenOffTimeoutMin: Int
        get() = normalizeBleScreenOffTimeoutMin(
            prefs.getInt(KEY_BLE_SCREEN_OFF_TIMEOUT_MIN, DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN)
        )
        set(value) {
            prefs.edit()
                .putInt(KEY_BLE_SCREEN_OFF_TIMEOUT_MIN, normalizeBleScreenOffTimeoutMin(value))
                .apply()
        }

    /** Last known valid S Pen BLE MAC address (cached fallback when intent extra isn't provided). */
    var cachedSpenMac: String?
        get() = prefs.getString(KEY_CACHED_SPEN_MAC, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_CACHED_SPEN_MAC, value).apply()
        }

    fun getActionForGesture(gesture: SpenGesture): SpenAction {
        val defaultAction = SpenAction.defaultFor(gesture)
        val raw = prefs.getString(KEY_ACTION_PREFIX + gesture.prefKeySuffix, defaultAction.prefValue)
        return SpenAction.fromPref(raw, defaultAction)
    }

    fun setActionForGesture(gesture: SpenGesture, action: SpenAction) {
        prefs.edit().putString(KEY_ACTION_PREFIX + gesture.prefKeySuffix, action.prefValue).apply()
    }

    fun resolvedTargetDirPath(): String {
        val base = vaultPath.trimEnd('/')
        val sub = subfolder.trim('/')
        return if (sub.isEmpty()) base else "$base/$sub"
    }

    companion object {
        private const val PREFS_NAME = "spen_memo_prefs"
        private const val KEY_VAULT_PATH = "vault_path"
        private const val KEY_SUBFOLDER = "subfolder"
        private const val KEY_SAF_TREE_URI = "saf_tree_uri"
        private const val KEY_EXPORT_FORMAT = "export_format"
        private const val KEY_ALLOW_FINGER = "allow_finger_drawing"
        private const val KEY_AUTO_SAVE_ON_INSERT = "auto_save_on_pen_insert"
        private const val KEY_TEXT_FONT_SIZE = "text_font_size"
        const val KEY_ERASER_SIZE_PRESET = "eraser_size_preset"
        const val KEY_WAKE_SCREEN_ON_PEN_DETACH = "wake_screen_on_pen_detach"
        const val KEY_OPEN_MEMO_ON_PEN_DETACH = "open_memo_on_pen_detach"
        const val KEY_OPEN_MEMO_ON_DETACH_SCREEN_ON = "open_memo_on_detach_screen_on"
        const val KEY_SCREEN_OFF_DETACH_MODE = "screen_off_detach_mode"
        const val KEY_SPEN_REMOTE_ENABLED = "spen_remote_enabled"
        const val KEY_SPEN_AIR_GESTURES_ENABLED = "spen_air_gestures_enabled"
        const val KEY_BLE_SCREEN_OFF_TIMEOUT_MIN = "ble_screen_off_timeout_min"
        private const val KEY_CACHED_SPEN_MAC = "spen_cached_mac"
        private const val KEY_ACTION_PREFIX = "spen_action_"

        const val DEFAULT_VAULT_PATH = "/storage/emulated/0/Documents/Obsidian"
        const val DEFAULT_SUBFOLDER = "SPen_Inbox"

        const val DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN = 25
        const val BLE_TIMEOUT_ALWAYS_ON = 0
        val BLE_TIMEOUT_PRESETS = intArrayOf(5, 15, 25, 60, BLE_TIMEOUT_ALWAYS_ON)

        fun normalizeBleScreenOffTimeoutMin(raw: Int): Int = when {
            raw == BLE_TIMEOUT_ALWAYS_ON -> BLE_TIMEOUT_ALWAYS_ON
            raw > 0 -> raw
            else -> DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN
        }

        fun formatBleTimeoutShort(minutes: Int): String = when (normalizeBleScreenOffTimeoutMin(minutes)) {
            BLE_TIMEOUT_ALWAYS_ON -> "Always On"
            DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN -> "25 min (Default)"
            else -> "${normalizeBleScreenOffTimeoutMin(minutes)} min"
        }

        fun formatBleTimeoutPickerLabel(minutes: Int): String = when (normalizeBleScreenOffTimeoutMin(minutes)) {
            BLE_TIMEOUT_ALWAYS_ON -> "Always On (Never disconnect while out)"
            DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN -> "25 min (Default)"
            else -> "${normalizeBleScreenOffTimeoutMin(minutes)} min"
        }

        fun resolveOpenMemoOnDetachScreenOn(
            explicitValue: Boolean?,
            legacyOpenMemo: Boolean?
        ): Boolean = explicitValue ?: legacyOpenMemo ?: true

        fun resolveScreenOffDetachMode(
            explicitRaw: String?,
            legacyWakeScreen: Boolean?,
            legacyOpenMemo: Boolean?
        ): ScreenOffDetachMode {
            if (explicitRaw != null) {
                return ScreenOffDetachMode.fromPref(explicitRaw)
            }
            return if (legacyWakeScreen == false || legacyOpenMemo == false) {
                ScreenOffDetachMode.OFF
            } else {
                ScreenOffDetachMode.INSTANT
            }
        }

        fun computeLegacyDetachFlags(
            openOnScreenOn: Boolean,
            screenOffMode: ScreenOffDetachMode
        ): Pair<Boolean, Boolean> {
            val wakeScreen = screenOffMode != ScreenOffDetachMode.OFF
            val openAny = openOnScreenOn || wakeScreen
            return wakeScreen to openAny
        }
    }
}
