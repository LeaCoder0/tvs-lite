package io.github.leacoder0.tvslite.nav

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon

/** Notification icon loading + [DHash], shared by [MapsCapture] and [NavBridge]. */
internal object MapsIcons {
    @Suppress("DEPRECATION")
    fun largeIcon(context: Context, n: Notification): Drawable? =
        when (val x = n.extras?.get(Notification.EXTRA_LARGE_ICON)) {
            is Bitmap -> BitmapDrawable(context.resources, x)
            is Icon -> x.loadDrawable(context)
            else -> n.getLargeIcon()?.loadDrawable(context)
        }

    fun toBitmap(d: Drawable): Bitmap {
        if (d is BitmapDrawable && d.bitmap != null) {
            val b = d.bitmap
            return if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        }
        val w = d.intrinsicWidth.takeIf { it > 0 } ?: 96
        val h = d.intrinsicHeight.takeIf { it > 0 } ?: 96
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            val c = Canvas(it)
            d.setBounds(0, 0, w, h)
            d.draw(c)
        }
    }

    fun hash(bmp: Bitmap): String {
        val pixels = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        return DHash.hex(DHash.compute(pixels, bmp.width, bmp.height))
    }

    /** dHash of the large icon, or null when there is none or it cannot be drawn. */
    fun largeIconHash(context: Context, n: Notification): String? =
        runCatching { largeIcon(context, n)?.let { hash(toBitmap(it)) } }.getOrNull()
}
