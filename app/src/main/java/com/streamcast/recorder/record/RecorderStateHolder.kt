package com.streamcast.recorder.record

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RecordingState {
    IDLE,
    RECORDING,
    PAUSED,
    STOPPING
}

data class RecorderStatus(
    val state: RecordingState = RecordingState.IDLE,
    val elapsedSeconds: Long = 0L,
    val lastSavedTitle: String? = null,
    val lastSavedUri: String? = null,
    val errorMessage: String? = null
)

object RecorderStateHolder {
    private val _status = MutableStateFlow(RecorderStatus())
    val status: StateFlow<RecorderStatus> = _status.asStateFlow()

    fun update(transform: (RecorderStatus) -> RecorderStatus) {
        _status.value = transform(_status.value)
    }

    fun clearError() {
        _status.value = _status.value.copy(errorMessage = null)
    }
}
