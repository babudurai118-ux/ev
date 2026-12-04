package com.durai.ev

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etApiKey: EditText
    private lateinit var etUserMemory: EditText
    private lateinit var spModel: Spinner
    private lateinit var swWakeWord: Switch
    private lateinit var swAutoArcade: Switch

    private lateinit var previewContainer: FrameLayout
    private lateinit var ivOrbPreview: ImageView
    private lateinit var tvOrbPreview: TextView
    private lateinit var tvOrbSizeLabel: TextView
    private lateinit var sbOrbSize: SeekBar

    private val models = listOf(
        "gemini-4-live",
        "gemini-3.8-live",
        "gemini-3.8-live-extended-thinking"
    )

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            if (OrbStyleManager.saveCustomImageFromUri(this, uri)) {
                Toast.makeText(this, "Custom Orb Image Applied!", Toast.LENGTH_SHORT).show()
                refreshOrbPreviewAndService()
            } else {
                Toast.makeText(this, "Failed to load image", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etApiKey = findViewById(R.id.etApiKey)
        etUserMemory = findViewById(R.id.etUserMemory)
        spModel = findViewById(R.id.spModel)
        swWakeWord = findViewById(R.id.swWakeWord)
        swAutoArcade = findViewById(R.id.swAutoArcade)

        previewContainer = findViewById(R.id.previewContainer)
        ivOrbPreview = findViewById(R.id.ivOrbPreview)
        tvOrbPreview = findViewById(R.id.tvOrbPreview)
        tvOrbSizeLabel = findViewById(R.id.tvOrbSizeLabel)
        sbOrbSize = findViewById(R.id.sbOrbSize)

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, models)
        spModel.adapter = adapter

        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        etApiKey.setText(prefs.getString("gemini_api_key", ""))
        etUserMemory.setText(MemoryManager.getProfileText(this))

        var savedModel = prefs.getString("gemini_model", "gemini-4-live") ?: "gemini-4-live"
        if (!models.contains(savedModel)) {
            savedModel = "gemini-4-live"
            prefs.edit().putString("gemini_model", savedModel).apply()
        }
        spModel.setSelection(models.indexOf(savedModel).coerceAtLeast(0))

        swWakeWord.isChecked = prefs.getBoolean("hey_ev_wakeup", true)
        swAutoArcade.isChecked = prefs.getBoolean("auto_arcade_bot", true)

        swWakeWord.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("hey_ev_wakeup", isChecked).apply()
            EVAccessibilityService.instance?.onWakeWordSettingChanged(isChecked)
        }
        swAutoArcade.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("auto_arcade_bot", isChecked).apply()
        }

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            val memory = etUserMemory.text.toString().trim()
            val selectedModel = models[spModel.selectedItemPosition]
            prefs.edit()
                .putString("gemini_api_key", key)
                .putString("gemini_model", selectedModel)
                .apply()
            MemoryManager.setProfileText(this, memory)
            Toast.makeText(this, "Saved ($selectedModel + ev_memory.json)", Toast.LENGTH_SHORT).show()
            updateStatus()
        }

        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            MemoryManager.clearLearnedData(this)
            Toast.makeText(this, "Cleared learned facts & interaction logs", Toast.LENGTH_SHORT).show()
            updateStatus()
        }

        val initialDp = OrbStyleManager.getOrbSizeDp(this)
        sbOrbSize.progress = (initialDp - 48).coerceIn(0, 64)
        tvOrbSizeLabel.text = "Orb Size: ${initialDp} dp"

        sbOrbSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = 48 + progress
                tvOrbSizeLabel.text = "Orb Size: ${dp} dp"
                OrbStyleManager.setOrbSizeDp(this@MainActivity, dp)
                refreshOrbPreviewAndService()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnPresetCyber).setOnClickListener {
            OrbStyleManager.setPreset(this, "cyber")
            refreshOrbPreviewAndService()
        }
        findViewById<Button>(R.id.btnPresetCrimson).setOnClickListener {
            OrbStyleManager.setPreset(this, "crimson")
            refreshOrbPreviewAndService()
        }
        findViewById<Button>(R.id.btnPresetStark).setOnClickListener {
            OrbStyleManager.setPreset(this, "stark")
            refreshOrbPreviewAndService()
        }
        findViewById<Button>(R.id.btnPresetStealth).setOnClickListener {
            OrbStyleManager.setPreset(this, "stealth")
            refreshOrbPreviewAndService()
        }

        findViewById<Button>(R.id.btnPickOrbImage).setOnClickListener {
            pickImageLauncher.launch("image/*")
        }
        findViewById<Button>(R.id.btnClearOrbImage).setOnClickListener {
            OrbStyleManager.clearCustomImage(this)
            Toast.makeText(this, "Restored E.V Logo", Toast.LENGTH_SHORT).show()
            refreshOrbPreviewAndService()
        }

        findViewById<Button>(R.id.btnMicPerm).setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ANSWER_PHONE_CALLS,
                Manifest.permission.READ_PHONE_STATE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
        }

        findViewById<Button>(R.id.btnBatteryPerm).setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }

        findViewById<Button>(R.id.btnAccessPerm).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnHyperOsSetup).setOnClickListener {
            applyHyperOsProtections()
        }

        refreshOrbPreviewAndService()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        refreshOrbPreviewAndService()
    }

    private fun refreshOrbPreviewAndService() {
        OrbStyleManager.applyStyle(
            context = this,
            container = previewContainer,
            imageView = ivOrbPreview,
            labelView = tvOrbPreview,
            isPaused = false,
            isExecuting = false
        )
        EVAccessibilityService.instance?.refreshOrbAppearance()
    }

    private fun applyHyperOsProtections() {
        try {
            val cmd = "dumpsys deviceidle whitelist +$packageName; " +
                "appops set $packageName PROJECT_MEDIA allow; " +
                "appops set $packageName ACCESS_RESTRICTED_SETTINGS allow"
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            if (process.waitFor() == 0) {
                Toast.makeText(this, "Root Doze & Screen Vision Grants Applied!", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
        }

        try {
            val intent = Intent().apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            }
            startActivity(intent)
        } catch (_: Exception) {
            val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(detailsIntent)
        }
    }

    private fun updateStatus() {
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val callGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryExempt = pm.isIgnoringBatteryOptimizations(packageName)
        val accessEnabled = isAccessibilityEnabled()
        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        val hasKey = !prefs.getString("gemini_api_key", "").isNullOrEmpty()
        val model = prefs.getString("gemini_model", "gemini-4-live")
        val memStats = MemoryManager.getStatsSummary(this)

        tvStatus.text = """
            Active Model: $model
            API Key: ${if (hasKey) "READY" else "MISSING"}
            Microphone: ${if (micGranted) "GRANTED" else "MISSING"}
            Call Answer/Decline: ${if (callGranted) "GRANTED" else "MISSING"}
            Battery Unrestricted: ${if (batteryExempt) "ENABLED" else "RESTRICTED"}
            Accessibility & Hey E.V: ${if (accessEnabled) "LIVE (Say "Hey E.V" when orb is gray)" else "DISABLED"}
            Memory File: $memStats
        """.trimIndent()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${EVAccessibilityService::class.java.canonicalName}"
        val enabledServices = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) return true
        }
        return false
    }
}
