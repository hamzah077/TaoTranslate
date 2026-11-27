package com.tarjuman.overlay.dict

import com.tarjuman.overlay.translate.TranslationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** معنى كلمة واحدة من القاموس المدمج بالثلاث لغات */
data class WordInfo(val word: String, val pinyin: String, val english: String, val arabic: String)

object Dict {

    /** معنى مختصر من CC-CEDICT يصلح للترجمة للعربية */
    fun shortGloss(english: String): String {
        val parts = english.split("; ").map { it.trim() }.filter {
            it.isNotEmpty() && !it.startsWith("CL:") && !it.startsWith("variant of") &&
                !it.startsWith("old variant") && !it.startsWith("see ")
        }
        val s = parts.take(3).joinToString("; ")
        return (s.ifEmpty { english }).take(160)
    }

    /**
     * يقطّع النص إلى كلمات ويعطي لكل كلمة: البينيين + الإنجليزي + العربي.
     * إذا الكلمة ما لها عربي بعد، تُترجم الآن وتُحفظ في القاموس (دمج تدريجي).
     */
    suspend fun breakdown(
        text: String,
        db: DictionaryDb,
        seg: Segmenter,
        engine: TranslationEngine,
        wantArabic: Boolean = true,
        maxWords: Int = 40
    ): List<WordInfo> {
        val words = withContext(Dispatchers.IO) { seg.segment(text) }
            .filter { Cjk.containsHan(it) }
            .distinct()
            .take(maxWords)
        val out = ArrayList<WordInfo>()
        for (w in words) {
            val e = withContext(Dispatchers.IO) { db.lookup(w, 1) }.firstOrNull()
            if (e == null) {
                out += WordInfo(w, "", "", "")
                continue
            }
            val gloss = shortGloss(e.english)
            var ar = e.arabic
            if (wantArabic && ar.isNullOrBlank()) {
                ar = engine.englishToArabic(gloss)
                if (ar.isNotBlank()) {
                    val id = e.id
                    val value = ar
                    withContext(Dispatchers.IO) { db.setArabic(id, value) }
                }
            }
            out += WordInfo(w, Pinyin.pretty(e.pinyin), gloss, ar ?: "")
        }
        return out
    }
}
