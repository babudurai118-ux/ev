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
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etApiKey: EditText
    private lateinit var spModel: Spinner

    private val models = listOf("gemini-4-live", "gemini-3.8-live")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etApiKey = findViewById(R.id.etApiKey)
        spModel = findViewById(R.id.spModel)

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, models)
        spModel.adapter = adapter

        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        etApiKey.setText(prefs.getString("gemini_api_key", ""))
        val savedModel = prefs.getString("gemini_model", "gemini-4-live")
        val modelIndex = models.indexOf(savedModel).coerceAtLeast(0)
        spModel.setSelection(modelIndex)

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            val selectedModel = models[spModel.selectedItemPosition]
            prefs.edit()
                .putString("gemini_api_key", key)
                .putString("gemini_model", selectedModel)
                .apply()
            Toast.makeText(this, "Saved ($selectedModel)", Toast.LENGTH_SHORT).show()
            updateStatus()
        }

        findViewById<Button>(R.id.btnMicPerm).setOnClickListener {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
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
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun applyHyperOsProtections() {
        try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "dumpsys deviceidle whitelist +$packageName"))
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                Toast.makeText(this, "Root Doze Whitelist Applied!", Toast.LENGTH_SHORT).show()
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
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryExempt = pm.isIgnoringBatteryOptimizations(packageName)
        val accessEnabled = isAccessibilityEnabled()
        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        val hasKey = !prefs.getString("gemini_api_key", "").isNullOrEmpty()
        val model = prefs.getString("gemini_model", "gemini-4-live")

        tvStatus.text = """
            Active Model: $model
            API Key: ${if (hasKey) "READY" else "MISSING"}
            Microphone: ${if (micGranted) "GRANTED" else "MISSING"}
            Battery Unrestricted: ${if (batteryExempt) "ENABLED" else "RESTRICTED"}
            Accessibility & Floating Orb: ${if (accessEnabled) "LIVE" else "DISABLED"}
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
