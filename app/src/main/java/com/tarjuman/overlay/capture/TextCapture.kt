package com.tarjuman.overlay.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tarjuman.overlay.dict.Cjk
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** نص صيني ظاهر على الشاشة مع مكانه */
data class TextBlock(val text: String, val bounds: Rect)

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
        for (r in list) walk(r, out, seen, 0, maxBlocks)
        return out
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        out: MutableList<TextBlock>,
        seen: MutableSet<String>,
        depth: Int,
        max: Int
    ) {
        if (depth > 80 || out.size >= max) return
        if (!node.isVisibleToUser) return
        val t = (node.text ?: node.contentDescription)?.toString()?.trim()
        if (!t.isNullOrEmpty() && Cjk.containsHan(t)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (!r.isEmpty && seen.add(t + "@" + r.toShortString())) {
                out.add(TextBlock(t.take(600), r))
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            walk(c, out, seen, depth + 1, max)
        }
    }
}

/** يصوّر الشاشة ويقرأ الصيني منها (للصور والألعاب والفيديو) – أندرويد 11+ */
@RequiresApi(30)
object OcrCapture {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    suspend fun capture(service: AccessibilityService): List<TextBlock> {
        val shot = suspendCancellableCoroutine<AccessibilityService.ScreenshotResult> { cont ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        cont.resume(result)
                    }

                    override fun onFailure(errorCode: Int) {
                        cont.resumeWithException(IllegalStateException("تصوير الشاشة فشل (رمز $errorCode)"))
                    }
                }
            )
        }
        val buffer = shot.hardwareBuffer
        val bitmap: Bitmap = try {
            val hw = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)
                ?: throw IllegalStateException("تعذّر قراءة لقطة الشاشة")
            hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
        } finally {
            buffer.close()
        }
        try {
            val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
            return result.textBlocks.mapNotNull { b ->
                val box = b.boundingBox ?: return@mapNotNull null
                val text = joinLines(b.lines.map { it.text })
                if (Cjk.containsHan(text)) TextBlock(text, box) else null
            }
        } finally {
            bitmap.recycle()
        }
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
