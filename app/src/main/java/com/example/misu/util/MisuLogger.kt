package com.example.misu.util

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

data class MisuLogEntry(
    val id: Long,
    val timestamp: String,
    val tag: String,
    val message: String,
    val isRejectionOrError: Boolean = false
)

/**
 * Real network & security logger.
 * Logs every real network message sent/received (type, seq, epoch, byte size — never secrets)
 * and every security decision (ACCEPTED / REJECTED + exact reason).
 */
object MisuLogger {
    private val idCounter = AtomicLong(1L)
    private val _logs = MutableStateFlow<List<MisuLogEntry>>(emptyList())
    val logs: StateFlow<List<MisuLogEntry>> = _logs.asStateFlow()

    fun logNetwork(direction: String, type: String, seq: Long, epoch: Int, sizeBytes: Int) {
        val msg = "$direction type=$type seq=$seq epoch=$epoch size=${sizeBytes}B"
        append("NET", msg, isRejectionOrError = false)
    }

    fun logSecurity(accepted: Boolean, action: String, reason: String) {
        val status = if (accepted) "ACCEPTED" else "REJECTED"
        append("SEC", "$status [$action]: $reason", isRejectionOrError = !accepted)
    }

    fun logState(fromPhase: String, toPhase: String, accepted: Boolean) {
        val status = if (accepted) "TRANSITION" else "ILLEGAL_TRANSITION_REJECTED"
        append("STATE", "$status: $fromPhase -> $toPhase", isRejectionOrError = !accepted)
    }

    fun logInfo(tag: String, message: String) {
        append(tag, message, isRejectionOrError = false)
    }

    fun logError(tag: String, message: String) {
        append(tag, message, isRejectionOrError = true)
    }

    fun clear() {
        _logs.value = emptyList()
    }

    private fun append(tag: String, message: String, isRejectionOrError: Boolean) {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = MisuLogEntry(
            id = idCounter.getAndIncrement(),
            timestamp = time,
            tag = tag,
            message = message,
            isRejectionOrError = isRejectionOrError
        )
        _logs.update { current -> (listOf(entry) + current).take(200) }
        runCatching {
            if (isRejectionOrError) {
                Log.w("MisuPlayer:$tag", message)
            } else {
                Log.i("MisuPlayer:$tag", message)
            }
        }
    }
}

/**
 * Generates and plays a real 1000Hz 120ms PCM test beep through Android AudioTrack
 * so the user can audibly test hardware output latency on the Settings screen.
 */
object HardwareTestBeepGenerator {
    fun playTestBeep(scope: CoroutineScope, latencyOffsetMs: Int) {
        scope.launch(Dispatchers.Default) {
            runCatching {
                val sampleRate = 44100
                val durationMs = 120
                val numSamples = (sampleRate * durationMs) / 1000
                val pcm = ShortArray(numSamples)
                val frequency = 1000.0

                for (i in 0 until numSamples) {
                    val t = i.toDouble() / sampleRate.toDouble()
                    val envelope = if (i < numSamples / 6) {
                        i.toDouble() / (numSamples / 6.0)
                    } else if (i > (numSamples * 4) / 5) {
                        (numSamples - i).toDouble() / (numSamples / 5.0)
                    } else {
                        1.0
                    }
                    pcm[i] = (sin(2.0 * PI * frequency * t) * Short.MAX_VALUE * 0.45 * envelope).toInt().toShort()
                }

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                MisuLogger.logInfo("AUDIO_TEST", "Played real 1000Hz PCM test beep (manual offset=${latencyOffsetMs}ms)")
                kotlinx.coroutines.delay(250L)
                track.stop()
                track.release()
            }.onFailure { err ->
                MisuLogger.logError("AUDIO_TEST", "AudioTrack test beep failed: ${err.message}")
            }
        }
    }
}
