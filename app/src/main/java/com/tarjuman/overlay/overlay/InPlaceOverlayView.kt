package com.tarjuman.overlay.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.View
import com.tarjuman.overlay.Fonts
import com.tarjuman.overlay.capture.TextBlock
import com.tarjuman.overlay.translate.TranslationEngine

/**
 * طبقة شفافة فوق الشاشة ترسم الترجمة مكان الصيني تماماً مثل ترجمة قوقل:
 * تغطي النص الأصلي بلون خلفيته، وتكتب الترجمة بلون خطه، وتصغّر الخط لين يدخل في نفس المساحة.
 * لا تستقبل اللمس، فأزرار تاوباو تحتها تشتغل عادي.
 */
class InPlaceOverlayView(ctx: Context) : View(ctx) {

    private class Item(
        val box: RectF,
        val layout: StaticLayout,
        val bg: Int,
        val styled: Boolean,
        val textTop: Float,
        val blur: Bitmap?,
        val blurDst: RectF?,
        val tint: Int,
        val textLeftPad: Float
    ) {
        var index = 0
        var key = ""
        var appear = 0L
    }

    private val dm = resources.displayMetrics
    private fun dp(v: Float) = v * dm.density
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, dm)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = Path()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = 0xFF26A69A.toInt()
    }

    private var data: List<Pair<TextBlock, TranslationEngine.Result>> = emptyList()
    private var items: List<Item> = emptyList()
    private val loc = IntArray(2)
    private var showEnglish = false
    private var showArabic = true

    fun setItems(newData: List<Pair<TextBlock, TranslationEngine.Result>>, english: Boolean, arabic: Boolean) {
        data = newData
        showEnglish = english
        showArabic = arabic
        rebuild()
        invalidate()
    }

    /** إزاحة كل الترجمات مع تمرير الصفحة (تبقى ملتصقة بالنص بدل ما تختفي) */
    fun setScrollOffset(dy: Float) {
        if (translationY != dy) translationY = dy
    }

    /** أي ترجمة تحت الإصبع؟ (للمس والتفاصيل) */
    fun itemAt(x: Float, y: Float): Pair<TextBlock, TranslationEngine.Result>? {
        val it = items.lastOrNull { it.box.contains(x, y) } ?: return null
        return data.getOrNull(it.index)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        rebuild()
    }

    private fun rebuild() {
        if (width == 0 || height == 0) return
        getLocationOnScreen(loc)
        // الترجمات الجديدة فقط تظهر بتلاشي ناعم، والموجودة تبقى ثابتة بدون أي وميض
        val oldKeys = items.associate { it.key to it.appear }
        val now = SystemClock.uptimeMillis()
        items = data.mapIndexedNotNull { i, (b, r) ->
            buildItem(b, r)?.also { item ->
                item.index = i
                item.key = (if (showArabic) r.arabic else r.english) + "@" + b.bounds.toShortString()
                item.appear = oldKeys[item.key] ?: now
            }
        }
    }

    private fun buildItem(b: TextBlock, r: TranslationEngine.Result): Item? {
        val primary = if (showArabic) r.arabic else r.english
        if (primary.isBlank()) return null
        val text = SpannableStringBuilder(primary)
        if (showArabic && showEnglish && r.english.isNotBlank()) {
            val s = text.length
            text.append('\n').append(r.english)
            text.setSpan(RelativeSizeSpan(0.75f), s, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        val styled = b.bg != Color.TRANSPARENT
        val pad = if (styled) dp(1f) else dp(5f)
        val left = (b.bounds.left - loc[0]).toFloat()
        val top = (b.bounds.top - loc[1]).toFloat()
        val w0 = b.bounds.width().toFloat()
        val h = b.bounds.height().toFloat()
        val innerH = (h - 2 * pad).coerceAtLeast(sp(9f))

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = if (styled) b.fg else Color.WHITE
            typeface = if (styled && b.text.length <= 8 && h > dp(22f)) Fonts.bold(context) else Fonts.medium(context)
        }

        // حجم الخط الأصلي تقريباً: الحرف الصيني مربع، فنقدّره من المساحة وعدد الحروف
        val n = b.text.count { !it.isWhitespace() }.coerceAtLeast(1)
        val estimated = minOf(h * 0.8f, kotlin.math.sqrt(w0 * h / n) * 0.95f)
        val maxSize = estimated.coerceIn(sp(9f), sp(19f))
        val readable = sp(10f)

        // نجرب نفس العرض، وإذا صار الخط صغير جداً نوسّع المربع شوي بدل ما نكتب بخط ميكروسكوبي
        var w = (if (styled) w0 else w0.coerceAtLeast(dp(140f))).coerceIn(dp(24f), width - dp(4f))
        var fit = fitText(text, paint, (w - 2 * pad).toInt().coerceAtLeast(8), innerH, maxSize)
        if (fit.second < readable) {
            for (factor in floatArrayOf(1.3f, 1.6f, 2f)) {
                val wider = (w0 * factor).coerceAtMost(width - dp(4f))
                val f = fitText(text, paint, (wider - 2 * pad).toInt().coerceAtLeast(8), innerH, maxSize)
                w = wider
                fit = f
                if (f.second >= readable) break
            }
        }
        paint.textSize = fit.second
        val layout = fit.first

        // إذا حتى أصغر خط ما دخل، نمد المربع للأسفل بدل ما نقص الكلام
        val boxH = maxOf(h, layout.height + 2 * pad)
        // العربي يتمدد لليسار (بداية السطر يمين)، الإنجليزي لليمين
        val growLeft = showArabic && w > w0
        val l0 = if (growLeft) left + w0 - w else left
        val l = l0.coerceIn(0f, (width - w).coerceAtLeast(0f))
        val t = top.coerceIn(0f, (height - boxH).coerceAtLeast(0f))
        val m = if (styled && b.uniform) dp(1.5f) else dp(3f)
        val box = RectF(l - m, t - dp(1f), l + w + m, t + boxH + dp(1f))
        val textTop = t + (boxH - layout.height) / 2f
        val bg = if (styled) b.bg else 0xEB101820.toInt()
        // طبقة زجاجية فوق البلر (للصور فقط): فاتحة على الفاتح وغامقة على الغامق
        val light = Color.red(bg) * 0.299 + Color.green(bg) * 0.587 + Color.blue(bg) * 0.114 > 140
        val tint = if (light) 0x8CFFFFFF.toInt() else 0x73000000
        val blurDst = b.blurRect?.let {
            RectF(
                (it.left - loc[0]).toFloat(), (it.top - loc[1]).toFloat(),
                (it.right - loc[0]).toFloat(), (it.bottom - loc[1]).toFloat()
            )
        }
        val blur = b.blur?.takeIf { styled && !b.uniform && !it.isRecycled }
        return Item(box, layout, bg, styled, textTop, blur, blurDst, tint, pad + m)
    }

    /** أكبر خط (≤ maxSize) يدخل في الارتفاع المتاح – بحث ثنائي */
    private fun fitText(text: CharSequence, paint: TextPaint, innerW: Int, innerH: Float, maxSize: Float): Pair<StaticLayout, Float> {
        var lo = sp(7.5f)
        var hi = maxSize
        paint.textSize = hi
        val first = makeLayout(text, paint, innerW)
        if (first.height <= innerH) return first to hi
        repeat(7) {
            val mid = (lo + hi) / 2
            paint.textSize = mid
            if (makeLayout(text, paint, innerW).height <= innerH) lo = mid else hi = mid
        }
        paint.textSize = lo
        return makeLayout(text, paint, innerW) to lo
    }

    /** أماكن الترجمات المرسومة الآن (بإحداثيات الشاشة) */
    fun drawnRects(): List<android.graphics.Rect> = items.map {
        android.graphics.Rect(
            (it.box.left + loc[0]).toInt(), (it.box.top + loc[1] + translationY).toInt(),
            (it.box.right + loc[0]).toInt(), (it.box.bottom + loc[1] + translationY).toInt()
        )
    }

    private fun makeLayout(text: CharSequence, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setIncludePad(false)
            .setLineSpacing(0f, 0.95f)
            .build()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        var animating = false
        for (it in items) {
            val a = ((now - it.appear) / FADE_MS).coerceIn(0f, 1f)
            if (a < 1f) animating = true
            val layer = if (a < 1f) canvas.saveLayerAlpha(it.box, (a * 255).toInt()) else -1
            drawItem(canvas, it)
            if (layer >= 0) canvas.restoreToCount(layer)
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun drawItem(canvas: Canvas, it: Item) {
        val radius = when {
            !it.styled -> dp(8f)
            it.blur != null -> dp(6f)
            else -> dp(2f)
        }
        if (it.blur != null && it.blurDst != null) {
            // خلفية بلر: الصورة المموّهة مقصوصة على شكل المربع
            clip.reset()
            clip.addRoundRect(it.box, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawBitmap(it.blur, null, it.blurDst, blurPaint)
            bgPaint.color = it.tint
            canvas.drawRect(it.box, bgPaint)
            canvas.restore()
        } else {
            bgPaint.color = it.bg
            canvas.drawRoundRect(it.box, radius, radius, bgPaint)
        }
        if (!it.styled) canvas.drawRoundRect(it.box, radius, radius, stroke)
        canvas.save()
        canvas.translate(it.box.left + it.textLeftPad, it.textTop)
        it.layout.draw(canvas)
        canvas.restore()
    }

    companion object {
        private const val FADE_MS = 170f
    }
}
