package com.akram.spenmemo

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.akram.spenmemo.spen.SpenAction
import com.akram.spenmemo.spen.SpenBleStateStore
import com.akram.spenmemo.spen.SpenGattConstants
import com.akram.spenmemo.spen.SpenGesture

class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: MemoPrefs

    private lateinit var etVaultPath: EditText
    private lateinit var etSubfolder: EditText
    private lateinit var tvStorageStatus: TextView
    private lateinit var tvNotesRoleStatus: TextView
    private lateinit var tvSafStatus: TextView
    private lateinit var btnGrantStorage: Button
    private lateinit var btnClearSaf: Button
    private lateinit var rgExportFormat: RadioGroup
    private lateinit var swFingerDrawing: Switch
    private lateinit var swAutoSaveInsert: Switch
    private lateinit var swOpenMemoOnDetachScreenOn: Switch
    private lateinit var rgScreenOffDetachMode: RadioGroup
    private lateinit var tvScreenOffDetachDesc: TextView

    // S Pen Remote & Air Actions controls
    private lateinit var tvSpenBlePill: TextView
    private lateinit var tvBluetoothPermStatus: TextView
    private lateinit var btnGrantBluetooth: Button
    private lateinit var swSpenRemoteEnabled: Switch
    private lateinit var swSpenAirGestures: Switch
    private lateinit var rowBleScreenOffTimeout: View
    private lateinit var tvBleScreenOffTimeoutValue: TextView
    private lateinit var containerButtonMappings: LinearLayout
    private lateinit var containerAirMappings: LinearLayout
    private lateinit var btnResetSpenMappings: Button

    private val mappingValueViews = mutableMapOf<SpenGesture, TextView>()

    private val bleStateListener: (SpenBleStateStore.Snapshot) -> Unit = { snapshot ->
        renderBlePill(snapshot)
    }

    private val safTreePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
            }
            prefs.safTreeUri = uri.toString()
            refreshStatus()
            Toast.makeText(this, "SAF folder saved", Toast.LENGTH_SHORT).show()
        }
    }

    private val bluetoothPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshStatus()
        if (granted) {
            Toast.makeText(this, "Bluetooth permission granted", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Bluetooth permission denied — enable Nearby devices in App Info",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        prefs = MemoPrefs(this)

        val root = findViewById<View>(R.id.settingsRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val hPad = (18 * resources.displayMetrics.density).toInt()
            val topPad = bars.top + (16 * resources.displayMetrics.density).toInt()
            val botPad = bars.bottom + (24 * resources.displayMetrics.density).toInt()
            v.setPadding(hPad, topPad, hPad, botPad)
            insets
        }

        etVaultPath = findViewById(R.id.etVaultPath)
        etSubfolder = findViewById(R.id.etSubfolder)
        tvStorageStatus = findViewById(R.id.tvStorageStatus)
        tvNotesRoleStatus = findViewById(R.id.tvNotesRoleStatus)
        tvSafStatus = findViewById(R.id.tvSafStatus)
        btnGrantStorage = findViewById(R.id.btnGrantStorage)
        btnClearSaf = findViewById(R.id.btnClearSaf)
        rgExportFormat = findViewById(R.id.rgExportFormat)
        swFingerDrawing = findViewById(R.id.swFingerDrawing)
        swAutoSaveInsert = findViewById(R.id.swAutoSaveInsert)
        swOpenMemoOnDetachScreenOn = findViewById(R.id.swOpenMemoOnDetachScreenOn)
        rgScreenOffDetachMode = findViewById(R.id.rgScreenOffDetachMode)
        tvScreenOffDetachDesc = findViewById(R.id.tvScreenOffDetachDesc)

        tvSpenBlePill = findViewById(R.id.tvSpenBlePill)
        tvBluetoothPermStatus = findViewById(R.id.tvBluetoothPermStatus)
        btnGrantBluetooth = findViewById(R.id.btnGrantBluetooth)
        swSpenRemoteEnabled = findViewById(R.id.swSpenRemoteEnabled)
        swSpenAirGestures = findViewById(R.id.swSpenAirGestures)
        rowBleScreenOffTimeout = findViewById(R.id.rowBleScreenOffTimeout)
        tvBleScreenOffTimeoutValue = findViewById(R.id.tvBleScreenOffTimeoutValue)
        containerButtonMappings = findViewById(R.id.containerButtonMappings)
        containerAirMappings = findViewById(R.id.containerAirMappings)
        btnResetSpenMappings = findViewById(R.id.btnResetSpenMappings)

        etVaultPath.setText(prefs.vaultPath)
        etSubfolder.setText(prefs.subfolder)

        when (prefs.exportFormat) {
            ExportFormat.SVG_MARKDOWN -> rgExportFormat.check(R.id.rbSvgMarkdown)
            ExportFormat.EXCALIDRAW -> rgExportFormat.check(R.id.rbExcalidraw)
            ExportFormat.BOTH -> rgExportFormat.check(R.id.rbBoth)
        }

        rgExportFormat.setOnCheckedChangeListener { _, checkedId ->
            prefs.exportFormat = when (checkedId) {
                R.id.rbExcalidraw -> ExportFormat.EXCALIDRAW
                R.id.rbBoth -> ExportFormat.BOTH
                else -> ExportFormat.SVG_MARKDOWN
            }
        }

        swFingerDrawing.isChecked = prefs.allowFingerDrawing
        swFingerDrawing.setOnCheckedChangeListener { _, isChecked ->
            prefs.allowFingerDrawing = isChecked
        }

        swAutoSaveInsert.isChecked = prefs.autoSaveOnPenInsert
        swAutoSaveInsert.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoSaveOnPenInsert = isChecked
        }

        swOpenMemoOnDetachScreenOn.isChecked = prefs.openMemoOnDetachScreenOn
        swOpenMemoOnDetachScreenOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.openMemoOnDetachScreenOn = isChecked
        }

        val initialScreenOffMode = prefs.screenOffDetachMode
        when (initialScreenOffMode) {
            ScreenOffDetachMode.INSTANT -> rgScreenOffDetachMode.check(R.id.rbScreenOffInstant)
            ScreenOffDetachMode.TAP_SCREEN -> rgScreenOffDetachMode.check(R.id.rbScreenOffTapScreen)
            ScreenOffDetachMode.OFF -> rgScreenOffDetachMode.check(R.id.rbScreenOffNone)
        }
        updateScreenOffModeDescription(initialScreenOffMode)
        rgScreenOffDetachMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbScreenOffTapScreen -> ScreenOffDetachMode.TAP_SCREEN
                R.id.rbScreenOffNone -> ScreenOffDetachMode.OFF
                else -> ScreenOffDetachMode.INSTANT
            }
            prefs.screenOffDetachMode = mode
            updateScreenOffModeDescription(mode)
        }

        swSpenRemoteEnabled.isChecked = prefs.spenRemoteEnabled
        swSpenRemoteEnabled.setOnCheckedChangeListener { _, isChecked ->
            prefs.spenRemoteEnabled = isChecked
            notifyBleConfigChanged()
            refreshSpenMappingState()
            renderBlePill(SpenBleStateStore.current)
        }

        swSpenAirGestures.isChecked = prefs.spenAirGesturesEnabled
        swSpenAirGestures.setOnCheckedChangeListener { _, isChecked ->
            prefs.spenAirGesturesEnabled = isChecked
            notifyBleConfigChanged()
            refreshSpenMappingState()
        }

        rowBleScreenOffTimeout.setOnClickListener {
            showBleTimeoutPickerDialog()
        }
        refreshBleTimeoutLabel()

        btnGrantBluetooth.setOnClickListener {
            if (shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                bluetoothPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                bluetoothPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        btnResetSpenMappings.setOnClickListener {
            for (gesture in SpenGesture.entries) {
                prefs.setActionForGesture(gesture, SpenAction.defaultFor(gesture))
            }
            refreshMappingLabels()
            Toast.makeText(this, "S Pen mappings restored to defaults", Toast.LENGTH_SHORT).show()
        }

        buildGestureMappingRows()

        findViewById<Button>(R.id.btnSavePaths).setOnClickListener {
            prefs.vaultPath = etVaultPath.text.toString()
            prefs.subfolder = etSubfolder.text.toString()
            refreshStatus()
            Toast.makeText(this, "Target: ${prefs.resolvedTargetDirPath()}", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnPickSaf).setOnClickListener {
            safTreePicker.launch(null)
        }

        btnClearSaf.setOnClickListener {
            prefs.safTreeUri = null
            refreshStatus()
        }

        btnGrantStorage.setOnClickListener {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }

        findViewById<Button>(R.id.btnTestQuickMemo).setOnClickListener {
            val intent = Intent(Intent.ACTION_CREATE_NOTE).apply {
                setClass(this@SettingsActivity, MemoActivity::class.java)
                putExtra(Intent.EXTRA_USE_STYLUS_MODE, true)
            }
            startActivity(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        SpenBleStateStore.addListener(bleStateListener)
    }

    override fun onStop() {
        SpenBleStateStore.removeListener(bleStateListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshBleTimeoutLabel()
        refreshMappingLabels()
        refreshSpenMappingState()
        renderBlePill(SpenBleStateStore.current)
    }

    private fun buildGestureMappingRows() {
        containerButtonMappings.removeAllViews()
        containerAirMappings.removeAllViews()
        mappingValueViews.clear()

        val buttonGestures = listOf(
            SpenGesture.SINGLE_CLICK,
            SpenGesture.DOUBLE_CLICK,
            SpenGesture.TRIPLE_CLICK,
            SpenGesture.LONG_PRESS
        )
        val airGestures = listOf(
            SpenGesture.SWIPE_UP,
            SpenGesture.SWIPE_DOWN,
            SpenGesture.SWIPE_LEFT,
            SpenGesture.SWIPE_RIGHT,
            SpenGesture.CIRCLE_CW,
            SpenGesture.CIRCLE_CCW
        )

        for (gesture in buttonGestures) {
            containerButtonMappings.addView(createMappingRow(gesture))
        }
        for (gesture in airGestures) {
            containerAirMappings.addView(createMappingRow(gesture))
        }
        refreshMappingLabels()
        refreshSpenMappingState()
    }

    private fun createMappingRow(gesture: SpenGesture): View {
        val d = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6 * d).toInt()
            }
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * d
                setColor(ContextCompat.getColor(this@SettingsActivity, R.color.surface_elevated))
            }
            setOnClickListener { showActionPickerDialog(gesture) }
        }

        val labelView = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            text = gesture.displayName
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
        }

        val valueView = TextView(this).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.accent_cyan))
        }

        row.addView(labelView)
        row.addView(valueView)
        mappingValueViews[gesture] = valueView
        return row
    }

    private fun showActionPickerDialog(gesture: SpenGesture) {
        val options = SpenAction.optionsFor(gesture)
        val labels = options.map { it.label }.toTypedArray()
        val current = prefs.getActionForGesture(gesture)
        val checkedIndex = options.indexOf(current).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(gesture.displayName)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = options[which]
                prefs.setActionForGesture(gesture, selected)
                refreshMappingLabels()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshMappingLabels() {
        for ((gesture, tv) in mappingValueViews) {
            val action = prefs.getActionForGesture(gesture)
            tv.text = "${action.label} ▾"
            val colorRes = if (action == SpenAction.NONE) R.color.text_secondary else R.color.accent_cyan
            tv.setTextColor(ContextCompat.getColor(this, colorRes))
        }
    }

    private fun updateScreenOffModeDescription(mode: ScreenOffDetachMode) {
        val descRes = when (mode) {
            ScreenOffDetachMode.INSTANT -> R.string.screen_off_mode_instant_desc
            ScreenOffDetachMode.TAP_SCREEN -> R.string.screen_off_mode_tap_screen_desc
            ScreenOffDetachMode.OFF -> R.string.screen_off_mode_off_desc
        }
        tvScreenOffDetachDesc.setText(descRes)
    }

    private fun showBleTimeoutPickerDialog() {
        val presets = MemoPrefs.BLE_TIMEOUT_PRESETS
        val labels = presets.map { MemoPrefs.formatBleTimeoutPickerLabel(it) }.toTypedArray()
        val current = prefs.bleScreenOffTimeoutMin
        val checkedIndex = presets.indexOf(current).let { if (it >= 0) it else presets.indexOf(MemoPrefs.DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN) }

        AlertDialog.Builder(this)
            .setTitle(R.string.ble_timeout_label)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = presets[which]
                prefs.bleScreenOffTimeoutMin = selected
                refreshBleTimeoutLabel()
                notifyBleConfigChanged()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshBleTimeoutLabel() {
        tvBleScreenOffTimeoutValue.text = "${MemoPrefs.formatBleTimeoutShort(prefs.bleScreenOffTimeoutMin)} ▾"
    }

    private fun refreshSpenMappingState() {
        val remoteOn = prefs.spenRemoteEnabled
        val airOn = remoteOn && prefs.spenAirGesturesEnabled
        swSpenAirGestures.isEnabled = remoteOn
        rowBleScreenOffTimeout.isEnabled = remoteOn
        rowBleScreenOffTimeout.alpha = if (remoteOn) 1.0f else 0.45f
        containerButtonMappings.alpha = if (remoteOn) 1.0f else 0.45f
        containerAirMappings.alpha = if (airOn) 1.0f else 0.45f
    }

    private fun notifyBleConfigChanged() {
        val intent = Intent(SpenGattConstants.ACTION_CONFIG_CHANGED).apply {
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun hasBluetoothConnectPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

    private fun renderBlePill(snapshot: SpenBleStateStore.Snapshot) {
        val d = resources.displayMetrics.density
        val effectiveStatus = when {
            !prefs.spenRemoteEnabled -> SpenBleStateStore.Status.DISABLED
            !hasBluetoothConnectPermission() -> SpenBleStateStore.Status.PERMISSION_REQUIRED
            else -> snapshot.status
        }
        val text = when (effectiveStatus) {
            SpenBleStateStore.Status.DISABLED -> "Disabled"
            SpenBleStateStore.Status.PERMISSION_REQUIRED -> "Permission Needed"
            else -> snapshot.formatPillText()
        }

        val (bgHex, strokeHex, textHex) = when (effectiveStatus) {
            SpenBleStateStore.Status.CONNECTED -> Triple("#243B28", "#81C784", "#81C784")
            SpenBleStateStore.Status.CONNECTING,
            SpenBleStateStore.Status.CONFIGURING -> Triple("#3A331C", "#FFD54F", "#FFD54F")
            SpenBleStateStore.Status.PERMISSION_REQUIRED,
            SpenBleStateStore.Status.BLUETOOTH_OFF,
            SpenBleStateStore.Status.UNAVAILABLE -> Triple("#3B2222", "#EF5350", "#EF5350")
            SpenBleStateStore.Status.DOCKED,
            SpenBleStateStore.Status.SLEEPING_IDLE,
            SpenBleStateStore.Status.DISABLED -> Triple("#24242D", "#4DD0E1", "#C8C8D2")
        }

        tvSpenBlePill.text = text
        tvSpenBlePill.setTextColor(Color.parseColor(textHex))
        tvSpenBlePill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * d
            setColor(Color.parseColor(bgHex))
            setStroke((1f * d).toInt(), Color.parseColor(strokeHex))
        }
    }

    private fun refreshStatus() {
        val hasAllFiles = Environment.isExternalStorageManager()
        tvStorageStatus.text = if (hasAllFiles) {
            "All Files Access: GRANTED ✓\nTarget: ${prefs.resolvedTargetDirPath()}"
        } else {
            "All Files Access: NOT GRANTED (required for direct vault write)"
        }
        btnGrantStorage.visibility = if (hasAllFiles) View.GONE else View.VISIBLE

        val roleManager = getSystemService(RoleManager::class.java)
        val holdsNotesRole = try {
            roleManager?.isRoleHeld(RoleManager.ROLE_NOTES) == true
        } catch (_: Exception) {
            false
        }
        tvNotesRoleStatus.text = if (holdsNotesRole) {
            "Android Notes Role: ASSIGNED ✓"
        } else {
            "Android Notes Role: Not assigned (assigned by KSU module or Settings)"
        }

        val saf = prefs.safTreeUri
        if (saf != null) {
            tvSafStatus.text = "SAF Fallback URI: configured"
            btnClearSaf.visibility = View.VISIBLE
        } else {
            tvSafStatus.text = "SAF Fallback URI: not set (using direct path)"
            btnClearSaf.visibility = View.GONE
        }

        val hasBtPerm = hasBluetoothConnectPermission()
        tvBluetoothPermStatus.text = if (hasBtPerm) {
            "Bluetooth Permission (BLUETOOTH_CONNECT): GRANTED ✓"
        } else {
            "Bluetooth Permission (BLUETOOTH_CONNECT): NOT GRANTED (required for S Pen BLE remote)"
        }
        btnGrantBluetooth.visibility = if (hasBtPerm) View.GONE else View.VISIBLE
    }
}
