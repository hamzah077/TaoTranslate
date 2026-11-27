package com.tarjuman.overlay.translate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * ترجمة أونلاين عبر Google Translate (بدون تحميل نماذج، وجودة أعلى: صيني ← عربي مباشرة).
 * للسرعة: كل نصوص الشاشة في طلب واحد، والاتصال يُعاد استخدامه (keep-alive).
 */
object OnlineTranslator {

    private const val BASE = "https://translate.googleapis.com/translate_a/single?client=gtx&dt=t"
    private const val CHUNK_CHARS = 1200

    /** ترجمة نص واحد */
    suspend fun translate(text: String, from: String, to: String): String =
        withContext(Dispatchers.IO) { request(text.take(4000), from, to).trim() }

    /**
     * ترجمة عدة نصوص في طلبات قليلة (سطر لكل نص). إذا ما تطابق عدد الأسطر نرجع لترجمة كل نص لحاله.
     */
    suspend fun translateBatch(texts: List<String>, from: String, to: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        if (texts.size == 1) return listOf(translate(texts[0], from, to))
        val out = ArrayList<String>(texts.size)
        for (chunk in chunks(texts)) {
            val joined = chunk.joinToString("\n") { it.replace('\n', ' ').replace('\r', ' ') }
            val lines = try {
                withContext(Dispatchers.IO) { request(joined, from, to) }
                    .trim('\n', ' ').split('\n').map { it.trim() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (lines != null && lines.size == chunk.size && lines.none { it.isEmpty() }) {
                out.addAll(lines)
            } else {
                out.addAll(eachAlone(chunk, from, to))
            }
        }
        return out
    }

    private suspend fun eachAlone(texts: List<String>, from: String, to: String): List<String> = coroutineScope {
        val sem = Semaphore(4)
        texts.map { t -> async { sem.withPermit { translate(t, from, to) } } }.awaitAll()
    }

    private fun chunks(texts: List<String>): List<List<String>> {
        val res = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var len = 0
        for (t in texts) {
            if (cur.isNotEmpty() && len + t.length > CHUNK_CHARS) {
                res.add(cur); cur = ArrayList(); len = 0
            }
            cur.add(t); len += t.length + 1
        }
        if (cur.isNotEmpty()) res.add(cur)
        return res
    }

    /** POST (يقبل نصوص طويلة)، وإذا رفض نجرب GET */
    private fun request(text: String, from: String, to: String): String {
        val q = "q=" + URLEncoder.encode(text, "UTF-8")
        val url = "$BASE&sl=$from&tl=$to"
        return try {
            call(URL(url), q)
        } catch (e: IOException) {
            if (text.length > 1500) throw e
            call(URL("$url&$q"), null)
        }
    }

    private fun call(url: URL, postBody: String?): String {
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 6_000
        c.readTimeout = 10_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) TaoTranslate")
        if (postBody != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            c.outputStream.use { it.write(postBody.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        if (code != 200) {
            runCatching { c.errorStream?.close() }
            throw IOException("الترجمة أونلاين: HTTP $code")
        }
        // نقرأ للنهاية ونغلق الـ stream فقط (بدون disconnect) حتى يُعاد استخدام الاتصال
        val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val parts = try {
            JSONArray(body).getJSONArray(0)
        } catch (e: Exception) {
            throw IOException("رد غير متوقع من الترجمة")
        }
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val seg = parts.optJSONArray(i) ?: continue
            sb.append(seg.optString(0))
        }
        val s = sb.toString()
        if (s.isBlank()) throw IOException("ترجمة فارغة")
        return s
    }
}
