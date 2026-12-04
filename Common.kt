package com.pdftoolkit.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/** (المنجَز، الإجمالي) — الواجهة بتحوّله لنسبة تقدّم. */
typealias Progress = (done: Int, total: Int) -> Unit

/** بننادي عليها كل صفحة/ملف: لو المستخدم ضغط "إلغاء" بترمي CancellationException. */
suspend fun checkCancelled() = coroutineContext.ensureActive()

object Storage {
    private fun dir(ctx: Context) = File(ctx.cacheDir, "work")
    fun workDir(ctx: Context) = dir(ctx).apply { mkdirs() }
    fun cleanTemp(ctx: Context) { dir(ctx).deleteRecursively() }

    fun sizeOf(ctx: Context, uri: Uri): Long =
        ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.coerceAtLeast(0L) } ?: 0L

    fun name(ctx: Context, uri: Uri): String =
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && i >= 0) c.getString(i) else null
        } ?: "file"

    /** فحص المساحة الحرة قبل البدء (حجم الدخل × معامل أمان). */
    fun requireSpace(ctx: Context, inputBytes: Long, factor: Double = 3.0) {
        val need = (inputBytes * factor).toLong()
        val free = StatFs(ctx.cacheDir.path).availableBytes
        require(free >= need) { "المساحة الحرة غير كافية: مطلوب ~${need shr 20} ميجا والمتاح ~${free shr 20} ميجا" }
    }

    /** نسخ تدريجي (64KB) إلى الكاش — الملف ما بيتحمّلش كله في الرام. */
    fun copyToCache(ctx: Context, uri: Uri, name: String): File {
        val f = File(workDir(ctx), name)
        ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        return f
    }
}

object Bitmaps {
    /** يفك الصورة بحد أقصى maxSide (inSampleSize لتوفير الرام) + يصحّح اتجاه EXIF. */
    fun decode(ctx: Context, uri: Uri, maxSide: Int): Bitmap {
        val cr = ctx.contentResolver
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, b) }
        var s = 1
        while (maxOf(b.outWidth, b.outHeight) / (s * 2) >= maxSide) s *= 2
        val o = BitmapFactory.Options().apply { inSampleSize = s }
        var bmp = cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
            ?: error("تعذّر قراءة الصورة")
        val deg = runCatching {
            cr.openInputStream(uri)!!.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f
                }
            }
        }.getOrDefault(0f)
        val longest = maxOf(bmp.width, bmp.height)
        if (deg != 0f || longest > maxSide) {
            val k = minOf(1f, maxSide.toFloat() / longest)
            val m = Matrix().apply { postScale(k, k); postRotate(deg) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        return bmp
    }

    /** JPEG لا يدعم الشفافية: خلفية بيضاء قبل الحفظ. */
    fun toJpeg(src: Bitmap, q: Int, out: OutputStream) {
        var b = src
        if (src.hasAlpha()) {
            b = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            Canvas(b).apply { drawColor(Color.WHITE); drawBitmap(src, 0f, 0f, null) }
        }
        b.compress(Bitmap.CompressFormat.JPEG, q, out)
    }
}
