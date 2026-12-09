package com.kidwatch.mirror.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.kidwatch.mirror.databinding.ActivityRoleSelectorBinding
import com.kidwatch.mirror.service.MirrorStateStore

class RoleSelectorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRoleSelectorBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // If Child screen sharing service is currently running, go straight to Child control screen
        if (MirrorStateStore.currentState.isServiceActive) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        binding = ActivityRoleSelectorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.cardParentMode.setOnClickListener {
            startActivity(Intent(this, ParentViewerActivity::class.java))
        }

        binding.cardChildMode.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
    }
}
