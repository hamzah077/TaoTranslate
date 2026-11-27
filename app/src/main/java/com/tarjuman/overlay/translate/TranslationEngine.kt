package com.tarjuman.overlay.translate

import android.util.LruCache
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.tarjuman.overlay.dict.DictionaryManager
import com.tarjuman.overlay.dict.Taobao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await

/** ترجمة على الجهاز: صيني ← إنجليزي ← عربي (بدون إنترنت بعد تحميل النماذج) */
class TranslationEngine {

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

    /** @param needArabic false عند اختيار الإنجليزية فقط (لا نحتاج نموذج العربي) */
    suspend fun isReady(needArabic: Boolean = true): Boolean {
        if (needArabic) {
            if (!readyAr) readyAr = DictionaryManager.modelsReady(true)
            if (readyAr) readyZh = true
            return readyAr
        }
        if (!readyZh) readyZh = DictionaryManager.modelsReady(false)
        return readyZh
    }

    suspend fun translate(text: String, wantArabic: Boolean = true): Result {
        val key = text.trim()
        Taobao.lookup(key)?.let { return it }
        val cached = cache.get(key)
        if (cached != null && (!wantArabic || cached.arabic.isNotBlank() || cached.error != null)) return cached
        return try {
            val en = cached?.english?.takeIf { it.isNotBlank() } ?: zhEn.translate(key).await()
            val ar = if (wantArabic) enAr.translate(en).await() else ""
            Result(key, en, ar).also { cache.put(key, it) }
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

    suspend fun englishToArabic(text: String): String {
        if (text.isBlank()) return ""
        glossCache.get(text)?.let { return it }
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
