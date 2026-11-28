package com.limelight.utils

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.limelight.ShortcutTrampoline

/** The local bridge between CreteOS's cover and the first host artwork frame. */
internal class CreteLoadingCover(activity: Activity) : FrameLayout(activity) {
    private val status = TextView(activity).apply {
        text = "Connecting to Bosgame…"
        setTextColor(0xB3FFFFFF.toInt())
        textSize = 13f
        gravity = Gravity.CENTER
    }

    init {
        setBackgroundColor(0xFF0A0D10.toInt())
        val bytes = activity.intent.getByteArrayExtra(ShortcutTrampoline.CRETE_LOADING_ART_EXTRA)
        if (bytes != null && bytes.size <= 180_000) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth in 1..960 && bounds.outHeight in 1..540) {
                val art = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                addView(ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(art)
                    foreground = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.argb(38, 0, 0, 0), Color.argb(102, 0, 0, 0)))
                }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
        }
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    fun update(message: String) { status.text = message }
}
