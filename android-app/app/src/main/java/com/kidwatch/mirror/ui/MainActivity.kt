package com.kidwatch.mirror.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.kidwatch.mirror.R
import com.kidwatch.mirror.data.AppPrefs
import com.kidwatch.mirror.data.UsageStatsHelper
import com.kidwatch.mirror.databinding.ActivityMainBinding
import com.kidwatch.mirror.service.MirrorStateStore
import com.kidwatch.mirror.service.MirrorStatus
import com.kidwatch.mirror.service.MirrorUiState
import com.kidwatch.mirror.service.ScreenMirrorService

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs

    private val stateListener: (MirrorUiState) -> Unit = { state ->
        renderUiState(state)
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // Proceed to screen capture request (audio & notifications degrade gracefully if denied)
        requestScreenCapturePermission()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenMirrorService::class.java).apply {
                action = ScreenMirrorService.ACTION_START
                putExtra(ScreenMirrorService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenMirrorService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            Toast.makeText(
                this,
                "Izin berbagi layar dibatalkan.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        populateInitialFields()
        setupClickListeners()
    }

    override fun onStart() {
        super.onStart()
        MirrorStateStore.addListener(stateListener)
        updateUsagePermissionButton()
    }

    override fun onStop() {
        MirrorStateStore.removeListener(stateListener)
        super.onStop()
    }

    private fun populateInitialFields() {
        binding.tvDeviceCode.text = prefs.deviceId
        binding.etServerUrl.setText(prefs.serverUrl)
        binding.etDeviceName.setText(prefs.deviceName)
        binding.etPin.setText(prefs.pin)
    }

    private fun setupClickListeners() {
        binding.btnCopyCode.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("KidWatch Code", prefs.deviceId))
            Toast.makeText(this, "Kode ${prefs.deviceId} disalin!", Toast.LENGTH_SHORT).show()
        }

        binding.btnRegenerateCode.setOnClickListener {
            if (MirrorStateStore.currentState.isServiceActive) {
                Toast.makeText(
                    this,
                    "Hentikan berbagi layar terlebih dahulu untuk mengganti kode.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val newCode = prefs.regenerateDeviceCode()
            binding.tvDeviceCode.text = newCode
        }

        binding.btnUsagePermission.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Buka Pengaturan -> Akses Penggunaan -> Aktifkan KidWatch.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnToggleMirror.setOnClickListener {
            val active = MirrorStateStore.currentState.isServiceActive
            if (active) {
                promptPinToStop()
            } else {
                validateAndStart()
            }
        }
    }

    private fun validateAndStart() {
        val rawUrl = binding.etServerUrl.text.toString().trim()
        val deviceName = binding.etDeviceName.text.toString().trim().ifEmpty { "HP Anak" }
        val pin = binding.etPin.text.toString().trim()

        if (rawUrl.isEmpty()) {
            binding.etServerUrl.error = "Masukkan URL Server Relay terlebih dahulu"
            binding.etServerUrl.requestFocus()
            return
        }

        if (pin.length < 4) {
            binding.etPin.error = "PIN minimal 4 angka/karakter"
            binding.etPin.requestFocus()
            return
        }

        prefs.serverUrl = rawUrl
        prefs.deviceName = deviceName
        prefs.pin = pin

        val neededPermissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.RECORD_AUDIO)
        }

        if (neededPermissions.isNotEmpty()) {
            permissionsLauncher.launch(neededPermissions.toTypedArray())
        } else {
            requestScreenCapturePermission()
        }
    }

    private fun updateUsagePermissionButton() {
        val granted = UsageStatsHelper.hasUsagePermission(this)
        binding.btnUsagePermission.text = if (granted) {
            "Izin Screen Time: Aktif"
        } else {
            "Aktifkan Izin Screen Time (Opsional)"
        }
    }

    private fun requestScreenCapturePermission() {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun promptPinToStop() {
        val savedPin = prefs.pin
        if (savedPin.isEmpty()) {
            stopMirrorService()
            return
        }

        val input = EditText(this).apply {
            hint = "Masukkan PIN Orang Tua"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setSingleLine(true)
        }

        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("Kunci Orang Tua")
            .setMessage("Masukkan PIN Orang Tua untuk menghentikan berbagi layar.")
            .setView(container)
            .setPositiveButton("Hentikan") { _, _ ->
                val entered = input.text.toString().trim()
                if (entered == savedPin) {
                    stopMirrorService()
                } else {
                    Toast.makeText(this, "PIN salah!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun stopMirrorService() {
        val stopIntent = Intent(this, ScreenMirrorService::class.java).apply {
            action = ScreenMirrorService.ACTION_STOP
        }
        startService(stopIntent)
    }

    private fun renderUiState(state: MirrorUiState) {
        val active = state.isServiceActive

        // Lock inputs while active so child cannot tamper with URL or PIN without stopping via PIN
        binding.etServerUrl.isEnabled = !active
        binding.etDeviceName.isEnabled = !active
        binding.etPin.isEnabled = !active
        binding.btnRegenerateCode.isEnabled = !active

        binding.tvStatusDetail.text = state.detailMessage

        when (state.status) {
            MirrorStatus.IDLE -> {
                binding.tvStatusBadge.text = "Belum Aktif"
                binding.tvStatusBadge.setTextColor(getColor(R.color.text_secondary))
                binding.btnToggleMirror.text = "Mulai Bagikan Layar"
                binding.btnToggleMirror.backgroundTintList =
                    ColorStateList.valueOf(getColor(R.color.primary_blue))
            }

            MirrorStatus.CONNECTING -> {
                binding.tvStatusBadge.text = "Menghubungkan..."
                binding.tvStatusBadge.setTextColor(getColor(R.color.warning_amber))
                binding.btnToggleMirror.text = "Hentikan (Perlu PIN)"
                binding.btnToggleMirror.backgroundTintList =
                    ColorStateList.valueOf(getColor(R.color.danger_red))
            }

            MirrorStatus.STANDBY -> {
                binding.tvStatusBadge.text = "Aktif • Standby"
                binding.tvStatusBadge.setTextColor(getColor(R.color.success_green))
                binding.btnToggleMirror.text = "Hentikan (Perlu PIN)"
                binding.btnToggleMirror.backgroundTintList =
                    ColorStateList.valueOf(getColor(R.color.danger_red))
            }

            MirrorStatus.STREAMING -> {
                binding.tvStatusBadge.text = "LIVE • Dipantau"
                binding.tvStatusBadge.setTextColor(getColor(R.color.success_green))
                binding.btnToggleMirror.text = "Hentikan (Perlu PIN)"
                binding.btnToggleMirror.backgroundTintList =
                    ColorStateList.valueOf(getColor(R.color.danger_red))
            }

            MirrorStatus.RECONNECTING -> {
                binding.tvStatusBadge.text = "Menyambung Ulang..."
                binding.tvStatusBadge.setTextColor(getColor(R.color.warning_amber))
                binding.btnToggleMirror.text = "Hentikan (Perlu PIN)"
                binding.btnToggleMirror.backgroundTintList =
                    ColorStateList.valueOf(getColor(R.color.danger_red))
            }

            MirrorStatus.ERROR -> {
                binding.tvStatusBadge.text = "Gagal"
                binding.tvStatusBadge.setTextColor(getColor(R.color.danger_red))
                binding.btnToggleMirror.text = "Mulai Bagikan Layar"
                binding.btnToggleMirror.backgroundTintList =
                    ColorStateList.valueOf(getColor(R.color.primary_blue))
            }
        }
    }
}
