package com.akram.spenmemo

import android.content.Context
import android.content.SharedPreferences
import com.akram.spenmemo.spen.SpenAction
import com.akram.spenmemo.spen.SpenGesture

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

    /** Default ON = wake display and open ink canvas when S Pen is detached while screen is off. */
    var wakeScreenOnPenDetach: Boolean
        get() = prefs.getBoolean(KEY_WAKE_SCREEN_ON_PEN_DETACH, true)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_SCREEN_ON_PEN_DETACH, value).apply()
        }

    /** Default ON = open Quick Memo canvas when S Pen is pulled out; OFF = pull out as media remote only. */
    var openMemoOnPenDetach: Boolean
        get() = prefs.getBoolean(KEY_OPEN_MEMO_ON_PEN_DETACH, true)
        set(value) {
            prefs.edit().putBoolean(KEY_OPEN_MEMO_ON_PEN_DETACH, value).apply()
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
        const val KEY_SPEN_REMOTE_ENABLED = "spen_remote_enabled"
        const val KEY_SPEN_AIR_GESTURES_ENABLED = "spen_air_gestures_enabled"
        private const val KEY_CACHED_SPEN_MAC = "spen_cached_mac"
        private const val KEY_ACTION_PREFIX = "spen_action_"

        const val DEFAULT_VAULT_PATH = "/storage/emulated/0/Documents/Obsidian"
        const val DEFAULT_SUBFOLDER = "SPen_Inbox"
    }
}
