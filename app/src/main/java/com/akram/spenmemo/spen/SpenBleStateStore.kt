package com.akram.spenmemo.spen

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Thread-safe in-process live state holder for the S Pen BLE controller so
 * `SettingsActivity` can display real-time status & battery percentage without binding.
 */
object SpenBleStateStore {

    enum class Status {
        DOCKED,
        CONNECTING,
        CONFIGURING,
        CONNECTED,
        SLEEPING_IDLE,
        DISABLED,
        PERMISSION_REQUIRED,
        BLUETOOTH_OFF,
        UNAVAILABLE
    }

    data class Snapshot(
        val status: Status = Status.DOCKED,
        val batteryPercent: Int? = null,
        val firmwareVersion: String? = null,
        val macAddress: String? = null,
        val isCharging: Boolean? = null,
        val detail: String = "Docked (Power Saving)"
    ) {
        fun formatPillText(): String = when (status) {
            Status.CONNECTED -> {
                val batt = batteryPercent?.let { " • $it%" } ?: ""
                val fw = firmwareVersion?.takeIf { it.isNotBlank() }?.let { " (FW $it)" } ?: ""
                "Connected$batt$fw"
            }

            Status.CONNECTING -> "Connecting…"
            Status.CONFIGURING -> "Configuring S Pen…"
            Status.DOCKED -> {
                val batt = batteryPercent?.let { " • Last $it%" } ?: ""
                "Docked (Power Saving)$batt"
            }

            Status.SLEEPING_IDLE -> "Idle Standby (Disconnected)"
            Status.DISABLED -> "S Pen Remote Disabled"
            Status.PERMISSION_REQUIRED -> "Bluetooth Permission Needed"
            Status.BLUETOOTH_OFF -> "Bluetooth is Off"
            Status.UNAVAILABLE -> detail.ifBlank { "S Pen Not Found" }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Snapshot) -> Unit>()

    @Volatile
    var current: Snapshot = Snapshot()
        private set

    fun update(transform: (Snapshot) -> Snapshot) {
        val next = transform(current)
        current = next
        mainHandler.post {
            for (listener in listeners) {
                listener(next)
            }
        }
    }

    fun addListener(listener: (Snapshot) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun removeListener(listener: (Snapshot) -> Unit) {
        listeners.remove(listener)
    }
}
