package com.example.hardware.glasses

import com.example.ai.EvaLanguage
import com.example.hardware.CameraFrameHolder
import com.example.hardware.CapturedCameraFrame
import com.example.hardware.EvaTtsManager
import com.example.hardware.SpeechWakeWordManager
import kotlinx.coroutines.flow.StateFlow

/**
 * Clean hardware abstraction layer separating Camera, Microphone, Audio Output
 * and HUD Display interfaces so a physical Smart Glasses SDK (e.g. Even Realities G1/G2,
 * Ray-Ban Meta, or custom BLE/USB-C optical glasses) can be cleanly integrated
 * without coupling core AI logic to phone sensors.
 */
interface GlassesCameraBridge {
    val sourceName: String
    fun start()
    fun stop()
    fun snapshotLatestFrame(): CapturedCameraFrame?
    suspend fun awaitFreshFrame(maxAgeMs: Long = 500L, timeoutMs: Long = 400L): CapturedCameraFrame?
    val frameHolder: CameraFrameHolder
}

class PhoneCameraBridge(
    override val frameHolder: CameraFrameHolder = CameraFrameHolder()
) : GlassesCameraBridge {
    override val sourceName: String = "Phone Camera (Dev Emulation)"
    override fun start() { /* CameraX managed via Compose lifecycle */ }
    override fun stop() { frameHolder.clear() }
    override fun snapshotLatestFrame(): CapturedCameraFrame? = frameHolder.snapshotLatestFrame()
    override suspend fun awaitFreshFrame(maxAgeMs: Long, timeoutMs: Long): CapturedCameraFrame? =
        frameHolder.awaitFreshFrame(maxAgeMs, timeoutMs)
}

interface GlassesAudioInputBridge {
    val sourceName: String
    val isListening: StateFlow<Boolean>
    val partialTranscript: StateFlow<String>
    val wakeWordState: StateFlow<String>
    val micRmsNormalized: StateFlow<Float>
    fun startPushToTalk(language: EvaLanguage)
    fun cancelListening()
    fun setWakeWordEnabled(enabled: Boolean, language: EvaLanguage)
    fun setContinuousCaptureMode(enabled: Boolean, localeTag: String? = null)
    fun setExternalAudioCaptureActive(active: Boolean)
    fun setLanguage(language: EvaLanguage)
    fun setEvaSpeaking(speaking: Boolean)
    fun setForeground(foreground: Boolean)
    fun destroy()
}

class PhoneAudioInputBridge(
    private val manager: SpeechWakeWordManager
) : GlassesAudioInputBridge {
    override val sourceName: String = "Phone Microphone"
    override val isListening: StateFlow<Boolean> get() = manager.isListening
    override val partialTranscript: StateFlow<String> get() = manager.partialTranscript
    override val wakeWordState: StateFlow<String> get() = manager.wakeWordState
    override val micRmsNormalized: StateFlow<Float> get() = manager.micRmsNormalized
    override fun startPushToTalk(language: EvaLanguage) = manager.startPushToTalk(language)
    override fun cancelListening() = manager.cancelListening()
    override fun setWakeWordEnabled(enabled: Boolean, language: EvaLanguage) = manager.setWakeWordEnabled(enabled, language)
    override fun setContinuousCaptureMode(enabled: Boolean, localeTag: String?) =
        manager.setContinuousCaptureMode(enabled, localeTag)
    override fun setExternalAudioCaptureActive(active: Boolean) = manager.setExternalAudioCaptureActive(active)
    override fun setLanguage(language: EvaLanguage) = manager.setLanguage(language)
    override fun setEvaSpeaking(speaking: Boolean) = manager.setEvaSpeaking(speaking)
    override fun setForeground(foreground: Boolean) = manager.setForeground(foreground)
    override fun destroy() = manager.destroy()
}

interface GlassesAudioOutputBridge {
    val sourceName: String
    val isSpeaking: StateFlow<Boolean>
    val availableOfflineVoices: StateFlow<List<com.example.hardware.LocalVoiceInfo>>
    val offlineVoiceHealth: StateFlow<com.example.hardware.LocalTtsHealth>
    fun updateVoiceSettings(voiceName: String?, rate: Float, pitch: Float)
    fun refreshOfflineVoices()
    fun runSelfTest(): com.example.vision.ModelSelfTestResult
    fun speak(text: String, language: EvaLanguage, playAlertToneFirst: Boolean = false, onComplete: (() -> Unit)? = null)
    fun playWakeChime()
    fun playCommandAckChime()
    fun playSafetyAlertTone()
    fun enqueueLivePcmChunk(pcm24kMono: ByteArray)
    fun flushLiveAudioStream()
    fun stopLiveAudioStream()
    fun stop()
    fun shutdown()
}

class PhoneAudioOutputBridge(
    private val ttsManager: EvaTtsManager
) : GlassesAudioOutputBridge {
    override val sourceName: String = "Phone Audio Output (Offline TTS)"
    override val isSpeaking: StateFlow<Boolean> get() = ttsManager.isSpeaking
    override val availableOfflineVoices get() = ttsManager.availableOfflineVoices
    override val offlineVoiceHealth get() = ttsManager.offlineVoiceHealth
    override fun updateVoiceSettings(voiceName: String?, rate: Float, pitch: Float) =
        ttsManager.updateVoiceSettings(voiceName, rate, pitch)
    override fun refreshOfflineVoices() = ttsManager.refreshOfflineVoices()
    override fun runSelfTest() = ttsManager.runSelfTest()
    override fun speak(text: String, language: EvaLanguage, playAlertToneFirst: Boolean, onComplete: (() -> Unit)?) =
        ttsManager.speak(text, language, playAlertToneFirst, onComplete)
    override fun playWakeChime() = ttsManager.playWakeChime()
    override fun playCommandAckChime() = ttsManager.playCommandAckChime()
    override fun playSafetyAlertTone() = ttsManager.playSafetyAlertTone()
    override fun enqueueLivePcmChunk(pcm24kMono: ByteArray) = ttsManager.enqueueLivePcmChunk(pcm24kMono)
    override fun flushLiveAudioStream() = ttsManager.flushLiveAudioStream()
    override fun stopLiveAudioStream() = ttsManager.stopLiveAudioStream()
    override fun stop() = ttsManager.stop()
    override fun shutdown() = ttsManager.shutdown()
}

interface GlassesDisplayBridge {
    val displayType: String
    val opticalWaveguideEmulation: Boolean get() = true
}

class PhoneHudDisplayBridge : GlassesDisplayBridge {
    override val displayType: String = "Monochrome Green Optical HUD (Simulated)"
}
