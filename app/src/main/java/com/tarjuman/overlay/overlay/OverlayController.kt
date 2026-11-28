package com.tarjuman.overlay.overlay

import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tarjuman.overlay.Fonts
import com.tarjuman.overlay.Prefs
import com.tarjuman.overlay.capture.TextBlock
import com.tarjuman.overlay.dict.WordInfo
import com.tarjuman.overlay.service.TranslatorAccessibilityService
import com.tarjuman.overlay.translate.TranslationEngine
import kotlin.math.hypot

/**
 * كل ما يظهر فوق التطبيقات: الفقاعة العائمة، قائمة الخيارات، لوحة الترجمة، والترجمة فوق النص.
 * نستخدم نافذة TYPE_ACCESSIBILITY_OVERLAY فلا نحتاج صلاحية "الظهور فوق التطبيقات" منفصلة.
 */
class OverlayController(private val svc: TranslatorAccessibilityService) {

    private val wm = svc.getSystemService(WindowManager::class.java)
    private val dm get() = svc.resources.displayMetrics
    private fun dp(v: Int) = (v * dm.density).toInt()
    private val main = Handler(Looper.getMainLooper())

    private var bubble: TextView? = null
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private var menu: View? = null
    private var menuLp: WindowManager.LayoutParams? = null
    private var panel: LinearLayout? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var list: LinearLayout? = null
    private var status: TextView? = null
    private var liveChip: TextView? = null
    private var modeChip: TextView? = null
    private var inPlace: InPlaceOverlayView? = null
    private var inPlaceLp: WindowManager.LayoutParams? = null
    private var panelAtTop = false
    private var live = false

    val isShowingResults: Boolean get() = panel != null || inPlace != null

    private fun lp(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT
    )

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    // ───────────────────────── الفقاعة ─────────────────────────

    fun showBubble() {
        if (bubble != null) return
        val size = dp(52)
        val tv = TextView(svc).apply {
            text = "译"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_IDLE)
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(6).toFloat()
        }
        bubbleLp = lp(
            size, size,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = dm.widthPixels - size - dp(6)
            y = dm.heightPixels / 3
        }
        tv.setOnTouchListener(BubbleTouch())
        wm.addView(tv, bubbleLp)
        bubble = tv
    }

    private fun raiseBubble() {
        val b = bubble ?: return
        try {
            wm.removeView(b)
            wm.addView(b, bubbleLp)
        } catch (_: Exception) {
        }
    }

    private var bubbleColor = COLOR_IDLE
    private var colorAnim: ValueAnimator? = null
    private var pulse: ObjectAnimator? = null

    /** تغيير لون الفقاعة بانتقال ناعم (أخضر ← برتقالي) */
    fun setLive(on: Boolean) {
        live = on
        val bg = bubble?.background as? GradientDrawable
        val to = if (on) COLOR_LIVE else COLOR_IDLE
        colorAnim?.cancel()
        colorAnim = ValueAnimator.ofObject(ArgbEvaluator(), bubbleColor, to).apply {
            duration = 260
            addUpdateListener { a -> (a.animatedValue as Int).also { c -> bubbleColor = c; bg?.setColor(c) } }
            start()
        }
        refreshChips()
    }

    /** نبض خفيف للفقاعة أثناء الترجمة */
    fun setBusy(busy: Boolean) {
        val b = bubble ?: return
        if (busy) {
            if (pulse?.isRunning == true) return
            pulse = ObjectAnimator.ofFloat(b, View.ALPHA, 1f, 0.55f).apply {
                duration = 420
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        } else {
            pulse?.cancel()
            pulse = null
            b.animate().alpha(1f).setDuration(120).start()
        }
    }

    fun setInPlaceOffset(dy: Float) {
        inPlace?.setScrollOffset(dy)
    }

    private inner class BubbleTouch : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longFired = false
        private val longPress = Runnable {
            longFired = true
            bubble?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            toggleMenu()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(90).start()
                    downX = e.rawX; downY = e.rawY
                    startX = bubbleLp.x; startY = bubbleLp.y
                    moved = false; longFired = false
                    main.postDelayed(longPress, 550)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > dp(8)) {
                        moved = true
                        main.removeCallbacks(longPress)
                        hideMenu()
                    }
                    if (moved) {
                        bubbleLp.x = startX + dx.toInt()
                        bubbleLp.y = startY + dy.toInt()
                        wm.updateViewLayout(v, bubbleLp)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    release(v)
                    when {
                        moved -> snapToEdge(v)
                        !longFired -> {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            hideMenu()
                            svc.onBubbleTap()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    release(v)
                }
            }
            return true
        }
    }

    private fun release(v: View) {
        v.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(3f)).start()
    }

    /** الفقاعة تنزلق للحافة بحركة ناعمة */
    private fun snapToEdge(v: View) {
        val w = v.width.takeIf { it > 0 } ?: dp(52)
        val fromX = bubbleLp.x
        val toX = if (bubbleLp.x + w / 2 < dm.widthPixels / 2) dp(4) else dm.widthPixels - w - dp(4)
        bubbleLp.y = bubbleLp.y.coerceIn(0, (dm.heightPixels - w).coerceAtLeast(0))
        ValueAnimator.ofInt(fromX, toX).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                bubbleLp.x = a.animatedValue as Int
                runCatching { wm.updateViewLayout(v, bubbleLp) }
            }
            start()
        }
    }

    // ───────────────────────── قائمة الضغط المطوّل ─────────────────────────

    private fun toggleMenu() {
        if (menu != null) hideMenu() else showMenu()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showMenu() {
        val box = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF2121826.toInt(), 14)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            elevation = dp(8).toFloat()
        }
        fun item(label: String, action: () -> Unit) {
            box.addView(TextView(svc).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = Fonts.medium(svc)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rounded(0x22FFFFFF, 10)
                setOnClickListener { hideMenu(); action() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            })
        }
        item(if (live) "⏸ إيقاف الترجمة المباشرة" else "▶ تشغيل الترجمة المباشرة") { svc.toggleLive() }
        item(if (Prefs.inPlace(svc)) "📋 عرض كقائمة (مع معاني الكلمات)" else "🔤 عرض فوق النص (مثل قوقل)") { svc.toggleDisplayMode() }
        item("⟳ ترجم الشاشة الآن") { svc.refreshNow() }
        item(if (inspect) "✋ إنهاء وضع اللمس" else "👆 لمس الترجمات (تفاصيل ونطق)") { svc.toggleInspect() }
        item("🌐 لغة الترجمة: ${Prefs.lang(svc).label}") { svc.cycleLang() }
        item("🩺 تشخيص") { svc.showDiagnostics() }
        item("⚙ الإعدادات والقواميس") { svc.openApp() }
        item("✕ إغلاق الفقاعة") { svc.disableSelfSafely() }

        val onLeft = bubbleLp.x < dm.widthPixels / 2
        val mlp = lp(
            dp(230), ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = if (onLeft) bubbleLp.x + dp(58) else (bubbleLp.x - dp(236)).coerceAtLeast(0)
            y = bubbleLp.y
        }
        box.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { hideMenu(); true } else false
        }
        box.alpha = 0f
        box.scaleX = 0.92f
        box.scaleY = 0.92f
        wm.addView(box, mlp)
        box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).setInterpolator(DecelerateInterpolator()).start()
        menu = box
        menuLp = mlp
    }

    fun hideMenu() {
        menu?.let { runCatching { wm.removeView(it) } }
        menu = null
        menuLp = null
    }

    // ───────────────────────── لوحة الترجمة (قائمة) ─────────────────────────

    private fun chip(label: String, onClick: () -> Unit) = TextView(svc).apply {
        text = label
        typeface = Fonts.medium(svc)
        setTextColor(Color.WHITE)
        textSize = 13f
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = rounded(0x33FFFFFF, 14)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) }
    }

    private fun ensurePanel() {
        if (panel != null) return
        val root = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF2121826.toInt(), 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val header = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(svc).apply {
            text = "TaoTranslate"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeChip = chip("") { svc.toggleDisplayMode() }
        liveChip = chip("") { svc.toggleLive() }
        header.addView(modeChip)
        header.addView(liveChip)
        header.addView(chip("⟳") { svc.scan() })
        header.addView(chip("⇅") { movePanel() })
        header.addView(chip("✕") { svc.hideAll() })

        val st = TextView(svc).apply {
            setTextColor(0xFF90A4AE.toInt())
            textSize = 12f
            setPadding(0, dp(6), 0, dp(6))
        }
        val scroll = ScrollView(svc)
        val l = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(l)
        root.addView(header)
        root.addView(st)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val plp = lp(
            ViewGroup.LayoutParams.MATCH_PARENT, (dm.heightPixels * 0.45f).toInt(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        ).apply {
            gravity = if (panelAtTop) Gravity.TOP else Gravity.BOTTOM
            y = dp(6)
        }
        wm.addView(root, plp)
        panel = root
        panelLp = plp
        list = l
        status = st
        refreshChips()
        raiseBubble()
    }

    private fun movePanel() {
        val p = panel ?: return
        val plp = panelLp ?: return
        panelAtTop = !panelAtTop
        plp.gravity = if (panelAtTop) Gravity.TOP else Gravity.BOTTOM
        wm.updateViewLayout(p, plp)
    }

    private fun refreshChips() {
        modeChip?.text = if (Prefs.inPlace(svc)) "📋 قائمة" else "🔲 فوق النص"
        liveChip?.text = if (live) "⚡ مباشر ✓" else "⚡ مباشر"
        liveChip?.background = rounded(if (live) COLOR_LIVE else 0x33FFFFFF, 14)
    }

    private fun removePanel() {
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null; panelLp = null; list = null; status = null; liveChip = null; modeChip = null
    }

    // ───────────────────────── الترجمة فوق النص ─────────────────────────

    private fun ensureInPlace(): InPlaceOverlayView {
        inPlace?.let { return it }
        val v = InPlaceOverlayView(svc)
        val ilp = lp(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        if (Build.VERSION.SDK_INT >= 28) {
            ilp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(v, ilp)
        inPlace = v
        inPlaceLp = ilp
        applyInspect()
        raiseBubble()
        return v
    }

    // ───────────────────────── وضع اللمس: اضغط أي ترجمة لتفاصيلها ─────────────────────────

    private var inspect = false
    private var hint: View? = null
    private var card: View? = null

    val isInspecting: Boolean get() = inspect

    fun setInspect(on: Boolean) {
        inspect = on
        applyInspect()
        if (on) showHint() else {
            removeHint()
            hideCard()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun applyInspect() {
        val v = inPlace ?: return
        val p = inPlaceLp ?: return
        val touchable = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        p.flags = if (inspect) p.flags and touchable.inv() else p.flags or touchable
        runCatching { wm.updateViewLayout(v, p) }
        v.setOnTouchListener(
            if (!inspect) null else View.OnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val hit = v.itemAt(e.x, e.y)
                    if (hit != null) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        showCard(hit.first, hit.second)
                    } else {
                        svc.toggleInspect() // ضغطة في مكان فاضي = خروج
                    }
                }
                true
            }
        )
    }

    private fun showHint() {
        removeHint()
        val tv = TextView(svc).apply {
            text = "👆 اضغط على أي ترجمة لتفاصيلها ونطقها • اضغط في مكان فاضي للخروج"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Fonts.medium(svc)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(0xE6121826.toInt(), 20)
        }
        val hlp = lp(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(40)
        }
        tv.alpha = 0f
        wm.addView(tv, hlp)
        tv.animate().alpha(1f).setDuration(180).start()
        hint = tv
    }

    private fun removeHint() {
        hint?.let { runCatching { wm.removeView(it) } }
        hint = null
    }

    /** بطاقة التفاصيل: الأصل الصيني + النطق + الترجمة + نطق صوتي + نسخ + معاني الكلمات */
    @SuppressLint("ClickableViewAccessibility")
    fun showCard(b: TextBlock, r: TranslationEngine.Result) {
        hideCard()
        val root = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF7121826.toInt(), 20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            elevation = dp(10).toFloat()
        }
        root.addView(label(r.source, Color.WHITE, 20f, rtl = false, bold = true))
        val pinyin = label("…", 0xFFFFD54F.toInt(), 14f, rtl = false)
        root.addView(pinyin)
        if (r.arabic.isNotBlank()) root.addView(label(r.arabic, Color.WHITE, 18f, rtl = true, bold = true).apply {
            setPadding(0, dp(8), 0, 0)
        })
        if (r.english.isNotBlank()) root.addView(label(r.english, 0xFFB2DFDB.toInt(), 14f, rtl = false).apply {
            setPadding(0, dp(4), 0, 0)
        })

        val actions = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(4))
        }
        actions.addView(chip("🔊 صيني") { svc.speak(r.source, java.util.Locale.CHINA) })
        if (r.arabic.isNotBlank()) actions.addView(chip("🔊 عربي") { svc.speak(r.arabic, java.util.Locale("ar")) })
        if (r.english.isNotBlank()) actions.addView(chip("🔊 EN") { svc.speak(r.english, java.util.Locale.US) })
        actions.addView(chip("📋 نسخ") {
            svc.copyToClipboard(listOf(r.source, r.arabic, r.english).filter { it.isNotBlank() }.joinToString("\n"))
        })
        actions.addView(chip("✕") { hideCard() })
        root.addView(android.widget.HorizontalScrollView(svc).apply {
            isHorizontalScrollBarEnabled = false
            addView(actions)
        })

        val words = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
        root.addView(words)
        svc.loadBreakdown(r.source) { list, err ->
            pinyin.text = list?.filter { it.pinyin.isNotBlank() }?.joinToString("  ") { it.pinyin }?.ifBlank { null } ?: ""
            pinyin.visibility = if (pinyin.text.isNullOrBlank()) View.GONE else View.VISIBLE
            fillBreakdown(words, list?.take(8), err)
        }

        val clp = lp(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        ).apply {
            gravity = Gravity.BOTTOM
            y = dp(10)
            width = dm.widthPixels - dp(20)
        }
        root.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { hideCard(); false } else false
        }
        root.alpha = 0f
        root.translationY = dp(60).toFloat()
        wm.addView(root, clp)
        root.animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
        card = root
        raiseBubble()
    }

    private var info: View? = null

    /** بطاقة معلومات (التشخيص): اضغط عليها تختفي، أو تختفي لحالها بعد 15 ثانية */
    fun showInfo(text: String) {
        info?.let { runCatching { wm.removeView(it) } }
        val tv = TextView(svc).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Fonts.regular(svc)
            textDirection = View.TEXT_DIRECTION_RTL
            setLineSpacing(0f, 1.15f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(0xF7121826.toInt(), 18)
            setOnClickListener { v -> runCatching { wm.removeView(v) }; if (info === v) info = null }
        }
        val ilp = lp(
            dm.widthPixels - dp(24), ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(60)
        }
        tv.alpha = 0f
        wm.addView(tv, ilp)
        tv.animate().alpha(1f).setDuration(160).start()
        info = tv
        main.postDelayed({ if (info === tv) { runCatching { wm.removeView(tv) }; info = null } }, 15_000)
    }

    fun hideCard() {
        card?.let { runCatching { wm.removeView(it) } }
        card = null
    }

    /** أماكن الترجمات المرسومة حالياً */
    fun drawnRects(): List<android.graphics.Rect> = inPlace?.drawnRects().orEmpty()

    /** مكان الفقاعة (مع هامش) حتى نتجاهل حرف 译 في قراءة الصورة */
    fun bubbleRect(): android.graphics.Rect? {
        val b = bubble ?: return null
        val size = b.width.takeIf { it > 0 } ?: dp(52)
        val m = dp(10)
        return android.graphics.Rect(bubbleLp.x - m, bubbleLp.y - m, bubbleLp.x + size + m, bubbleLp.y + size + m + dp(40))
    }

    fun clearInPlace() {
        inPlace?.setItems(emptyList(), Prefs.wantEnglish(svc), Prefs.wantArabic(svc))
    }

    private fun removeInPlace() {
        if (inspect) setInspect(false)
        inPlace?.let { runCatching { wm.removeView(it) } }
        inPlace = null
        inPlaceLp = null
    }

    // ───────────────────────── عرض النتائج ─────────────────────────

    fun showLoading() {
        if (!Prefs.inPlace(svc)) {
            ensurePanel()
            status?.text = "جارٍ القراءة والترجمة…"
        }
    }

    fun showMessage(msg: String) {
        if (Prefs.inPlace(svc)) {
            Toast.makeText(svc, msg, Toast.LENGTH_SHORT).show()
        } else {
            ensurePanel()
            status?.text = msg
            list?.removeAllViews()
        }
    }

    fun showResults(items: List<Pair<TextBlock, TranslationEngine.Result>>) {
        val english = Prefs.wantEnglish(svc)
        val arabic = Prefs.wantArabic(svc)
        if (Prefs.inPlace(svc)) {
            removePanel()
            ensureInPlace().setItems(items, english, arabic)
            return
        }
        removeInPlace()
        ensurePanel()
        val l = list ?: return
        l.removeAllViews()
        status?.text = if (items.isEmpty()) "لا يوجد نص صيني ظاهر على الشاشة"
        else "${items.size} نص • اضغط على أي نص لمعاني الكلمات • ضغطة مطوّلة للنسخ"
        for ((_, r) in items) l.addView(itemView(r, english, arabic))
    }

    private fun label(text: String, color: Int, size: Float, rtl: Boolean, bold: Boolean = false) =
        TextView(svc).apply {
            this.text = text
            setTextColor(color)
            textSize = size
            typeface = if (bold) Fonts.bold(svc) else Fonts.regular(svc)
            textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            gravity = if (rtl) Gravity.RIGHT else Gravity.LEFT
            setTextIsSelectable(false)
        }

    private fun itemView(r: TranslationEngine.Result, english: Boolean, arabic: Boolean): View {
        val box = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(0x1FFFFFFF, 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        box.addView(label(r.source, 0xFFB0BEC5.toInt(), 13f, rtl = false))
        if (english && arabic && r.english.isNotBlank()) box.addView(label(r.english, 0xFFB2DFDB.toInt(), 14f, rtl = false))
        if (arabic && r.arabic.isNotBlank()) box.addView(label(r.arabic, Color.WHITE, 17f, rtl = true, bold = true))
        if (!arabic && r.english.isNotBlank()) box.addView(label(r.english, Color.WHITE, 17f, rtl = false, bold = true))
        r.error?.let { box.addView(label("⚠ $it", 0xFFFF8A80.toInt(), 12f, rtl = true)) }

        val details = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        box.addView(details)
        box.setOnClickListener {
            if (details.visibility == View.GONE) {
                details.visibility = View.VISIBLE
                if (details.childCount == 0) {
                    details.addView(label("جارٍ البحث في القاموس…", 0xFF90A4AE.toInt(), 12f, rtl = true))
                    svc.loadBreakdown(r.source) { words, err -> fillBreakdown(details, words, err) }
                }
            } else {
                details.visibility = View.GONE
            }
        }
        box.setOnLongClickListener {
            svc.copyToClipboard(listOf(r.source, r.english, r.arabic).filter { it.isNotBlank() }.joinToString("\n"))
            true
        }
        return box
    }

    private fun fillBreakdown(container: LinearLayout, words: List<WordInfo>?, err: String?) {
        container.removeAllViews()
        if (err != null) {
            container.addView(label(err, 0xFFFFCC80.toInt(), 12f, rtl = true))
            return
        }
        for (w in words.orEmpty()) {
            val row = LinearLayout(svc).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = rounded(0x14FFFFFF, 8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            row.addView(label("${w.word}   ${w.pinyin}", 0xFFFFD54F.toInt(), 15f, rtl = false, bold = true))
            if (Prefs.wantEnglish(svc) && w.english.isNotBlank()) row.addView(label(w.english, 0xFFB2DFDB.toInt(), 12f, rtl = false))
            if (Prefs.wantArabic(svc)) row.addView(label(w.arabic.ifBlank { "—" }, Color.WHITE, 14f, rtl = true))
            container.addView(row)
        }
    }

    // ───────────────────────── عام ─────────────────────────

    /** إخفاء كل نوافذنا لحظة تصوير الشاشة حتى لا تدخل في القراءة */
    fun setHiddenForCapture(hidden: Boolean) {
        val a = if (hidden) 0f else 1f
        fun setAlpha(v: View?, p: WindowManager.LayoutParams?) {
            if (v == null || p == null) return
            p.alpha = a
            runCatching { wm.updateViewLayout(v, p) }
        }
        bubble?.let { setAlpha(it, bubbleLp) }
        setAlpha(menu, menuLp)
        setAlpha(panel, panelLp)
        setAlpha(inPlace, inPlaceLp)
    }

    fun hideResults() {
        removePanel()
        removeInPlace()
    }

    fun removeAll() {
        info?.let { runCatching { wm.removeView(it) } }
        info = null
        hideMenu()
        hideCard()
        removeHint()
        hideResults()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
    }

    companion object {
        private const val COLOR_IDLE = 0xFF00897B.toInt()
        private const val COLOR_LIVE = 0xFFE65100.toInt()
    }
}
