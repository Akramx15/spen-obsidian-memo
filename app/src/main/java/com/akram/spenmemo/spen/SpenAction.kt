package com.akram.spenmemo.spen

/**
 * Actions assignable to S Pen button clicks and air gestures.
 *
 * - Media & Volume actions dispatch natively via `AudioManager` (zero root, zero AccessibilityService).
 * - `OPEN_MEMO` and `LAUNCH_CAMERA` launch standard Android intents.
 * - System key actions emit a strictly whitelisted `SYSKEY:<TOKEN>` marker consumed by the
 *   UID-authenticated KSU bridge (`spen-watch.sh`), with zero runtime `su` calls.
 */
enum class SpenAction(
    val prefValue: String,
    val label: String,
    val sysKeyToken: String? = null
) {
    NONE("NONE", "None"),
    PLAY_PAUSE("PLAY_PAUSE", "Play / Pause"),
    MEDIA_NEXT("MEDIA_NEXT", "Next Track"),
    MEDIA_PREVIOUS("MEDIA_PREVIOUS", "Previous Track"),
    VOLUME_UP("VOLUME_UP", "Volume Up"),
    VOLUME_DOWN("VOLUME_DOWN", "Volume Down"),
    OPEN_MEMO("OPEN_MEMO", "Open Quick Memo"),
    LAUNCH_CAMERA("LAUNCH_CAMERA", "Launch Camera"),
    BACK("BACK", "Back", "BACK"),
    HOME("HOME", "Home", "HOME"),
    RECENTS("RECENTS", "Recents", "RECENTS"),
    CAMERA_SHUTTER("CAMERA_SHUTTER", "Camera Shutter", "CAMERA_SHUTTER"),
    SCREENSHOT("SCREENSHOT", "Screenshot", "SCREENSHOT");

    /** True for volume step actions that support continuous hold-to-ramp on vertical flicks. */
    val isContinuousVolumeAction: Boolean
        get() = this == VOLUME_UP || this == VOLUME_DOWN

    companion object {
        fun fromPref(value: String?, fallback: SpenAction): SpenAction =
            entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: fallback

        fun defaultFor(gesture: SpenGesture): SpenAction = when (gesture) {
            SpenGesture.SINGLE_CLICK -> PLAY_PAUSE
            SpenGesture.DOUBLE_CLICK -> MEDIA_NEXT
            SpenGesture.TRIPLE_CLICK -> MEDIA_PREVIOUS
            SpenGesture.LONG_PRESS -> OPEN_MEMO
            SpenGesture.SWIPE_UP -> VOLUME_UP
            SpenGesture.SWIPE_DOWN -> VOLUME_DOWN
            SpenGesture.SWIPE_LEFT -> MEDIA_PREVIOUS
            SpenGesture.SWIPE_RIGHT -> MEDIA_NEXT
            SpenGesture.CIRCLE_CW -> NONE
            SpenGesture.CIRCLE_CCW -> NONE
        }

        /**
         * Curated choices shown in Settings pickers for each gesture category.
         */
        fun optionsFor(gesture: SpenGesture): List<SpenAction> = when (gesture) {
            SpenGesture.SINGLE_CLICK,
            SpenGesture.DOUBLE_CLICK,
            SpenGesture.TRIPLE_CLICK -> listOf(
                PLAY_PAUSE,
                MEDIA_NEXT,
                MEDIA_PREVIOUS,
                VOLUME_UP,
                VOLUME_DOWN,
                CAMERA_SHUTTER,
                OPEN_MEMO,
                LAUNCH_CAMERA,
                BACK,
                HOME,
                RECENTS,
                SCREENSHOT,
                NONE
            )

            SpenGesture.LONG_PRESS -> listOf(
                OPEN_MEMO,
                LAUNCH_CAMERA,
                PLAY_PAUSE,
                CAMERA_SHUTTER,
                SCREENSHOT,
                HOME,
                NONE
            )

            SpenGesture.SWIPE_UP,
            SpenGesture.SWIPE_DOWN -> listOf(
                VOLUME_UP,
                VOLUME_DOWN,
                PLAY_PAUSE,
                MEDIA_NEXT,
                MEDIA_PREVIOUS,
                HOME,
                RECENTS,
                SCREENSHOT,
                NONE
            )

            SpenGesture.SWIPE_LEFT,
            SpenGesture.SWIPE_RIGHT -> listOf(
                MEDIA_PREVIOUS,
                MEDIA_NEXT,
                BACK,
                RECENTS,
                VOLUME_UP,
                VOLUME_DOWN,
                NONE
            )

            SpenGesture.CIRCLE_CW,
            SpenGesture.CIRCLE_CCW -> listOf(
                NONE,
                LAUNCH_CAMERA,
                CAMERA_SHUTTER,
                SCREENSHOT,
                OPEN_MEMO,
                PLAY_PAUSE,
                HOME
            )
        }
    }
}
