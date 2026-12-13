package com.akram.spenmemo.spen

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import com.akram.spenmemo.MemoActivity

/**
 * Dispatches recognized [SpenGesture] actions cleanly with zero runtime `su` calls
 * and zero AccessibilityService dependencies.
 */
object SpenActionDispatcher {

    private val ALLOWED_SYSKEY_TOKENS = setOf(
        "BACK",
        "HOME",
        "RECENTS",
        "CAMERA_SHUTTER",
        "SCREENSHOT"
    )

    fun dispatch(context: Context, action: SpenAction, gesture: SpenGesture) {
        if (action == SpenAction.NONE) return
        val appContext = context.applicationContext
        Log.i(SpenGattConstants.LOG_TAG_BLE, "Dispatching $gesture -> ${action.prefValue}")

        when (action) {
            SpenAction.NONE -> Unit

            SpenAction.PLAY_PAUSE ->
                dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)

            SpenAction.MEDIA_NEXT ->
                dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_NEXT)

            SpenAction.MEDIA_PREVIOUS ->
                dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_PREVIOUS)

            SpenAction.VOLUME_UP ->
                adjustMusicVolume(appContext, AudioManager.ADJUST_RAISE)

            SpenAction.VOLUME_DOWN ->
                adjustMusicVolume(appContext, AudioManager.ADJUST_LOWER)

            SpenAction.OPEN_MEMO ->
                openQuickMemo(appContext)

            SpenAction.LAUNCH_CAMERA ->
                launchCamera(appContext)

            SpenAction.BACK,
            SpenAction.HOME,
            SpenAction.RECENTS,
            SpenAction.CAMERA_SHUTTER,
            SpenAction.SCREENSHOT -> {
                val token = action.sysKeyToken
                if (token != null && token in ALLOWED_SYSKEY_TOKENS) {
                    dispatchWhitelistedSystemKey(appContext, token)
                }
            }
        }
    }

    private fun dispatchMediaKey(context: Context, keyCode: Int) {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return
        val now = SystemClock.uptimeMillis()
        try {
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        } catch (e: Exception) {
            Log.w(SpenGattConstants.LOG_TAG_BLE, "dispatchMediaKeyEvent($keyCode) failed: ${e.message}")
        }
    }

    private fun adjustMusicVolume(context: Context, direction: Int) {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return
        try {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                direction,
                AudioManager.FLAG_SHOW_UI
            )
        } catch (e: Exception) {
            Log.w(SpenGattConstants.LOG_TAG_BLE, "adjustStreamVolume($direction) failed: ${e.message}")
        }
    }

    private fun openQuickMemo(context: Context) {
        val intent = Intent(Intent.ACTION_CREATE_NOTE).apply {
            setClass(context, MemoActivity::class.java)
            putExtra(Intent.EXTRA_USE_STYLUS_MODE, true)
            putExtra(MemoActivity.EXTRA_FROM_SPEN_DETACH, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(SpenGattConstants.LOG_TAG_BLE, "openQuickMemo failed: ${e.message}")
        }
    }

    private fun launchCamera(context: Context) {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val primaryAction = if (keyguard?.isKeyguardLocked == true) {
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE
        } else {
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
        }
        val intent = Intent(primaryAction).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            // Fallback to standard camera action if secure camera intent isn't resolved.
            if (primaryAction != MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA) {
                try {
                    context.startActivity(
                        Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (e2: Exception) {
                    Log.w(SpenGattConstants.LOG_TAG_BLE, "launchCamera fallback failed: ${e2.message}")
                }
            } else {
                Log.w(SpenGattConstants.LOG_TAG_BLE, "launchCamera failed: ${e.message}")
            }
        }
    }

    /**
     * Signals the UID-authenticated KSU `spen-watch.sh` daemon for strictly whitelisted system keys
     * (`BACK`, `HOME`, `RECENTS`, `CAMERA_SHUTTER`, `SCREENSHOT`) without root shell spawns.
     */
    private fun dispatchWhitelistedSystemKey(context: Context, token: String) {
        // Primary UID-authenticated channel watched by KSU `logcat -b main --uid=$APP_UID -s SpenMemoAction:I`
        Log.i(SpenGattConstants.LOG_TAG_ACTION, "SYSKEY:$token")

        // Secondary explicit package-local broadcast for diagnostics/extensions
        try {
            val intent = Intent(SpenGattConstants.ACTION_SYSTEM_KEY).apply {
                setPackage(context.packageName)
                putExtra(SpenGattConstants.EXTRA_KEY_TOKEN, token)
            }
            context.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w(SpenGattConstants.LOG_TAG_BLE, "ACTION_SYSTEM_KEY broadcast warning: ${e.message}")
        }
    }
}
