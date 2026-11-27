package com.tarjuman.overlay.dict

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.tarjuman.overlay.App
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * يحمّل ويدمج القواميس في الخلفية:
 * 1) نماذج الترجمة: الصينية + الإنجليزية + العربية
 * 2) قاموس CC-CEDICT (صيني/بينيين/إنجليزي) من الإنترنت أو من ملف
 * 3) (اختياري) دمج كامل: ترجمة معنى كل مدخل للعربية وحفظه في نفس القاموس
 */
class DictionarySetupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        const val UNIQUE = "dict_setup"
        const val KEY_STAGE = "stage"
        const val KEY_PCT = "pct"
        const val KEY_ERROR = "error"
        private const val KEY_MERGE = "merge"
        private const val KEY_URI = "uri"
        private const val KEY_MODELS = "models"
        private const val NOTIF_ID = 4201

        fun enqueue(ctx: Context, fullMerge: Boolean, localFile: Uri? = null, models: Boolean = true) {
            val req = OneTimeWorkRequestBuilder<DictionarySetupWorker>()
                .setInputData(
                    workDataOf(KEY_MERGE to fullMerge, KEY_URI to localFile?.toString(), KEY_MODELS to models)
                )
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(ctx: Context) = WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE)
    }

    private var lastStage = ""
    private var lastPct = -2

    override suspend fun doWork(): Result {
        val fullMerge = inputData.getBoolean(KEY_MERGE, false)
        val uri = inputData.getString(KEY_URI)
        val wantModels = inputData.getBoolean(KEY_MODELS, true)
        val db = DictionaryDb.get(applicationContext)
        return try {
            // 1/3) قاموس الكلمات الصيني CC-CEDICT (تقدّم حقيقي) – فشله لا يوقف باقي التحميل
            var cedictError: String? = null
            if (uri != null || withContext(Dispatchers.IO) { db.entryCount() } == 0L) try {
                val stage = if (uri != null) "١/٣ استيراد القاموس من الملف…" else "١/٣ تجهيز قاموس الكلمات الصيني…"
                val pct = AtomicInteger(-1)
                val job = currentCoroutineContext().job
                coroutineScope {
                    val reporter = launch {
                        while (isActive) { report(stage, pct.get()); delay(700) }
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            val importer = CedictImporter(db)
                            if (uri != null) {
                                val input = applicationContext.contentResolver.openInputStream(Uri.parse(uri))
                                    ?: throw IllegalStateException("تعذّر فتح الملف")
                                input.use { importer.importStream(it, {}, { !job.isActive }) }
                            } else if (importer.importFromAssets(applicationContext) { !job.isActive } == null) {
                                importer.downloadAndImport({ pct.set(it) }, { !job.isActive })
                            }
                        }
                    } finally {
                        reporter.cancel()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cedictError = e.message ?: e.toString()
            }

            // 2/3 و 3/3) نماذج «بدون إنترنت» (اختيارية – فشلها لا يوقف التطبيق)
            var modelsError: String? = null
            if (wantModels) try {
                DictionaryManager.MODELS.forEachIndexed { i, (code, name) ->
                    val step = if (i == 0) "٢/٣" else "٣/٣"
                    report("$step نموذج $name (بدون إنترنت)… جارٍ التجهيز", -1)
                    DictionaryManager.downloadModel(applicationContext, code) { text, pct ->
                        report("$step نموذج $name (بدون إنترنت): $text", pct)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                modelsError = e.message ?: e.toString()
            }

            // 3) دمج العربي الكامل (اختياري)
            if (fullMerge && modelsError == null) mergeArabic(db)

            val done = buildString {
                append("✓ الترجمة جاهزة")
                if (cedictError != null) append("\n⚠ قاموس معاني الكلمات: $cedictError")
                if (modelsError != null) append("\n⚠ $modelsError")
            }
            report(done, 100)
            Result.success(workDataOf(KEY_STAGE to done))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(workDataOf(KEY_ERROR to (e.message ?: e.toString())))
        }
    }

    private suspend fun mergeArabic(db: DictionaryDb) {
        val tr = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.ARABIC)
                .build()
        )
        try {
            tr.downloadModelIfNeeded().await()
            val total = withContext(Dispatchers.IO) { db.entryCount() }.coerceAtLeast(1L)
            while (true) {
                currentCoroutineContext().ensureActive()
                val batch = withContext(Dispatchers.IO) { db.unmerged(120) }
                if (batch.isEmpty()) break
                val rows = coroutineScope {
                    batch.map { e ->
                        async {
                            val ar = try {
                                tr.translate(Dict.shortGloss(e.english)).await()
                            } catch (c: CancellationException) {
                                throw c
                            } catch (_: Exception) {
                                ""
                            }
                            e.id to ar
                        }
                    }.awaitAll()
                }
                withContext(Dispatchers.IO) { db.setArabicBatch(rows) }
                val done = withContext(Dispatchers.IO) { db.mergedCount() }
                report("دمج العربي مع القاموس… $done / $total", (done * 100 / total).toInt())
            }
        } finally {
            tr.close()
        }
    }

    private suspend fun report(stage: String, pct: Int) {
        if (stage == lastStage && pct == lastPct) return
        lastStage = stage
        lastPct = pct
        setProgress(workDataOf(KEY_STAGE to stage, KEY_PCT to pct))
        try {
            setForeground(foregroundInfo(stage, pct))
        } catch (_: Throwable) {
            // بعض الأجهزة تمنع الخدمة الأمامية من الخلفية؛ نكمل بدون إشعار
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("تحميل القواميس…", -1)

    private fun foregroundInfo(stage: String, pct: Int): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, App.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("TaoTranslate: القواميس")
            .setContentText(stage)
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, n)
        }
    }
}
