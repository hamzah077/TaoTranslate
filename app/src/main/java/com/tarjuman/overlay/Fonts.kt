package com.tarjuman.overlay

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** خط IBM Plex Sans Arabic (مدمج داخل التطبيق وقت البناء؛ إذا ما وُجد نرجع لخط النظام) */
object Fonts {
    @Volatile private var regular: Typeface? = null
    @Volatile private var medium: Typeface? = null
    @Volatile private var bold: Typeface? = null

    fun regular(c: Context): Typeface =
        regular ?: load(c, "IBMPlexSansArabic-Regular.ttf", Typeface.DEFAULT).also { regular = it }

    fun medium(c: Context): Typeface =
        medium ?: load(c, "IBMPlexSansArabic-Medium.ttf", regular(c)).also { medium = it }

    fun bold(c: Context): Typeface =
        bold ?: load(c, "IBMPlexSansArabic-Bold.ttf", Typeface.DEFAULT_BOLD).also { bold = it }

    private fun load(c: Context, name: String, fallback: Typeface): Typeface = try {
        Typeface.createFromAsset(c.assets, "fonts/$name")
    } catch (_: Exception) {
        fallback
    }

    /** يطبّق الخط على كل النصوص داخل الشاشة */
    fun applyTo(view: View) {
        when (view) {
            is TextView -> {
                val isBold = view.typeface?.isBold == true
                view.typeface = if (isBold) bold(view.context) else regular(view.context)
            }
            is ViewGroup -> for (i in 0 until view.childCount) applyTo(view.getChildAt(i))
        }
    }
}
