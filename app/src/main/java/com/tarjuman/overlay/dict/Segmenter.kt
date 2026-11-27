package com.tarjuman.overlay.dict

/** تقطيع الجملة الصينية إلى كلمات بأطول تطابق مع القاموس */
class Segmenter(private val db: DictionaryDb) {

    fun segment(text: String, maxWordLen: Int = 8): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            if (!Cjk.isHan(text[i])) {
                var j = i
                while (j < text.length && !Cjk.isHan(text[j])) j++
                val run = text.substring(i, j).trim()
                if (run.isNotEmpty()) out.add(run)
                i = j
                continue
            }
            var end = i
            while (end < text.length && end - i < maxWordLen && Cjk.isHan(text[end])) end++
            val cands = (i + 1..end).map { text.substring(i, it) }
            val found = db.existingWords(cands)
            var len = 1
            for (c in cands.asReversed()) {
                if (c in found) { len = c.length; break }
            }
            out.add(text.substring(i, i + len))
            i += len
        }
        return out
    }
}
