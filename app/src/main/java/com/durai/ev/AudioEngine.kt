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
import android.speech.tts.TextToSpeech
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class AudioEngine(
    context: Context,
    private val scope: CoroutineScope,
    private val onAudioChunkBase64: (String) -> Unit,
    private val onSpeechEnded: () -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var recordJob: Job? = null
    private var playbackJob: Job? = null

    private val pcmQueue = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    private var focusRequest: AudioFocusRequest? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    var isMuted: Boolean = true

    @Volatile
    var lastLiveAudioTimestamp: Long = 0L

    private val inSampleRate = 16000
    private val outSampleRate = 24000

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.06f)
                ttsReady = true
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        stopAudioStreams()
        requestTransientAudioFocus()

        val minInBuf = AudioRecord.getMinBufferSize(
            inSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            inSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minInBuf * 2
        )

        val speechAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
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
        ).coerceAtLeast(4800)

        player = AudioTrack.Builder()
            .setAudioAttributes(speechAttributes)
            .setAudioFormat(outFormat)
            .setBufferSizeInBytes(minOutBuf * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        player?.play()
        recorder?.startRecording()

        playbackJob = scope.launch(Dispatchers.IO) {
            for (pcmBytes in pcmQueue) {
                if (!isActive) break
                if (pcmBytes.isNotEmpty()) {
                    try {
                        val track = player
                        if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                track.play()
                            }
                            track.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_BLOCKING)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }

        recordJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(2048)
            var hangOverFrames = 0
            var wasSpeaking = false

            while (isActive) {
                val read = recorder?.read(buffer, 0, buffer.size) ?: -1
                if (read > 0 && !isMuted) {
                    if (hasSpeechEnergy(buffer, read)) {
                        hangOverFrames = 14
                        wasSpeaking = true
                    }
                    if (hangOverFrames > 0) {
                        hangOverFrames--
                        val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                        onAudioChunkBase64(b64)
                    } else if (wasSpeaking) {
                        wasSpeaking = false
                        onSpeechEnded()
                    }
                }
            }
        }
    }

    private fun requestTransientAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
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

    private fun hasSpeechEnergy(pcm: ByteArray, len: Int): Boolean {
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
        return avg > 85
    }

    fun enqueuePcmBytes(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        lastLiveAudioTimestamp = System.currentTimeMillis()
        pcmQueue.trySend(pcmBytes)
    }

    fun playPcmBase64(base64Audio: String) {
        try {
            val bytes = Base64.decode(base64Audio, Base64.DEFAULT)
            enqueuePcmBytes(bytes)
        } catch (_: Exception) {
        }
    }

    fun speakDirect(text: String) {
        if (!ttsReady || text.isBlank()) return
        requestTransientAudioFocus()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ev_direct")
    }

    fun speakFallbackIfSilent(text: String) {
        if (!ttsReady || text.isBlank()) return
        if (System.currentTimeMillis() - lastLiveAudioTimestamp > 1400L) {
            requestTransientAudioFocus()
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "ev_utterance")
        }
    }

    fun clearPlaybackBuffer() {
        while (pcmQueue.tryReceive().isSuccess) {
        }
        try {
            player?.pause()
            player?.flush()
            player?.play()
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    private fun stopAudioStreams() {
        recordJob?.cancel()
        recordJob = null
        playbackJob?.cancel()
        playbackJob = null

        while (pcmQueue.tryReceive().isSuccess) {
        }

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

    fun stop() {
        stopAudioStreams()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
    }
}
