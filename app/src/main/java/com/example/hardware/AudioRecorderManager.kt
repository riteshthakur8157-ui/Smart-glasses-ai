package com.example.hardware

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FinishedRecording(
    val label: String,
    val filePath: String,
    val durationSec: Int
)

/**
 * Local voice memo recorder and playback manager writing strictly to app-private filesDir.
 * Guards against permission revocation, short (<500ms) stop failures, and corrupt 0-byte files.
 */
class AudioRecorderManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var currentFile: File? = null
    private var currentLabel: String = ""
    private var startedAtMs: Long = 0L
    private var timerJob: Job? = null

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds.asStateFlow()

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _playingPath = MutableStateFlow<String?>(null)
    val playingPath: StateFlow<String?> = _playingPath.asStateFlow()

    fun startRecording(labelHint: String = ""): Result<String> {
        if (_isRecording.value) return Result.success(currentLabel)
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            EvaLogger.warn("AUDIO", "record_blocked_no_permission")
            return Result.failure(SecurityException("Microphone permission is required to record audio."))
        }

        stopPlayback()

        return runCatching {
            val dir = File(context.filesDir, "eva_recordings").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outputFile = File(dir, "eva_rec_$stamp.m4a")

            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            rec.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44100)
                setAudioEncodingBitRate(96000)
                setOutputFile(outputFile.absolutePath)
                prepare()
                start()
            }

            recorder = rec
            currentFile = outputFile
            currentLabel = labelHint.trim().ifBlank {
                "HUD Memo ${SimpleDateFormat("HH:mm", Locale.US).format(Date())}"
            }
            startedAtMs = System.currentTimeMillis()
            _elapsedSeconds.value = 0
            _isRecording.value = true
            EvaLogger.info("AUDIO", "recording_started")

            timerJob?.cancel()
            timerJob = scope.launch {
                while (isActive && _isRecording.value) {
                    val elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt()
                    _elapsedSeconds.value = elapsed
                    val rawAmp = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
                    _amplitude.value = (rawAmp / 16000f).coerceIn(0.05f, 1f)
                    delay(180L)
                }
            }
            currentLabel
        }.onFailure { e ->
            EvaLogger.error("AUDIO", "recording_start_failed", throwable = e)
            runCatching { currentFile?.delete() }
            currentFile = null
            cleanupRecorder()
        }
    }

    fun stopRecording(): FinishedRecording? {
        if (!_isRecording.value) return null
        val elapsedMs = System.currentTimeMillis() - startedAtMs
        val duration = (elapsedMs / 1000L).toInt().coerceAtLeast(1)
        val file = currentFile
        val label = currentLabel
        var stopSucceeded = true
        try {
            recorder?.stop()
        } catch (e: Exception) {
            stopSucceeded = false
            EvaLogger.warn("AUDIO", "recording_stop_exception", "elapsedMs" to elapsedMs, throwable = e)
        } finally {
            cleanupRecorder()
            currentFile = null
        }

        val validFile = file != null && file.exists() && file.length() > 128L && (stopSucceeded || elapsedMs >= 600L)
        return if (validFile) {
            EvaLogger.info("AUDIO", "recording_saved", "durationSec" to duration, "bytes" to file.length())
            FinishedRecording(label = label, filePath = file.absolutePath, durationSec = duration)
        } else {
            runCatching { file?.delete() }
            EvaLogger.warn("AUDIO", "recording_discarded_empty", "elapsedMs" to elapsedMs)
            null
        }
    }

    fun togglePlayback(filePath: String) {
        if (_playingPath.value == filePath) {
            stopPlayback()
            return
        }
        stopPlayback()
        val file = File(filePath)
        if (!file.exists() || file.length() == 0L) {
            EvaLogger.warn("AUDIO", "playback_missing_file")
            return
        }
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(filePath)
                setOnErrorListener { _, what, extra ->
                    EvaLogger.error("AUDIO", "mediaplayer_error", "what" to what, "extra" to extra)
                    stopPlayback()
                    true
                }
                setOnCompletionListener {
                    stopPlayback()
                }
                prepare()
                start()
            }
            player = mp
            _playingPath.value = filePath
        }.onFailure { err ->
            EvaLogger.error("AUDIO", "playback_failed", throwable = err)
            stopPlayback()
        }
    }

    fun stopPlayback() {
        runCatching {
            player?.stop()
            player?.release()
        }
        player = null
        _playingPath.value = null
    }

    fun deleteFile(filePath: String) {
        if (_playingPath.value == filePath) {
            stopPlayback()
        }
        runCatching { File(filePath).delete() }
    }

    private fun cleanupRecorder() {
        timerJob?.cancel()
        timerJob = null
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        recorder = null
        _isRecording.value = false
        _amplitude.value = 0f
    }

    fun release() {
        if (_isRecording.value) {
            stopRecording()
        }
        stopPlayback()
        scope.cancel()
    }
}
