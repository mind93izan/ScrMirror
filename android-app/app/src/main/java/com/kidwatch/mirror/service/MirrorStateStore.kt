package com.kidwatch.mirror.service

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

enum class MirrorStatus {
    IDLE,
    CONNECTING,
    STANDBY,
    STREAMING,
    RECONNECTING,
    ERROR
}

data class MirrorUiState(
    val status: MirrorStatus = MirrorStatus.IDLE,
    val detailMessage: String = "Masukkan Kode Perangkat dan PIN di browser Orang Tua untuk memantau layar.",
    val viewerCount: Int = 0
) {
    val isServiceActive: Boolean
        get() = status != MirrorStatus.IDLE && status != MirrorStatus.ERROR
}

object MirrorStateStore {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(MirrorUiState) -> Unit>()

    @Volatile
    var currentState: MirrorUiState = MirrorUiState()
        private set

    fun update(newState: MirrorUiState) {
        currentState = newState
        mainHandler.post {
            for (listener in listeners) {
                listener(newState)
            }
        }
    }

    fun addListener(listener: (MirrorUiState) -> Unit) {
        listeners.add(listener)
        listener(currentState)
    }

    fun removeListener(listener: (MirrorUiState) -> Unit) {
        listeners.remove(listener)
    }
}
