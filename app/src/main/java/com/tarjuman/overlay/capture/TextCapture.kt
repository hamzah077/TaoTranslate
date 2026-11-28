package com.tarjuman.overlay.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tarjuman.overlay.dict.Cjk
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** نص صيني ظاهر على الشاشة مع مكانه */
data class TextBlock(val text: String, val bounds: Rect) {
    /** لون الخلفية ولون الخط الأصليين (من لقطة الشاشة) – خارج equals عمداً */
    var bg: Int = Color.TRANSPARENT
    var fg: Int = Color.WHITE
    /** صورة مصغّرة ومموّهة لما خلف النص – تُرسم مكبّرة فتطلع خلفية بلر */
    var blur: Bitmap? = null
    /** المنطقة اللي تغطيها صورة البلر على الشاشة */
    var blurRect: Rect? = null
    /** خلفية بلون واحد (نرسم بنفس اللون كأنه جزء من التطبيق) أو صورة (نستخدم البلر) */
    var uniform: Boolean = true

    fun copyStyleFrom(o: TextBlock) {
        bg = o.bg; fg = o.fg; blur = o.blur; blurRect = o.blurRect; uniform = o.uniform
    }
}

/** يقرأ النص مباشرة من عناصر التطبيق المفتوح (سريع ودقيق) */
object NodeTextCollector {

    /** اسم حزمة التطبيق المفتوح حالياً (مثلاً com.taobao.taobao) */
    fun activePackage(service: AccessibilityService): String? = try {
        service.rootInActiveWindow?.packageName?.toString()
            ?: service.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.root?.packageName?.toString()
    } catch (_: Exception) {
        null
    }

    /**
     * دمج نص التطبيق مع نص الصور (OCR): نحتفظ بكل نص التطبيق، ونضيف من الصور فقط
     * ما ليس تكراراً له – مفيد في تاوباو لأن وصف المنتج غالباً صور فيها كتابة صينية.
     */
    fun merge(nodes: List<TextBlock>, ocr: List<TextBlock>): List<TextBlock> =
        nodes + ocr.filter { o -> nodes.none { n -> isDuplicate(o, n) } }

    private fun isDuplicate(o: TextBlock, n: TextBlock): Boolean {
        val inter = Rect()
        if (!inter.setIntersect(o.bounds, n.bounds)) return false
        val oArea = o.bounds.width().toLong() * o.bounds.height()
        if (oArea <= 0L) return true
        val nArea = n.bounds.width().toLong() * n.bounds.height()
        if (nArea > oArea * 4) return false // حاوية كبيرة (بطاقة منتج) ما تعتبر نسخة من سطر العنوان
        if (inter.width().toLong() * inter.height() * 2 < oArea) return false
        val oChars = o.text.filter { Cjk.isHan(it) }.toSet()
        if (oChars.isEmpty()) return true
        val nChars = n.text.toSet()
        return oChars.count { it in nChars } * 2 >= oChars.size
    }

    fun collect(service: AccessibilityService, maxBlocks: Int = 120): List<TextBlock> {
        val out = ArrayList<TextBlock>()
        val seen = HashSet<String>()
        val roots = try {
            service.windows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root }
        } catch (_: Exception) {
            emptyList()
        }
        val list = roots.ifEmpty { listOfNotNull(service.rootInActiveWindow) }
        val dm = service.resources.displayMetrics
        val limits = Limits((60 * dm.density).toInt(), dm.widthPixels.toLong() * dm.heightPixels / 5)
        for (r in list) walk(r, out, seen, 0, maxBlocks, limits)
        // نحذف الحاويات الكبيرة اللي تكرر نص عنصر داخلها (مثل أزرار الشريط السفلي)
        return out.filterNot { big ->
            out.any { small -> small !== big && small.text == big.text && big.bounds.contains(small.bounds) && big.bounds != small.bounds }
        }
    }

    /**
     * توقيع للمقارنة السريعة: نتجاهل الأرقام (العدادات التنازلية والأسعار المتحركة)
     * حتى ما نعيد الترجمة كل ثانية بسبب عداد.
     */
    fun stableSignature(blocks: List<TextBlock>): Int =
        blocks.joinToString("|") { it.text.filterNot { c -> c.isDigit() } + "@" + it.bounds.left + "," + it.bounds.top }
            .hashCode()

    private class Limits(val maxDescHeight: Int, val maxArea: Long)

    private fun walk(
        node: AccessibilityNodeInfo,
        out: MutableList<TextBlock>,
        seen: MutableSet<String>,
        depth: Int,
        max: Int,
        lim: Limits
    ) {
        if (depth > 80 || out.size >= max) return
        if (!node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        // النص الظاهر فقط. الأوصاف المخفية لقارئ الشاشة («زر التصفية»، «اسحب للتحديث»…) ما نترجمها؛
        // والنص المرسوم كصورة (عناوين المنتجات في تاوباو) نقرأه من لقطة الشاشة
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty() && Cjk.containsHan(t) && !r.isEmpty &&
            r.width().toLong() * r.height() <= lim.maxArea * 2
        ) {
            if (seen.add(t + "@" + r.toShortString())) out.add(TextBlock(t.take(600), r))
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            walk(c, out, seen, depth + 1, max, lim)
        }
    }
}

/** لقطة شاشة كاملة (أندرويد 11+) */
@RequiresApi(30)
object ScreenCapture {
    /** أندرويد يسمح بلقطة تقريباً كل ثانية؛ نرتّب الطلبات ونعيد المحاولة مرة إذا رُفضت */
    private const val MIN_GAP_MS = 1050L
    @Volatile private var lastAt = 0L
    @Volatile var lastError: String? = null

    suspend fun take(service: AccessibilityService): Bitmap {
        val wait = lastAt + MIN_GAP_MS - android.os.SystemClock.uptimeMillis()
        if (wait > 0) kotlinx.coroutines.delay(wait)
        return try {
            takeOnce(service).also { lastError = null }
        } catch (e: ScreenshotError) {
            if (e.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                lastError = e.message
                throw e
            }
            kotlinx.coroutines.delay(MIN_GAP_MS)
            try {
                takeOnce(service).also { lastError = null }
            } catch (e2: Exception) {
                lastError = e2.message
                throw e2
            }
        }
    }

    class ScreenshotError(val code: Int) : IllegalStateException("تصوير الشاشة رُفض (رمز $code)")

    private suspend fun takeOnce(service: AccessibilityService): Bitmap {
        lastAt = android.os.SystemClock.uptimeMillis()
        val shot = suspendCancellableCoroutine<AccessibilityService.ScreenshotResult> { cont ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        cont.resume(result)
                    }

                    override fun onFailure(errorCode: Int) {
                        cont.resumeWithException(ScreenshotError(errorCode))
                    }
                }
            )
        }
        val buffer = shot.hardwareBuffer
        try {
            val hw = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)
                ?: throw IllegalStateException("تعذّر قراءة لقطة الشاشة")
            return hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
        } finally {
            buffer.close()
        }
    }
}

/** نسخة سريعة من بكسلات الشاشة (قراءة مصفوفة بدل استدعاء getPixel لكل نقطة) */
class Pixels(val width: Int, val height: Int, private val data: IntArray) {
    fun get(x: Int, y: Int): Int = data[y * width + x]

    companion object {
        fun of(b: Bitmap): Pixels {
            val arr = IntArray(b.width * b.height)
            b.getPixels(arr, 0, b.width, 0, 0, b.width, b.height)
            return Pixels(b.width, b.height, arr)
        }
    }
}

/** قراءة الصيني من صورة الشاشة (OCR) – ثلاث أجزاء بالتوازي، وكل جزء يُرسل نتيجته أول ما يخلص */
object OcrCapture {

    private const val PARTS = 3
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(PARTS)
    private val clients by lazy {
        List(PARTS) {
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().setExecutor(pool).build())
        }
    }

    suspend fun recognizeProgressive(
        bitmap: Bitmap,
        onPart: suspend (List<TextBlock>) -> Unit
    ): Int = kotlinx.coroutines.coroutineScope {
        val h = bitmap.height
        val overlap = maxOf(90, h / 22)
        val strip = h / PARTS
        val jobs = (0 until PARTS).map { i ->
            val top = (i * strip - overlap).coerceAtLeast(0)
            val bottom = if (i == PARTS - 1) h else ((i + 1) * strip + overlap).coerceAtMost(h)
            val crop = Bitmap.createBitmap(bitmap, 0, top, bitmap.width, bottom - top)
            // للسرعة نقرأ بدقة 80% (الحروف تبقى واضحة) ونرجّع الأماكن لحجمها الأصلي
            val scale = if (bitmap.width >= 1000) 0.8f else 1f
            val sub = if (scale < 1f) {
                Bitmap.createScaledBitmap(crop, (crop.width * scale).toInt(), (crop.height * scale).toInt(), true)
                    .also { if (it !== crop && crop !== bitmap) crop.recycle() }
            } else crop
            val subH = sub.height
            async {
                try {
                    recognizeWith(clients[i], sub).mapNotNull { b ->
                        // سطر مقصوص عند حافة الجزء: نتركه للجزء المجاور (اللي فيه كامل بفضل التداخل)
                        val cutTop = top > 0 && b.bounds.top <= 3
                        val cutBottom = bottom < h && b.bounds.bottom >= subH - 3
                        if (cutTop || cutBottom) null
                        else TextBlock(
                            b.text,
                            Rect(
                                (b.bounds.left / scale).toInt(), (b.bounds.top / scale).toInt() + top,
                                (b.bounds.right / scale).toInt(), (b.bounds.bottom / scale).toInt() + top
                            )
                        )
                    }
                } finally {
                    if (sub !== bitmap) sub.recycle()
                }
            }
        }
        val seen = ArrayList<TextBlock>()
        // الجزء العلوي أولاً ثم اللي تحته – كل واحد يظهر أول ما يجهز
        for (j in jobs) {
            val fresh = j.await().filter { nb ->
                seen.none { o -> o.text == nb.text && Rect.intersects(o.bounds, nb.bounds) }
            }
            seen.addAll(fresh)
            if (fresh.isNotEmpty()) onPart(fresh)
        }
        seen.size
    }

    private suspend fun recognizeWith(
        client: com.google.mlkit.vision.text.TextRecognizer,
        bitmap: Bitmap
    ): List<TextBlock> {
        val result = client.process(InputImage.fromBitmap(bitmap, 0)).await()
        val out = ArrayList<TextBlock>()
        for (b in result.textBlocks) {
            // نقسم الكتلة لمجموعات أسطر بنفس حجم الخط ونفس البداية:
            // عنوان المنتج (سطرين) يبقى جملة وحدة، والسعر و«شاهده 20 ألف» كل واحد في مكانه
            var group = ArrayList<com.google.mlkit.vision.text.Text.Line>()
            fun flush() {
                if (group.isEmpty()) return
                val rect = Rect(group[0].boundingBox ?: return)
                group.drop(1).forEach { l -> l.boundingBox?.let { rect.union(it) } }
                val text = joinLines(group.map { it.text })
                if (Cjk.containsHan(text)) out.add(TextBlock(text, rect))
                group = ArrayList()
            }
            for (line in b.lines) {
                val lb = line.boundingBox ?: continue
                val last = group.lastOrNull()?.boundingBox
                if (last != null) {
                    val h0 = last.height().toFloat()
                    val h1 = lb.height().toFloat()
                    val sameSize = kotlin.math.abs(h1 - h0) <= maxOf(h0, h1) * 0.22f
                    val aligned = kotlin.math.abs(lb.left - last.left) <= h0 * 1.2f
                    val close = lb.top - last.bottom <= h0 * 0.8f
                    if (!(sameSize && aligned && close)) flush()
                }
                group.add(line)
            }
            flush()
        }
        return out
    }

    /** الصيني بدون مسافات بين الأسطر، وغيره بمسافة */
    private fun joinLines(lines: List<String>): String {
        val sb = StringBuilder()
        for (l in lines) {
            if (sb.isNotEmpty()) {
                val prev = sb[sb.length - 1]
                val next = l.firstOrNull()
                if (!(Cjk.isHan(prev) && next != null && Cjk.isHan(next))) sb.append(' ')
            }
            sb.append(l)
        }
        return sb.toString()
    }
}

/**
 * مثل ترجمة قوقل: نأخذ لون الخلفية حول النص (الأكثر تكراراً على حواف المربع)
 * ولون الخط (البكسلات الأبعد عن لون الخلفية) حتى نرسم العربي بنفس الشكل.
 */
object ColorSampler {

    fun apply(blocks: List<TextBlock>, bmp: Bitmap, px: Pixels) {
        for (b in blocks) {
            val r = Rect(b.bounds)
            if (!r.intersect(0, 0, bmp.width, bmp.height) || r.width() < 3 || r.height() < 3) continue
            val (bg, uniform) = background(px, r)
            b.bg = bg
            b.uniform = uniform
            b.fg = foreground(px, r, bg)
            // خلفية بلر واقعية دائماً: نمسح الحروف الصينية من الخلفية أولاً ثم نموّه
            b.blurRect = blurRectFor(bmp, r)
            b.blur = b.blurRect?.let { blurPatch(bmp, it, bg, b.fg, r.height()) }
        }
    }

    /** نقص المنطقة (مع هامش) ونصغّرها جداً ثم نموّهها؛ رسمها مكبّرة يعطي بلر ناعم وسريع */
    private fun blurRectFor(bmp: Bitmap, box: Rect): Rect? {
        val m = maxOf(3, box.height() / 5)
        val r = Rect(box.left - m, box.top - m, box.right + m, box.bottom + m)
        return if (r.intersect(0, 0, bmp.width, bmp.height) && r.width() > 2 && r.height() > 2) r else null
    }

    /**
     * 1) نقص المنطقة  2) نمسح بكسلات الحروف (الأقرب للون الخط) ونعوّضها بلون الخلفية
     * 3) نصغّر ونموّه ← خلفية حقيقية ناعمة بدون آثار الكتابة الصينية
     */
    private fun blurPatch(bmp: Bitmap, r: Rect, bg: Int, fg: Int, textH: Int): Bitmap? = try {
        val cw = r.width()
        val ch = r.height()
        val px = IntArray(cw * ch)
        bmp.getPixels(px, 0, cw, r.left, r.top, cw, ch)
        // تعويض الحروف بخليط من لون الخلفية الأقرب أفقياً (يحافظ على تدرّج الصورة)
        for (y in 0 until ch) {
            var lastBg = bg
            val row = y * cw
            for (x in 0 until cw) {
                val c = px[row + x]
                if (dist(c, fg) < dist(c, bg)) px[row + x] = lastBg else lastBg = c
            }
        }
        val clean = Bitmap.createBitmap(px, cw, ch, Bitmap.Config.ARGB_8888)
        val factor = maxOf(4, textH / 5)
        val small = Bitmap.createScaledBitmap(clean, maxOf(2, cw / factor), maxOf(2, ch / factor), true)
        if (small !== clean) clean.recycle()
        boxBlur(small)
    } catch (_: Exception) {
        null
    }

    private fun boxBlur(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        repeat(2) {
            for (y in 0 until h) for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx; val yy = y + dy
                    if (xx in 0 until w && yy in 0 until h) {
                        val c = px[yy * w + xx]
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++
                    }
                }
                tmp[y * w + x] = Color.rgb(r / n, g / n, b / n)
            }
            System.arraycopy(tmp, 0, px, 0, px.size)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        if (out !== src) src.recycle()
        return out
    }

    /** @return (لون الخلفية، هل هي لون واحد تقريباً) */
    private fun background(bmp: Pixels, r: Rect): Pair<Int, Boolean> {
        val counts = HashMap<Int, IntArray>() // مفتاح مُكمّم ← [عدد، مجموع أحمر، أخضر، أزرق]
        fun add(x: Int, y: Int) {
            val c = bmp.get(x, y)
            val key = c and 0xF0F0F0
            val a = counts.getOrPut(key) { IntArray(4) }
            a[0]++; a[1] += Color.red(c); a[2] += Color.green(c); a[3] += Color.blue(c)
        }
        val stepX = maxOf(1, r.width() / 40)
        val stepY = maxOf(1, r.height() / 12)
        val top = r.top + 1
        val bottom = r.bottom - 2
        val left = r.left + 1
        val right = r.right - 2
        var x = r.left
        while (x < r.right) { add(x, top); add(x, bottom); x += stepX }
        var y = r.top
        while (y < r.bottom) { add(left, y); add(right, y); y += stepY }
        val best = counts.values.maxByOrNull { it[0] } ?: return Color.WHITE to true
        val total = counts.values.sumOf { it[0] }
        val uniform = best[0] >= total * 0.6
        return Color.rgb(best[1] / best[0], best[2] / best[0], best[3] / best[0]) to uniform
    }

    private fun foreground(bmp: Pixels, r: Rect, bg: Int): Int {
        var n = 0
        var sr = 0; var sg = 0; var sb = 0
        val stepX = maxOf(1, r.width() / 48)
        val stepY = maxOf(1, r.height() / 16)
        var y = r.top + 1
        while (y < r.bottom - 1) {
            var x = r.left + 1
            while (x < r.right - 1) {
                val c = bmp.get(x, y)
                if (dist(c, bg) > 110) {
                    n++; sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c)
                }
                x += stepX
            }
            y += stepY
        }
        val fg = if (n > 0) Color.rgb(sr / n, sg / n, sb / n) else Color.TRANSPARENT
        return if (n == 0 || dist(fg, bg) < 120) contrastOf(bg) else fg
    }

    private fun dist(a: Int, b: Int): Int {
        val dr = Color.red(a) - Color.red(b)
        val dg = Color.green(a) - Color.green(b)
        val db = Color.blue(a) - Color.blue(b)
        return kotlin.math.sqrt((dr * dr + dg * dg + db * db).toDouble()).toInt()
    }

    private fun contrastOf(bg: Int): Int {
        val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
        return if (lum > 150) 0xFF202020.toInt() else Color.WHITE
    }
}

/**
 * بصمة مصغّرة للشاشة (شبكة 24×48 من درجات الرمادي) لاكتشاف تغيّر الشاشة بصرياً
 * – مثل فتح نافذة اختيار المقاس/اللون – حتى لو ما تغيّر نص التطبيق المقروء.
 * الخلايا تحت ترجماتنا أو الفقاعة تُستثنى (‎-1).
 */
object Fingerprint {
    private const val COLS = 24
    private const val ROWS = 48

    fun of(bmp: Pixels, avoid: List<Rect>): IntArray {
        val out = IntArray(COLS * ROWS)
        val cw = bmp.width / COLS.toFloat()
        val ch = bmp.height / ROWS.toFloat()
        for (r in 0 until ROWS) for (c in 0 until COLS) {
            val cx = (c * cw + cw / 2).toInt()
            val cy = (r * ch + ch / 2).toInt()
            if (avoid.any { it.contains(cx, cy) }) { out[r * COLS + c] = -1; continue }
            var sum = 0
            for ((dx, dy) in arrayOf(-0.25f to -0.25f, 0.25f to -0.25f, -0.25f to 0.25f, 0.25f to 0.25f, 0f to 0f)) {
                val x = (cx + dx * cw).toInt().coerceIn(0, bmp.width - 1)
                val y = (cy + dy * ch).toInt().coerceIn(0, bmp.height - 1)
                val p = bmp.get(x, y)
                sum += (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
            }
            out[r * COLS + c] = sum / 5
        }
        return out
    }

    /** نسبة الخلايا المتغيرة (0..1) بين بصمتين، أو -1 إذا ما فيه مقارنة */
    fun diff(a: IntArray?, b: IntArray?): Float {
        if (a == null || b == null || a.size != b.size) return -1f
        var valid = 0
        var changed = 0
        for (i in a.indices) {
            if (a[i] < 0 || b[i] < 0) continue
            valid++
            if (kotlin.math.abs(a[i] - b[i]) > 18) changed++
        }
        return if (valid < 20) -1f else changed.toFloat() / valid
    }
}
