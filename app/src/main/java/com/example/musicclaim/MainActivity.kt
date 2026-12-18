package com.example.musicclaim

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var serviceStatus: TextView
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var modeAdaptive: RadioButton
    private lateinit var modeFixed: RadioButton
    private lateinit var dwellExternalInput: EditText
    private lateinit var dwellInternalInput: EditText
    private lateinit var backAttemptsInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        serviceStatus = findViewById(R.id.serviceStatus)
        statusText = findViewById(R.id.statusText)
        logText = findViewById(R.id.logText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)

        findViewById<Button>(R.id.enableServiceButton).setOnClickListener {
            openAccessibilitySettings()
        }
        startButton.setOnClickListener {
            val service = ClaimAccessibilityService.instance
            if (service == null) {
                ClaimStatus.update("请先在系统设置中开启绿钻任务助手的无障碍服务", false)
                openAccessibilitySettings()
            } else {
                service.startClaim()
            }
        }
        stopButton.setOnClickListener {
            ClaimAccessibilityService.instance?.stopClaim()
        }

        modeAdaptive = findViewById(R.id.modeAdaptive)
        modeFixed = findViewById(R.id.modeFixed)
        dwellExternalInput = findViewById(R.id.dwellExternalInput)
        dwellInternalInput = findViewById(R.id.dwellInternalInput)
        backAttemptsInput = findViewById(R.id.backAttemptsInput)
        val prefs = getSharedPreferences(ClaimPrefs.NAME, MODE_PRIVATE)
        if (prefs.getString(ClaimPrefs.KEY_MODE, ClaimPrefs.MODE_ADAPTIVE) == ClaimPrefs.MODE_FIXED) {
            modeFixed.isChecked = true
        } else {
            modeAdaptive.isChecked = true
        }
        dwellExternalInput.setText(prefs.getFloat(ClaimPrefs.KEY_SECONDS_EXTERNAL, 2.0f).toString())
        dwellInternalInput.setText(prefs.getFloat(ClaimPrefs.KEY_SECONDS_INTERNAL, 2.0f).toString())
        backAttemptsInput.setText(prefs.getInt(ClaimPrefs.KEY_BACK_ATTEMPTS, 1).toString())
        val saveSettings = {
            prefs.edit()
                .putString(
                    ClaimPrefs.KEY_MODE,
                    if (modeFixed.isChecked) ClaimPrefs.MODE_FIXED else ClaimPrefs.MODE_ADAPTIVE
                )
                .putFloat(
                    ClaimPrefs.KEY_SECONDS_EXTERNAL,
                    dwellExternalInput.text.toString().toFloatOrNull()?.coerceIn(0.5f, 15.0f) ?: 2.0f
                )
                .putFloat(
                    ClaimPrefs.KEY_SECONDS_INTERNAL,
                    dwellInternalInput.text.toString().toFloatOrNull()?.coerceIn(0.5f, 15.0f) ?: 2.0f
                )
                .putInt(
                    ClaimPrefs.KEY_BACK_ATTEMPTS,
                    backAttemptsInput.text.toString().toIntOrNull()?.coerceIn(0, 3) ?: 1
                )
                .apply()
        }
        modeAdaptive.setOnCheckedChangeListener { _, _ -> saveSettings() }
        modeFixed.setOnCheckedChangeListener { _, _ -> saveSettings() }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                saveSettings()
            }
        }
        dwellExternalInput.addTextChangedListener(watcher)
        dwellInternalInput.addTextChangedListener(watcher)
        backAttemptsInput.addTextChangedListener(watcher)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ClaimStatus.state.collect { state ->
                    serviceStatus.text = if (state.serviceConnected) {
                        "无障碍服务：已连接"
                    } else {
                        "无障碍服务：未开启"
                    }
                    statusText.text = state.status
                    logText.text = state.log.ifEmpty { "暂无日志" }
                    startButton.isEnabled = state.serviceConnected && !state.running
                    stopButton.isEnabled = state.running
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ClaimStatus.setServiceConnected(ClaimAccessibilityService.instance != null)
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 20
    }
}
