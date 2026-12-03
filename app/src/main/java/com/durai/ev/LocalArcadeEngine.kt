package com.durai.ev

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * High-speed on-device computer vision reflex engine for Subway Surfers & Temple Run.
 * 1. Auto-detects Menu / Game Over / "Tap to Play" screens and taps PLAY automatically.
 * 2. During active runs, tracks 3-lane background scroll baselines + vertical obstacle height
 *    (full train vs low barrier vs high barrier) to choose LEFT / RIGHT / UP / DOWN with ~22ms latency.
 */
class LocalArcadeEngine(
    private val scope: CoroutineScope,
    private val captureFrame: suspend () -> Bitmap?,
    private val performSwipe: (dir: String) -> Unit,
    private val performTapAt: (x: Float, y: Float) -> Unit,
    private val onStateChange: (active: Boolean, gameName: String) -> Unit
) {
    private var loopJob: Job? = null
    var isRunning: Boolean = false
        private set

    private var currentLane = 1 // 0 = Left, 1 = Center, 2 = Right
    private var lastActionTime = 0L
    private var lastPlayTapTime = 0L
    private var stagnantFrameCount = 0
    private var prevCenterHash = 0

    // Adaptive baseline luminance for open track in each of the 3 lanes
    private val laneBaseLum = FloatArray(3) { -1f }

    private val fastArcadePackages = mapOf(
        "com.kiloo.subwaysurf" to "Subway Surfers",
        "com.imangi.templerun" to "Temple Run",
        "com.imangi.templerun2" to "Temple Run 2",
        "com.fingersoft.hillclimb" to "Hill Climb Racing",
        "com.robtopx.geometryjump" to "Geometry Dash"
    )

    fun isFastArcadePackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return fastArcadePackages.keys.any { lower.contains(it) } ||
            lower.contains("subwaysurf") ||
            lower.contains("templerun") ||
            lower.contains("runner")
    }

    fun getGameDisplayName(pkg: String): String {
        val lower = pkg.lowercase()
        return fastArcadePackages.entries.firstOrNull { lower.contains(it.key) }?.value ?: "Arcade Runner"
    }

    fun start(pkg: String) {
        if (isRunning) return
        isRunning = true
        currentLane = 1
        stagnantFrameCount = 0
        prevCenterHash = 0
        for (i in 0..2) laneBaseLum[i] = -1f

        val label = getGameDisplayName(pkg)
        onStateChange(true, label)

        loopJob = scope.launch(Dispatchers.Default) {
            // Brief wait on launch so game splash finishes
            delay(900)
            while (isActive && isRunning) {
                val frame = captureFrame()
                if (frame != null) {
                    processFrame(frame)
                    frame.recycle()
                }
                // 85ms cycle (~12 FPS full-frame CV analysis)
                delay(85)
            }
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w < 80 || h < 120) return

        val now = System.currentTimeMillis()

        // 1. Detect static Menu / "Tap to Play" / Game Over screen by checking if center track motion stopped
        var centerHash = 0
        val sampleXs = intArrayOf((w * 0.30f).toInt(), (w * 0.50f).toInt(), (w * 0.70f).toInt())
        val sampleYs = intArrayOf((h * 0.45f).toInt(), (h * 0.58f).toInt(), (h * 0.70f).toInt())
        for (sx in sampleXs) {
            for (sy in sampleYs) {
                val p = bmp.getPixel(sx, sy)
                centerHash = centerHash * 31 + ((Color.red(p) shr 4) shl 8) + ((Color.green(p) shr 4) shl 4) + (Color.blue(p) shr 4)
            }
        }

        if (abs(centerHash - prevCenterHash) < 25) {
            stagnantFrameCount++
        } else {
            stagnantFrameCount = 0
        }
        prevCenterHash = centerHash

        // If screen is static for ~1.1s (Menu, Tap to Play, or Save Me / Play Again), tap the Play button zone!
        if (stagnantFrameCount >= 12 && (now - lastPlayTapTime > 2200L)) {
            stagnantFrameCount = 0
            lastPlayTapTime = now
            currentLane = 1
            for (i in 0..2) laneBaseLum[i] = -1f

            // In Subway Surfers:
            // - Lower-right green PLAY button sits around (0.72w, 0.84h)
            // - Center "Tap to Play" / "Play Again" sits around (0.50w, 0.78h)
            // Alternate taps between both hotspots so any menu state starts immediately
            val tapLowerRight = ((now / 2200L) % 2L == 0L)
            val tapX = if (tapLowerRight) w * 0.72f else w * 0.50f
            val tapY = if (tapLowerRight) h * 0.84f else h * 0.78f
            performTapAt(tapX, tapY)
            return
        }

        // 2. Active Run Obstacle Avoidance (3 Lanes: Left=0, Center=1, Right=2)
        // Perspective-corrected Subway Surfers track corridors in lookahead zone (44% to 74% height)
        val laneTopX = floatArrayOf(w * 0.33f, w * 0.50f, w * 0.67f)
        val laneBotX = floatArrayOf(w * 0.21f, w * 0.50f, w * 0.79f)

        val yTop = (h * 0.44f).toInt()
        val yMid = (h * 0.58f).toInt()
        val yBot = (h * 0.74f).toInt()
        val rows = 12
        val yStep = ((yBot - yTop) / rows).coerceAtLeast(1)

        val laneThreat = IntArray(3)
        val highZoneThreat = IntArray(3) // Upper part of obstacle (tall train vs overhead barrier)
        val lowZoneThreat = IntArray(3)  // Lower part of obstacle (low jumpable hurdle vs train front)

        for (lane in 0..2) {
            var totalDev = 0
            var upperDev = 0
            var lowerDev = 0
            var rowIdx = 0
            var y = yTop
            while (y <= yBot && rowIdx < rows) {
                val t = rowIdx.toFloat() / (rows - 1).coerceAtLeast(1)
                val x = (laneTopX[lane] * (1f - t) + laneBotX[lane] * t).toInt().coerceIn(2, w - 3)

                // Sample 3-pixel horizontal strip for noise immunity
                var stripLum = 0
                var trainColorBonus = 0
                for (dx in -2..2 step 2) {
                    val px = bmp.getPixel(x + dx, y)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    stripLum += (r * 3 + g * 6 + b) / 10

                    // Subway Surfers train & barrier colors: bright red/orange fronts, yellow/white hazard stripes, dark tunnel walls
                    val isRedTrain = (r > 165 && g < 85 && b < 85)
                    val isYellowHazard = (r > 195 && g > 165 && b < 75)
                    val isBlueTrain = (b > 165 && r < 85 && g < 120)
                    if (isRedTrain || isYellowHazard || isBlueTrain) {
                        trainColorBonus += 35
                    }
                }
                val avgLum = stripLum / 3f

                if (laneBaseLum[lane] < 0f) {
                    laneBaseLum[lane] = avgLum
                }

                val dev = abs(avgLum - laneBaseLum[lane]).toInt() + trainColorBonus
                totalDev += dev
                if (y < yMid) upperDev += dev else lowerDev += dev

                // Slowly adapt baseline to lighting changes when deviation is small
                if (dev < 38) {
                    laneBaseLum[lane] = laneBaseLum[lane] * 0.92f + avgLum * 0.08f
                }

                y += yStep
                rowIdx++
            }
            laneThreat[lane] = totalDev
            highZoneThreat[lane] = upperDev
            lowZoneThreat[lane] = lowerDev
        }

        // Cool-down between consecutive swipes (210ms allows crisp consecutive lane dodges)
        if (now - lastActionTime < 210L) return

        val dangerThreshold = 460
        if (laneThreat[currentLane] > dangerThreshold) {
            // Pick safest neighboring lane first
            val bestAdjacent = when (currentLane) {
                0 -> if (laneThreat[1] < dangerThreshold - 60) 1 else -1
                2 -> if (laneThreat[1] < dangerThreshold - 60) 1 else -1
                else -> {
                    val leftSafe = laneThreat[0] < dangerThreshold - 60
                    val rightSafe = laneThreat[2] < dangerThreshold - 60
                    when {
                        leftSafe && rightSafe -> if (laneThreat[0] <= laneThreat[2]) 0 else 2
                        leftSafe -> 0
                        rightSafe -> 2
                        else -> -1
                    }
                }
            }

            lastActionTime = now
            when {
                bestAdjacent != -1 && bestAdjacent < currentLane -> {
                    currentLane = bestAdjacent
                    performSwipe("LEFT")
                }
                bestAdjacent != -1 && bestAdjacent > currentLane -> {
                    currentLane = bestAdjacent
                    performSwipe("RIGHT")
                }
                // If adjacent lanes are also blocked, check whether obstacle is high (roll DOWN) or low (jump UP)
                highZoneThreat[currentLane] > lowZoneThreat[currentLane] * 1.45 -> {
                    performSwipe("DOWN")
                }
                else -> {
                    performSwipe("UP")
                }
            }
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        loopJob?.cancel()
        loopJob = null
        onStateChange(false, "")
    }
}
