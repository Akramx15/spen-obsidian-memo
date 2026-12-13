package com.akram.spenmemo.spen

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import java.util.UUID

/**
 * Zero-drain, race-safe Samsung S Pen BLE GATT client.
 *
 * Fixes all known S Pen BLE reliability & battery bugs:
 * 1. Strict `if (gatt !== activeGatt) return` identity guard kills stale duplicate GATT callbacks (D015).
 * 2. Serialized [GattOpQueue] with a 3-second watchdog timeout so a dropped callback can never wedge setup.
 * 3. Full Samsung One UI GATT setup sequence including `MODE = 0xFC` (`CONNECTION_INTERVAL_AUTO`)
 *    and `MODE = 0x11` (`STANDBY`) for minimum BLE radio duty cycle while undocked.
 * 4. Capped exponential backoff reconnect (`1s, 2s, 4s, 8s`, max 4 attempts) on fresh `BluetoothGatt`
 *    instances only while undocked & enabled — never an infinite 2s reconnect storm!
 * 5. Zero runtime `su` calls; guarded against missing `BLUETOOTH_CONNECT` permission.
 */
class SpenGattClient(
    private val context: Context,
    private val shouldReconnect: () -> Boolean,
    private val listener: Listener
) {
    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONFIGURING,
        CONNECTED
    }

    interface Listener {
        fun onStateChanged(state: ConnectionState, detail: String)
        fun onBatteryUpdated(percent: Int)
        fun onFirmwareUpdated(version: String)
        fun onChargeStatusUpdated(charging: Boolean)
        fun onPacketsReceived(packets: List<SpenPacket>, rawHex: String)
        fun onReconnectExhausted(reason: String)
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val opQueue = GattOpQueue(handler, OP_WATCHDOG_TIMEOUT_MS)

    @Volatile
    private var activeGatt: BluetoothGatt? = null
    private var targetDevice: BluetoothDevice? = null
    @Volatile
    private var closed = true
    private var reconnectAttempt = 0
    private var pendingReconnectRunnable: Runnable? = null
    private var pendingSetupRunnable: Runnable? = null

    private var lastBatteryPercent: Int? = null
    private var lastFirmwareVersion: String? = null

    val isConnectedOrConnecting: Boolean
        get() = !closed && activeGatt != null

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        if (!hasBluetoothConnectPermission()) {
            Log.w(TAG, "connect aborted: BLUETOOTH_CONNECT permission missing")
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Bluetooth permission required")
            return
        }

        // Tear down any previous GATT client cleanly before opening a fresh one.
        closeInternal(notifyDisconnected = false)

        closed = false
        targetDevice = device
        reconnectAttempt = 0
        connectFreshGatt(device)
    }

    fun disconnectAndClose() {
        closeInternal(notifyDisconnected = true)
    }

    @SuppressLint("MissingPermission")
    private fun connectFreshGatt(device: BluetoothDevice) {
        if (closed) return
        if (!hasBluetoothConnectPermission()) {
            Log.w(TAG, "connectFreshGatt aborted: BLUETOOTH_CONNECT permission missing")
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Bluetooth permission required")
            return
        }

        cancelScheduledWork()
        opQueue.clear()
        safeCloseGatt(activeGatt)
        activeGatt = null

        Log.i(TAG, "Connecting fresh GATT to ${device.address} (attempt=${reconnectAttempt + 1}/${MAX_RECONNECT_ATTEMPTS + 1})")
        listener.onStateChanged(ConnectionState.CONNECTING, "Connecting to ${device.address}")

        activeGatt = try {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException on connectGatt", e)
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Permission denied")
            null
        } catch (e: Exception) {
            Log.e(TAG, "Exception on connectGatt: ${e.message}", e)
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Connect failed")
            null
        }
    }

    private fun closeInternal(notifyDisconnected: Boolean) {
        closed = true
        cancelScheduledWork()
        opQueue.clear()
        val gattToClose = activeGatt
        activeGatt = null
        targetDevice = null
        safeCloseGatt(gattToClose)
        if (notifyDisconnected) {
            Log.i(TAG, "GATT disconnected and closed cleanly")
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Disconnected")
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeCloseGatt(gatt: BluetoothGatt?) {
        if (gatt == null) return
        try {
            if (hasBluetoothConnectPermission()) {
                gatt.disconnect()
                gatt.close()
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException closing GATT: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Error closing GATT: ${e.message}")
        }
    }

    private fun cancelScheduledWork() {
        pendingReconnectRunnable?.let(handler::removeCallbacks)
        pendingReconnectRunnable = null
        pendingSetupRunnable?.let(handler::removeCallbacks)
        pendingSetupRunnable = null
    }

    private fun hasBluetoothConnectPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (gatt !== activeGatt || closed) return@post
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> onConnected(gatt, status)
                    BluetoothProfile.STATE_DISCONNECTED -> onDisconnected(gatt, status)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                if (gatt !== activeGatt || closed) return@post
                onServicesReady(gatt, status)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            handler.post {
                if (gatt !== activeGatt || closed) return@post
                val name = "CCCD ${descriptor.characteristic.uuid.shortHex()}"
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "GATT op failed: $name status=$status")
                }
                opQueue.completeCurrent()
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            handler.post {
                if (gatt !== activeGatt || closed) return@post
                val name = "WRITE ${characteristic.uuid.shortHex()}"
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "GATT op failed: $name status=$status")
                }
                opQueue.completeCurrent()
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            val copy = value.copyOf()
            handler.post {
                if (gatt !== activeGatt || closed) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    handleCharacteristicRead(characteristic.uuid, copy)
                } else {
                    Log.w(TAG, "GATT op failed: READ ${characteristic.uuid.shortHex()} status=$status")
                }
                opQueue.completeCurrent()
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val copy = value.copyOf()
            handler.post {
                if (gatt !== activeGatt || closed) return@post
                handleNotification(characteristic.uuid, copy)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun onConnected(gatt: BluetoothGatt, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "STATE_CONNECTED with non-zero status=$status; treating as disconnect")
            onDisconnected(gatt, status)
            return
        }
        Log.i(TAG, "GATT connected (status=$status), discovering services...")
        listener.onStateChanged(ConnectionState.CONFIGURING, "Discovering services")
        opQueue.clear()
        if (!hasBluetoothConnectPermission()) {
            disconnectAndClose()
            return
        }
        val started = try {
            gatt.discoverServices()
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException on discoverServices", e)
            false
        }
        if (!started) {
            Log.w(TAG, "discoverServices() returned false; scheduling reconnect")
            onDisconnected(gatt, BluetoothGatt.GATT_FAILURE)
        }
    }

    @SuppressLint("MissingPermission")
    private fun onServicesReady(gatt: BluetoothGatt, status: Int) {
        val spenService = gatt.getService(SpenGattConstants.SERVICE_UUID)
        if (status != BluetoothGatt.GATT_SUCCESS || spenService == null) {
            Log.w(TAG, "S Pen service 0xFD6C missing (status=$status)")
            onDisconnected(gatt, status)
            return
        }

        if (!hasBluetoothConnectPermission()) {
            disconnectAndClose()
            return
        }

        val bondState = try {
            gatt.device.bondState
        } catch (_: SecurityException) {
            BluetoothDevice.BOND_NONE
        }

        if (bondState != BluetoothDevice.BOND_BONDED) {
            Log.w(TAG, "S Pen ${gatt.device.address} not bonded (bondState=$bondState); aborting setup without retry storm")
            closeInternal(notifyDisconnected = false)
            listener.onStateChanged(ConnectionState.DISCONNECTED, "S Pen not paired in Bluetooth")
            listener.onReconnectExhausted("Not bonded")
            return
        }

        Log.i(TAG, "Service 0xFD6C ready & BOND_BONDED; waiting ${SETUP_SETTLE_DELAY_MS}ms before One UI setup sequence")
        pendingSetupRunnable?.let(handler::removeCallbacks)
        val setupTask = Runnable {
            pendingSetupRunnable = null
            if (gatt !== activeGatt || closed) return@Runnable
            runOneUiSetupSequence(gatt)
        }
        pendingSetupRunnable = setupTask
        handler.postDelayed(setupTask, SETUP_SETTLE_DELAY_MS)
    }

    private fun runOneUiSetupSequence(gatt: BluetoothGatt) {
        Log.i(TAG, "Running Samsung One UI GATT setup sequence...")
        listener.onStateChanged(ConnectionState.CONFIGURING, "Configuring S Pen low-power mode")
        opQueue.clear()

        // Exact One UI setup sequence:
        // 1. Enable BATTERY_LEVEL notifications
        opQueue.enqueue("CCCD BATTERY_LEVEL") {
            if (gatt !== activeGatt || closed) return@enqueue false
            enableNotifications(gatt, SpenGattConstants.CHAR_BATTERY_LEVEL)
        }
        // 2. Enable BUTTON_EVENT notifications
        opQueue.enqueue("CCCD BUTTON_EVENT") {
            if (gatt !== activeGatt || closed) return@enqueue false
            enableNotifications(gatt, SpenGattConstants.CHAR_BUTTON_EVENT)
        }
        // 3. Read FIRMWARE_VERSION
        opQueue.enqueue("READ FIRMWARE_VERSION") {
            if (gatt !== activeGatt || closed) return@enqueue false
            readCharacteristic(gatt, SpenGattConstants.CHAR_FIRMWARE_VERSION)
        }
        // 4. Read BATTERY_LEVEL
        opQueue.enqueue("READ BATTERY_LEVEL") {
            if (gatt !== activeGatt || closed) return@enqueue false
            readCharacteristic(gatt, SpenGattConstants.CHAR_BATTERY_LEVEL)
        }
        // 5. Write 0xFC (CONNECTION_INTERVAL_AUTO / low-power scaling) to MODE
        opQueue.enqueue("WRITE MODE 0xFC") {
            if (gatt !== activeGatt || closed) return@enqueue false
            Log.i(TAG, "Writing MODE = 0xFC (CONNECTION_INTERVAL_AUTO)")
            writeMode(gatt, SpenGattConstants.MODE_CONNECTION_INTERVAL_AUTO)
        }
        // 6. Enable CHARGE_STATUS notifications
        opQueue.enqueue("CCCD CHARGE_STATUS") {
            if (gatt !== activeGatt || closed) return@enqueue false
            enableNotifications(gatt, SpenGattConstants.CHAR_CHARGE_STATUS)
        }
        // 7. Write 0x11 (STANDBY) to MODE
        opQueue.enqueue("WRITE MODE 0x11") {
            if (gatt !== activeGatt || closed) return@enqueue false
            Log.i(TAG, "Writing MODE = 0x11 (STANDBY)")
            writeMode(gatt, SpenGattConstants.MODE_STANDBY)
        }
        // 8. Finalize connected state
        opQueue.enqueue("SETUP_COMPLETE") {
            if (gatt !== activeGatt || closed) return@enqueue false
            reconnectAttempt = 0
            val fw = lastFirmwareVersion ?: "?"
            val batt = lastBatteryPercent?.let { "$it%" } ?: "?"
            Log.i(TAG, "S Pen ready (MODE 0xFC + 0x11 STANDBY active, fw=$fw, battery=$batt)")
            listener.onStateChanged(ConnectionState.CONNECTED, "Connected")
            false
        }
    }

    private fun onDisconnected(gatt: BluetoothGatt, status: Int) {
        cancelScheduledWork()
        opQueue.clear()
        // Always close dead BluetoothGatt; never reuse stale GATT instance!
        activeGatt = null
        safeCloseGatt(gatt)

        if (closed) {
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Disconnected")
            return
        }

        if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION) {
            Log.w(TAG, "Disconnected with GATT_INSUFFICIENT_AUTHENTICATION (bond lost); halting retries")
            closed = true
            listener.onStateChanged(ConnectionState.DISCONNECTED, "S Pen pairing lost")
            listener.onReconnectExhausted("Bond lost (status=$status)")
            return
        }

        val device = targetDevice
        if (device == null || !shouldReconnect()) {
            Log.i(TAG, "Disconnected (status=$status); reconnect suppressed (docked/disabled)")
            closed = true
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Disconnected")
            return
        }

        if (reconnectAttempt >= BACKOFF_DELAYS_MS.size) {
            Log.w(TAG, "Disconnected (status=$status); capped reconnect attempts ($MAX_RECONNECT_ATTEMPTS) exhausted")
            closed = true
            listener.onStateChanged(ConnectionState.DISCONNECTED, "Pen unreachable")
            listener.onReconnectExhausted("Max backoff retries reached (status=$status)")
            return
        }

        val delayMs = BACKOFF_DELAYS_MS[reconnectAttempt]
        reconnectAttempt += 1
        Log.i(TAG, "Disconnected (status=$status); retry #$reconnectAttempt/$MAX_RECONNECT_ATTEMPTS in ${delayMs}ms")
        listener.onStateChanged(ConnectionState.CONNECTING, "Reconnecting ($reconnectAttempt/$MAX_RECONNECT_ATTEMPTS)")

        val retryTask = Runnable {
            pendingReconnectRunnable = null
            if (closed || !shouldReconnect()) {
                Log.i(TAG, "Cancelled scheduled reconnect (docked/disabled)")
                return@Runnable
            }
            connectFreshGatt(device)
        }
        pendingReconnectRunnable = retryTask
        handler.postDelayed(retryTask, delayMs)
    }

    private fun handleCharacteristicRead(uuid: UUID, value: ByteArray) {
        when (uuid) {
            SpenGattConstants.CHAR_BATTERY_LEVEL -> {
                val percent = value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                if (percent in 0..100) {
                    lastBatteryPercent = percent
                    Log.i(TAG, "Battery level: $percent%")
                    listener.onBatteryUpdated(percent)
                }
            }

            SpenGattConstants.CHAR_FIRMWARE_VERSION -> {
                val fw = SpenPacketDecoder.decodeFirmwareVersion(value)
                lastFirmwareVersion = fw
                Log.i(TAG, "Firmware version: $fw")
                listener.onFirmwareUpdated(fw)
            }
        }
    }

    private fun handleNotification(uuid: UUID, value: ByteArray) {
        when (uuid) {
            SpenGattConstants.CHAR_BUTTON_EVENT -> {
                val packets = SpenPacketDecoder.decode(value)
                if (packets.isNotEmpty()) {
                    listener.onPacketsReceived(packets, value.toHexString())
                }
            }

            SpenGattConstants.CHAR_BATTERY_LEVEL -> {
                val percent = value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                if (percent in 0..100) {
                    lastBatteryPercent = percent
                    Log.i(TAG, "Battery notify: $percent%")
                    listener.onBatteryUpdated(percent)
                }
            }

            SpenGattConstants.CHAR_CHARGE_STATUS -> {
                val charging = value.firstOrNull()?.toInt() == 1
                Log.i(TAG, "Charge status notify: charging=$charging")
                listener.onChargeStatusUpdated(charging)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(gatt: BluetoothGatt, charUuid: UUID): Boolean {
        if (!hasBluetoothConnectPermission()) return false
        val characteristic = gatt.getService(SpenGattConstants.SERVICE_UUID)
            ?.getCharacteristic(charUuid)
            ?: run {
                Log.w(TAG, "Characteristic missing: ${charUuid.shortHex()}")
                return false
            }
        return try {
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(SpenGattConstants.DESC_CCCD) ?: return false
            val res = gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            res == BluetoothGatt.GATT_SUCCESS
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException enabling notify ${charUuid.shortHex()}", e)
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCharacteristic(gatt: BluetoothGatt, charUuid: UUID): Boolean {
        if (!hasBluetoothConnectPermission()) return false
        val characteristic = gatt.getService(SpenGattConstants.SERVICE_UUID)
            ?.getCharacteristic(charUuid)
            ?: return false
        return try {
            gatt.readCharacteristic(characteristic)
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException reading ${charUuid.shortHex()}", e)
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeMode(gatt: BluetoothGatt, modeByte: Byte): Boolean {
        if (!hasBluetoothConnectPermission()) return false
        val characteristic = gatt.getService(SpenGattConstants.SERVICE_UUID)
            ?.getCharacteristic(SpenGattConstants.CHAR_MODE)
            ?: run {
                Log.w(TAG, "MODE characteristic missing")
                return false
            }
        return try {
            val res = gatt.writeCharacteristic(
                characteristic,
                byteArrayOf(modeByte),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            res == BluetoothGatt.GATT_SUCCESS
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException writing MODE", e)
            false
        }
    }

    /**
     * Serialized GATT operation queue with a 3-second watchdog timeout so dropped BLE
     * callbacks can never stall setup.
     */
    private class GattOpQueue(
        private val handler: Handler,
        private val watchdogTimeoutMs: Long
    ) {
        private data class Entry(val name: String, val execute: () -> Boolean)

        private val queue = ArrayDeque<Entry>()
        private var inFlight: Entry? = null
        private var watchdogRunnable: Runnable? = null

        fun enqueue(name: String, execute: () -> Boolean) {
            queue.addLast(Entry(name, execute))
            if (inFlight == null) {
                runNext()
            }
        }

        fun completeCurrent() {
            cancelWatchdog()
            inFlight = null
            runNext()
        }

        fun clear() {
            cancelWatchdog()
            queue.clear()
            inFlight = null
        }

        private fun runNext() {
            while (inFlight == null && queue.isNotEmpty()) {
                val entry = queue.removeFirst()
                inFlight = entry
                val asyncStarted = try {
                    entry.execute()
                } catch (e: Exception) {
                    Log.w(TAG, "GATT op threw (${entry.name}): ${e.message}")
                    false
                }
                if (asyncStarted) {
                    val watchdog = Runnable {
                        if (inFlight === entry) {
                            Log.w(TAG, "GATT op watchdog timeout (${watchdogTimeoutMs}ms): ${entry.name}")
                            watchdogRunnable = null
                            inFlight = null
                            runNext()
                        }
                    }
                    watchdogRunnable = watchdog
                    handler.postDelayed(watchdog, watchdogTimeoutMs)
                    return
                } else {
                    inFlight = null
                }
            }
        }

        private fun cancelWatchdog() {
            watchdogRunnable?.let(handler::removeCallbacks)
            watchdogRunnable = null
        }
    }

    private fun UUID.shortHex(): String = toString().substring(0, 8)

    private fun ByteArray.toHexString(): String =
        joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    companion object {
        private const val TAG = SpenGattConstants.LOG_TAG_BLE
        private const val SETUP_SETTLE_DELAY_MS = 500L
        const val OP_WATCHDOG_TIMEOUT_MS = 3_000L
        const val MAX_RECONNECT_ATTEMPTS = 4
        val BACKOFF_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L)
    }
}
