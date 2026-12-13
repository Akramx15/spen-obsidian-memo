package com.akram.spenmemo

import android.app.role.RoleManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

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
    private lateinit var swWakeScreenOnDetach: Switch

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
        swWakeScreenOnDetach = findViewById(R.id.swWakeScreenOnDetach)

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

        swWakeScreenOnDetach.isChecked = prefs.wakeScreenOnPenDetach
        swWakeScreenOnDetach.setOnCheckedChangeListener { _, isChecked ->
            prefs.wakeScreenOnPenDetach = isChecked
        }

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

    override fun onResume() {
        super.onResume()
        refreshStatus()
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
    }
}
