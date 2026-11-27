package com.tarjuman.overlay.translate

import android.content.Context
import android.util.LruCache
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.tarjuman.overlay.Prefs
import com.tarjuman.overlay.dict.DictionaryManager
import com.tarjuman.overlay.dict.Taobao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await

/**
 * محرك الترجمة:
 * 1) مصطلحات تاوباو الجاهزة
 * 2) أونلاين (Google Translate) – الافتراضي، لا يحتاج تحميل
 * 3) على الجهاز (ML Kit) – بدون إنترنت إذا كانت النماذج محمّلة
 */
class TranslationEngine(context: Context) {

    private val ctx = context.applicationContext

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
        val cacheKey = "$wantArabic|$wantEnglish|$key"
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

    suspend fun translateAll(texts: List<String>, wantArabic: Boolean = true): List<Result> = coroutineScope {
        val sem = Semaphore(4)
        texts.map { t -> async { sem.withPermit { translate(t, wantArabic) } } }.awaitAll()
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
