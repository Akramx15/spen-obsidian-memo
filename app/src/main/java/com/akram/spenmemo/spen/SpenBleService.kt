package com.akram.spenmemo.spen

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.akram.spenmemo.MemoActivity
import com.akram.spenmemo.MemoPrefs
import com.akram.spenmemo.R
import com.akram.spenmemo.SettingsActivity

/**
 * Zero-drain `connectedDevice` foreground service managing the S Pen BLE Remote & Air Actions link.
 *
 * Lifecycle guarantees:
 * - Runs **ONLY while the S Pen is undocked** (`ACTION_PEN_UNDOCKED`) and `spen_remote_enabled == true`.
 * - Immediately disconnects/closes `BluetoothGatt` and calls `stopSelf()` on `ACTION_PEN_DOCKED`
 *   -> **0% BT Rx/Tx and 0 mAh/h idle drain while docked**.
 * - On `ACTION_SCREEN_OFF` while undocked: honors `ble_screen_off_timeout_min` (default `25 min`,
 *   or `0` = Always On while undocked; keeps 60s extension while `AudioManager.isMusicActive`),
 *   then disconnects & stops when the configured timeout expires. Always disconnects immediately
 *   on `ACTION_PEN_DOCKED` regardless of timeout setting.
 * - On `ACTION_SCREEN_ON` while undocked: cancels grace timer and reconnects cleanly.
 * - Suppresses BLE button/air actions while `MemoActivity.isForegroundActive` is `true` so holding
 *   the S Pen side button to erase ink never triggers media/system actions.
 * - Zero runtime `su` calls; guarded against missing `BLUETOOTH_CONNECT` or denied `POST_NOTIFICATIONS`.
 */
class SpenBleService : Service() {

    private lateinit var prefs: MemoPrefs
    private lateinit var gattClient: SpenGattClient
    private lateinit var gestureEngine: SpenGestureEngine
    private val mainHandler = Handler(Looper.getMainLooper())

    private var foregroundStarted = false
    private var isPenUndocked = false
    private var isScreenOff = false
    private var lastMacHint: String? = null
    private var receiverRegistered = false
    private var screenOffGraceRunnable: Runnable? = null

    private val handlerScheduler = object : GestureScheduler {
        override fun nowMs(): Long = SystemClock.uptimeMillis()

        override fun schedule(delayMs: Long, task: Runnable): GestureScheduler.Cancellable {
            mainHandler.postDelayed(task, delayMs)
            return GestureScheduler.Cancellable { mainHandler.removeCallbacks(task) }
        }
    }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                SpenGattConstants.ACTION_PEN_DOCKED -> handlePenDocked()

                SpenGattConstants.ACTION_PEN_UNDOCKED -> {
                    val mac = intent.getStringExtra(SpenGattConstants.EXTRA_SPEN_MAC)
                    handlePenUndocked(mac)
                }

                SpenGattConstants.ACTION_SCREEN_OFF,
                Intent.ACTION_SCREEN_OFF -> handleScreenOff()

                SpenGattConstants.ACTION_SCREEN_ON,
                Intent.ACTION_SCREEN_ON -> {
                    val mac = intent.getStringExtra(SpenGattConstants.EXTRA_SPEN_MAC)
                    handleScreenOn(mac)
                }

                SpenGattConstants.ACTION_CONFIG_CHANGED -> handleConfigChanged()

                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    handleBluetoothStateChanged(btState)
                }
            }
        }
    }

    private val gattListener = object : SpenGattClient.Listener {
        override fun onStateChanged(state: SpenGattClient.ConnectionState, detail: String) {
            val mapped = when (state) {
                SpenGattClient.ConnectionState.CONNECTING -> SpenBleStateStore.Status.CONNECTING
                SpenGattClient.ConnectionState.CONFIGURING -> SpenBleStateStore.Status.CONFIGURING
                SpenGattClient.ConnectionState.CONNECTED -> SpenBleStateStore.Status.CONNECTED
                SpenGattClient.ConnectionState.DISCONNECTED -> {
                    if (!isPenUndocked) {
                        SpenBleStateStore.Status.DOCKED
                    } else if (!prefs.spenRemoteEnabled) {
                        SpenBleStateStore.Status.DISABLED
                    } else if (!hasBluetoothConnectPermission()) {
                        SpenBleStateStore.Status.PERMISSION_REQUIRED
                    } else {
                        SpenBleStateStore.Status.UNAVAILABLE
                    }
                }
            }
            if (state == SpenGattClient.ConnectionState.DISCONNECTED) {
                gestureEngine.reset()
            }
            SpenBleStateStore.update { it.copy(status = mapped, detail = detail) }
            updateNotificationIfForeground()
        }

        override fun onBatteryUpdated(percent: Int) {
            SpenBleStateStore.update { it.copy(batteryPercent = percent) }
            updateNotificationIfForeground()
        }

        override fun onFirmwareUpdated(version: String) {
            SpenBleStateStore.update { it.copy(firmwareVersion = version) }
            updateNotificationIfForeground()
        }

        override fun onChargeStatusUpdated(charging: Boolean) {
            SpenBleStateStore.update { it.copy(isCharging = charging) }
        }

        override fun onPacketsReceived(packets: List<SpenPacket>, rawHex: String) {
            if (MemoActivity.isForegroundActive.get()) {
                gestureEngine.reset()
                Log.d(TAG, "Suppressed BLE packet ($rawHex) while MemoActivity is foreground")
                return
            }
            gestureEngine.airGesturesEnabled = prefs.spenAirGesturesEnabled
            gestureEngine.onPackets(packets)
        }

        override fun onReconnectExhausted(reason: String) {
            Log.w(TAG, "Stopping SpenBleService after reconnect exhaustion: $reason")
            SpenBleStateStore.update {
                it.copy(
                    status = SpenBleStateStore.Status.UNAVAILABLE,
                    detail = reason
                )
            }
            stopServiceCleanly()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = MemoPrefs(this)
        ensureNotificationChannel()

        gestureEngine = SpenGestureEngine(
            scheduler = handlerScheduler,
            airGesturesEnabled = prefs.spenAirGesturesEnabled,
            isContinuousHoldAction = { gesture ->
                (gesture == SpenGesture.SWIPE_UP || gesture == SpenGesture.SWIPE_DOWN) &&
                    prefs.getActionForGesture(gesture).isContinuousVolumeAction
            }
        ) { gesture, details ->
            if (MemoActivity.isForegroundActive.get()) {
                gestureEngine.reset()
                Log.d(TAG, "Suppressed BLE gesture $gesture while MemoActivity is foreground")
                return@SpenGestureEngine
            }
            if (!prefs.spenRemoteEnabled) {
                gestureEngine.reset()
                return@SpenGestureEngine
            }
            val action = prefs.getActionForGesture(gesture)
            Log.i(TAG, "Gesture recognized: $gesture ($details) -> ${action.prefValue}")
            SpenActionDispatcher.dispatch(this, action, gesture)
        }

        gattClient = SpenGattClient(
            context = this,
            shouldReconnect = {
                isPenUndocked &&
                    prefs.spenRemoteEnabled &&
                    hasBluetoothConnectPermission() &&
                    isBluetoothEnabled()
            },
            listener = gattListener
        )

        val filter = IntentFilter().apply {
            addAction(SpenGattConstants.ACTION_PEN_UNDOCKED)
            addAction(SpenGattConstants.ACTION_PEN_DOCKED)
            addAction(SpenGattConstants.ACTION_SCREEN_OFF)
            addAction(SpenGattConstants.ACTION_SCREEN_ON)
            addAction(SpenGattConstants.ACTION_CONFIG_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        // RECEIVER_EXPORTED is required so root KSU daemon (uid=0) can deliver dock/screen broadcasts.
        ContextCompat.registerReceiver(this, eventReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
        Log.i(TAG, "SpenBleService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: SpenGattConstants.ACTION_PEN_UNDOCKED
        val macExtra = intent?.getStringExtra(SpenGattConstants.EXTRA_SPEN_MAC)

        // Guard against Android 14-17 SecurityException before starting connectedDevice FGS.
        if (!hasBluetoothConnectPermission()) {
            Log.w(TAG, "onStartCommand($action): BLUETOOTH_CONNECT missing; stopping cleanly without crash")
            SpenBleStateStore.update {
                it.copy(
                    status = SpenBleStateStore.Status.PERMISSION_REQUIRED,
                    detail = "Grant Bluetooth permission in Settings"
                )
            }
            stopServiceCleanly()
            return START_NOT_STICKY
        }

        if (!promoteToForeground("Starting S Pen Remote…")) {
            stopServiceCleanly()
            return START_NOT_STICKY
        }

        when (action) {
            SpenGattConstants.ACTION_PEN_DOCKED -> handlePenDocked()
            SpenGattConstants.ACTION_SCREEN_OFF -> handleScreenOff()
            SpenGattConstants.ACTION_SCREEN_ON -> handleScreenOn(macExtra)
            SpenGattConstants.ACTION_CONFIG_CHANGED -> handleConfigChanged()
            else -> handlePenUndocked(macExtra)
        }

        // Never START_STICKY: service must stay dead when docked or stopped.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cancelScreenOffGraceTimer()
        gestureEngine.reset()
        gattClient.disconnectAndClose()
        if (receiverRegistered) {
            try {
                unregisterReceiver(eventReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
        foregroundStarted = false
        Log.i(TAG, "SpenBleService destroyed (0% idle BLE drain)")
        super.onDestroy()
    }

    private fun handlePenUndocked(macHint: String?) {
        if (!prefs.spenRemoteEnabled) {
            Log.i(TAG, "Pen undocked but spen_remote_enabled=false; stopping service")
            SpenBleStateStore.update {
                it.copy(status = SpenBleStateStore.Status.DISABLED, detail = "S Pen Remote disabled")
            }
            stopServiceCleanly()
            return
        }

        isPenUndocked = true
        isScreenOff = !isScreenInteractive()
        cancelScreenOffGraceTimer()
        if (!macHint.isNullOrBlank()) {
            lastMacHint = macHint
        }

        connectIfNeeded(macHint ?: lastMacHint)
        if (isScreenOff) {
            armScreenOffTimeoutIfNeeded("Pen undocked with screen OFF")
        }
    }

    private fun handlePenDocked() {
        Log.i(TAG, "ACTION_PEN_DOCKED -> closing GATT & stopping SpenBleService immediately")
        isPenUndocked = false
        cancelScreenOffGraceTimer()
        gestureEngine.reset()
        gattClient.disconnectAndClose()
        SpenBleStateStore.update {
            it.copy(status = SpenBleStateStore.Status.DOCKED, detail = "Docked (Power Saving)")
        }
        stopServiceCleanly()
    }

    private fun handleScreenOff() {
        if (!isPenUndocked) {
            stopServiceCleanly()
            return
        }
        isScreenOff = true
        armScreenOffTimeoutIfNeeded("ACTION_SCREEN_OFF while undocked")
    }

    private fun handleScreenOn(macHint: String?) {
        isScreenOff = false
        cancelScreenOffGraceTimer()
        if (!prefs.spenRemoteEnabled) {
            SpenBleStateStore.update {
                it.copy(status = SpenBleStateStore.Status.DISABLED, detail = "S Pen Remote disabled")
            }
            stopServiceCleanly()
            return
        }
        isPenUndocked = true
        if (!macHint.isNullOrBlank()) {
            lastMacHint = macHint
        }
        Log.i(TAG, "ACTION_SCREEN_ON while undocked -> grace timer cancelled, ensuring BLE connected")
        connectIfNeeded(macHint ?: lastMacHint)
    }

    private fun handleConfigChanged() {
        gestureEngine.airGesturesEnabled = prefs.spenAirGesturesEnabled
        if (!prefs.spenRemoteEnabled) {
            Log.i(TAG, "spen_remote_enabled toggled OFF -> disconnecting & stopping service")
            isPenUndocked = false
            cancelScreenOffGraceTimer()
            gestureEngine.reset()
            gattClient.disconnectAndClose()
            SpenBleStateStore.update {
                it.copy(status = SpenBleStateStore.Status.DISABLED, detail = "S Pen Remote disabled")
            }
            stopServiceCleanly()
        } else {
            Log.i(
                TAG,
                "Config updated: airGesturesEnabled=${prefs.spenAirGesturesEnabled} bleScreenOffTimeoutMin=${prefs.bleScreenOffTimeoutMin}"
            )
            if (isPenUndocked && isScreenOff) {
                armScreenOffTimeoutIfNeeded("Config changed while screen OFF")
            }
        }
    }

    private fun handleBluetoothStateChanged(btState: Int) {
        when (btState) {
            BluetoothAdapter.STATE_TURNING_OFF,
            BluetoothAdapter.STATE_OFF -> {
                Log.i(TAG, "Bluetooth turned OFF -> closing GATT cleanly")
                gestureEngine.reset()
                gattClient.disconnectAndClose()
                SpenBleStateStore.update {
                    it.copy(status = SpenBleStateStore.Status.BLUETOOTH_OFF, detail = "Bluetooth is Off")
                }
                stopServiceCleanly()
            }

            BluetoothAdapter.STATE_ON -> {
                if (isPenUndocked && prefs.spenRemoteEnabled) {
                    Log.i(TAG, "Bluetooth turned ON while undocked -> reconnecting S Pen")
                    connectIfNeeded(lastMacHint)
                }
            }
        }
    }

    private fun connectIfNeeded(macHint: String?) {
        if (!hasBluetoothConnectPermission()) {
            SpenBleStateStore.update {
                it.copy(
                    status = SpenBleStateStore.Status.PERMISSION_REQUIRED,
                    detail = "Grant Bluetooth permission in Settings"
                )
            }
            stopServiceCleanly()
            return
        }

        if (!isBluetoothEnabled()) {
            Log.i(TAG, "Bluetooth adapter OFF; stopping SpenBleService cleanly")
            SpenBleStateStore.update {
                it.copy(status = SpenBleStateStore.Status.BLUETOOTH_OFF, detail = "Bluetooth is Off")
            }
            stopServiceCleanly()
            return
        }

        if (gattClient.isConnectedOrConnecting) {
            Log.d(TAG, "GATT already connected/connecting; keeping active link")
            return
        }

        val device = resolveSpenDevice(macHint)
        if (device == null) {
            Log.w(TAG, "No S Pen MAC resolved (no spen_mac extra, no bonded SPEN device, no cached MAC)")
            SpenBleStateStore.update {
                it.copy(
                    status = SpenBleStateStore.Status.UNAVAILABLE,
                    detail = "No paired S Pen found"
                )
            }
            stopServiceCleanly()
            return
        }

        SpenBleStateStore.update { it.copy(macAddress = device.address) }
        gattClient.connect(device)
    }

    private fun armScreenOffTimeoutIfNeeded(reason: String) {
        val timeoutMin = prefs.bleScreenOffTimeoutMin
        val timeoutMs = computeScreenOffTimeoutMs(timeoutMin)
        if (timeoutMs == null) {
            cancelScreenOffGraceTimer()
            Log.i(TAG, "$reason -> ble_screen_off_timeout_min=0 (Always On), keeping BLE link active until pen docked")
            return
        }
        val musicActive = isMusicActive()
        Log.i(
            TAG,
            "$reason (musicActive=$musicActive) -> arming ${timeoutMin}m (${timeoutMs / 1000L}s) grace timer"
        )
        scheduleScreenOffGraceTimer(timeoutMs)
    }

    private fun scheduleScreenOffGraceTimer(delayMs: Long) {
        cancelScreenOffGraceTimer()
        val task = Runnable {
            screenOffGraceRunnable = null
            if (!isPenUndocked) {
                stopServiceCleanly()
                return@Runnable
            }
            if (!isScreenOff || isScreenInteractive()) {
                isScreenOff = false
                return@Runnable
            }
            if (computeScreenOffTimeoutMs(prefs.bleScreenOffTimeoutMin) == null) {
                Log.i(TAG, "Screen-off grace check: Always On active -> keeping BLE link active until pen docked")
                return@Runnable
            }
            if (isMusicActive()) {
                Log.i(
                    TAG,
                    "Screen-off grace check: media active -> keeping low-power 0xFC/0x11 BLE link (recheck in ${MUSIC_ACTIVE_RECHECK_MS / 1000}s)"
                )
                scheduleScreenOffGraceTimer(MUSIC_ACTIVE_RECHECK_MS)
                return@Runnable
            }
            Log.i(TAG, "Screen-off grace expired & no media active -> disconnecting BLE & stopping service")
            gestureEngine.reset()
            gattClient.disconnectAndClose()
            SpenBleStateStore.update {
                it.copy(
                    status = SpenBleStateStore.Status.SLEEPING_IDLE,
                    detail = "Disconnected after screen-off grace"
                )
            }
            stopServiceCleanly()
        }
        screenOffGraceRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelScreenOffGraceTimer() {
        screenOffGraceRunnable?.let(mainHandler::removeCallbacks)
        screenOffGraceRunnable = null
    }

    @SuppressLint("MissingPermission")
    private fun resolveSpenDevice(macHint: String?): BluetoothDevice? {
        val adapter = bluetoothAdapter() ?: return null
        if (!hasBluetoothConnectPermission()) return null

        // 1. Explicit spen_mac extra from KSU daemon (read once from EFS)
        val normalizedHint = normalizeValidMac(macHint)
        if (normalizedHint != null) {
            prefs.cachedSpenMac = normalizedHint
            return try {
                adapter.getRemoteDevice(normalizedHint)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        // 2. Fallback: bonded devices matching "SPEN" (zero su calls!)
        val bondedMatch = try {
            adapter.bondedDevices?.firstOrNull { device ->
                val name = device.name ?: ""
                name.contains("SPEN", ignoreCase = true)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException reading bondedDevices: ${e.message}")
            null
        }
        if (bondedMatch != null) {
            prefs.cachedSpenMac = bondedMatch.address
            return bondedMatch
        }

        // 3. Fallback: previously cached S Pen MAC in SharedPreferences
        val cached = normalizeValidMac(prefs.cachedSpenMac)
        if (cached != null) {
            return try {
                adapter.getRemoteDevice(cached)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        return null
    }

    private fun bluetoothAdapter(): BluetoothAdapter? =
        getSystemService(BluetoothManager::class.java)?.adapter

    private fun isBluetoothEnabled(): Boolean =
        bluetoothAdapter()?.isEnabled == true

    private fun isMusicActive(): Boolean =
        getSystemService(AudioManager::class.java)?.isMusicActive == true

    private fun isScreenInteractive(): Boolean =
        getSystemService(PowerManager::class.java)?.isInteractive ?: true

    private fun hasBluetoothConnectPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

    private fun promoteToForeground(contentText: String): Boolean {
        val notification = buildNotification(contentText)
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            foregroundStarted = true
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException calling startForeground(connectedDevice): ${e.message}")
            SpenBleStateStore.update {
                it.copy(
                    status = SpenBleStateStore.Status.PERMISSION_REQUIRED,
                    detail = "Bluetooth permission required"
                )
            }
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground: ${e.message}", e)
            false
        }
    }

    private fun updateNotificationIfForeground() {
        if (!foregroundStarted) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(SpenBleStateStore.current.formatPillText()))
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS denied is non-fatal; never block or crash BLE remote.
        }
    }

    private fun stopServiceCleanly() {
        if (foregroundStarted) {
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.spen_ble_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.spen_ble_channel_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openSettings = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.spen_ble_notif_title))
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openSettings)
            .build()
    }

    companion object {
        private const val TAG = SpenGattConstants.LOG_TAG_BLE
        private const val CHANNEL_ID = "spen_ble_remote"
        private const val NOTIFICATION_ID = 2041
        private const val MUSIC_ACTIVE_RECHECK_MS = 60_000L
        private val MAC_REGEX = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
        private const val ZERO_MAC = "00:00:00:00:00:00"

        /**
         * Returns the screen-off BLE disconnect delay in milliseconds, or `null` when
         * configured as Always On (`0` = never disconnect while undocked).
         */
        internal fun computeScreenOffTimeoutMs(timeoutMinutes: Int): Long? {
            val normalized = MemoPrefs.normalizeBleScreenOffTimeoutMin(timeoutMinutes)
            if (normalized == MemoPrefs.BLE_TIMEOUT_ALWAYS_ON) return null
            return normalized.toLong() * 60_000L
        }

        internal fun normalizeValidMac(raw: String?): String? {
            val trimmed = raw?.trim()?.uppercase() ?: return null
            if (!MAC_REGEX.matches(trimmed) || trimmed == ZERO_MAC) return null
            return trimmed
        }
    }
}
