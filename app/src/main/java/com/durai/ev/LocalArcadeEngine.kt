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
    private val performNormTap: (normX: Float, normY: Float) -> Unit,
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
        "subwaycity" to "Subway City",
        "subway.city" to "Subway City",
        "com.imangi.templerun" to "Temple Run",
        "com.imangi.templerun2" to "Temple Run 2",
        "com.fingersoft.hillclimb" to "Hill Climb Racing",
        "com.robtopx.geometryjump" to "Geometry Dash"
    )

    fun isFastArcadePackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return fastArcadePackages.keys.any { lower.contains(it) } ||
            (lower.contains("subway") && (lower.contains("surf") || lower.contains("city") || lower.contains("run"))) ||
            lower.contains("templerun") ||
            lower.contains("endless")
    }

    fun getGameDisplayName(pkg: String): String {
        val lower = pkg.lowercase()
        return fastArcadePackages.entries.firstOrNull { lower.contains(it.key) }?.value
            ?: if (lower.contains("city")) "Subway City" else "Arcade Runner"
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
            delay(850)
            while (isActive && isRunning) {
                val frame = captureFrame()
                if (frame != null) {
                    processFrame(frame)
                    frame.recycle()
                }
                delay(70)
            }
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w < 80 || h < 80) return

        val isLandscape = w > h
        val now = System.currentTimeMillis()

        // 1. Detect static Menu / "Tap to Play" / Game Over screen
        var centerHash = 0
        val sampleXs = intArrayOf((w * 0.32f).toInt(), (w * 0.50f).toInt(), (w * 0.68f).toInt())
        val sampleYs = intArrayOf((h * 0.44f).toInt(), (h * 0.58f).toInt(), (h * 0.70f).toInt())
        for (sx in sampleXs) {
            for (sy in sampleYs) {
                val p = bmp.getPixel(sx, sy)
                centerHash = centerHash * 31 + ((Color.red(p) shr 4) shl 8) + ((Color.green(p) shr 4) shl 4) + (Color.blue(p) shr 4)
            }
        }

        if (abs(centerHash - prevCenterHash) < 28) {
            stagnantFrameCount++
        } else {
            stagnantFrameCount = 0
        }
        prevCenterHash = centerHash

        if (stagnantFrameCount >= 11 && (now - lastPlayTapTime > 2100L)) {
            stagnantFrameCount = 0
            lastPlayTapTime = now
            currentLane = 1

            val alt = ((now / 2100L) % 2L == 0L)
            if (isLandscape) {
                // Landscape runners (Subway City): bottom-right PLAY button or center screen tap
                if (alt) performNormTap(0.84f, 0.82f) else performNormTap(0.50f, 0.72f)
            } else {
                // Portrait runners (Subway Surfers): green PLAY button (0.73, 0.85) or center Tap to Play
                if (alt) performNormTap(0.73f, 0.85f) else performNormTap(0.50f, 0.78f)
            }
            return
        }

        // 2. Orientation-Aware 3-Lane Horizon-to-Player Corridors
        val laneTopX = if (isLandscape) {
            floatArrayOf(w * 0.41f, w * 0.50f, w * 0.59f)
        } else {
            floatArrayOf(w * 0.34f, w * 0.50f, w * 0.66f)
        }
        val laneBotX = if (isLandscape) {
            floatArrayOf(w * 0.32f, w * 0.50f, w * 0.68f)
        } else {
            floatArrayOf(w * 0.21f, w * 0.50f, w * 0.79f)
        }

        val yTop = (h * (if (isLandscape) 0.42f else 0.46f)).toInt()
        val yMid = (h * (if (isLandscape) 0.58f else 0.60f)).toInt()
        val yBot = (h * (if (isLandscape) 0.76f else 0.74f)).toInt()
        val rows = 14
        val yStep = ((yBot - yTop) / rows).coerceAtLeast(1)

        val laneThreat = IntArray(3)
        val upperThreat = IntArray(3) // Tall train body / high barrier
        val ankleThreat = IntArray(3) // Low jumpable hurdle at ankle height

        for (lane in 0..2) {
            var uniformSolidRun = 0
            var totalScore = 0
            var upperScore = 0
            var ankleScore = 0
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

                var rowScore = 0
                if (prevR != -1) {
                    val diff = abs(r - prevR) + abs(g - prevG) + abs(b - prevB)
                    if (diff < 22) {
                        uniformSolidRun++
                        if (uniformSolidRun >= 2) rowScore += 42
                    } else {
                        uniformSolidRun = 0
                    }
                }

                // Saturated train fronts (red, blue, yellow/orange hazard stripes)
                val isRedTrain = (r > 165 && g < 85 && b < 85)
                val isBlueTrain = (b > 165 && r < 85 && g < 125)
                val isYellowHazard = (r > 195 && g > 165 && b < 80)
                if (isRedTrain || isBlueTrain || isYellowHazard) {
                    rowScore += 60
                }

                totalScore += rowScore
                if (y < yMid) upperScore += rowScore else ankleScore += rowScore

                prevR = r
                prevG = g
                prevB = b
                y += yStep
                rowIdx++
            }
            laneThreat[lane] = totalScore
            upperThreat[lane] = upperScore
            ankleThreat[lane] = ankleScore
        }

        if (now - lastActionTime < 220L) return

        // Higher threshold (310) prevents premature jumps while trains are still far away
        val dangerThreshold = 310
        if (laneThreat[currentLane] > dangerThreshold) {
            val isLowHurdleOnly = (upperThreat[currentLane] < 75 && ankleThreat[currentLane] > 180)
            val isHighBarrierOnly = (upperThreat[currentLane] > 180 && ankleThreat[currentLane] < 75)

            if (isLowHurdleOnly) {
                lastActionTime = now
                performSwipe("UP")
                return
            }
            if (isHighBarrierOnly) {
                lastActionTime = now
                performSwipe("DOWN")
                return
            }

            // For full-height trains, NEVER jump blindly! Always switch to the safest adjacent lane.
            val targetLane = when (currentLane) {
                0 -> 1
                2 -> 1
                else -> if (laneThreat[0] <= laneThreat[2]) 0 else 2
            }

            // Only switch if the target lane is actually safer than our current lane
            if (laneThreat[targetLane] + 40 < laneThreat[currentLane]) {
                lastActionTime = now
                val dir = if (targetLane < currentLane) "LEFT" else "RIGHT"
                currentLane = targetLane
                performSwipe(dir)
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
