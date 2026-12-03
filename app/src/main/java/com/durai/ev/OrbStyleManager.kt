package com.durai.ev

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream

object OrbStyleManager {

    data class Preset(
        val id: String,
        val bgColor: String,
        val activeRingColor: String,
        val textColor: String
    )

    val PRESETS = mapOf(
        "cyber" to Preset("cyber", "#EB0A0D12", "#00E5FF", "#00E5FF"),
        "crimson" to Preset("crimson", "#EB1A0509", "#FF1744", "#FF5252"),
        "stark" to Preset("stark", "#EB161004", "#FFD54F", "#FFE082"),
        "stealth" to Preset("stealth", "#F5000000", "#FFFFFF", "#E0E0E0")
    )

    fun getOrbSizeDp(context: Context): Int {
        val prefs = context.getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
        return prefs.getInt("orb_size_dp", 68).coerceIn(48, 112)
    }

    fun setOrbSizeDp(context: Context, dp: Int) {
        context.getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("orb_size_dp", dp.coerceIn(48, 112))
            .apply()
    }

    fun getPreset(context: Context): Preset {
        val id = context.getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
            .getString("orb_preset", "cyber") ?: "cyber"
        return PRESETS[id] ?: PRESETS.getValue("cyber")
    }

    fun setPreset(context: Context, presetId: String) {
        context.getSharedPreferences("ev_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("orb_preset", presetId)
            .apply()
    }

    fun saveCustomImageFromUri(context: Context, uri: Uri): Boolean {
        return try {
            val input = context.contentResolver.openInputStream(uri) ?: return false
            val rawBitmap = BitmapFactory.decodeStream(input)
            input.close()
            if (rawBitmap == null) return false

            val scaled = Bitmap.createScaledBitmap(rawBitmap, 256, 256, true)
            if (scaled != rawBitmap) rawBitmap.recycle()

            val file = File(context.filesDir, "custom_orb.png")
            FileOutputStream(file).use { out ->
                scaled.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
            scaled.recycle()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clearCustomImage(context: Context) {
        val file = File(context.filesDir, "custom_orb.png")
        if (file.exists()) file.delete()
    }

    fun loadCircularOrbBitmap(context: Context): Bitmap? {
        val file = File(context.filesDir, "custom_orb.png")
        if (!file.exists()) return null
        val src = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val size = minOf(src.width, src.height)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val r = size / 2f
        canvas.drawCircle(r, r, r, paint)
        src.recycle()
        return output
    }

    fun applyStyle(
        context: Context,
        container: View,
        imageView: ImageView,
        labelView: TextView,
        isPaused: Boolean,
        isExecuting: Boolean,
        isLocalBotActive: Boolean = false
    ) {
        val preset = getPreset(context)
        val dp = getOrbSizeDp(context)
        val px = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            context.resources.displayMetrics
        ).toInt()

        container.layoutParams?.let { lp ->
            lp.width = px
            lp.height = px
            container.layoutParams = lp
        }

        val ringColor = when {
            isPaused -> Color.parseColor("#555555")
            isLocalBotActive -> Color.parseColor("#00E676") // Neon Green for Local Reflex Bot
            isExecuting -> Color.parseColor("#FFB300")
            else -> Color.parseColor(preset.activeRingColor)
        }

        val strokePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            2.5f,
            context.resources.displayMetrics
        ).toInt()

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(preset.bgColor))
            setStroke(strokePx, ringColor)
        }
        container.background = bg

        val customBmp = loadCircularOrbBitmap(context)
        if (customBmp != null) {
            imageView.visibility = View.VISIBLE
            imageView.setImageBitmap(customBmp)
            imageView.alpha = if (isPaused) 0.45f else 1.0f
            labelView.visibility = View.GONE
        } else {
            imageView.visibility = View.GONE
            labelView.visibility = View.VISIBLE
            labelView.text = if (isLocalBotActive) "BOT" else "E.V"
            labelView.textSize = (dp * 0.22f).coerceIn(12f, 22f)
            labelView.setTextColor(
                when {
                    isPaused -> Color.parseColor("#777777")
                    isLocalBotActive -> Color.parseColor("#00E676")
                    isExecuting -> Color.parseColor("#FFB300")
                    else -> Color.parseColor(preset.textColor)
                }
            )
        }
    }
}
