package com.tarjuman.overlay.translate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * ترجمة أونلاين عبر Google Translate (بدون تحميل نماذج، وجودة أعلى: صيني ← عربي مباشرة).
 * تحتاج إنترنت؛ إذا فشلت نرجع للترجمة على الجهاز إن كانت نماذجها محمّلة.
 */
object OnlineTranslator {

    suspend fun translate(text: String, from: String, to: String): String = withContext(Dispatchers.IO) {
        val q = URLEncoder.encode(text.take(1800), "UTF-8")
        val url = URL(
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$from&tl=$to&dt=t&q=$q"
        )
        val c = url.openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8_000
            c.readTimeout = 12_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) TaoTranslate")
            val code = c.responseCode
            if (code != 200) throw IOException("الترجمة أونلاين: HTTP $code")
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parts = JSONArray(body).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val seg = parts.optJSONArray(i) ?: continue
                sb.append(seg.optString(0))
            }
            sb.toString().trim().ifEmpty { throw IOException("ترجمة فارغة") }
        } finally {
            c.disconnect()
        }
    }
}
