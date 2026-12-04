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

    private var currentLane = 1 // 0 = Left, 1 = Center, 2 = Right
    private var lastLaneSwitchTime = 0L
    private var lastVerticalActionTime = 0L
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
                }
                delay(55)
            }
        }
    }

    private fun processFrame(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 64) return

        val isLandscape = w > h
        val now = System.currentTimeMillis()

        // 1. Auto-detect Menu / "Tap to Play" / Game Over screen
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

        if (stagnantFrameCount >= 12 && (now - lastPlayTapTime > 2000L) && !isGestureBusy()) {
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

        // 2. Perspective-Adjusted Trapezoid Lane Scanning
        // Horizon (y = 0.42h): tracks at 0.36w / 0.50w / 0.64w
        // Player zone (y = 0.78h): tracks at 0.20w / 0.50w / 0.80w
        val horizonX = if (isLandscape) {
            floatArrayOf(w * 0.40f, w * 0.50f, w * 0.60f)
        } else {
            floatArrayOf(w * 0.36f, w * 0.50f, w * 0.64f)
        }
        val playerX = if (isLandscape) {
            floatArrayOf(w * 0.30f, w * 0.50f, w * 0.70f)
        } else {
            floatArrayOf(w * 0.20f, w * 0.50f, w * 0.80f)
        }

        val yStart = (h * 0.42f).toInt()
        val yEnd = (h * 0.78f).toInt()
        val rows = 18
        val yStep = ((yEnd - yStart) / rows).coerceAtLeast(1)

        val fullTrainScore = IntArray(3)   // 0.48h .. 0.74h
        val lowBarrierScore = IntArray(3)  // 0.68h .. 0.76h
        val clearAboveScore = IntArray(3)  // 0.46h .. 0.58h
        val highBarrierScore = IntArray(3) // 0.52h .. 0.62h
        val clearFloorScore = IntArray(3)  // 0.70h .. 0.76h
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

                    val isRedTrain = (r > 160 && g < 85 && b < 85)
                    val isBlueTrain = (b > 160 && r < 85 && g < 125)
                    val isYellowHazard = (r > 190 && g > 160 && b < 80)
                    val isWhiteStripe = (r > 215 && g > 215 && b > 215)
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

                if (yNorm in 0.48f..0.74f && isBlockedRow) {
                    fullTrainScore[lane] += solidSamples * 12
                }
                if (yNorm in 0.68f..0.76f) {
                    if (isBlockedRow) lowBarrierScore[lane] += solidSamples * 18
                    if (yNorm in 0.70f..0.76f && !isBlockedRow) clearFloorScore[lane] += 25
                }
                if (yNorm in 0.46f..0.58f && !isBlockedRow) {
                    clearAboveScore[lane] += 25
                }
                if (yNorm in 0.52f..0.62f && isBlockedRow) {
                    highBarrierScore[lane] += solidSamples * 18
                }
                if (!isBlockedRow) {
                    laneClearance[lane] += 20
                }

                y += yStep
                rowIdx++
            }
        }

        if (isGestureBusy()) return

        val laneThreat = fullTrainScore[currentLane]
        val isTrainBlocking = laneThreat >= 175
        val isLowBarrier = !isTrainBlocking && lowBarrierScore[currentLane] >= 70 && clearAboveScore[currentLane] >= 75
        val isHighBarrier = !isTrainBlocking && highBarrierScore[currentLane] >= 70 && clearFloorScore[currentLane] >= 50

        if (isLowBarrier && (now - lastVerticalActionTime >= 260L)) {
            lastVerticalActionTime = now
            performSwipe("UP")
            return
        }

        if (isHighBarrier && (now - lastVerticalActionTime >= 260L)) {
            lastVerticalActionTime = now
            performSwipe("DOWN")
            return
        }

        if (isTrainBlocking && (now - lastLaneSwitchTime >= 220L)) {
            val targetLane = when (currentLane) {
                0 -> 1
                2 -> 1
                else -> if (laneClearance[0] >= laneClearance[2]) 0 else 2
            }

            if (laneClearance[targetLane] > laneClearance[currentLane] || fullTrainScore[targetLane] + 35 < fullTrainScore[currentLane]) {
                lastLaneSwitchTime = now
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
