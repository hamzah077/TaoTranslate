package com.tarjuman.overlay.dict

object Cjk {
    fun isHan(c: Char): Boolean =
        Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    fun hanCount(s: CharSequence): Int = s.count { isHan(it) }

    fun containsHan(s: CharSequence): Boolean = s.any { isHan(it) }
}

/** تحويل البينيين المرقّم (ni3 hao3) إلى بعلامات النغمة (nǐ hǎo) */
object Pinyin {
    private val marks = mapOf(
        'a' to "āáǎà", 'e' to "ēéěè", 'i' to "īíǐì",
        'o' to "ōóǒò", 'u' to "ūúǔù", 'ü' to "ǖǘǚǜ"
    )

    fun pretty(numbered: String): String =
        numbered.split(' ').filter { it.isNotEmpty() }.joinToString(" ") { syllable(it) }

    private fun syllable(raw: String): String {
        var s = raw.replace("u:", "ü").replace("U:", "Ü")
        val last = s.lastOrNull() ?: return s
        if (!last.isDigit()) return s
        val tone = last - '0'
        s = s.dropLast(1)
        if (tone !in 1..4) return s
        val lower = s.lowercase()
        val idx = when {
            lower.indexOf('a') >= 0 -> lower.indexOf('a')
            lower.indexOf('e') >= 0 -> lower.indexOf('e')
            lower.contains("ou") -> lower.indexOf('o')
            else -> lower.indexOfLast { it in "aeiouü" }
        }
        if (idx < 0) return s
        val mark = marks[lower[idx]]?.get(tone - 1) ?: return s
        val out = if (s[idx].isUpperCase()) mark.uppercaseChar() else mark
        return s.substring(0, idx) + out + s.substring(idx + 1)
    }
}
