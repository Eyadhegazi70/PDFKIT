package com.pdftoolkit.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap

// PDFBox يخزّن الأجزاء الكبيرة في ملف مؤقت بدل الرام — أساس التعامل مع ملفات الجيجابايت
private fun mem() = MemoryUsageSetting.setupTempFileOnly()
private fun Context.sink(u: Uri) = contentResolver.openOutputStream(u)!!
private fun mb(b: Long) = "%.1f".format(b / 1048576.0)

/** دمج: الترتيب = ترتيب القائمة اللي المستخدم حدده. */
object PdfMerger {
    suspend fun execute(ctx: Context, inputs: List<Uri>, out: Uri, p: Progress): String = withContext(Dispatchers.IO) {
        require(inputs.size >= 2) { "اختار ملفين PDF على الأقل" }
        Storage.requireSpace(ctx, inputs.sumOf { Storage.sizeOf(ctx, it) })
        val m = mem()
        val opened = mutableListOf<PDDocument>()
        try {
            PDDocument(m).use { dst ->
                val util = PDFMergerUtility()
                inputs.forEachIndexed { i, uri ->
                    checkCancelled()
                    val d = PDDocument.load(Storage.copyToCache(ctx, uri, "m$i.pdf"), m)
                    opened += d                       // لازم يفضل مفتوح لحد ما نحفظ
                    util.appendDocument(dst, d)
                    p(i + 1, inputs.size)
                }
                ctx.sink(out).use { dst.save(it) }
            }
        } finally { opened.forEach { runCatching { it.close() } } }
        "تم دمج ${inputs.size} ملفات (${mb(Storage.sizeOf(ctx, out))} MB)"
    }
}

/** ترقيم الصفحات (يمين/وسط/يسار × أعلى/أسفل) — نطاق وبداية وحجم. TODO: دعم /Rotate والأرقام العربية (خط TTF). */
enum class HPos { LEFT, CENTER, RIGHT }
enum class VPos { TOP, BOTTOM }
data class NumberOpts(
    val start: Int = 1, val from: Int = 1, val to: Int = Int.MAX_VALUE,
    val size: Float = 12f, val h: HPos = HPos.CENTER, val v: VPos = VPos.BOTTOM,
)

object PdfNumberer {
    suspend fun execute(ctx: Context, input: Uri, out: Uri, o: NumberOpts, p: Progress): String = withContext(Dispatchers.IO) {
        Storage.requireSpace(ctx, Storage.sizeOf(ctx, input))
        val src = Storage.copyToCache(ctx, input, "in.pdf")
        PDDocument.load(src, mem()).use { doc ->
            val first = o.from - 1
            val last = minOf(o.to, doc.numberOfPages)
            val font = PDType1Font.HELVETICA
            val m = 24f
            for (i in first until last) {                      // صفحة بصفحة
                checkCancelled()
                val page = doc.getPage(i)
                val box = page.cropBox
                val txt = (o.start + i - first).toString()
                val w = font.getStringWidth(txt) / 1000f * o.size
                val x = when (o.h) {
                    HPos.LEFT -> box.lowerLeftX + m
                    HPos.CENTER -> box.lowerLeftX + (box.width - w) / 2
                    HPos.RIGHT -> box.upperRightX - m - w
                }
                val y = if (o.v == VPos.BOTTOM) box.lowerLeftY + m else box.upperRightY - m - o.size
                PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                    cs.beginText(); cs.setFont(font, o.size); cs.newLineAtOffset(x, y); cs.showText(txt); cs.endText()
                }
                p(i - first + 1, last - first)
            }
            ctx.sink(out).use { doc.save(it) }
        }
        "تم ترقيم الصفحات"
    }
}

/** قفل بكلمة سر (تشفير AES-128). */
object PdfLocker {
    suspend fun execute(ctx: Context, input: Uri, out: Uri, password: String, p: Progress): String = withContext(Dispatchers.IO) {
        require(password.length >= 4) { "كلمة السر لازم تكون 4 أحرف على الأقل" }
        Storage.requireSpace(ctx, Storage.sizeOf(ctx, input))
        val src = Storage.copyToCache(ctx, input, "in.pdf")
        PDDocument.load(src, mem()).use { doc ->
            doc.protect(StandardProtectionPolicy(password, password, AccessPermission()).apply { encryptionKeyLength = 128 })
            ctx.sink(out).use { doc.save(it) }
        }
        p(1, 1); "تم قفل الملف بكلمة سر"
    }
}

/**
 * ضغط PDF: بنعيد ضغط الصور الداخلية فقط (النص والرسم المتجه يفضلوا زي ما هم).
 * المستوى بيحدد أقصى دقة (DPI) وجودة JPEG. لو الناتج مش أصغر من الأصل بنمسحه ونبلّغ المستخدم.
 */
object PdfCompressor {
    enum class Level(val dpi: Int, val q: Float) { MAX(110, 0.45f), BALANCED(150, 0.70f), HIGH(220, 0.88f) }

    suspend fun execute(ctx: Context, input: Uri, out: Uri, lv: Level, p: Progress): String = withContext(Dispatchers.IO) {
        val before = Storage.sizeOf(ctx, input)
        Storage.requireSpace(ctx, before)
        val src = Storage.copyToCache(ctx, input, "in.pdf")
        PDDocument.load(src, mem()).use { doc ->
            val seen = IdentityHashMap<COSBase, PDImageXObject>()   // نفس الصورة في أكتر من صفحة تتضغط مرة واحدة
            val n = doc.numberOfPages
            for (i in 0 until n) {
                checkCancelled()
                val page = doc.getPage(i)
                val res = page.resources
                if (res != null) {
                    val maxSide = (maxOf(page.mediaBox.width, page.mediaBox.height) / 72f * lv.dpi).toInt()
                    for (name in res.xObjectNames.toList()) {
                        val img = res.getXObject(name) as? PDImageXObject ?: continue
                        val c = img.cosObject
                        if (img.isStencil || c.containsKey(COSName.SMASK) || c.containsKey(COSName.MASK)) continue // نحافظ على الشفافية
                        val cached = seen[c]
                        if (cached != null) { res.put(name, cached); continue }
                        if (lv != Level.MAX && maxOf(img.width, img.height) <= maxSide) continue
                        val bmp = decode(img, maxSide) ?: continue
                        val newImg = JPEGFactory.createFromImage(doc, bmp, lv.q)
                        bmp.recycle()
                        seen[c] = newImg; res.put(name, newImg)
                    }
                }
                p(i + 1, n)
            }
            ctx.sink(out).use { doc.save(it) }
        }
        val after = Storage.sizeOf(ctx, out)
        if (after >= before) {
            runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, out) }
            error("الملف محسّن بالفعل — مفيش تصغير ممكن بهذا المستوى")
        }
        "من ${mb(before)} إلى ${mb(after)} MB (توفير ${100 - after * 100 / before}%)"
    }

    /** JPEG: نفكه بـinSampleSize (رام قليلة). غير JPEG: نفكه عادي لو مش ضخم. */
    private fun decode(img: PDImageXObject, maxSide: Int): Bitmap? {
        val big = maxOf(img.width, img.height)
        var bmp: Bitmap? = if (img.suffix == "jpg") {
            val bytes = img.stream.createInputStream(listOf("DCTDecode")).use { it.readBytes() }
            var s = 1
            while (big / (s * 2) >= maxSide) s *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
        } else if (big <= 4000) img.image else null
        if (bmp != null && maxOf(bmp.width, bmp.height) > maxSide) {
            val k = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
            val sc = Bitmap.createScaledBitmap(
                bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true,
            )
            bmp.recycle(); bmp = sc
        }
        return bmp
    }
}

/** صور → PDF: صفحة لكل صورة بعرض A4، والكتابة بالتدريج بدون تجميع كل الصور في الرام. */
object ImagesToPdf {
    suspend fun execute(ctx: Context, imgs: List<Uri>, out: Uri, p: Progress): String = withContext(Dispatchers.IO) {
        Storage.requireSpace(ctx, imgs.sumOf { Storage.sizeOf(ctx, it) })
        PDDocument(mem()).use { doc ->
            imgs.forEachIndexed { i, uri ->
                checkCancelled()
                val bmp = Bitmaps.decode(ctx, uri, 2480)            // ≈ A4 عند 300dpi
                val img = JPEGFactory.createFromImage(doc, bmp, 0.85f)
                val w = 595f
                val h = w * bmp.height / bmp.width
                val page = PDPage(PDRectangle(w, h)); doc.addPage(page)
                PDPageContentStream(doc, page).use { it.drawImage(img, 0f, 0f, w, h) }
                bmp.recycle(); p(i + 1, imgs.size)
            }
            ctx.sink(out).use { doc.save(it) }
        }
        "تم إنشاء PDF من ${imgs.size} صورة"
    }
}

/** PDF → JPG بـPdfRenderer المدمج: صفحة واحدة في الذاكرة كل مرة، وكل صفحة تتحفظ فورًا في المجلد المختار. */
object PdfToImages {
    suspend fun execute(ctx: Context, pdf: Uri, tree: Uri, dpi: Int, quality: Int, p: Progress): String = withContext(Dispatchers.IO) {
        val dir = DocumentFile.fromTreeUri(ctx, tree) ?: error("تعذّر فتح المجلد")
        var n = 0
        ctx.contentResolver.openFileDescriptor(pdf, "r")!!.use { fd ->
            PdfRenderer(fd).use { r ->
                n = r.pageCount
                for (i in 0 until n) {
                    checkCancelled()
                    r.openPage(i).use { pg ->
                        val k = dpi / 72f
                        val s = minOf(1f, 4000f / (maxOf(pg.width, pg.height) * k))   // سقف 4000px للضلع الأطول
                        val bmp = Bitmap.createBitmap((pg.width * k * s).toInt(), (pg.height * k * s).toInt(), Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val f = dir.createFile("image/jpeg", "page_%04d".format(i + 1)) ?: error("تعذّر إنشاء الملف")
                        ctx.contentResolver.openOutputStream(f.uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                        bmp.recycle()
                    }
                    p(i + 1, n)
                }
            }
        }
        "تم حفظ $n صورة في المجلد"
    }
}
