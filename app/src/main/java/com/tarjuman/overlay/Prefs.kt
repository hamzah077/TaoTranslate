package com.tarjuman.overlay

import android.content.Context

object Prefs {
    /** من أين نأخذ النص الصيني */
    enum class Source { AUTO, TEXT, OCR }

    private fun sp(c: Context) = c.getSharedPreferences("tarjuman", Context.MODE_PRIVATE)

    fun source(c: Context): Source =
        runCatching { Source.valueOf(sp(c).getString("source", null) ?: "AUTO") }
            .getOrDefault(Source.AUTO)

    fun setSource(c: Context, s: Source) = sp(c).edit().putString("source", s.name).apply()

    /** true = عرض الترجمة فوق النص الأصلي مباشرة، false = لوحة قائمة */
    fun inPlace(c: Context) = sp(c).getBoolean("in_place", false)
    fun setInPlace(c: Context, v: Boolean) = sp(c).edit().putBoolean("in_place", v).apply()

    fun showEnglish(c: Context) = sp(c).getBoolean("show_en", true)
    fun setShowEnglish(c: Context, v: Boolean) = sp(c).edit().putBoolean("show_en", v).apply()
}
