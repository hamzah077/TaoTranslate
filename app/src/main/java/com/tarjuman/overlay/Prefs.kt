package com.tarjuman.overlay

import android.content.Context

object Prefs {
    /** من أين نأخذ النص الصيني */
    enum class Source { AUTO, TEXT, OCR }

    /** لغة الترجمة */
    enum class Lang(val label: String) { AR("العربية"), EN("English"), BOTH("العربية + English") }

    private fun sp(c: Context) = c.getSharedPreferences("tarjuman", Context.MODE_PRIVATE)

    fun source(c: Context): Source {
        // ترقية لمرة وحدة: نرجّع الجميع لـ«تلقائي» حتى تنترجم الكتابة المرسومة وداخل الصور
        val p = sp(c)
        if (!p.getBoolean("src_reset_v2", false)) {
            p.edit().putString("source", "AUTO").putBoolean("src_reset_v2", true).apply()
        }
        return runCatching { Source.valueOf(p.getString("source", null) ?: "AUTO") }.getOrDefault(Source.AUTO)
    }

    fun setSource(c: Context, s: Source) = sp(c).edit().putString("source", s.name).apply()

    /** true = عرض الترجمة فوق النص الأصلي مباشرة، false = لوحة قائمة */
    fun inPlace(c: Context) = sp(c).getBoolean("in_place", true)
    fun setInPlace(c: Context, v: Boolean) = sp(c).edit().putBoolean("in_place", v).apply()

    fun lang(c: Context): Lang =
        runCatching { Lang.valueOf(sp(c).getString("lang", null) ?: "AR") }.getOrDefault(Lang.AR)

    fun setLang(c: Context, l: Lang) = sp(c).edit().putString("lang", l.name).apply()

    /** true = لا نستخدم الإنترنت للترجمة (يحتاج تحميل النماذج) */
    fun offlineOnly(c: Context) = sp(c).getBoolean("offline_only", false)
    fun setOfflineOnly(c: Context, v: Boolean) = sp(c).edit().putBoolean("offline_only", v).apply()

    fun wantArabic(c: Context) = lang(c) != Lang.EN
    fun wantEnglish(c: Context) = lang(c) != Lang.AR
}
