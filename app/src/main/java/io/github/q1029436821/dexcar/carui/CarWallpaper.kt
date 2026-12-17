package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import io.github.q1029436821.dexcar.R

/** CarLife 内置的三套壁纸；每套都有白天/暗夜两张。 */
enum class CarWallpaper(
    val id: String,
    @androidx.annotation.StringRes val labelRes: Int,
    val dayAsset: String,
    val nightAsset: String,
) {
    GUANGYING(
        "guangying",
        R.string.car_wallpaper_light_space,
        "wallpapers/guangying_day.webp",
        "wallpapers/guangying_night.webp",
    ),
    LIUSHA(
        "liusha",
        R.string.car_wallpaper_starry_sands,
        "wallpapers/liusha_day.webp",
        "wallpapers/liusha_night.webp",
    ),
    DEFAULT(
        "default",
        R.string.car_wallpaper_default,
        "wallpapers/default_day.webp",
        "wallpapers/default_night.webp",
    ),
}

object CarWallpapers {
    fun load(context: Context, wallpaper: CarWallpaper, dark: Boolean): Bitmap? =
        runCatching {
            context.assets.open(if (dark) wallpaper.nightAsset else wallpaper.dayAsset).use {
                BitmapFactory.decodeStream(it)
            }
        }.getOrNull() ?: runCatching { renderFallback(wallpaper, dark) }.getOrNull()

    /** 仓库不再附带位图壁纸：用程序化渐变+几何光斑渲染，不同主题/日夜模式各有差异。 */
    private fun renderFallback(wallpaper: CarWallpaper, dark: Boolean): Bitmap {
        val w = 1280
        val h = 720
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val palette = when (wallpaper) {
            CarWallpaper.GUANGYING -> if (dark) intArrayOf(0xFF07090C.toInt(), 0xFF141821.toInt(), 0xFF4A2E08.toInt())
            else intArrayOf(0xFF0B0E13.toInt(), 0xFF1D2633.toInt(), 0xFFFF9F1C.toInt())
            CarWallpaper.LIUSHA -> if (dark) intArrayOf(0xFF040608.toInt(), 0xFF1A1F24.toInt(), 0xFF6B4A1E.toInt())
            else intArrayOf(0xFF11151A.toInt(), 0xFF2A3A46.toInt(), 0xFFE0A458.toInt())
            CarWallpaper.DEFAULT -> if (dark) intArrayOf(0xFF050507.toInt(), 0xFF101114.toInt(), 0xFF2A2115.toInt())
            else intArrayOf(0xFF101114.toInt(), 0xFF1E232B.toInt(), 0xFFB45309.toInt())
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            palette, floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        // 柔和光斑，避免纯色背景显得死板。
        val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        glow.color = palette[2]
        glow.alpha = if (dark) 36 else 52
        canvas.drawCircle(w * 0.78f, h * 0.26f, h * 0.55f, glow)
        glow.alpha = if (dark) 22 else 30
        canvas.drawCircle(w * 0.18f, h * 0.82f, h * 0.45f, glow)
        // 极淡的斜向细线纹理。
        val line = Paint(Paint.ANTI_ALIAS_FLAG)
        line.color = 0xFFFFFFFF.toInt()
        line.alpha = if (dark) 6 else 10
        line.strokeWidth = 1f
        var x = -h
        while (x < w) {
            canvas.drawLine(x.toFloat(), 0f, (x + h).toFloat(), h.toFloat(), line)
            x += 56
        }
        return bitmap
    }

    fun fromId(id: String?): CarWallpaper =
        CarWallpaper.entries.firstOrNull { it.id == id } ?: CarWallpaper.GUANGYING
}
