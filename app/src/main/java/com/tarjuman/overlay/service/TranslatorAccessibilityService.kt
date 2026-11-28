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
import com.tarjuman.overlay.capture.Fingerprint
import com.tarjuman.overlay.capture.OcrCapture
import com.tarjuman.overlay.capture.Pixels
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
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
        scope.launch(Dispatchers.IO) { runCatching { db.pruneCache() } }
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
                if (isMajorScroll(event)) {
                    // أول ما تسحب الصفحة تختفي الترجمة فوراً، وترجع أول ما توقف
                    hideForMotion()
                    schedule(full = true, delayMs = 150)
                } else {
                    // شريط متحرك/بانر/تبويبات صغيرة: لا نخفي الترجمة
                    schedule(full = false, delayMs = 450)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                hideForMotion()
                schedule(full = true, delayMs = 350)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> schedule(full = false, delayMs = 450)
        }
    }

    /** تمرير الصفحة الرئيسي فقط (قائمة كبيرة) – نتجاهل البانرات والأشرطة الصغيرة المتحركة */
    private fun isMajorScroll(e: AccessibilityEvent): Boolean {
        val src = e.source ?: return false
        val r = android.graphics.Rect()
        src.getBoundsInScreen(r)
        return r.height() >= resources.displayMetrics.heightPixels * 0.25f
    }

    // ───────────── تتبّع التمرير: نزيح الترجمات مع النص بدل ما نخفيها ─────────────

    private var scrollShift = 0
    private var motionHidden = false
    private var lastTrackAt = 0L
    private var rebaseJob: Job? = null

    /** نقيس كم تحرّك النص (بمطابقة نصوص فريدة قبل/بعد) ونزيح الترجمات بنفس المقدار */
    private fun trackScroll(): Boolean {
        if (!Prefs.inPlace(this) || lastResults.isEmpty()) return false
        val now = SystemClock.uptimeMillis()
        if (now - lastTrackAt < 33) return true
        lastTrackAt = now
        val base = lastResults.map { it.first }.filter { b -> lastExtra.none { it === b } }
        val oldByText = base.groupBy { it.text }.filterValues { it.size == 1 }.mapValues { it.value[0] }
        if (oldByText.isEmpty()) return false
        val current = try { NodeTextCollector.collect(this) } catch (_: Exception) { return false }
        val dys = ArrayList<Int>()
        for ((text, list) in current.groupBy { it.text }) {
            if (list.size != 1) continue
            val old = oldByText[text] ?: continue
            val nb = list[0].bounds
            if (kotlin.math.abs(nb.left - old.bounds.left) > 4) continue
            dys.add(nb.top - old.bounds.top)
        }
        if (dys.isEmpty()) return false
        dys.sort()
        scrollShift = dys[dys.size / 2]
        overlay.setInPlaceOffset(scrollShift.toFloat())
        return true
    }

    /** بعد ما يوقف التمرير: نثبّت الترجمات في أماكنها الجديدة ونترجم اللي ظهر جديد */
    private fun scheduleRebase() {
        rebaseJob?.cancel()
        debounceJob?.cancel()
        rebaseJob = scope.launch {
            delay(200)
            rebase()
            scan(fromLive = true, full = false)
        }
    }

    private fun rebase() {
        val dy = scrollShift
        if (dy == 0) return
        scrollShift = 0
        val h = resources.displayMetrics.heightPixels
        fun move(b: TextBlock): TextBlock = TextBlock(b.text, android.graphics.Rect(b.bounds).apply { offset(0, dy) }).also { nb ->
            nb.copyStyleFrom(b)
            nb.blurRect = b.blurRect?.let { android.graphics.Rect(it).apply { offset(0, dy) } }
        }
        val visible = { b: TextBlock -> b.bounds.bottom > 0 && b.bounds.top < h }
        val movedExtra = HashMap<TextBlock, TextBlock>()
        lastExtra = lastExtra.map { b -> move(b).also { movedExtra[b] = it } }.filter(visible)
        lastResults = lastResults.map { (b, r) -> (movedExtra[b] ?: move(b)) to r }.filter { visible(it.first) }
        lastSig = 0
        overlay.setInPlaceOffset(0f)
        overlay.showResults(lastResults)
    }

    private fun hideForMotion() {
        if (motionHidden && scanJob?.isActive != true) return // مخفية أصلاً (أحداث التمرير تتكرر بسرعة)
        motionHidden = true
        rebaseJob?.cancel()
        scrollShift = 0
        overlay.setInPlaceOffset(0f)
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
            if (scrollShift != 0 || rebaseJob?.isActive == true) return@launch // التمرير جاري، نخليها لما يوقف
            val f = pendingFull
            pendingFull = false
            if (!f) {
                // فحص سريع: هل تغيّر نص التطبيق؟ وإذا لا، هل تغيّرت الشاشة بصرياً؟ (نوافذ مرسومة كصور)
                val textChanged = Prefs.source(this@TranslatorAccessibilityService) != Prefs.Source.OCR &&
                    NodeTextCollector.stableSignature(NodeTextCollector.collect(this@TranslatorAccessibilityService)) != lastNodeSig
                if (!textChanged) {
                    visualRescanIfChanged()
                    return@launch
                }
            }
            scan(fromLive = true, full = f)
        }
    }

    // ───────────── اكتشاف التغيّر البصري ─────────────

    private var lastFingerprint: IntArray? = null
    private var settleJob: Job? = null

    private fun avoidRects() = overlay.drawnRects() + listOfNotNull(overlay.bubbleRect())

    /** لقطة سريعة بدون إخفاء أي شيء، ونقارنها بآخر بصمة */
    private var lastVisualAt = 0L

    private suspend fun visualRescanIfChanged() {
        if (Build.VERSION.SDK_INT < 30 || !live) return
        val now = SystemClock.uptimeMillis()
        if (now - lastVisualAt < 1100) return
        lastVisualAt = now
        val bmp = try { ScreenCapture.take(this) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
        val fp = try {
            val av = avoidRects()
            withContext(Dispatchers.Default) { Fingerprint.of(Pixels.of(bmp), av) }
        } catch (e: Exception) {
            bmp.recycle(); throw e
        }
        val d = Fingerprint.diff(lastFingerprint, fp)
        lastFingerprint = fp
        when {
            d < 0.04f -> bmp.recycle() // تغيّر بسيط جداً (بانر متحرك) أو ما فيه مقارنة
            d > 0.30f -> { // تغيّر كبير (نافذة جديدة / صفحة): نمسح ونقرأ كل شيء من لقطة نظيفة
                bmp.recycle()
                hideForMotion()
                delay(50)
                scan(fromLive = true, full = true)
            }
            // تغيّر جزئي: نستخدم نفس اللقطة (أندرويد ما يسمح بلقطة ثانية فوراً)
            else -> scan(fromLive = true, full = false, preShot = bmp)
        }
    }

    /** بعد ترجمة كاملة نتأكد مرة ثانية (النافذة يمكن كانت لسه تتحرك وقت القراءة) */
    private fun scheduleSettle() {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(900)
            if (scanJob?.isActive == true || debounceJob?.isActive == true || rebaseJob?.isActive == true) return@launch
            visualRescanIfChanged()
        }
    }

    /** زر «ترجم الآن» من القائمة */
    fun refreshNow() {
        if (!live) {
            toggleLive()
            return
        }
        hideForMotion()
        scope.launch {
            delay(50)
            scan(fromLive = false, full = true)
        }
    }

    private var lastErrorToast = 0L

    /** آخر حالة قراءة/ترجمة – تظهر من «🩺 تشخيص» في القائمة */
    private var diag = "ما صارت أي ترجمة بعد. شغّل الترجمة بالضغط على 译."

    fun showDiagnostics() {
        overlay.showInfo(
            "🩺 تشخيص آخر ترجمة (الإصدار ${runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()})\n$diag\n\nأندرويد ${Build.VERSION.RELEASE} • المصدر: ${Prefs.source(this)} • " +
                "اللغة: ${Prefs.lang(this).label} • ${if (Prefs.offlineOnly(this)) "بدون إنترنت" else "أونلاين"}"
        )
    }

    /** إذا فشلت الترجمة كلها (نت/Google) نوضح السبب بدل ما يطلع لا شيء */
    private fun reportFailures(res: List<Pair<TextBlock, TranslationEngine.Result>>) {
        if (res.isEmpty()) return
        val failed = res.count { it.second.arabic.isBlank() && it.second.english.isBlank() }
        diag += "\n• الترجمة: ${res.size - failed} نجحت، $failed فشلت" +
            (res.firstNotNullOfOrNull { it.second.error }?.let { " ($it)" } ?: "")
        if (failed * 2 < res.size) return
        val now = SystemClock.uptimeMillis()
        if (now - lastErrorToast < 10_000) return
        lastErrorToast = now
        val why = res.firstNotNullOfOrNull { it.second.error } ?: "سبب غير معروف"
        Toast.makeText(this, "تعذّرت الترجمة: $why", Toast.LENGTH_LONG).show()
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
            rebaseJob?.cancel()
            scrollShift = 0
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

    /** وضع اللمس: اضغط أي ترجمة لتفاصيلها ونطقها */
    fun toggleInspect() {
        if (overlay.isInspecting) {
            overlay.setInspect(false)
            return
        }
        if (!Prefs.inPlace(this)) Prefs.setInPlace(this, true)
        overlay.setInspect(true)
        if (!live) toggleLive() else if (lastResults.isNotEmpty()) overlay.showResults(lastResults)
    }

    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeak: Pair<String, java.util.Locale>? = null

    fun speak(text: String, locale: java.util.Locale) {
        if (text.isBlank()) return
        val engine = tts
        if (engine == null || !ttsReady) {
            pendingSpeak = text to locale
            if (engine == null) {
                tts = android.speech.tts.TextToSpeech(this) { status ->
                    ttsReady = status == android.speech.tts.TextToSpeech.SUCCESS
                    pendingSpeak?.let { (t, l) -> pendingSpeak = null; if (ttsReady) speak(t, l) }
                }
            }
            return
        }
        val res = engine.setLanguage(locale)
        if (res == android.speech.tts.TextToSpeech.LANG_MISSING_DATA || res == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED) {
            Toast.makeText(this, "صوت هذي اللغة غير مثبت – ثبّته من إعدادات «تحويل النص إلى كلام»", Toast.LENGTH_LONG).show()
            return
        }
        engine.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "tao")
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

    private var lastExtra: List<TextBlock> = emptyList()

    /**
     * @param full true بعد التمرير أو صفحة جديدة (الترجمة مخفية أصلاً فنقرأ كل شيء من جديد)،
     * false لتغيّر بسيط: نحدّث بدون ما نخفي شيء، ونحتفظ بالألوان والترجمات الموجودة
     */
    fun scan(fromLive: Boolean = false, full: Boolean = true, preShot: Bitmap? = null) {
        if (fromLive && scanJob?.isActive == true) {
            preShot?.recycle()
            return
        }
        scanJob?.cancel()
        scanJob = scope.launch {
            val ctx = this@TranslatorAccessibilityService
            val wantAr = Prefs.wantArabic(ctx)
            if (!engine.isReady(wantAr)) {
                overlay.showMessage("وضع «بدون إنترنت» مفعّل لكن نماذج الترجمة غير محمّلة. افتح TaoTranslate وحمّلها أو ألغِ الوضع.")
                return@launch
            }
            overlay.setBusy(true)
            motionHidden = false
            if (!fromLive) overlay.showLoading()
            try {
                val src = Prefs.source(ctx)
                val inPlace = Prefs.inPlace(ctx)
                val rawNodes = (if (src != Prefs.Source.OCR) NodeTextCollector.collect(ctx) else emptyList())
                    .sortedWith(compareBy<TextBlock>({ it.bounds.top }, { it.bounds.left }))
                    .take(80)
                // تحديث بسيط: نفس النص اللي ضبطنا مربعه قبل (على السطر الظاهر فعلاً) يبقى بنفس المربع
                val prevBlocks = lastResults.map { it.first }
                val nodes = if (full) rawNodes else rawNodes.map { b ->
                    prevBlocks.firstOrNull { it.text == b.text && it.bounds != b.bounds && b.bounds.contains(it.bounds) } ?: b
                }
                lastNodeSig = NodeTextCollector.stableSignature(rawNodes)

                // «تلقائي»: نترجم كل شيء على الشاشة في أي تطبيق = نص التطبيق + كل كتابة مرسومة أو داخل الصور
                val needOcr = src != Prefs.Source.TEXT

                // لقطة الشاشة: للصور (OCR) وللبلر والألوان في وضع «فوق النص»
                var shot: Bitmap? = preShot
                // في وضع «فوق النص» ما نخفي شيء (بدون وميض): نتجاهل أماكن ترجماتنا والفقاعة في الصورة
                val drawn = if (inPlace) overlay.drawnRects() else emptyList()
                val avoid = drawn + listOfNotNull(overlay.bubbleRect())
                val hide = !inPlace
                if (shot == null && (needOcr || inPlace) && Build.VERSION.SDK_INT >= 30) {
                    if (hide) overlay.setHiddenForCapture(true)
                    if (!hide && full && !fromLive) delay(40) // ننتظر إطار حتى تنمسح الترجمات القديمة
                    try {
                        if (hide) delay(60)
                        shot = ScreenCapture.take(ctx)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (src == Prefs.Source.OCR) {
                            Toast.makeText(ctx, e.message ?: "تعذّر تصوير الشاشة", Toast.LENGTH_SHORT).show()
                        }
                    } finally {
                        if (hide) overlay.setHiddenForCapture(false)
                    }
                } else if (needOcr && src == Prefs.Source.OCR) {
                    Toast.makeText(ctx, "قراءة الصور (OCR) تحتاج أندرويد 11 أو أحدث", Toast.LENGTH_SHORT).show()
                }

                // نبدأ ترجمة نص التطبيق فوراً، بالتوازي مع قراءة الصور
                val nodeTr: Deferred<List<TranslationEngine.Result>> = async {
                    if (nodes.isEmpty()) emptyList() else engine.translateAll(nodes.map { it.text }, wantAr)
                }
                // بعد التمرير/صفحة جديدة: نعرض كل جزء أول ما يجهز (نص التطبيق، ثم أجزاء الشاشة)
                val progressive = full && inPlace
                val shown = ArrayList<Pair<TextBlock, TranslationEngine.Result>>()
                val jobs = ArrayList<Job>()
                if (progressive) jobs += launch {
                    val pairs = nodes.zip(nodeTr.await())
                    shown.addAll(0, pairs)
                    overlay.showResults(shown.toList())
                }
                val matches = HashMap<Int, MutableList<TextBlock>>()
                val extraPairs = ArrayList<Pair<TextBlock, TranslationEngine.Result>>()
                var finalNodes: List<TextBlock> = nodes

                val extra = ArrayList<TextBlock>()
                var ocrCount = 0
                var ocrError: String? = null
                val bmp: Bitmap? = shot
                try {
                    val px: Pixels? = if (bmp != null) withContext(Dispatchers.Default) { Pixels.of(bmp) } else null
                    if (px != null) {
                        val av = avoid
                        lastFingerprint = withContext(Dispatchers.Default) { Fingerprint.of(px, av) }
                    }
                    if (inPlace) {
                        // نفس النص في نفس المكان ← نفس الشكل (ثبات)، المغطّى بترجمتنا ← لون جاره السابق، الجديد ← نقيس
                        val prev = lastResults.map { it.first }
                        val toSample = ArrayList<TextBlock>()
                        for (b in nodes) {
                            val same = prev.firstOrNull { it.bounds == b.bounds && it.text == b.text && it.bg != android.graphics.Color.TRANSPARENT }
                            val covered = avoid.any { android.graphics.Rect.intersects(it, b.bounds) }
                            when {
                                same != null -> b.copyStyleFrom(same)
                                covered -> prev.firstOrNull {
                                    android.graphics.Rect.intersects(it.bounds, b.bounds) && it.bg != android.graphics.Color.TRANSPARENT
                                }?.let { b.copyStyleFrom(it) } ?: run { if (px != null) toSample.add(b) }
                                px != null -> toSample.add(b)
                            }
                        }
                        if (bmp != null && px != null && toSample.isNotEmpty()) {
                            withContext(Dispatchers.Default) { ColorSampler.apply(toSample, bmp, px) }
                        }
                    }
                    if (needOcr && bmp != null && px != null) {
                        try {
                            ocrCount = OcrCapture.recognizeProgressive(bmp) { part ->
                                // نتجاهل أي شيء تحت ترجماتنا أو تحت الفقاعة.
                                // السطر اللي نصّه موجود في نص التطبيق بنفس المكان = نفس الشيء (ما نترجمه مرتين)
                                val clean = part.filter { o -> avoid.none { android.graphics.Rect.intersects(it, o.bounds) } }
                                val fresh = ArrayList<TextBlock>()
                                for (o in clean) {
                                    val i = if (src == Prefs.Source.OCR) -1 else matchNode(nodes, o)
                                    if (i >= 0) matches.getOrPut(i) { ArrayList() }.add(o) else fresh.add(o)
                                }
                                val add = fresh.filter { a -> extra.none { android.graphics.Rect.intersects(it.bounds, a.bounds) } }
                                    .take((90 - nodes.size - extra.size).coerceAtLeast(0))
                                if (add.isEmpty()) return@recognizeProgressive
                                if (inPlace) withContext(Dispatchers.Default) { ColorSampler.apply(add, bmp, px) }
                                extra.addAll(add)
                                if (progressive) jobs += launch {
                                    val r = engine.translateAll(add.map { it.text }, wantAr)
                                    shown.addAll(add.zip(r))
                                    extraPairs.addAll(add.zip(r))
                                    overlay.showResults(shown.toList())
                                }
                            }
                            // نص التطبيق اللي شفناه كامل على الشاشة: نحط ترجمته على السطر الظاهر نفسه
                            // (مربع دقيق بحجم الكتابة) بدل مربع العنصر كله (فقاعة/بطاقة)
                            val refined = HashMap<Int, TextBlock>()
                            for ((i, list) in matches) {
                                val n = nodes[i]
                                val nHan = n.text.count { Cjk.isHan(it) }
                                val got = list.sumOf { p -> p.text.count { Cjk.isHan(it) } }
                                if (nHan == 0 || got * 10 < nHan * 7) continue
                                val u = android.graphics.Rect(list[0].bounds)
                                list.forEach { u.union(it.bounds) }
                                if (u != n.bounds) refined[i] = TextBlock(n.text, u)
                            }
                            if (refined.isNotEmpty()) {
                                if (inPlace) withContext(Dispatchers.Default) { ColorSampler.apply(refined.values.toList(), bmp, px) }
                                finalNodes = nodes.mapIndexed { i, n -> refined[i] ?: n }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ocrError = e.message ?: e.toString()
                        }
                    }
                } catch (e: Exception) {
                    nodeTr.cancel()
                    jobs.forEach { it.cancel() }
                    throw e
                } finally {
                    bmp?.recycle()
                }
                // تحديث بسيط: نحتفظ بنصوص الصور السابقة (مغطاة بترجمتنا فما نقدر نقرأها الآن)
                if (!full && inPlace) {
                    val keep = lastExtra.filter { pe ->
                        extra.none { android.graphics.Rect.intersects(it.bounds, pe.bounds) } &&
                            finalNodes.none { android.graphics.Rect.intersects(it.bounds, pe.bounds) }
                    }
                    extra.addAll(0, keep)
                }
                lastExtra = extra.toList()

                val blocks = finalNodes + extra
                diag = buildString {
                    append("• نص التطبيق المقروء: ${nodes.size}\n")
                    append("• لقطة الشاشة: ")
                    append(
                        when {
                            Build.VERSION.SDK_INT < 30 -> "غير مدعومة (تحتاج أندرويد 11+)"
                            bmp != null -> "✓"
                            else -> "✗ ${ScreenCapture.lastError ?: "لم تُلتقط"}"
                        }
                    )
                    append("\n• نصوص من الصورة (OCR): ${if (needOcr) ocrCount.toString() else "مطفأة ⚠ غيّر «طريقة القراءة» إلى «تلقائي»"}")
                    if (ocrError != null) append(" ✗ $ocrError")
                    append("\n• أُضيف من الصورة: ${extra.size}")
                }
                val sig = blocks.hashCode()
                if (fromLive && sig == lastSig) {
                    nodeTr.cancel()
                    jobs.forEach { it.cancel() }
                    // نفس النص: نعيد رسم الترجمة (ربما أخفيناها وقت التمرير)
                    if (inPlace) overlay.showResults(lastResults)
                    return@launch
                }
                lastSig = sig
                if (blocks.isEmpty()) {
                    nodeTr.cancel()
                    jobs.forEach { it.cancel() }
                    lastResults = emptyList()
                    if (fromLive || inPlace) overlay.showResults(emptyList())
                    else overlay.showMessage("لا يوجد نص صيني ظاهر على الشاشة")
                    return@launch
                }
                if (full && inPlace) scheduleSettle()

                if (progressive) {
                    jobs.joinAll()
                    lastResults = finalNodes.zip(nodeTr.await()) + extraPairs
                    overlay.showResults(lastResults)
                    reportFailures(lastResults)
                    return@launch
                }

                val nodePairs = finalNodes.zip(nodeTr.await())
                if (extra.isEmpty()) {
                    lastResults = nodePairs
                    overlay.showResults(nodePairs)
                    reportFailures(nodePairs)
                    return@launch
                }
                val extraRes = engine.translateAll(extra.map { it.text }, wantAr)
                lastResults = nodePairs + extra.zip(extraRes)
                overlay.showResults(lastResults)
                reportFailures(lastResults)
            } finally {
                overlay.setBusy(false)
            }
        }
    }

    /**
     * هل سطر الصورة هذا هو نفس نص عنصر من التطبيق؟ (أغلب حروفه موجودة في نص العنصر
     * وأغلب مساحته داخل مربع العنصر) – بالمحتوى مش بحجم المربع
     */
    private fun matchNode(nodes: List<TextBlock>, o: TextBlock): Int {
        val oHan = o.text.filter { Cjk.isHan(it) }
        if (oHan.isEmpty()) return -1
        val oArea = o.bounds.width().toLong() * o.bounds.height()
        val inter = android.graphics.Rect()
        for ((i, n) in nodes.withIndex()) {
            if (!inter.setIntersect(n.bounds, o.bounds)) continue
            if (inter.width().toLong() * inter.height() * 10 < oArea * 6) continue
            val set = n.text.toSet()
            if (oHan.count { it in set } * 10 >= oHan.length * 6) return i
        }
        return -1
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
        tts?.shutdown()
        if (::overlay.isInitialized) overlay.removeAll()
        if (::engine.isInitialized) engine.close()
        super.onDestroy()
    }
}
