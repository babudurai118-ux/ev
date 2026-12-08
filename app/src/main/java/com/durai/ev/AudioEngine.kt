package com.durai.ev

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import kotlin.math.abs

class AudioEngine(
    context: Context,
    private val scope: CoroutineScope,
    private val onAudioChunkBase64: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var recordJob: Job? = null
    private var playbackJob: Job? = null

    private val pcmQueue = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    var isMuted: Boolean = true

    @Volatile
    private var isAssistantSpeaking: Boolean = false

    @Volatile
    private var lastPlaybackWriteMs: Long = 0L

    private val inSampleRate = 16000
    private val outSampleRate = 24000

    @SuppressLint("MissingPermission")
    fun start() {
        stop()
        requestTransientAudioFocus()

        val minInBuf = AudioRecord.getMinBufferSize(
            inSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            inSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minInBuf * 2
        )

        recorder?.audioSessionId?.let { sessionId ->
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }

        val mediaAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val outFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(outSampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minOutBuf = AudioTrack.getMinBufferSize(
            outSampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(12000)

        player = AudioTrack.Builder()
            .setAudioAttributes(mediaAttributes)
            .setAudioFormat(outFormat)
            .setBufferSizeInBytes(minOutBuf * 8)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        recorder?.startRecording()

        playbackJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            // 450ms pre-buffer at 24kHz 16-bit mono = 21,600 bytes to absorb 5G/Wi-Fi jitter
            val preBufferThreshold = 21600
            val jitterAccumulator = ByteArrayOutputStream(32768)
            var isTrackPlaying = false

            for (chunk in pcmQueue) {
                if (!isActive) break
                if (chunk.isEmpty()) {
                    if (jitterAccumulator.size() > 0) {
                        val tail = jitterAccumulator.toByteArray()
                        jitterAccumulator.reset()
                        writeToTrack(tail, startIfNeeded = true)
                    }
                    isTrackPlaying = false
                    isAssistantSpeaking = false
                    continue
                }

                isAssistantSpeaking = true
                if (!isTrackPlaying) {
                    jitterAccumulator.write(chunk)
                    if (jitterAccumulator.size() >= preBufferThreshold) {
                        val initialBurst = jitterAccumulator.toByteArray()
                        jitterAccumulator.reset()
                        writeToTrack(initialBurst, startIfNeeded = true)
                        isTrackPlaying = true
                    }
                } else {
                    writeToTrack(chunk, startIfNeeded = false)
                }
            }
        }

        recordJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(2048)
            var hangOverFrames = 0

            while (isActive) {
                val read = recorder?.read(buffer, 0, buffer.size) ?: -1
                if (read > 0 && !isMuted) {
                    val now = System.currentTimeMillis()
                    // Echo-gate: require higher voice energy while E.V is actively speaking so speaker bleed doesn't self-interrupt
                    val speakingCooldown = isAssistantSpeaking || (now - lastPlaybackWriteMs < 450L)
                    val threshold = if (speakingCooldown) 650 else 80

                    if (hasSpeechEnergy(buffer, read, threshold)) {
                        hangOverFrames = 26
                    }
                    if (hangOverFrames > 0) {
                        hangOverFrames--
                        val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                        onAudioChunkBase64(b64)
                    }
                }
            }
        }
    }

    fun playWakeChime() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
            scope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(180)
                tg.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun writeToTrack(bytes: ByteArray, startIfNeeded: Boolean) {
        try {
            val track = player ?: return
            if (track.state != AudioTrack.STATE_INITIALIZED) return
            if (startIfNeeded && track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            var offset = 0
            while (offset < bytes.size) {
                val written = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            lastPlaybackWriteMs = System.currentTimeMillis()
        } catch (_: Exception) {
        }
    }

    private fun requestTransientAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { }
            .build()

        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
        }
        focusRequest = null
    }

    private fun hasSpeechEnergy(pcm: ByteArray, len: Int, threshold: Int): Boolean {
        var sum = 0L
        var samples = 0
        var i = 0
        while (i + 1 < len) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort()
            sum += abs(sample.toInt())
            samples++
            i += 2
        }
        val avg = if (samples > 0) sum / samples else 0
        return avg > threshold
    }

    fun enqueuePcmBytes(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        pcmQueue.trySend(pcmBytes)
    }

    fun flushRemainingAudio() {
        pcmQueue.trySend(ByteArray(0))
    }

    fun clearPlaybackBuffer() {
        isAssistantSpeaking = false
        while (pcmQueue.tryReceive().isSuccess) {
        }
        try {
            player?.pause()
            player?.flush()
        } catch (_: Exception) {
        }
    }

    fun stop() {
        isAssistantSpeaking = false
        recordJob?.cancel()
        recordJob = null
        playbackJob?.cancel()
        playbackJob = null

        while (pcmQueue.tryReceive().isSuccess) {
        }

        try {
            echoCanceler?.release()
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        echoCanceler = null
        noiseSuppressor = null

        try {
            recorder?.stop()
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null

        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        abandonAudioFocus()
    }
}
