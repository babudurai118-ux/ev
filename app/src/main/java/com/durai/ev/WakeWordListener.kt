package com.durai.ev

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import java.util.Locale

class WakeWordListener(
    private val context: Context,
    private val onWakePhraseDetected: (trailingCommand: String?) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false

    private val wakeTriggers = listOf(
        "hey ev", "hey e.v", "hey e v", "hey heavy",
        "hey ivy", "hey eevee", "hey tv", "ok ev", "okay ev"
    )

    fun start() {
        mainHandler.post {
            if (isListening) return@post
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return@post
            }
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                return@post
            }
            isListening = true
            startCycle()
        }
    }

    private fun startCycle() {
        if (!isListening) return
        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (isListening) {
                            val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200L else 550L
                            mainHandler.postDelayed({ startCycle() }, backoff)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        if (checkMatches(matches)) return
                        if (isListening) {
                            mainHandler.postDelayed({ startCycle() }, 300L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        checkMatches(matches)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toString())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            if (isListening) {
                mainHandler.postDelayed({ startCycle() }, 1500L)
            }
        }
    }

    private fun checkMatches(matches: List<String>): Boolean {
        for (raw in matches) {
            val lower = raw.lowercase().trim()
            val hit = wakeTriggers.firstOrNull { lower.contains(it) }
            if (hit != null) {
                val idx = lower.indexOf(hit) + hit.length
                val trailing = if (idx < raw.length) raw.substring(idx).trim(',', '.', ' ') else ""
                stop()
                onWakePhraseDetected(trailing.ifBlank { null })
                return true
            }
        }
        return false
    }

    fun stop() {
        mainHandler.post {
            isListening = false
            mainHandler.removeCallbacksAndMessages(null)
            try {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
            }
            recognizer = null
        }
    }
}
