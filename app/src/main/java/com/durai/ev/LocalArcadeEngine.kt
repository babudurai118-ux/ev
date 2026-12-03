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

        val label = getGameDisplayName(pkg)
        onStateChange(true, label)

        loopJob = scope.launch(Dispatchers.Default) {
            delay(800)
            while (isActive && isRunning) {
                val frame = captureFrame()
                if (frame != null) {
                    processFrame(frame)
                    frame.recycle()
                }
                delay(75)
            }
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w < 80 || h < 120) return

        val now = System.currentTimeMillis()

        // 1. Detect Menu / Tap to Play / Game Over / Save Me static screen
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

        if (stagnantFrameCount >= 11 && (now - lastPlayTapTime > 2000L)) {
            stagnantFrameCount = 0
            lastPlayTapTime = now
            currentLane = 1

            // Alternate between Subway Surfers green PLAY button (bottom-right) and center Tap to Play
            val tapGreenPlay = ((now / 2000L) % 2L == 0L)
            val tapX = if (tapGreenPlay) w * 0.73f else w * 0.50f
            val tapY = if (tapGreenPlay) h * 0.85f else h * 0.78f
            performTapAt(tapX, tapY)
            return
        }

        // 2. Vertical Obstacle Detection (Horizon-to-Player Perspective Corridors)
        // Open track ties create high vertical pixel-to-pixel variance; solid train bodies & barriers create
        // large uniform vertical blocks + saturated paint colors.
        val laneTopX = floatArrayOf(w * 0.34f, w * 0.50f, w * 0.66f)
        val laneBotX = floatArrayOf(w * 0.21f, w * 0.50f, w * 0.79f)

        val yTop = (h * 0.45f).toInt()
        val yMid = (h * 0.59f).toInt()
        val yBot = (h * 0.73f).toInt()
        val rows = 14
        val yStep = ((yBot - yTop) / rows).coerceAtLeast(1)

        val laneThreat = IntArray(3)
        val highZoneThreat = IntArray(3)
        val lowZoneThreat = IntArray(3)

        for (lane in 0..2) {
            var uniformSolidRun = 0
            var colorHitScore = 0
            var upperHits = 0
            var lowerHits = 0
            var prevR = -1
            var prevG = -1
            var prevB = -1

            var rowIdx = 0
            var y = yTop
            while (y <= yBot && rowIdx < rows) {
                val t = rowIdx.toFloat() / (rows - 1).coerceAtLeast(1)
                val x = (laneTopX[lane] * (1f - t) + laneBotX[lane] * t).toInt().coerceIn(2, w - 3)

                val px = bmp.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)

                var rowThreat = 0
                // Solid train wall check: adjacent vertical samples share nearly identical color
                if (prevR != -1) {
                    val diff = abs(r - prevR) + abs(g - prevG) + abs(b - prevB)
                    if (diff < 24) {
                        uniformSolidRun++
                        if (uniformSolidRun >= 2) rowThreat += 45
                    } else {
                        uniformSolidRun = 0
                    }
                }

                // Saturated train fronts (red, blue, yellow/orange hazard bars)
                val isRedTrain = (r > 165 && g < 85 && b < 85)
                val isBlueTrain = (b > 165 && r < 85 && g < 125)
                val isYellowHazard = (r > 195 && g > 165 && b < 80)
                if (isRedTrain || isBlueTrain || isYellowHazard) {
                    rowThreat += 65
                }

                colorHitScore += rowThreat
                if (y < yMid) upperHits += rowThreat else lowerHits += rowThreat

                prevR = r
                prevG = g
                prevB = b
                y += yStep
                rowIdx++
            }
            laneThreat[lane] = colorHitScore
            highZoneThreat[lane] = upperHits
            lowZoneThreat[lane] = lowerHits
        }

        if (now - lastActionTime < 195L) return

        val dangerThreshold = 230
        if (laneThreat[currentLane] > dangerThreshold) {
            val bestAdjacent = when (currentLane) {
                0 -> if (laneThreat[1] < dangerThreshold - 40) 1 else -1
                2 -> if (laneThreat[1] < dangerThreshold - 40) 1 else -1
                else -> {
                    val leftSafe = laneThreat[0] < dangerThreshold - 40
                    val rightSafe = laneThreat[2] < dangerThreshold - 40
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
                highZoneThreat[currentLane] > lowZoneThreat[currentLane] * 1.4 -> {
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
