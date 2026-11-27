package com.tarjuman.overlay.dict

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.tasks.await

/** نماذج الترجمة على الجهاز (قواميس اللغات الثلاث للترجمة الكاملة للجمل) */
object DictionaryManager {

    val MODELS = listOf(
        TranslateLanguage.CHINESE to "الصينية",
        TranslateLanguage.ENGLISH to "الإنجليزية",
        TranslateLanguage.ARABIC to "العربية"
    )

    suspend fun modelsReady(needArabic: Boolean = true): Boolean {
        val mgr = RemoteModelManager.getInstance()
        val langs = if (needArabic) listOf(TranslateLanguage.CHINESE, TranslateLanguage.ARABIC)
        else listOf(TranslateLanguage.CHINESE)
        for (lang in langs) {
            val ok = mgr.isModelDownloaded(TranslateRemoteModel.Builder(lang).build()).await()
            if (ok != true) return false
        }
        return true
    }

    suspend fun downloadModel(lang: String) {
        RemoteModelManager.getInstance()
            .download(TranslateRemoteModel.Builder(lang).build(), DownloadConditions.Builder().build())
            .await()
    }
}
