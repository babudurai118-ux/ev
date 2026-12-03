package com.durai.ev

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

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

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var liveClient: GeminiLiveClient? = null
    private var audioEngine: AudioEngine? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        showFloatingPill()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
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
                isExecuting = isExecutingAction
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
        var model = prefs.getString("gemini_model", "gemini-3.8-live").orEmpty()
        if (model == "gemini-4-live") {
            model = "gemini-3.8-live"
            prefs.edit().putString("gemini_model", model).apply()
        }

        if (apiKey.isEmpty()) {
            Toast.makeText(this, "Set Gemini API Key in E.V app first", Toast.LENGTH_SHORT).show()
            return
        }

        isPaused = false
        refreshOrbAppearance()
        EVForegroundService.start(this)

        if (audioEngine == null) {
            audioEngine = AudioEngine(serviceScope) { b64Audio ->
                liveClient?.sendAudioChunk(b64Audio)
            }
        }
        audioEngine?.isMuted = false
        audioEngine?.start()

        if (liveClient == null || liveClient?.isConnected == false) {
            liveClient = GeminiLiveClient(
                apiKey = apiKey,
                model = model,
                onSetupComplete = {
                    mainHandler.post {
                        if (!silentToast) {
                            Toast.makeText(this, "E.V Live Ready", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onAudioOutput = { pcmB64 ->
                    audioEngine?.playPcmBase64(pcmB64)
                },
                onTextOutput = { _ -> },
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
    }

    private fun pauseEV() {
        isPaused = true
        isExecutingAction = false
        audioEngine?.isMuted = true
        audioEngine?.stop()
        audioEngine = null
        liveClient?.disconnect()
        liveClient = null
        EVForegroundService.stop(this)
        refreshOrbAppearance()
        Toast.makeText(this, "E.V Paused", Toast.LENGTH_SHORT).show()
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
        val screenJson = UITreeParser.parseActiveWindow(rootInActiveWindow)
        if (isPaused || liveClient?.isConnected != true) {
            unpauseEV(silentToast = true)
        }
        // Queues automatically if handshake is still completing, then flushes on setupComplete
        liveClient?.sendTextCommand(cmd, screenJson)
    }

    private fun handleToolCall(callId: String, name: String, args: JSONObject) {
        if (isPaused) return
        serviceScope.launch {
            isExecutingAction = true
            refreshOrbAppearance()

            val result = JSONObject()
            try {
                when (name) {
                    "get_screen_state" -> {
                        val tree = UITreeParser.parseActiveWindow(rootInActiveWindow)
                        result.put("elements", tree)
                    }
                    "open_app" -> {
                        val appQuery = args.optString("app_name", "")
                        val launched = launchAppByNameOrPackage(appQuery)
                        delay(1200)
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

    private fun launchAppByNameOrPackage(query: String): Boolean {
        val pm = packageManager
        pm.getLaunchIntentForPackage(query)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
            return true
        }
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().equals(query, ignoreCase = true)
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().contains(query, ignoreCase = true)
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
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun performScroll(direction: String) {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        val path = Path()
        when (direction) {
            "UP" -> {
                path.moveTo(cx, cy * 0.6f)
                path.lineTo(cx, cy * 1.4f)
            }
            "LEFT" -> {
                path.moveTo(cx * 1.5f, cy)
                path.lineTo(cx * 0.5f, cy)
            }
            "RIGHT" -> {
                path.moveTo(cx * 0.5f, cy)
                path.lineTo(cx * 1.5f, cy)
            }
            else -> {
                path.moveTo(cx, cy * 1.4f)
                path.lineTo(cx, cy * 0.6f)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 280)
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
        pauseEV()
        serviceScope.cancel()
        pillView?.let { windowManager.removeView(it) }
        closeKeyboardInput()
    }
}
