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
        // الترجمة داخل مربع النص الأصلي تماماً: لا توسيع ولا تمديد – الخط يصغر لين يدخل
        val left = (b.bounds.left - loc[0]).toFloat()
        val top = (b.bounds.top - loc[1]).toFloat()
        val w = b.bounds.width().toFloat().coerceAtLeast(dp(10f))
        val h = b.bounds.height().toFloat().coerceAtLeast(dp(8f))
        val padX = dp(1f)
        val padY = 0f
        val innerW = (w - 2 * padX).toInt().coerceAtLeast(4)
        val innerH = (h - 2 * padY)

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = if (styled) b.fg else Color.WHITE
            typeface = if (b.text.length <= 8 && h > dp(22f)) Fonts.bold(context) else Fonts.medium(context)
        }

        // حجم قريب من الأصلي كحد أعلى (الحرف الصيني مربع)
        val n = b.text.count { !it.isWhitespace() }.coerceAtLeast(1)
        val estimated = minOf(h * 0.82f, kotlin.math.sqrt(w * h / n) * 0.98f)
        val maxSize = estimated.coerceIn(sp(6f), sp(20f))
        var layout = fitText(text, paint, innerW, innerH, maxSize)
        // «العربية + English»: إذا الإنجليزي بيصغّر الخط، نكتفي بالعربي في مكانه (الاثنين في وضع اللمس)
        if (text.length > primary.length && paint.textSize < sp(10.5f)) {
            layout = fitText(primary, paint, innerW, innerH, maxSize)
        }

        val m = dp(1.5f)
        val box = RectF(left - m, top - m * 0.5f, left + w + m, top + h + m * 0.5f)
        val textTop = top + (h - layout.height) / 2f
        val bg = if (styled) b.bg else 0xEB101820.toInt()
        // طبقة خفيفة جداً فوق البلر فقط لتوضيح الخط (حسب لون الخلفية)
        val light = Color.red(bg) * 0.299 + Color.green(bg) * 0.587 + Color.blue(bg) * 0.114 > 140
        val tint = if (light) 0x33FFFFFF else 0x33000000
        val blurDst = b.blurRect?.let {
            RectF(
                (it.left - loc[0]).toFloat(), (it.top - loc[1]).toFloat(),
                (it.right - loc[0]).toFloat(), (it.bottom - loc[1]).toFloat()
            )
        }
        val blur = b.blur?.takeIf { styled && !it.isRecycled }
        return Item(box, layout, bg, styled, textTop, blur, blurDst, tint, padX + m)
    }

    /** أكبر خط (≤ maxSize) يدخل في المربع – بحث ثنائي؛ وإذا حتى 5sp ما كفى نقص بـ «…» */
    private fun fitText(text: CharSequence, paint: TextPaint, innerW: Int, innerH: Float, maxSize: Float): StaticLayout {
        var lo = sp(5f)
        var hi = maxSize
        paint.textSize = hi
        val first = makeLayout(text, paint, innerW)
        if (first.height <= innerH) return first
        paint.textSize = lo
        if (makeLayout(text, paint, innerW).height <= innerH) {
            repeat(8) {
                val mid = (lo + hi) / 2
                paint.textSize = mid
                if (makeLayout(text, paint, innerW).height <= innerH) lo = mid else hi = mid
            }
            paint.textSize = lo
            return makeLayout(text, paint, innerW)
        }
        // آخر حل: أصغر خط + عدد الأسطر اللي تدخل فقط، والباقي «…»
        paint.textSize = lo
        val lines = (innerH / paint.fontSpacing).toInt().coerceAtLeast(1)
        return makeLayout(text, paint, innerW, lines)
    }

    /** أماكن الترجمات المرسومة الآن (بإحداثيات الشاشة) */
    fun drawnRects(): List<android.graphics.Rect> = items.map {
        android.graphics.Rect(
            (it.box.left + loc[0]).toInt(), (it.box.top + loc[1] + translationY).toInt(),
            (it.box.right + loc[0]).toInt(), (it.box.bottom + loc[1] + translationY).toInt()
        )
    }

    private fun makeLayout(text: CharSequence, paint: TextPaint, width: Int, maxLines: Int = Int.MAX_VALUE): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setIncludePad(false)
            .setLineSpacing(0f, 0.92f)
            .setMaxLines(maxLines)
            .setEllipsize(if (maxLines == Int.MAX_VALUE) null else android.text.TextUtils.TruncateAt.END)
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
        val radius = if (it.styled) dp(4f) else dp(8f)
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
        canvas.clipRect(it.box) // الخط ما يطلع من مكانه أبداً
        canvas.translate(it.box.left + it.textLeftPad, it.textTop)
        it.layout.draw(canvas)
        canvas.restore()
    }

    companion object {
        private const val FADE_MS = 110f
    }
}
