package com.tarjuman.overlay.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.tarjuman.overlay.MainActivity
import com.tarjuman.overlay.Prefs
import com.tarjuman.overlay.capture.NodeTextCollector
import com.tarjuman.overlay.capture.OcrCapture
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
    private var liveJob: Job? = null
    private var lastSig = 0
    private var lastResults: List<Pair<TextBlock, TranslationEngine.Result>> = emptyList()

    override fun onServiceConnected() {
        super.onServiceConnected()
        engine = TranslationEngine(this)
        overlay = OverlayController(this)
        overlay.showBubble()
        Toast.makeText(this, "TaoTranslate يعمل – اضغط الفقاعة 译 للترجمة", Toast.LENGTH_SHORT).show()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!live || event == null) return
        if (event.packageName?.toString() == packageName) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && Prefs.inPlace(this)) {
            overlay.clearInPlace() // لا نترك ترجمات في أماكن قديمة أثناء التمرير
        }
        if (liveJob?.isActive == true) return
        val usesOcr = Prefs.source(this) == Prefs.Source.OCR ||
            Taobao.isShoppingApp(event.packageName?.toString())
        val wait = if (usesOcr) 1500L else 700L
        liveJob = scope.launch {
            delay(wait)
            scan(fromLive = true)
        }
    }

    override fun onInterrupt() {}

    // ───────────────────────── أوامر من الواجهة ─────────────────────────

    fun onBubbleTap() {
        if (overlay.isShowingResults) hideAll() else scan()
    }

    fun toggleLive() {
        live = !live
        overlay.setLive(live)
        if (live) {
            lastSig = 0
            scan()
        } else {
            liveJob?.cancel()
        }
    }

    fun toggleDisplayMode() {
        Prefs.setInPlace(this, !Prefs.inPlace(this))
        if (lastResults.isNotEmpty()) overlay.showResults(lastResults) else scan()
    }

    /** العربية ← English ← الاثنين */
    fun cycleLang() {
        val all = Prefs.Lang.values()
        val next = all[(Prefs.lang(this).ordinal + 1) % all.size]
        Prefs.setLang(this, next)
        Toast.makeText(this, "لغة الترجمة: ${next.label}", Toast.LENGTH_SHORT).show()
        if (overlay.isShowingResults) {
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
            if (!fromLive) {
                overlay.setBusy(true)
                overlay.showLoading()
            }
            try {
                val blocks = collectBlocks()
                val sig = blocks.hashCode()
                if (fromLive && sig == lastSig) return@launch
                lastSig = sig
                if (blocks.isEmpty()) {
                    lastResults = emptyList()
                    if (fromLive) overlay.showResults(emptyList())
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
        var blocks: List<TextBlock> =
            if (src != Prefs.Source.OCR) NodeTextCollector.collect(this) else emptyList()

        // في تاوباو وتطبيقات التسوق: نقرأ نص التطبيق + الكتابة داخل صور المنتجات معاً
        val hybrid = src == Prefs.Source.AUTO &&
            Taobao.isShoppingApp(NodeTextCollector.activePackage(this))
        val needOcr = src == Prefs.Source.OCR || hybrid ||
            (src == Prefs.Source.AUTO && blocks.sumOf { Cjk.hanCount(it.text) } < 2)
        if (needOcr && Build.VERSION.SDK_INT >= 30) {
            overlay.setHiddenForCapture(true)
            try {
                delay(150)
                val ocr = OcrCapture.capture(this)
                blocks = if (hybrid) NodeTextCollector.merge(blocks, ocr) else ocr
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (src == Prefs.Source.OCR) {
                    Toast.makeText(this, e.message ?: "تعذّر تصوير الشاشة", Toast.LENGTH_SHORT).show()
                }
            } finally {
                overlay.setHiddenForCapture(false)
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
