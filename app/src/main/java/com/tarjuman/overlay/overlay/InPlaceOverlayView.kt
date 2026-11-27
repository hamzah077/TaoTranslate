package com.tarjuman.overlay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.View
import com.tarjuman.overlay.capture.TextBlock
import com.tarjuman.overlay.translate.TranslationEngine

/** طبقة شفافة تغطي الشاشة وترسم الترجمة العربية فوق مكان النص الصيني الأصلي */
class InPlaceOverlayView(ctx: Context) : View(ctx) {

    private class Item(val box: RectF, val layout: StaticLayout)

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEB101820.toInt() }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = 0xFF26A69A.toInt()
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }

    private var data: List<Pair<TextBlock, TranslationEngine.Result>> = emptyList()
    private var items: List<Item> = emptyList()
    private val loc = IntArray(2)
    private var showEnglish = true
    private var showArabic = true

    fun setItems(newData: List<Pair<TextBlock, TranslationEngine.Result>>, english: Boolean, arabic: Boolean) {
        data = newData
        showEnglish = english
        showArabic = arabic
        rebuild()
        invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        rebuild()
    }

    private fun rebuild() {
        if (width == 0 || height == 0) return
        getLocationOnScreen(loc)
        val pad = dp(6f)
        val minW = dp(150f)
        val maxW = width - dp(8f)
        items = data.mapNotNull { (b, r) ->
            val primary = if (showArabic) r.arabic else r.english
            val main = primary.ifBlank { r.error ?: return@mapNotNull null }
            val text = SpannableStringBuilder(main)
            if (showArabic && showEnglish && r.english.isNotBlank()) {
                val s = text.length
                text.append('\n').append(r.english)
                text.setSpan(RelativeSizeSpan(0.8f), s, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(ForegroundColorSpan(0xFFB2DFDB.toInt()), s, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val w = b.bounds.width().toFloat().coerceAtLeast(minW).coerceAtMost(maxW)
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, (w - 2 * pad).toInt().coerceAtLeast(10))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setIncludePad(false)
                .build()
            val h = layout.height + 2 * pad
            val l = (b.bounds.left - loc[0]).toFloat().coerceIn(dp(4f), (width - w - dp(4f)).coerceAtLeast(dp(4f)))
            val t = (b.bounds.top - loc[1]).toFloat().coerceIn(0f, (height - h).coerceAtLeast(0f))
            Item(RectF(l, t, l + w, t + h), layout)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = dp(8f)
        val pad = dp(6f)
        for (it in items) {
            canvas.drawRoundRect(it.box, r, r, bg)
            canvas.drawRoundRect(it.box, r, r, stroke)
            canvas.save()
            canvas.translate(it.box.left + pad, it.box.top + pad)
            it.layout.draw(canvas)
            canvas.restore()
        }
    }
}
