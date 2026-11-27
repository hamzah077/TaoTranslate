package com.tarjuman.overlay.overlay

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

    fun setLive(on: Boolean) {
        live = on
        (bubble?.background as? GradientDrawable)?.setColor(if (on) COLOR_LIVE else COLOR_IDLE)
        refreshChips()
    }

    fun setBusy(busy: Boolean) {
        bubble?.text = if (busy) "…" else "译"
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
                    when {
                        moved -> snapToEdge(v)
                        !longFired -> { hideMenu(); svc.onBubbleTap() }
                    }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            return true
        }
    }

    private fun snapToEdge(v: View) {
        val w = v.width.takeIf { it > 0 } ?: dp(52)
        bubbleLp.x = if (bubbleLp.x + w / 2 < dm.widthPixels / 2) dp(4) else dm.widthPixels - w - dp(4)
        bubbleLp.y = bubbleLp.y.coerceIn(0, (dm.heightPixels - w).coerceAtLeast(0))
        wm.updateViewLayout(v, bubbleLp)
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
        item("🌐 لغة الترجمة: ${Prefs.lang(svc).label}") { svc.cycleLang() }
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
        wm.addView(box, mlp)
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
        raiseBubble()
        return v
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
        hideMenu()
        hideResults()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
    }

    companion object {
        private const val COLOR_IDLE = 0xFF00897B.toInt()
        private const val COLOR_LIVE = 0xFFE65100.toInt()
    }
}
