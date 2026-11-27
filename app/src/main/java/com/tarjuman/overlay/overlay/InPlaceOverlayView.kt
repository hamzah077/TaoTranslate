package com.tarjuman.overlay.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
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
        val tint: Int
    )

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
        val wasEmpty = items.isEmpty()
        data = newData
        showEnglish = english
        showArabic = arabic
        rebuild()
        invalidate()
        // ظهور ناعم بعد التمرير بدل القفزة
        if (wasEmpty && items.isNotEmpty()) {
            animate().cancel()
            alpha = 0f
            animate().alpha(1f).setDuration(160).start()
        } else if (items.isEmpty()) {
            animate().cancel()
            alpha = 1f
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        rebuild()
    }

    private fun rebuild() {
        if (width == 0 || height == 0) return
        getLocationOnScreen(loc)
        items = data.mapNotNull { (b, r) -> buildItem(b, r) }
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
        var w = b.bounds.width().toFloat()
        val h = b.bounds.height().toFloat()
        if (!styled) w = w.coerceAtLeast(dp(140f))
        w = w.coerceAtMost(width - dp(4f)).coerceAtLeast(dp(24f))
        val innerW = (w - 2 * pad).toInt().coerceAtLeast(8)
        val innerH = (h - 2 * pad).coerceAtLeast(sp(9f))

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = if (styled) b.fg else Color.WHITE
            typeface = if (styled && h > dp(18f) && b.text.length <= 12) Fonts.bold(context) else Fonts.medium(context)
        }

        // أكبر خط يدخل في مساحة النص الأصلي (بحث ثنائي بين 8sp وارتفاع السطر الأصلي)
        val maxSize = (h * 0.72f).coerceIn(sp(9f), sp(22f))
        val minSize = sp(8f)
        var lo = minSize
        var hi = maxSize
        var layout = makeLayout(text, paint.also { it.textSize = hi }, innerW)
        if (layout.height > innerH) {
            repeat(7) {
                val mid = (lo + hi) / 2
                paint.textSize = mid
                if (makeLayout(text, paint, innerW).height <= innerH) lo = mid else hi = mid
            }
            paint.textSize = lo
            layout = makeLayout(text, paint, innerW)
        }

        // إذا حتى أصغر خط ما دخل، نمد المربع للأسفل بدل ما نقص الكلام
        val boxH = maxOf(h, layout.height + 2 * pad)
        val l = left.coerceIn(0f, (width - w).coerceAtLeast(0f))
        val t = top.coerceIn(0f, (height - boxH).coerceAtLeast(0f))
        val box = RectF(l - dp(3f), t - dp(2f), l + w + dp(3f), t + boxH + dp(2f))
        val textTop = t + (boxH - layout.height) / 2f
        val bg = if (styled) b.bg else 0xEB101820.toInt()
        // طبقة زجاجية فوق البلر: فاتحة على الخلفيات الفاتحة وغامقة على الغامقة، حتى يوضح الخط
        val light = Color.red(bg) * 0.299 + Color.green(bg) * 0.587 + Color.blue(bg) * 0.114 > 140
        val tint = if (light) 0x8CFFFFFF.toInt() else 0x73000000
        val blurDst = b.blurRect?.let {
            RectF(
                (it.left - loc[0]).toFloat(), (it.top - loc[1]).toFloat(),
                (it.right - loc[0]).toFloat(), (it.bottom - loc[1]).toFloat()
            )
        }
        return Item(box, layout, bg, styled, textTop, b.blur?.takeIf { styled && !it.isRecycled }, blurDst, tint)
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
        for (it in items) {
            val radius = if (it.styled) dp(6f) else dp(8f)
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
            val pad = if (it.styled) dp(1f) else dp(5f)
            canvas.save()
            canvas.translate(it.box.left + dp(3f) + pad, it.textTop)
            it.layout.draw(canvas)
            canvas.restore()
        }
    }
}
