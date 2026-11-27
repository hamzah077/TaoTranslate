package com.tarjuman.overlay.dict

import android.app.DownloadManager
import android.content.Context
import android.os.SystemClock
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import java.io.IOException
import java.util.Locale

/** نماذج الترجمة على الجهاز (قواميس اللغات للترجمة الكاملة للجمل) */
object DictionaryManager {

    /** الإنجليزية مدمجة في ML Kit دائماً فلا تحتاج تحميل */
    val MODELS = listOf(
        TranslateLanguage.CHINESE to "الصينية",
        TranslateLanguage.ARABIC to "العربية"
    )

    private const val STALL_MS = 3 * 60_000L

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

    /**
     * تحميل نموذج مع متابعة حقيقية:
     * - يعرض الميجابايت المحمّلة وسبب التوقف (بانتظار الشبكة/الواي فاي)
     * - إذا اكتمل الملف ولم تصل إشارة الانتهاء (مشكلة في بعض الأجهزة) نكمل تلقائياً
     * - إذا ما تحمّل شيء لمدة 3 دقائق نوقف برسالة واضحة بدل التعليق
     */
    suspend fun downloadModel(ctx: Context, lang: String, onStatus: suspend (String, Int) -> Unit) {
        val mgr = RemoteModelManager.getInstance()
        val model = TranslateRemoteModel.Builder(lang).build()
        if (mgr.isModelDownloaded(model).await() == true) return

        clearStuckDownloads(ctx)
        val task = mgr.download(model, DownloadConditions.Builder().build())
        var lastBytes = -1L
        var lastChange = SystemClock.elapsedRealtime()
        var checks = 0
        while (true) {
            if (task.isComplete) {
                task.exception?.let { throw it }
                return
            }
            if (checks++ % 3 == 0 && mgr.isModelDownloaded(model).await() == true) return

            val st = queryDownloads(ctx)
            if (st.bytes != lastBytes) {
                lastBytes = st.bytes
                lastChange = SystemClock.elapsedRealtime()
            }
            onStatus(st.text, st.pct)

            if (SystemClock.elapsedRealtime() - lastChange > STALL_MS) {
                throw IOException(
                    "تحميل نماذج «بدون إنترنت» ما بدأ" + (st.reason?.let { " ($it)" } ?: "") +
                        ". الترجمة أونلاين تشتغل عادي. لو تبي بدون إنترنت: شغّل الواي فاي، أوقف «توفير البيانات»، " +
                        "وتأكد إن «مدير التنزيلات» مفعّل في إعدادات التطبيقات، ثم أعد المحاولة."
                )
            }
            delay(2000)
        }
    }

    /** حذف تنزيلات قديمة معلّقة (من محاولات سابقة) حتى لا تسد قائمة الانتظار */
    private fun clearStuckDownloads(ctx: Context) {
        try {
            val dm = ctx.getSystemService(DownloadManager::class.java)
            val q = DownloadManager.Query().setFilterByStatus(
                DownloadManager.STATUS_PENDING or DownloadManager.STATUS_PAUSED or DownloadManager.STATUS_FAILED
            )
            val ids = ArrayList<Long>()
            dm.query(q)?.use { c ->
                val iId = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                while (c.moveToNext()) ids.add(c.getLong(iId))
            }
            if (ids.isNotEmpty()) dm.remove(*ids.toLongArray())
        } catch (_: Exception) {
        }
    }

    private class Status(val text: String, val pct: Int, val bytes: Long, val reason: String?)

    /** نقرأ حالة التحميل من مدير التنزيلات في أندرويد (ML Kit يحمّل من خلاله) */
    private fun queryDownloads(ctx: Context): Status {
        return try {
            val dm = ctx.getSystemService(DownloadManager::class.java)
            val q = DownloadManager.Query().setFilterByStatus(
                DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PAUSED
            )
            var done = 0L
            var total = 0L
            var reason: String? = null
            var any = false
            dm.query(q)?.use { c ->
                val iDone = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val iTotal = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val iStatus = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                val iReason = c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                while (c.moveToNext()) {
                    any = true
                    done += c.getLong(iDone).coerceAtLeast(0)
                    total += c.getLong(iTotal).coerceAtLeast(0)
                    val s = c.getInt(iStatus)
                    if (s == DownloadManager.STATUS_PAUSED) reason = pausedReason(c.getInt(iReason))
                    if (s == DownloadManager.STATUS_PENDING && reason == null) reason = "في قائمة الانتظار"
                }
            }
            when {
                !any -> Status("جارٍ التجهيز…", -1, 0, null)
                total > 0 -> Status(
                    "${mb(done)} / ${mb(total)} ميجا" + (reason?.let { " – $it" } ?: ""),
                    (done * 100 / total).toInt(), done, reason
                )
                else -> Status("${mb(done)} ميجا" + (reason?.let { " – $it" } ?: ""), -1, done, reason)
            }
        } catch (_: Exception) {
            Status("جارٍ التحميل…", -1, 0, null)
        }
    }

    private fun pausedReason(r: Int) = when (r) {
        DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "بانتظار الإنترنت"
        DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "بانتظار الواي فاي"
        DownloadManager.PAUSED_WAITING_TO_RETRY -> "خطأ في الشبكة، يعيد المحاولة"
        else -> "متوقف مؤقتاً"
    }

    private fun mb(b: Long) = String.format(Locale.US, "%.1f", b / 1_048_576.0)
}
