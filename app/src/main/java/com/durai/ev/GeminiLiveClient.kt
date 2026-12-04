package com.durai.ev

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val apiKey: String,
    private val model: String,
    private val userMemory: String,
    private val onSetupComplete: () -> Unit,
    private val onAudioBytesOutput: (ByteArray) -> Unit,
    private val onTurnAudioFinished: () -> Unit,
    private val onTextOutput: (String, Boolean) -> Unit,
    private val onInterrupted: () -> Unit,
    private val onToolCall: (id: String, name: String, args: JSONObject) -> Unit,
    private val onStatusChange: (connected: Boolean, info: String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    var isConnected: Boolean = false
        private set
    var isSetupDone: Boolean = false
        private set

    private val pendingQueue = mutableListOf<String>()
    private val turnTextBuffer = StringBuilder()

    fun connect() {
        disconnect()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                isConnected = true
                sendSetupMessage(ws)
                onStatusChange(true, "Connecting to $model...")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                isConnected = false
                isSetupDone = false
                onStatusChange(false, "Closed ($code): $reason")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                isConnected = false
                isSetupDone = false
                if (code != 1000) {
                    onStatusChange(false, "Disconnected ($code): $reason")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                isSetupDone = false
                Log.e("EV_LIVE", "WebSocket failure", t)
                onStatusChange(false, "Network Error: ${t.message}")
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val toolsArray = JSONArray().put(
            JSONObject().put("functionDeclarations", buildToolDeclarations())
        )

        val memoryBlock = if (userMemory.isNotBlank()) "

ABOUT THE USER:
$userMemory" else ""
        val sysPrompt = "You are E.V, a personal autonomous Android AI assistant with full screen vision, touch control, " +
            "and hands-free phone call management.$memoryBlock

" +
            "INSTRUCTIONS:
" +
            "- Address the user naturally using their personal context above.
" +
            "- Always speak your answers clearly and concisely out loud, and confirm every action you complete.
" +
            "- When an incoming call arrives or the user asks to answer/pick up/decline/end a call, use manage_phone_call.
" +
            "- For standard apps, use get_screen_state. When inside a game (such as Carrom Disc Pool) or when get_screen_state " +
            "returns empty UI, call look_at_screen to read the labeled (X, Y) coordinate grid and use tap_coordinates or drag_gesture.
" +
            "- Never click payment, transfer, or account deletion buttons without explicit verbal confirmation."

        val genConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", "Puck")
                    )
                )
            )

        val setupPayload = JSONObject().put(
            "setup",
            JSONObject()
                .put("model", "models/$model")
                .put("generationConfig", genConfig)
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", sysPrompt))
                    )
                )
                .put("tools", toolsArray)
        )

        ws.send(setupPayload.toString())
    }

    private fun buildToolDeclarations(): JSONArray {
        return JSONArray()
            .put(
                JSONObject()
                    .put("name", "manage_phone_call")
                    .put("description", "Answers or ends/rejects an incoming or active phone call, and optionally turns speakerphone ON or OFF.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("action", JSONObject().put("type", "STRING").put("description", "ANSWER, END, or SPEAKER_ON"))
                            )
                            .put("required", JSONArray().put("action"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "get_screen_state")
                    .put("description", "Returns visible interactive UI elements on screen with text (t), description (d), clickable (c), editable (e), scrollable (s), and center coordinates (x, y).")
                    .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))
            )
            .put(
                JSONObject()
                    .put("name", "look_at_screen")
                    .put("description", "Captures a live screenshot with a labeled pixel coordinate grid overlay so you can read exact (X, Y) pixel coordinates of game pieces like the Carrom striker, pucks, and pockets.")
                    .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))
            )
            .put(
                JSONObject()
                    .put("name", "open_app")
                    .put("description", "Launches an installed Android app or game by name or package (e.g. 'Carrom Disc Pool', 'Subway Surfers', 'Subway City', 'WhatsApp', 'YouTube').")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("app_name", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("app_name"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "tap_coordinates")
                    .put("description", "Taps the screen at exact (x, y) pixel coordinates from the grid.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("x", JSONObject().put("type", "INTEGER"))
                                    .put("y", JSONObject().put("type", "INTEGER"))
                            )
                            .put("required", JSONArray().put("x").put("y"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "drag_gesture")
                    .put("description", "Performs a touch drag/pull gesture from (startX, startY) to (endX, endY) over durationMs using exact grid coordinates.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("startX", JSONObject().put("type", "INTEGER"))
                                    .put("startY", JSONObject().put("type", "INTEGER"))
                                    .put("endX", JSONObject().put("type", "INTEGER"))
                                    .put("endY", JSONObject().put("type", "INTEGER"))
                                    .put("durationMs", JSONObject().put("type", "INTEGER"))
                            )
                            .put("required", JSONArray().put("startX").put("startY").put("endX").put("endY"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "input_text")
                    .put("description", "Types text into a text field. Optionally provide (x, y) of the input field to focus it first.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("text", JSONObject().put("type", "STRING"))
                                    .put("x", JSONObject().put("type", "INTEGER"))
                                    .put("y", JSONObject().put("type", "INTEGER"))
                            )
                            .put("required", JSONArray().put("text"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "scroll_screen")
                    .put("description", "Scrolls or swipes the screen UP, DOWN, LEFT, or RIGHT.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("direction", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("direction"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "press_global")
                    .put("description", "Triggers a global Android navigation button: BACK, HOME, or RECENTS.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("action", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("action"))
                    )
            )
    }

    private fun sendOrQueue(payload: String) {
        if (isConnected && isSetupDone) {
            webSocket?.send(payload)
        } else {
            synchronized(pendingQueue) {
                if (pendingQueue.size < 10) {
                    pendingQueue.add(payload)
                }
            }
        }
    }

    private fun flushPendingQueue() {
        synchronized(pendingQueue) {
            for (msg in pendingQueue) {
                webSocket?.send(msg)
            }
            pendingQueue.clear()
        }
    }

    fun sendAudioChunk(base64Pcm: String) {
        if (!isConnected || !isSetupDone) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("data", base64Pcm)
                    .put("mimeType", "audio/pcm;rate=16000")
            )
        )
        webSocket?.send(msg.toString())
    }

    fun sendAudioStreamEnd() {
        if (!isConnected || !isSetupDone) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("audioStreamEnd", true)
        )
        webSocket?.send(msg.toString())
    }

    fun sendVisionFrame(base64Jpeg: String) {
        if (!isConnected || !isSetupDone) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("data", base64Jpeg)
                    .put("mimeType", "image/jpeg")
            )
        )
        webSocket?.send(msg.toString())
    }

    fun sendTextCommand(text: String, screenJson: String, screenshotB64: String? = null) {
        val parts = JSONArray()
        if (!screenshotB64.isNullOrEmpty()) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", screenshotB64)
                )
            )
        }
        val combined = "User request: $text\nVisible UI elements: $screenJson"
        parts.put(JSONObject().put("text", combined))

        val msg = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", parts)
                    )
                )
                .put("turnComplete", true)
        )
        sendOrQueue(msg.toString())
    }

    fun sendToolResponse(callId: String, functionName: String, resultJson: JSONObject) {
        if (!isConnected) return
        val msg = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", functionName)
                        .put("response", resultJson)
                )
            )
        )
        webSocket?.send(msg.toString())
    }

    private fun handleServerMessage(raw: String) {
        try {
            val json = JSONObject(raw)

            if (json.has("setupComplete")) {
                isSetupDone = true
                flushPendingQueue()
                onSetupComplete()
                onStatusChange(true, "E.V Live Ready ($model)")
                return
            }

            if (json.has("error")) {
                val errMsg = json.getJSONObject("error").optString("message", raw)
                onStatusChange(false, "API Error: $errMsg")
                return
            }

            if (json.has("serverContent")) {
                val sc = json.getJSONObject("serverContent")
                if (sc.optBoolean("interrupted", false)) {
                    turnTextBuffer.clear()
                    onInterrupted()
                }
                if (sc.has("outputTranscription")) {
                    val transcript = sc.getJSONObject("outputTranscription").optString("text", "")
                    if (transcript.isNotBlank()) {
                        turnTextBuffer.append(transcript)
                    }
                }
                if (sc.has("modelTurn")) {
                    val parts = sc.getJSONObject("modelTurn").optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            if (part.has("inlineData")) {
                                val inline = part.getJSONObject("inlineData")
                                val mime = inline.optString("mimeType", "")
                                val dataB64 = inline.optString("data", "")
                                if (dataB64.isNotEmpty() && (mime.startsWith("audio/pcm") || mime.startsWith("audio/"))) {
                                    val rawPcmBytes = Base64.decode(dataB64, Base64.DEFAULT)
                                    onAudioBytesOutput(rawPcmBytes)
                                }
                            } else if (part.has("text")) {
                                val txt = part.optString("text", "")
                                if (txt.isNotBlank()) {
                                    turnTextBuffer.append(txt)
                                }
                            }
                        }
                    }
                }
                if (sc.optBoolean("turnComplete", false)) {
                    onTurnAudioFinished()
                    val fullText = turnTextBuffer.toString().trim()
                    turnTextBuffer.clear()
                    if (fullText.isNotEmpty()) {
                        onTextOutput(fullText, true)
                    }
                }
            }

            if (json.has("toolCall")) {
                val calls = json.getJSONObject("toolCall").optJSONArray("functionCalls")
                if (calls != null) {
                    for (i in 0 until calls.length()) {
                        val call = calls.getJSONObject(i)
                        val id = call.getString("id")
                        val name = call.getString("name")
                        val args = call.optJSONObject("args") ?: JSONObject()
                        onToolCall(id, name, args)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("EV_LIVE", "Parse error", e)
        }
    }

    fun disconnect() {
        isConnected = false
        isSetupDone = false
        turnTextBuffer.clear()
        synchronized(pendingQueue) {
            pendingQueue.clear()
        }
        try {
            webSocket?.close(1000, "User paused")
        } catch (_: Exception) {
        }
        webSocket = null
    }
}
