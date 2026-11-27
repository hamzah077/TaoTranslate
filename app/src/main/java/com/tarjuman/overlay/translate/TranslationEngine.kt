package com.tarjuman.overlay.translate

import android.content.Context
import android.util.LruCache
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.tarjuman.overlay.Prefs
import com.tarjuman.overlay.dict.DictionaryDb
import com.tarjuman.overlay.dict.DictionaryManager
import com.tarjuman.overlay.dict.Taobao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * محرك الترجمة:
 * 1) مصطلحات تاوباو الجاهزة
 * 2) أونلاين (Google Translate) – الافتراضي، لا يحتاج تحميل
 * 3) على الجهاز (ML Kit) – بدون إنترنت إذا كانت النماذج محمّلة
 */
class TranslationEngine(context: Context) {

    private val ctx = context.applicationContext
    private val db = DictionaryDb.get(ctx)

    data class Result(
        val source: String,
        val english: String,
        val arabic: String,
        val error: String? = null
    )

    private val zhEn: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.CHINESE)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
    )
    private val enAr: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )

    private val cache = LruCache<String, Result>(1500)
    private val glossCache = LruCache<String, String>(3000)

    @Volatile private var readyZh = false
    @Volatile private var readyAr = false

    /** نماذج الجهاز جاهزة؟ */
    suspend fun offlineReady(needArabic: Boolean): Boolean {
        if (needArabic) {
            if (!readyAr) readyAr = runCatching { DictionaryManager.modelsReady(true) }.getOrDefault(false)
            if (readyAr) readyZh = true
            return readyAr
        }
        if (!readyZh) readyZh = runCatching { DictionaryManager.modelsReady(false) }.getOrDefault(false)
        return readyZh
    }

    /** نقدر نترجم الآن؟ (أونلاين دائماً نحاول؛ وضع «بدون إنترنت» يحتاج النماذج) */
    suspend fun isReady(needArabic: Boolean = true): Boolean =
        !Prefs.offlineOnly(ctx) || offlineReady(needArabic)

    suspend fun translate(text: String, wantArabic: Boolean = true): Result {
        val key = text.trim()
        Taobao.lookup(key)?.let { return it }
        val wantEnglish = Prefs.wantEnglish(ctx) || !wantArabic
        val cacheKey = ck(key, wantArabic, wantEnglish)
        cache.get(cacheKey)?.let { return it }

        var onlineError: String? = null
        if (!Prefs.offlineOnly(ctx)) {
            try {
                val ar = if (wantArabic) OnlineTranslator.translate(key, "zh-CN", "ar") else ""
                val en = if (wantEnglish) OnlineTranslator.translate(key, "zh-CN", "en") else ""
                return Result(key, en, ar).also { cache.put(cacheKey, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onlineError = e.message
            }
        }

        if (!offlineReady(wantArabic)) {
            return Result(
                key, "", "",
                if (onlineError != null) "ما فيه إنترنت، ونماذج الترجمة بدون إنترنت غير محمّلة"
                else "نماذج الترجمة بدون إنترنت غير محمّلة – حمّلها من التطبيق أو ألغِ وضع «بدون إنترنت»"
            )
        }
        return try {
            val en = zhEn.translate(key).await()
            val ar = if (wantArabic) enAr.translate(en).await() else ""
            Result(key, en, ar).also { cache.put(cacheKey, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result(key, "", "", e.message ?: "خطأ في الترجمة")
        }
    }

    private fun ck(text: String, ar: Boolean, en: Boolean) = "$ar|$en|$text"

    /**
     * ترجمة كل نصوص الشاشة بأسرع طريقة:
     * مصطلحات تاوباو ← ذاكرة الجهاز (فورية) ← طلب أونلاين واحد لكل الباقي ← نص بنص كحل أخير
     */
    suspend fun translateAll(texts: List<String>, wantArabic: Boolean = true): List<Result> {
        val wantEnglish = Prefs.wantEnglish(ctx) || !wantArabic
        val keys = texts.map { it.trim() }
        val out = arrayOfNulls<Result>(keys.size)
        val missing = ArrayList<Int>()
        for ((i, k) in keys.withIndex()) {
            val r = Taobao.lookup(k) ?: cache.get(ck(k, wantArabic, wantEnglish))
            if (r != null) out[i] = r else missing.add(i)
        }

        if (missing.isNotEmpty()) {
            val disk = withContext(Dispatchers.IO) {
                runCatching { db.cachedTranslations(missing.map { ck(keys[it], wantArabic, wantEnglish) }.distinct()) }
                    .getOrDefault(emptyMap())
            }
            missing.removeAll { i ->
                val d = disk[ck(keys[i], wantArabic, wantEnglish)] ?: return@removeAll false
                val r = Result(keys[i], d.first, d.second)
                out[i] = r
                cache.put(ck(keys[i], wantArabic, wantEnglish), r)
                true
            }
        }

        if (missing.isNotEmpty() && !Prefs.offlineOnly(ctx)) {
            val src = missing.map { keys[it] }.distinct()
            try {
                val (ar, en) = coroutineScope {
                    val arD = async { if (wantArabic) OnlineTranslator.translateBatch(src, "zh-CN", "ar") else src.map { "" } }
                    val enD = async { if (wantEnglish) OnlineTranslator.translateBatch(src, "zh-CN", "en") else src.map { "" } }
                    arD.await() to enD.await()
                }
                val byText = HashMap<String, Result>()
                val save = ArrayList<Triple<String, String, String>>()
                for (j in src.indices) {
                    val r = Result(src[j], en[j], ar[j])
                    byText[src[j]] = r
                    cache.put(ck(src[j], wantArabic, wantEnglish), r)
                    save.add(Triple(ck(src[j], wantArabic, wantEnglish), en[j], ar[j]))
                }
                for (i in missing) out[i] = byText[keys[i]]
                missing.clear()
                withContext(Dispatchers.IO) { runCatching { db.saveTranslations(save) } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // نكمل تحت بالترجمة نص بنص (أو على الجهاز)
            }
        }

        if (missing.isNotEmpty()) coroutineScope {
            val sem = Semaphore(4)
            missing.map { i -> async { sem.withPermit { out[i] = translate(keys[i], wantArabic) } } }.awaitAll()
        }
        return out.map { it ?: Result("", "", "", "خطأ في الترجمة") }
    }

    /** معنى كلمة من القاموس (إنجليزي) ← عربي */
    suspend fun englishToArabic(text: String): String {
        if (text.isBlank()) return ""
        glossCache.get(text)?.let { return it }
        if (!Prefs.offlineOnly(ctx)) {
            try {
                return OnlineTranslator.translate(text, "en", "ar").also { glossCache.put(text, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        if (!offlineReady(true)) return ""
        return try {
            enAr.translate(text).await().also { glossCache.put(text, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
    }

    fun close() {
        zhEn.close()
        enAr.close()
    }
}
