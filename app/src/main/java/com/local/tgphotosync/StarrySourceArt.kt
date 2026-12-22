package com.local.tgphotosync

import android.app.Activity
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RotateDrawable
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.view.children
import androidx.core.view.isVisible

/** 只同步照片来源的锁定外观，拦截及提示仍由 RealtimePhotoSourceControls 处理。 */
internal fun StarryDecor.refreshSourceLock(activity: Activity, locked: Boolean) {
    val strip = activity.findViewById<LinearLayout>(R.id.homePhotoStrip) ?: return
    if (strip.getChildAt(0)?.background !is StarrySourceGlass) return
    val hint = activity.findViewById<View>(R.id.homePhotoSourceLock)
    if (hint.isVisible == locked) return
    hint.isVisible = locked
    strip.children.forEach { (it.background as? StarrySourceGlass)?.locked = locked }
}

/** 只解码随包提供的两张星图缩略图，不读取设备相册。 */
internal fun sourceAlbumArtwork(resources: Resources): LayerDrawable {
    val density = resources.displayMetrics.density
    fun photo(@DrawableRes image: Int, angle: Float): RotateDrawable {
        val bitmap = BitmapFactory.decodeResource(resources, image, BitmapFactory.Options().apply { inSampleSize = 4 })
        val rounded = RoundedBitmapDrawableFactory.create(resources, bitmap).apply { cornerRadius = 6f * density }
        return RotateDrawable().apply {
            drawable = rounded
            fromDegrees = angle
            toDegrees = angle
            level = 10000
        }
    }
    fun dp(value: Int) = (value * density).toInt()
    return LayerDrawable(arrayOf(photo(R.drawable.flight_03654, -12f), photo(R.drawable.flight_13932, 6f))).apply {
        setLayerInset(0, dp(3), dp(4), dp(3), dp(9))
        setLayerInset(1, dp(5), dp(9), dp(1), dp(4))
    }
}
