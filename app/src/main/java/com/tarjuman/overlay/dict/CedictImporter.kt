package com.tarjuman.overlay.dict

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * يحمّل قاموس CC-CEDICT (صيني ← إنجليزي، أكثر من 120 ألف مدخل، رخصة CC BY-SA 4.0)
 * ويستورده في قاعدة البيانات. كل الدوال هنا متزامنة (blocking) عمداً: تُستدعى من خيط
 * خلفي واحد حتى تبقى معاملة SQLite على نفس الخيط من بدايتها لنهايتها.
 */
class CedictImporter(private val db: DictionaryDb) {

    companion object {
        val URLS = listOf(
            "https://www.mdbg.net/chinese/export/cedict/cedict_1_0_ts_utf-8_mdbg.txt.gz",
            "https://www.mdbg.net/chinese/export/cedict/cedict_1_0_ts_utf-8_mdbg.zip"
        )
        const val ASSET = "cedict.txt.gz"
        private val LINE = Regex("""^(\S+)\s+(\S+)\s+\[([^\]]*)]\s+/(.*)/\s*$""")
    }

    /** القاموس المدمج داخل التطبيق (يُضاف وقت البناء) */
    fun importFromAssets(ctx: android.content.Context, cancelled: () -> Boolean): Int? {
        val input = try { ctx.assets.open(ASSET) } catch (_: IOException) { return null }
        return input.use { importStream(it, {}, cancelled) }
    }

    /** @param progress نسبة 0..100 (أو -1 إذا الحجم غير معروف) */
    fun downloadAndImport(progress: (Int) -> Unit, cancelled: () -> Boolean): Int {
        var last: Exception? = null
        for (u in URLS) {
            if (cancelled()) throw IOException("أُلغي")
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "TaoTranslate/1.0 (Android)")
                }
                val code = conn.responseCode
                if (code !in 200..299) throw IOException("HTTP $code")
                val total = conn.contentLengthLong
                val counting = CountingInputStream(conn.inputStream)
                return importStream(counting, {
                    progress(if (total > 0) (counting.count * 100 / total).toInt().coerceIn(0, 100) else -1)
                }, cancelled)
            } catch (e: Exception) {
                last = e
            } finally {
                conn?.disconnect()
            }
        }
        throw IOException("تعذّر تنزيل قاموس CC-CEDICT: ${last?.message}", last)
    }

    /** يقبل ملف .txt أو .gz أو .zip (يُكتشف النوع تلقائياً) */
    fun importStream(raw: InputStream, tick: () -> Unit, cancelled: () -> Boolean): Int {
        val bis = BufferedInputStream(raw, 64 * 1024)
        bis.mark(8)
        val b0 = bis.read()
        val b1 = bis.read()
        bis.reset()
        val text: InputStream = when {
            b0 == 0x1f && b1 == 0x8b -> GZIPInputStream(bis, 64 * 1024)
            b0 == 0x50 && b1 == 0x4b -> openZipEntry(ZipInputStream(bis))
            else -> bis
        }
        val reader = BufferedReader(InputStreamReader(text, Charsets.UTF_8), 64 * 1024)
        val w = db.writableDatabase
        var n = 0
        w.beginTransaction()
        try {
            w.delete("entries", null, null)
            val st = w.compileStatement(
                "INSERT INTO entries(trad, simp, pinyin, english) VALUES(?,?,?,?)"
            )
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty() || line[0] == '#') continue
                val m = LINE.matchEntire(line) ?: continue
                val (trad, simp, py, gloss) = m.destructured
                st.clearBindings()
                st.bindString(1, trad)
                st.bindString(2, simp)
                st.bindString(3, py)
                st.bindString(4, gloss.replace("/", "; "))
                st.executeInsert()
                n++
                if (n % 3000 == 0) {
                    if (cancelled()) throw IOException("أُلغي")
                    tick()
                }
            }
            if (n < 1000) throw IOException("الملف لا يبدو قاموس CC-CEDICT صالحاً ($n سطر فقط)")
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        db.setMeta("cedict_count", n.toString())
        return n
    }

    private fun openZipEntry(z: ZipInputStream): InputStream {
        var e = z.nextEntry
        while (e != null) {
            val name = e.name.lowercase()
            if (!e.isDirectory && (name.contains("cedict") || name.endsWith(".txt") || name.endsWith(".u8"))) {
                return z
            }
            e = z.nextEntry
        }
        throw IOException("ملف zip لا يحتوي على قاموس")
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        @Volatile var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) count += it }
    }
}
