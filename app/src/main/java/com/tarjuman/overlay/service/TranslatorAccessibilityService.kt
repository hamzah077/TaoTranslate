package com.tarjuman.overlay.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.tarjuman.overlay.MainActivity
import com.tarjuman.overlay.Prefs
import com.tarjuman.overlay.capture.NodeTextCollector
import com.tarjuman.overlay.capture.ColorSampler
import com.tarjuman.overlay.capture.OcrCapture
import com.tarjuman.overlay.capture.ScreenCapture
import com.tarjuman.overlay.capture.TextBlock
import com.tarjuman.overlay.dict.Cjk
import com.tarjuman.overlay.dict.Dict
import com.tarjuman.overlay.dict.DictionaryDb
import com.tarjuman.overlay.dict.Segmenter
import com.tarjuman.overlay.dict.Taobao
import com.tarjuman.overlay.dict.WordInfo
import com.tarjuman.overlay.overlay.OverlayController
import com.tarjuman.overlay.translate.TranslationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * قلب التطبيق: يعمل فوق كل التطبيقات، يقرأ النص الصيني ويعرض الترجمة.
 * - ضغطة على الفقاعة: ترجمة الشاشة الحالية (ضغطة ثانية تخفي الترجمة)
 * - ضغطة مطوّلة: قائمة (ترجمة مباشرة، طريقة العرض، الإعدادات…)
 * - سحب: تحريك الفقاعة
 */
class TranslatorAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: TranslationEngine
    private lateinit var overlay: OverlayController
    private val db by lazy { DictionaryDb.get(this) }
    private val segmenter by lazy { Segmenter(db) }

    private var live = false
    private var scanJob: Job? = null
    private var debounceJob: Job? = null
    private var pendingFull = false
    private var firstPendingAt = 0L
    private var lastSig = 0
    private var lastNodeSig = 0
    private var lastResults: List<Pair<TextBlock, TranslationEngine.Result>> = emptyList()

    override fun onServiceConnected() {
        super.onServiceConnected()
        engine = TranslationEngine(this)
        overlay = OverlayController(this)
        overlay.showBubble()
        Toast.makeText(this, "TaoTranslate يعمل – اضغط الفقاعة 译 للترجمة", Toast.LENGTH_SHORT).show()
    }

    /**
     * الترجمة المباشرة:
     * - تمرير الصفحة ← تختفي الترجمة فوراً، وترجع تلقائياً بعد ما يوقف التمرير
     * - صفحة جديدة ← تختفي وتترجم الصفحة الجديدة تلقائياً
     * - تغيّر بسيط في المحتوى ← نتحقق بسرعة من النص، ونعيد الترجمة فقط لو تغيّر فعلاً
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!live || event == null) return
        if (event.packageName?.toString() == packageName) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                hideForMotion()
                schedule(full = true, delayMs = 450)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                hideForMotion()
                schedule(full = true, delayMs = 700)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> schedule(full = false, delayMs = 700)
        }
    }

    private fun hideForMotion() {
        scanJob?.cancel()
        lastSig = 0
        if (Prefs.inPlace(this)) overlay.clearInPlace()
    }

    /** ننتظر لين تهدأ الشاشة؛ التمرير ينتظر لين يوقف، والتغيّرات الصغيرة بحد أقصى 3 ثواني */
    private fun schedule(full: Boolean, delayMs: Long) {
        if (full) pendingFull = true
        val now = SystemClock.uptimeMillis()
        if (debounceJob?.isActive != true) firstPendingAt = now
        if (!pendingFull && now - firstPendingAt > 3000) return
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(delayMs)
            val f = pendingFull
            pendingFull = false
            if (!f && Prefs.source(this@TranslatorAccessibilityService) != Prefs.Source.OCR) {
                // فحص سريع بدون تصوير: هل تغيّر النص فعلاً؟
                val sig = NodeTextCollector.collect(this@TranslatorAccessibilityService).hashCode()
                if (sig == lastNodeSig) return@launch
            } else if (!f) {
                return@launch
            }
            scan(fromLive = true)
        }
    }

    override fun onInterrupt() {}

    // ───────────────────────── أوامر من الواجهة ─────────────────────────

    /** وضع «فوق النص»: ضغطة = تشغيل/إيقاف الترجمة المباشرة. وضع القائمة: إظهار/إخفاء */
    fun onBubbleTap() {
        if (Prefs.inPlace(this)) {
            toggleLive()
        } else if (overlay.isShowingResults) {
            hideAll()
        } else {
            scan()
        }
    }

    fun toggleLive() {
        live = !live
        overlay.setLive(live)
        if (live) {
            lastSig = 0
            scan()
        } else {
            debounceJob?.cancel()
            scanJob?.cancel()
            overlay.hideResults()
            overlay.setBusy(false)
        }
    }

    fun toggleDisplayMode() {
        Prefs.setInPlace(this, !Prefs.inPlace(this))
        lastSig = 0
        scan()
    }

    /** العربية ← English ← الاثنين */
    fun cycleLang() {
        val all = Prefs.Lang.values()
        val next = all[(Prefs.lang(this).ordinal + 1) % all.size]
        Prefs.setLang(this, next)
        Toast.makeText(this, "لغة الترجمة: ${next.label}", Toast.LENGTH_SHORT).show()
        if (overlay.isShowingResults || live) {
            lastSig = 0
            scan()
        }
    }

    fun hideAll() {
        if (live) toggleLive()
        scanJob?.cancel()
        overlay.hideResults()
        overlay.setBusy(false)
    }

    fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun disableSelfSafely() {
        hideAll()
        disableSelf()
    }

    fun copyToClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("ترجمة", text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "تم النسخ", Toast.LENGTH_SHORT).show()
    }

    // ───────────────────────── القراءة والترجمة ─────────────────────────

    fun scan(fromLive: Boolean = false) {
        if (fromLive && scanJob?.isActive == true) return
        scanJob?.cancel()
        scanJob = scope.launch {
            val wantAr = Prefs.wantArabic(this@TranslatorAccessibilityService)
            if (!engine.isReady(wantAr)) {
                overlay.showMessage("وضع «بدون إنترنت» مفعّل لكن نماذج الترجمة غير محمّلة. افتح TaoTranslate وحمّلها أو ألغِ الوضع.")
                return@launch
            }
            overlay.setBusy(true)
            if (!fromLive) overlay.showLoading()
            try {
                val blocks = collectBlocks()
                val sig = blocks.hashCode()
                if (fromLive && sig == lastSig) {
                    // نفس النص: نعيد رسم الترجمة (ربما أخفيناها وقت التصوير)
                    if (Prefs.inPlace(this@TranslatorAccessibilityService)) overlay.showResults(lastResults)
                    return@launch
                }
                lastSig = sig
                if (blocks.isEmpty()) {
                    lastResults = emptyList()
                    if (fromLive || Prefs.inPlace(this@TranslatorAccessibilityService)) overlay.showResults(emptyList())
                    else overlay.showMessage("لا يوجد نص صيني ظاهر على الشاشة")
                    return@launch
                }
                val results = engine.translateAll(blocks.map { it.text }, wantAr)
                lastResults = blocks.zip(results)
                overlay.showResults(lastResults)
            } finally {
                overlay.setBusy(false)
            }
        }
    }

    private suspend fun collectBlocks(): List<TextBlock> {
        val src = Prefs.source(this)
        val inPlace = Prefs.inPlace(this)
        var blocks: List<TextBlock> =
            if (src != Prefs.Source.OCR) NodeTextCollector.collect(this) else emptyList()
        lastNodeSig = blocks.hashCode()

        // في تاوباو وتطبيقات التسوق: نقرأ نص التطبيق + الكتابة داخل صور المنتجات معاً
        val hybrid = src == Prefs.Source.AUTO &&
            Taobao.isShoppingApp(NodeTextCollector.activePackage(this))
        val needOcr = src == Prefs.Source.OCR || hybrid ||
            (src == Prefs.Source.AUTO && blocks.sumOf { Cjk.hanCount(it.text) } < 2)

        // لقطة الشاشة نحتاجها للصور (OCR) ولمطابقة الألوان في وضع «فوق النص»
        if ((needOcr || inPlace) && Build.VERSION.SDK_INT >= 30) {
            var shot: Bitmap? = null
            overlay.setHiddenForCapture(true)
            try {
                delay(120)
                shot = ScreenCapture.take(this)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (src == Prefs.Source.OCR) {
                    Toast.makeText(this, e.message ?: "تعذّر تصوير الشاشة", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (inPlace) overlay.clearInPlace()
                overlay.setHiddenForCapture(false)
            }
            if (shot != null) {
                try {
                    if (needOcr) {
                        val ocr = OcrCapture.recognize(shot)
                        blocks = if (src == Prefs.Source.OCR || blocks.isEmpty()) ocr
                        else NodeTextCollector.merge(blocks, ocr)
                    }
                    if (inPlace) ColorSampler.apply(blocks, shot)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                } finally {
                    shot.recycle()
                }
            }
        } else if (needOcr && src == Prefs.Source.OCR) {
            Toast.makeText(this, "قراءة الصور (OCR) تحتاج أندرويد 11 أو أحدث", Toast.LENGTH_SHORT).show()
        }
        return blocks
            .sortedWith(compareBy<TextBlock>({ it.bounds.top }, { it.bounds.left }))
            .take(80)
    }

    /** معاني كل كلمة بالثلاث لغات من القاموس المدمج */
    fun loadBreakdown(text: String, sink: (List<WordInfo>?, String?) -> Unit) {
        scope.launch {
            try {
                val count = withContext(Dispatchers.IO) { db.entryCount() }
                if (count == 0L) {
                    sink(null, "قاموس CC-CEDICT غير محمّل بعد – حمّله من إعدادات التطبيق")
                    return@launch
                }
                sink(Dict.breakdown(text, db, segmenter, engine, Prefs.wantArabic(this@TranslatorAccessibilityService)), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sink(null, e.message ?: "خطأ في القاموس")
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        if (::overlay.isInitialized) overlay.removeAll()
        if (::engine.isInitialized) engine.close()
        super.onDestroy()
    }
}
