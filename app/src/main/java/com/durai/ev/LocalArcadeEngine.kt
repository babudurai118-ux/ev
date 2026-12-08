package com.durai.ev

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
    private val isGestureBusy: () -> Boolean,
    private val onStateChange: (active: Boolean, gameName: String) -> Unit
) {
    private var loopJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    private var currentLane = 1
    private var lastActionTime = 0L
    private var lastPlayTapTime = 0L
    private var stagnantFrameCount = 0
    private var prevCenterHash = 0

    private val gameKeywords = listOf(
        "subwaysurf", "subway", "kiloo", "sybo", "miniclip",
        "carrom", "tencent", "krafton", "supercell", "unity",
        "roblox", "templerun", "runner", "hillclimb", "geometryjump"
    )

    private val systemPrefixes = listOf(
        "com.android.", "com.google.android.", "com.miui.",
        "com.xiaomi.", "android", "com.qualcomm.", "com.mediatek."
    )

    fun isSystemPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return systemPrefixes.any { lower.startsWith(it) }
    }

    fun isGamePackage(
        context: Context,
        pkg: String,
        ownPackageName: String,
        rootChildCount: Int
    ): Boolean {
        if (pkg.isBlank() || pkg == ownPackageName || isSystemPackage(pkg)) return false
        val lower = pkg.lowercase()

        if (gameKeywords.any { lower.contains(it) }) return true

        try {
            val appInfo = context.packageManager.getApplicationInfo(pkg, PackageManager.GET_META_DATA)
            if (appInfo.category == ApplicationInfo.CATEGORY_GAME) return true
            @Suppress("DEPRECATION")
            if ((appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0) return true
        } catch (_: Exception) {
        }

        if (rootChildCount == 0) return true
        return false
    }

    fun getGameDisplayName(context: Context, pkg: String): String {
        val lower = pkg.lowercase()
        return when {
            lower.contains("subwaysurf") -> "Subway Surfers"
            lower.contains("city") -> "Subway City"
            lower.contains("carrom") -> "Carrom Disc Pool"
            lower.contains("templerun") -> "Temple Run"
            else -> {
                try {
                    val ai = context.packageManager.getApplicationInfo(pkg, 0)
                    context.packageManager.getApplicationLabel(ai).toString()
                } catch (_: Exception) {
                    "Arcade Game"
                }
            }
        }
    }

    fun start(displayName: String) {
        if (isRunning) return
        isRunning = true
        currentLane = 1
        stagnantFrameCount = 0
        prevCenterHash = 0

        onStateChange(true, displayName)

        loopJob = scope.launch(Dispatchers.Default) {
            delay(650)
            while (isActive && isRunning) {
                val frame = captureFrame()
                if (frame != null) {
                    try {
                        processFrame(frame)
                    } finally {
                        frame.recycle()
                    }
                    // Respect Android's 330ms Accessibility takeScreenshot() cooldown so zero frames get dropped
                    delay(340)
                } else {
                    delay(360)
                }
            }
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 64) return

        val isLandscape = w > h
        val now = System.currentTimeMillis()

        // 1. Detect static Menu / "Tap to Play" / Game Over screen
        var centerHash = 0
        val sampleXs = intArrayOf((w * 0.32f).toInt(), (w * 0.50f).toInt(), (w * 0.68f).toInt())
        val sampleYs = intArrayOf((h * 0.44f).toInt(), (h * 0.58f).toInt(), (h * 0.70f).toInt())
        for (sx in sampleXs) {
            for (sy in sampleYs) {
                val p = bmp.getPixel(sx, sy)
                centerHash = centerHash * 31 +
                    ((Color.red(p) shr 4) shl 8) +
                    ((Color.green(p) shr 4) shl 4) +
                    (Color.blue(p) shr 4)
            }
        }

        if (abs(centerHash - prevCenterHash) < 28) {
            stagnantFrameCount++
        } else {
            stagnantFrameCount = 0
        }
        prevCenterHash = centerHash

        if (stagnantFrameCount >= 4 && (now - lastPlayTapTime > 2000L) && !isGestureBusy()) {
            stagnantFrameCount = 0
            lastPlayTapTime = now
            currentLane = 1

            val alt = ((now / 2000L) % 2L == 0L)
            if (isLandscape) {
                if (alt) performNormTap(0.84f, 0.82f) else performNormTap(0.50f, 0.72f)
            } else {
                if (alt) performNormTap(0.73f, 0.85f) else performNormTap(0.50f, 0.78f)
            }
            return
        }

        // 2. Early-Horizon Perspective Trapezoid Scan (compensates for 340ms screenshot cadence)
        // Scans higher up the track (0.34h .. 0.68h) to react before trains reach the player
        val horizonX = if (isLandscape) {
            floatArrayOf(w * 0.41f, w * 0.50f, w * 0.59f)
        } else {
            floatArrayOf(w * 0.38f, w * 0.50f, w * 0.62f)
        }
        val playerX = if (isLandscape) {
            floatArrayOf(w * 0.31f, w * 0.50f, w * 0.69f)
        } else {
            floatArrayOf(w * 0.22f, w * 0.50f, w * 0.78f)
        }

        val yStart = (h * 0.34f).toInt()
        val yEnd = (h * 0.68f).toInt()
        val rows = 18
        val yStep = ((yEnd - yStart) / rows).coerceAtLeast(1)

        val trainScore = IntArray(3)
        val lowBarrierScore = IntArray(3)
        val highBarrierScore = IntArray(3)
        val laneClearance = IntArray(3)

        for (lane in 0..2) {
            var uniformRun = 0
            var prevR = -1
            var prevG = -1
            var prevB = -1

            var rowIdx = 0
            var y = yStart
            while (y <= yEnd && rowIdx < rows) {
                val t = (y - yStart).toFloat() / (yEnd - yStart).coerceAtLeast(1)
                val cx = (horizonX[lane] * (1f - t) + playerX[lane] * t).toInt().coerceIn(3, w - 4)
                val yNorm = y.toFloat() / h.toFloat()

                var solidSamples = 0
                var rSum = 0
                var gSum = 0
                var bSum = 0
                for (dx in -2..2 step 2) {
                    val px = bmp.getPixel(cx + dx, y)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    rSum += r
                    gSum += g
                    bSum += b

                    val isRedTrain = (r > 155 && g < 85 && b < 85)
                    val isBlueTrain = (b > 155 && r < 85 && g < 125)
                    val isYellowHazard = (r > 185 && g > 155 && b < 80)
                    val isWhiteStripe = (r > 210 && g > 210 && b > 210)
                    if (isRedTrain || isBlueTrain || isYellowHazard || isWhiteStripe) {
                        solidSamples += 2
                    }
                }

                val avgR = rSum / 3
                val avgG = gSum / 3
                val avgB = bSum / 3

                if (prevR != -1) {
                    val vDiff = abs(avgR - prevR) + abs(avgG - prevG) + abs(avgB - prevB)
                    if (vDiff < 24) {
                        uniformRun++
                        if (uniformRun >= 2) solidSamples += 2
                    } else {
                        uniformRun = 0
                    }
                }
                prevR = avgR
                prevG = avgG
                prevB = avgB

                val isBlockedRow = solidSamples >= 2
                if (isBlockedRow) {
                    trainScore[lane] += solidSamples * 12
                    if (yNorm in 0.56f..0.68f) lowBarrierScore[lane] += solidSamples * 16
                    if (yNorm in 0.40f..0.52f) highBarrierScore[lane] += solidSamples * 16
                } else {
                    laneClearance[lane] += 20
                }

                y += yStep
                rowIdx++
            }
        }

        if (isGestureBusy() || (now - lastActionTime < 220L)) return

        if (trainScore[currentLane] >= 150) {
            val targetLane = when (currentLane) {
                0 -> 1
                2 -> 1
                else -> if (laneClearance[0] >= laneClearance[2]) 0 else 2
            }

            if (laneClearance[targetLane] > laneClearance[currentLane] || trainScore[targetLane] + 25 < trainScore[currentLane]) {
                lastActionTime = now
                val dir = if (targetLane < currentLane) "LEFT" else "RIGHT"
                currentLane = targetLane
                performSwipe(dir)
            } else if (lowBarrierScore[currentLane] > highBarrierScore[currentLane]) {
                lastActionTime = now
                performSwipe("UP")
            } else {
                lastActionTime = now
                performSwipe("DOWN")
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
