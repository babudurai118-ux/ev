package com.durai.ev

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Base64
import android.view.Display
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class EVAccessibilityService : AccessibilityService() {

    companion object {
        var instance: EVAccessibilityService? = null
    }

    private lateinit var windowManager: WindowManager
    private var pillView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var inputView: View? = null

    private var isPaused = true
    private var isExecutingAction = false
    private var currentForegroundPackage = ""
    private var isCallRinging = false

    private val isSwiping = AtomicBoolean(false)

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var foregroundPollerJob: Job? = null

    private var liveClient: GeminiLiveClient? = null
    private var audioEngine: AudioEngine? = null
    private var localArcadeEngine: LocalArcadeEngine? = null
    private var wakeWordListener: WakeWordListener? = null
    private var telephonyCallback: TelephonyCallback? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        localArcadeEngine = LocalArcadeEngine(
            scope = serviceScope,
            captureFrame = { captureFastArcadeBitmap() },
            performSwipe = { dir -> performFastArcadeSwipe(dir) },
            performNormTap = { normX, normY ->
                val dm = resources.displayMetrics
                performTap(normX * dm.widthPixels, normY * dm.heightPixels)
            },
            isGestureBusy = { isSwiping.get() },
            onStateChange = { active, gameName ->
                mainHandler.post {
                    refreshOrbAppearance()
                    if (active) {
                        Toast.makeText(this, "E.V Bot Mode: $gameName", Toast.LENGTH_SHORT).show()
                        audioEngine?.speakDirect("Bot mode active for $gameName")
                    }
                }
            }
        )

        wakeWordListener = WakeWordListener(this) { trailingCommand ->
            handleHeyEvWakeup(trailingCommand)
        }

        registerCallStateObserver()
        showFloatingPill()
        startForegroundWindowPoller()
        syncWakeWordState()
    }

    fun onWakeWordSettingChanged(enabled: Boolean) {
        if (enabled && isPaused) {
            wakeWordListener?.start()
        } else {
            wakeWordListener?.stop()
        }
    }

    private fun syncWakeWordState() {
        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        val wakeEnabled = prefs.getBoolean("hey_ev_wakeup", true)
        if (isPaused && wakeEnabled) {
            wakeWordListener?.start()
        } else {
            wakeWordListener?.stop()
        }
    }

    private fun handleHeyEvWakeup(trailingCommand: String?) {
        mainHandler.post {
            Toast.makeText(this, "Hey E.V!", Toast.LENGTH_SHORT).show()
            if (isPaused) {
                unpauseEV(silentToast = true)
            }
            if (!trailingCommand.isNullOrBlank()) {
                val lower = trailingCommand.lowercase()
                if (isCallRinging && (lower.contains("answer") || lower.contains("pick") || lower.contains("accept") || lower.contains("call"))) {
                    val answered = answerIncomingCall()
                    audioEngine?.speakDirect(if (answered) "Answering your call" else "Could not answer call")
                    return@post
                }
                if (lower.contains("end call") || lower.contains("reject") || lower.contains("decline") || lower.contains("hang up")) {
                    endOrRejectCall()
                    audioEngine?.speakDirect("Call ended")
                    return@post
                }
                dispatchTextCommand(trailingCommand)
            } else {
                audioEngine?.speakDirect("Yes Durai?")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerCallStateObserver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    when (state) {
                        TelephonyManager.CALL_STATE_RINGING -> {
                            isCallRinging = true
                            // Ensure "Hey E.V" wake-word is listening during incoming calls so you can say "Hey E.V answer call"
                            val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
                            if (isPaused && prefs.getBoolean("hey_ev_wakeup", true)) {
                                wakeWordListener?.start()
                            }
                        }
                        TelephonyManager.CALL_STATE_OFFHOOK -> {
                            isCallRinging = false
                            // Mute E.V mic capture while you are talking on the call so it doesn't interrupt your conversation
                            audioEngine?.isMuted = true
                        }
                        TelephonyManager.CALL_STATE_IDLE -> {
                            isCallRinging = false
                            if (!isPaused) {
                                audioEngine?.isMuted = false
                            } else {
                                syncWakeWordState()
                            }
                        }
                    }
                }
            }
            telephonyCallback = cb
            tm.registerTelephonyCallback(mainExecutor, cb)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun answerIncomingCall(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            val telecom = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            telecom.acceptRingingCall()
            mainHandler.postDelayed({ enableSpeakerphone(true) }, 900L)
            true
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun endOrRejectCall(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            val telecom = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            telecom.endCall()
            true
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun enableSpeakerphone(on: Boolean) {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = on
        } catch (_: Exception) {
        }
    }

    private fun startForegroundWindowPoller() {
        foregroundPollerJob?.cancel()
        foregroundPollerJob = serviceScope.launch(Dispatchers.Main) {
            while (isActive) {
                val root = rootInActiveWindow
                val pkg = root?.packageName?.toString().orEmpty()
                if (pkg.isNotEmpty() && pkg != packageName && pkg != "com.android.systemui") {
                    currentForegroundPackage = pkg
                    evaluateForegroundAppMode(pkg, root.childCount)
                }
                delay(1200L)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui") return
        val childCount = rootInActiveWindow?.childCount ?: 0
        if (pkg != currentForegroundPackage) {
            currentForegroundPackage = pkg
        }
        evaluateForegroundAppMode(pkg, childCount)
    }

    private fun evaluateForegroundAppMode(pkg: String, rootChildCount: Int) {
        if (isPaused) {
            localArcadeEngine?.stop()
            return
        }
        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        val autoArcade = prefs.getBoolean("auto_arcade_bot", true)
        val engine = localArcadeEngine ?: return

        val isGame = autoArcade && engine.isGamePackage(this, pkg, packageName, rootChildCount)
        if (isGame) {
            if (!engine.isRunning) {
                val displayName = engine.getGameDisplayName(this, pkg)
                engine.start(displayName)
            }
        } else if (engine.isRunning) {
            engine.stop()
            refreshOrbAppearance()
        }
    }

    override fun onInterrupt() {
        pauseEV()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            System.gc()
        }
    }

    fun refreshOrbAppearance() {
        mainHandler.post {
            val root = pillView ?: return@post
            val iv = root.findViewById<ImageView>(R.id.ivPillImage)
            val tv = root.findViewById<TextView>(R.id.tvPillLabel)
            OrbStyleManager.applyStyle(
                context = this,
                container = root,
                imageView = iv,
                labelView = tv,
                isPaused = isPaused,
                isExecuting = isExecutingAction,
                isLocalBotActive = localArcadeEngine?.isRunning == true
            )
            pillParams?.let { windowManager.updateViewLayout(root, it) }
        }
    }

    private fun showFloatingPill() {
        if (pillView != null) return
        pillView = LayoutInflater.from(this).inflate(R.layout.overlay_pill, null)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 320
        }
        pillParams = params

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isPaused) unpauseEV() else pauseEV()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                showKeyboardInput()
                return true
            }
        })

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        pillView?.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(pillView, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(pillView, params)
        refreshOrbAppearance()
    }

    private fun unpauseEV(silentToast: Boolean = false) {
        val prefs = getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val userMemory = prefs.getString("user_memory", MainActivity.DEFAULT_USER_MEMORY).orEmpty()
        var model = prefs.getString("gemini_model", "gemini-3.8-live").orEmpty()
        if (model == "gemini-4-live" || model.isEmpty()) {
            model = "gemini-3.8-live"
            prefs.edit().putString("gemini_model", model).apply()
        }

        if (apiKey.isEmpty()) {
            Toast.makeText(this, "Set Gemini API Key in E.V app first", Toast.LENGTH_SHORT).show()
            return
        }

        // Release WakeWordListener mic lock before starting full-duplex AudioRecord
        wakeWordListener?.stop()

        isPaused = false
        isSwiping.set(false)
        refreshOrbAppearance()
        EVForegroundService.start(this)

        if (audioEngine == null) {
            audioEngine = AudioEngine(
                context = this,
                scope = serviceScope,
                onAudioChunkBase64 = { b64Audio ->
                    if (localArcadeEngine?.isRunning != true) {
                        liveClient?.sendAudioChunk(b64Audio)
                    }
                },
                onSpeechEnded = {
                    if (localArcadeEngine?.isRunning != true) {
                        liveClient?.sendAudioStreamEnd()
                    }
                }
            )
        }
        audioEngine?.isMuted = false
        audioEngine?.start()

        if (liveClient == null || liveClient?.isConnected == false) {
            liveClient = GeminiLiveClient(
                apiKey = apiKey,
                model = model,
                userMemory = userMemory,
                onSetupComplete = {
                    mainHandler.post {
                        if (!silentToast) {
                            Toast.makeText(this, "E.V Live Ready", Toast.LENGTH_SHORT).show()
                            audioEngine?.speakDirect("E.V online")
                        }
                    }
                },
                onAudioBytesOutput = { rawPcmBytes ->
                    audioEngine?.enqueuePcmBytes(rawPcmBytes)
                },
                onTurnAudioFinished = {
                    audioEngine?.flushRemainingAudio()
                },
                onTextOutput = { fullReply, isTurnEnd ->
                    val forceVoice = prefs.getBoolean("force_voice_reply", true)
                    if (isTurnEnd && forceVoice) {
                        audioEngine?.speakFallbackIfSilent(fullReply)
                    }
                },
                onInterrupted = {
                    audioEngine?.clearPlaybackBuffer()
                },
                onToolCall = { id, name, args ->
                    handleToolCall(id, name, args)
                },
                onStatusChange = { connected, info ->
                    mainHandler.post {
                        if (!connected && !isPaused) {
                            Toast.makeText(this, "E.V: $info", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )
            liveClient?.connect()
        }

        val root = rootInActiveWindow
        val activePkg = root?.packageName?.toString() ?: currentForegroundPackage
        if (activePkg.isNotEmpty() && activePkg != packageName) {
            currentForegroundPackage = activePkg
            evaluateForegroundAppMode(activePkg, root?.childCount ?: 0)
        }
    }

    private fun pauseEV() {
        isPaused = true
        isExecutingAction = false
        isSwiping.set(false)
        localArcadeEngine?.stop()
        audioEngine?.isMuted = true
        audioEngine?.stop()
        audioEngine = null
        liveClient?.disconnect()
        liveClient = null
        EVForegroundService.stop(this)
        refreshOrbAppearance()
        Toast.makeText(this, "E.V Paused (Hey E.V Standby)", Toast.LENGTH_SHORT).show()
        syncWakeWordState()
    }

    private fun showKeyboardInput() {
        if (inputView != null) return
        inputView = LayoutInflater.from(this).inflate(R.layout.overlay_input, null)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val etCommand = inputView!!.findViewById<EditText>(R.id.etCommand)
        val btnSend = inputView!!.findViewById<Button>(R.id.btnSendCmd)
        val btnClose = inputView!!.findViewById<Button>(R.id.btnCloseCmd)

        btnSend.setOnClickListener {
            val cmd = etCommand.text.toString().trim()
            closeKeyboardInput()
            if (cmd.isNotEmpty()) {
                dispatchTextCommand(cmd)
            }
        }

        btnClose.setOnClickListener { closeKeyboardInput() }

        windowManager.addView(inputView, params)
        etCommand.requestFocus()
    }

    private fun closeKeyboardInput() {
        inputView?.let {
            windowManager.removeView(it)
            inputView = null
        }
    }

    private fun dispatchTextCommand(cmd: String) {
        serviceScope.launch {
            val screenJson = UITreeParser.parseActiveWindow(rootInActiveWindow)
            val needsVision = screenJson == "[]" ||
                cmd.contains("screen", ignoreCase = true) ||
                cmd.contains("play", ignoreCase = true) ||
                cmd.contains("shoot", ignoreCase = true) ||
                cmd.contains("carrom", ignoreCase = true) ||
                cmd.contains("look", ignoreCase = true)

            val shotB64 = if (needsVision) captureGriddedScreenshotJpegBase64() else null

            if (isPaused || liveClient?.isConnected != true) {
                unpauseEV(silentToast = true)
            }
            liveClient?.sendTextCommand(cmd, screenJson, shotB64)
        }
    }

    private fun handleToolCall(callId: String, name: String, args: JSONObject) {
        if (isPaused) return
        serviceScope.launch {
            isExecutingAction = true
            refreshOrbAppearance()

            val result = JSONObject()
            try {
                when (name) {
                    "manage_phone_call" -> {
                        val act = args.optString("action", "ANSWER").uppercase()
                        val ok = when (act) {
                            "ANSWER" -> answerIncomingCall()
                            "END" -> endOrRejectCall()
                            "SPEAKER_ON" -> {
                                enableSpeakerphone(true)
                                true
                            }
                            else -> false
                        }
                        result.put("success", ok)
                        result.put("action", act)
                    }
                    "get_screen_state" -> {
                        val tree = UITreeParser.parseActiveWindow(rootInActiveWindow)
                        result.put("elements", tree)
                        if (tree == "[]") {
                            result.put("hint", "UI tree is empty (likely a game or canvas). Call look_at_screen to see the coordinate-gridded screenshot.")
                        }
                    }
                    "look_at_screen" -> {
                        val b64 = captureGriddedScreenshotJpegBase64()
                        val dm = resources.displayMetrics
                        if (b64 != null) {
                            liveClient?.sendVisionFrame(b64)
                            result.put("screen_width", dm.widthPixels)
                            result.put("screen_height", dm.heightPixels)
                            result.put("status", "Gridded screenshot sent. Read the exact (X,Y) labels on the grid to aim/tap/drag.")
                        } else {
                            result.put("error", "Screenshot unavailable. Tell user to tap HyperOS Root Grants in E.V app.")
                        }
                    }
                    "open_app" -> {
                        val appQuery = args.optString("app_name", "")
                        val launched = launchAppByNameOrPackage(appQuery)
                        delay(1300)
                        result.put("launched", launched)
                        result.put("screen_after", UITreeParser.parseActiveWindow(rootInActiveWindow))
                    }
                    "tap_coordinates" -> {
                        val x = args.optInt("x", -1)
                        val y = args.optInt("y", -1)
                        val sensitive = UITreeParser.isSensitiveTarget(rootInActiveWindow, x, y)
                        if (sensitive != null) {
                            result.put("blocked", true)
                            result.put("reason", "Sensitive action detected ($sensitive). Ask user for confirmation first.")
                        } else if (x >= 0 && y >= 0) {
                            performTap(x.toFloat(), y.toFloat())
                            delay(850)
                            result.put("tapped", true)
                            result.put("screen_after", UITreeParser.parseActiveWindow(rootInActiveWindow))
                        } else {
                            result.put("error", "Invalid coordinates")
                        }
                    }
                    "drag_gesture" -> {
                        val sx = args.optInt("startX", -1)
                        val sy = args.optInt("startY", -1)
                        val ex = args.optInt("endX", -1)
                        val ey = args.optInt("endY", -1)
                        val dur = args.optLong("durationMs", 480L).coerceIn(100L, 2000L)
                        if (sx >= 0 && sy >= 0 && ex >= 0 && ey >= 0) {
                            performDrag(sx.toFloat(), sy.toFloat(), ex.toFloat(), ey.toFloat(), dur)
                            delay(dur + 1200L)
                            captureGriddedScreenshotJpegBase64()?.let { liveClient?.sendVisionFrame(it) }
                            result.put("dragged", true)
                        } else {
                            result.put("error", "Invalid drag coordinates")
                        }
                    }
                    "input_text" -> {
                        val text = args.optString("text", "")
                        val x = args.optInt("x", -1)
                        val y = args.optInt("y", -1)
                        if (x >= 0 && y >= 0) {
                            performTap(x.toFloat(), y.toFloat())
                            delay(450)
                        }
                        val ok = performTextInput(text)
                        delay(600)
                        result.put("typed", ok)
                        result.put("screen_after", UITreeParser.parseActiveWindow(rootInActiveWindow))
                    }
                    "scroll_screen" -> {
                        val dir = args.optString("direction", "DOWN").uppercase()
                        performScroll(dir)
                        delay(750)
                        result.put("scrolled", dir)
                        result.put("screen_after", UITreeParser.parseActiveWindow(rootInActiveWindow))
                    }
                    "press_global" -> {
                        val act = args.optString("action", "BACK").uppercase()
                        val code = when (act) {
                            "HOME" -> GLOBAL_ACTION_HOME
                            "RECENTS" -> GLOBAL_ACTION_RECENTS
                            else -> GLOBAL_ACTION_BACK
                        }
                        performGlobalAction(code)
                        delay(700)
                        result.put("pressed", act)
                        result.put("screen_after", UITreeParser.parseActiveWindow(rootInActiveWindow))
                    }
                    else -> {
                        result.put("error", "Unknown tool: $name")
                    }
                }
            } catch (e: Exception) {
                result.put("error", e.message ?: "Execution failure")
            }

            liveClient?.sendToolResponse(callId, name, result)
            isExecutingAction = false
            refreshOrbAppearance()
        }
    }

    private suspend fun captureFastArcadeBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val hwBufferAndSpace = suspendCancellableCoroutine<Pair<android.hardware.HardwareBuffer, android.graphics.ColorSpace?>?> { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            if (cont.isActive) {
                                cont.resume(Pair(screenshot.hardwareBuffer, screenshot.colorSpace))
                            } else {
                                screenshot.hardwareBuffer.close()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        } ?: return null

        return withContext(Dispatchers.Default) {
            val (hb, cs) = hwBufferAndSpace
            val hwBmp = Bitmap.wrapHardwareBuffer(hb, cs)
            hb.close()
            if (hwBmp == null) return@withContext null
            val softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
            hwBmp.recycle()

            val isLandscape = softBmp.width > softBmp.height
            val targetW = if (isLandscape) 256 else 144
            val targetH = if (isLandscape) 144 else 256
            val scaled = Bitmap.createScaledBitmap(softBmp, targetW, targetH, false)
            if (scaled != softBmp) softBmp.recycle()
            scaled
        }
    }

    private suspend fun captureAspectAwareBitmap(shortEdgePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hb = screenshot.hardwareBuffer
                            val cs = screenshot.colorSpace
                            val hwBmp = Bitmap.wrapHardwareBuffer(hb, cs)
                            hb.close()
                            if (hwBmp != null) {
                                val softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp.recycle()
                                val origW = softBmp.width
                                val origH = softBmp.height
                                val scale = shortEdgePx.toFloat() / minOf(origW, origH).coerceAtLeast(1)
                                val targetW = (origW * scale).toInt().coerceAtLeast(80)
                                val targetH = (origH * scale).toInt().coerceAtLeast(80)
                                val scaled = Bitmap.createScaledBitmap(softBmp, targetW, targetH, true)
                                if (scaled != softBmp) softBmp.recycle()
                                if (cont.isActive) cont.resume(scaled)
                            } else {
                                if (cont.isActive) cont.resume(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private suspend fun captureGriddedScreenshotJpegBase64(): String? {
        val rawBmp = captureAspectAwareBitmap(640) ?: return null
        val dm = resources.displayMetrics
        val realW = dm.widthPixels
        val realH = dm.heightPixels

        val mutableBmp = rawBmp.copy(Bitmap.Config.ARGB_8888, true)
        rawBmp.recycle()

        val canvas = Canvas(mutableBmp)
        val w = mutableBmp.width.toFloat()
        val h = mutableBmp.height.toFloat()

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(115, 0, 229, 255)
            strokeWidth = 1.5f
        }
        val bgPaint = Paint().apply {
            color = Color.argb(175, 0, 0, 0)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 245, 255)
            textSize = 16f
            isFakeBoldText = true
        }

        for (i in 1..4) {
            val gx = (w * i) / 5f
            val realX = (realW * i) / 5
            canvas.drawLine(gx, 0f, gx, h, linePaint)
            canvas.drawRect(gx + 2f, 4f, gx + 54f, 24f, bgPaint)
            canvas.drawText("x=$realX", gx + 4f, 20f, textPaint)

            val gy = (h * i) / 5f
            val realY = (realH * i) / 5
            canvas.drawLine(0f, gy, w, gy, linePaint)
            canvas.drawRect(4f, gy - 20f, 62f, gy - 2f, bgPaint)
            canvas.drawText("y=$realY", 6f, gy - 6f, textPaint)
        }

        return try {
            val out = ByteArrayOutputStream()
            mutableBmp.compress(Bitmap.CompressFormat.JPEG, 72, out)
            mutableBmp.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            mutableBmp.recycle()
            null
        }
    }

    private fun launchAppByNameOrPackage(query: String): Boolean {
        val pm = packageManager
        val normalized = query.trim().lowercase()

        val packageAliases = mapOf(
            "subway surf" to "com.kiloo.subwaysurf",
            "subway surfers" to "com.kiloo.subwaysurf",
            "carrom" to "com.miniclip.carrom",
            "carrom disc pool" to "com.miniclip.carrom",
            "temple run" to "com.imangi.templerun2",
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube"
        )

        val aliasPkg = packageAliases.entries.firstOrNull { normalized.contains(it.key) }?.value
        if (aliasPkg != null) {
            pm.getLaunchIntentForPackage(aliasPkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(it)
                return true
            }
        }

        pm.getLaunchIntentForPackage(query.trim())?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
            return true
        }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().equals(query.trim(), ignoreCase = true)
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().contains(query.trim(), ignoreCase = true)
        }

        if (match != null) {
            val launchIntent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
                return true
            }
        }
        return false
    }

    private fun performTap(x: Float, y: Float) {
        if (!isSwiping.compareAndSet(false, true)) return
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 45)
        val dispatched = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    isSwiping.set(false)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    isSwiping.set(false)
                }
            },
            mainHandler
        )
        if (!dispatched) isSwiping.set(false)
    }

    private fun performDrag(sx: Float, sy: Float, ex: Float, ey: Float, durationMs: Long) {
        if (!isSwiping.compareAndSet(false, true)) return
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val dispatched = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    isSwiping.set(false)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    isSwiping.set(false)
                }
            },
            mainHandler
        )
        if (!dispatched) isSwiping.set(false)
    }

    private fun performFastArcadeSwipe(direction: String) {
        if (!isSwiping.compareAndSet(false, true)) return
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels * 0.60f
        val path = Path()
        when (direction) {
            "UP" -> {
                path.moveTo(cx, cy + 120f)
                path.lineTo(cx, cy - 180f)
            }
            "DOWN" -> {
                path.moveTo(cx, cy - 120f)
                path.lineTo(cx, cy + 180f)
            }
            "LEFT" -> {
                path.moveTo(cx + 140f, cy)
                path.lineTo(cx - 140f, cy)
            }
            "RIGHT" -> {
                path.moveTo(cx - 140f, cy)
                path.lineTo(cx + 140f, cy)
            }
            else -> {
                isSwiping.set(false)
                return
            }
        }

        val stroke = GestureDescription.StrokeDescription(path, 0, 55L)
        val dispatched = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    isSwiping.set(false)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    isSwiping.set(false)
                }
            },
            mainHandler
        )
        if (!dispatched) isSwiping.set(false)
    }

    private fun performScroll(direction: String) {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        val path = Path()
        when (direction) {
            "UP" -> {
                path.moveTo(cx, cy * 1.3f)
                path.lineTo(cx, cy * 0.65f)
            }
            "LEFT" -> {
                path.moveTo(cx * 1.45f, cy)
                path.lineTo(cx * 0.55f, cy)
            }
            "RIGHT" -> {
                path.moveTo(cx * 0.55f, cy)
                path.lineTo(cx * 1.45f, cy)
            }
            else -> {
                path.moveTo(cx, cy * 0.65f)
                path.lineTo(cx, cy * 1.3f)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 180)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun performTextInput(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        foregroundPollerJob?.cancel()
        wakeWordListener?.stop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            telephonyCallback?.let {
                try {
                    (getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).unregisterTelephonyCallback(it)
                } catch (_: Exception) {
                }
            }
        }
        pauseEV()
        audioEngine?.shutdown()
        serviceScope.cancel()
        pillView?.let { windowManager.removeView(it) }
        closeKeyboardInput()
    }
}
