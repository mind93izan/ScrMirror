package com.kidwatch.mirror.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.kidwatch.mirror.data.AppPrefs
import com.kidwatch.mirror.databinding.ActivityRestLockBinding
import com.kidwatch.mirror.service.ScreenMirrorService

class RestLockActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRestLockBinding
    private lateinit var prefs: AppPrefs
    private var isLockMode = false

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_DISMISS_REST_LOCK) {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRestLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        applyIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isLockMode) {
                    sendAckAndClose("notice_read", "Anak telah membaca pesan.")
                } else {
                    Toast.makeText(
                        this@RestLockActivity,
                        "Mode Istirahat aktif. Masukkan PIN Orang Tua untuk membuka.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })

        val filter = IntentFilter(ACTION_DISMISS_REST_LOCK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(dismissReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(dismissReceiver, filter)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(dismissReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun applyIntent(intent: Intent?) {
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_NOTIFY
        val message = intent?.getStringExtra(EXTRA_MESSAGE) ?: "Pesan dari Orang Tua"
        isLockMode = (mode == MODE_LOCK_REST)

        playAlertSound()

        if (isLockMode) {
            binding.tvRestTitle.text = "Mode Istirahat Aktif"
            binding.tvRestMessage.text = message
            binding.btnRestAction.text = "Buka dengan PIN Orang Tua"
            binding.btnRestAction.setOnClickListener {
                promptParentPinToUnlock()
            }
        } else {
            binding.tvRestTitle.text = "Pesan dari Orang Tua"
            binding.tvRestMessage.text = message
            binding.btnRestAction.text = "Oke, Mengerti"
            binding.btnRestAction.setOnClickListener {
                sendAckAndClose("notice_read", "Anak menekan 'Oke, Mengerti'.")
            }
        }
    }

    private fun playAlertSound() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(applicationContext, uri)
            ringtone?.play()
        } catch (_: Exception) {
        }
    }

    private fun promptParentPinToUnlock() {
        val savedPin = prefs.pin
        if (savedPin.isEmpty()) {
            sendAckAndClose("rest_unlocked", "Mode Istirahat dibuka.")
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
            .setTitle("Buka Mode Istirahat")
            .setMessage("Masukkan PIN Orang Tua untuk membuka layar kembali.")
            .setView(container)
            .setPositiveButton("Buka") { _, _ ->
                if (input.text.toString().trim() == savedPin) {
                    sendAckAndClose("rest_unlocked", "Mode Istirahat dibuka dengan PIN.")
                } else {
                    Toast.makeText(this, "PIN salah!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun sendAckAndClose(event: String, message: String) {
        val ackIntent = Intent(this, ScreenMirrorService::class.java).apply {
            action = ScreenMirrorService.ACTION_CHILD_ACK
            putExtra(ScreenMirrorService.EXTRA_ACK_EVENT, event)
            putExtra(ScreenMirrorService.EXTRA_ACK_MESSAGE, message)
            putExtra(ScreenMirrorService.EXTRA_ACK_REST_LOCKED, false)
        }
        try {
            startService(ackIntent)
        } catch (_: Exception) {
        }
        finish()
    }

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_MESSAGE = "extra_message"
        const val MODE_NOTIFY = "notify"
        const val MODE_LOCK_REST = "lock_rest"
        const val ACTION_DISMISS_REST_LOCK = "com.kidwatch.mirror.ACTION_DISMISS_REST_LOCK"
    }
}
