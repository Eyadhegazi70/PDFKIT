package com.pdftoolkit.core

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ImageTools {
    /** q = جودة JPEG، maxSide = أقصى طول للضلع الأطول بالبكسل. */
    enum class Preset(val q: Int, val maxSide: Int) { MAX(40, 1280), BALANCED(70, 2048), HIGH(88, 4096) }

    sealed interface Spec {
        data class Px(val w: Int?, val h: Int?, val keepRatio: Boolean) : Spec
        data class Pct(val pct: Int) : Spec
    }

    /** ضغط صورة أو أكتر → مجلد الإخراج (الأصل ما بيتلمسش). */
    suspend fun compress(ctx: Context, imgs: List<Uri>, tree: Uri, pr: Preset, p: Progress): String = withContext(Dispatchers.IO) {
        val dir = DocumentFile.fromTreeUri(ctx, tree) ?: error("تعذّر فتح المجلد")
        var before = 0L
        var after = 0L
        imgs.forEachIndexed { i, uri ->
            checkCancelled()
            before += Storage.sizeOf(ctx, uri)
            val bmp = Bitmaps.decode(ctx, uri, pr.maxSide)
            val f = dir.createFile("image/jpeg", Storage.name(ctx, uri).substringBeforeLast('.') + "_small")
                ?: error("تعذّر إنشاء الملف")
            ctx.contentResolver.openOutputStream(f.uri)!!.use { Bitmaps.toJpeg(bmp, pr.q, it) }
            after += f.length()
            bmp.recycle(); p(i + 1, imgs.size)
        }
        "الحجم الإجمالي: ${before shr 10} KB ← ${after shr 10} KB"
    }

    /** تغيير الحجم بالبكسل (مع قفل/فك التناسب) أو بنسبة مئوية. */
    suspend fun resize(ctx: Context, uri: Uri, out: Uri, spec: Spec): String = withContext(Dispatchers.IO) {
        val src = Bitmaps.decode(ctx, uri, Int.MAX_VALUE)
        val (w, h) = when (spec) {
            is Spec.Pct -> (src.width * spec.pct / 100) to (src.height * spec.pct / 100)
            is Spec.Px -> when {
                !spec.keepRatio -> (spec.w ?: src.width) to (spec.h ?: src.height)
                spec.w != null && spec.h != null -> {
                    val k = minOf(spec.w / src.width.toFloat(), spec.h / src.height.toFloat())
                    (src.width * k).toInt() to (src.height * k).toInt()
                }
                spec.w != null -> spec.w to (src.height * spec.w / src.width)
                spec.h != null -> (src.width * spec.h / src.height) to spec.h
                else -> src.width to src.height
            }
        }
        require(w in 1..12000 && h in 1..12000 && w.toLong() * h * 4 < 400_000_000) { "الأبعاد غير صالحة أو كبيرة جدًا" }
        val dst = Bitmap.createScaledBitmap(src, w, h, true)
        ctx.contentResolver.openOutputStream(out)!!.use { Bitmaps.toJpeg(dst, 92, it) }
        "${src.width}×${src.height} ← ${w}×${h}"
    }
}
