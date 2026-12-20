package com.example.qiafan.fanfou

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 本机处理完成、可以直接放进 multipart 表单的图片。 */
internal class UploadPhoto(val bytes: ByteArray, val mimeType: String, val filename: String) {
    val size: Int get() = bytes.size
}

/**
 * 选图之后、上传之前的本机处理，全部在内存里完成，不写临时文件。
 *
 * 饭否文档没有声明图片的格式和大小上限，这里按常见实现采用的 5MB 设上限：静态图片长边缩到
 * [MAX_EDGE] 以内，重新编码为 JPEG（PNG 保留为 PNG），并把 EXIF 方向烘进像素、去掉其余 EXIF
 * （含拍摄位置）。GIF 原样上传以保留动画；HEIC、WebP 等格式经重编码后也能发出去。
 */
internal object PhotoUpload {
    const val MAX_EDGE = 2048
    const val MAX_BYTES = 5 * 1024 * 1024
    private val jpegQualities = listOf(90, 85, 80, 75, 70)

    /**
     * 把选中的图片处理成可上传的字节。[openSource] 每次调用都应返回一个新的流，处理过程中会多次打开。
     * 无法识别或超出上限时抛出带中文原因的异常，由界面原样显示。
     */
    fun prepare(openSource: () -> InputStream): UploadPhoto {
        val header = openSource().use { readUpTo(it, 8) }
        val magic = header.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        if (magic.startsWith("47494638")) {
            val bytes = openSource().use { readCapped(it) } ?: error("这张 GIF 超过 5MB，请换一张更小的")
            return UploadPhoto(bytes, "image/gif", "photo.gif")
        }
        val keepPng = magic.startsWith("89504e470d0a1a0a")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(openSource(), null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("无法识别这张图片，请换一张试试")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
        val orientation = openSource().use { stream ->
            runCatching {
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        }
        // 内存不够就加大采样率重来；四次都读不进内存才算超出本机能力。
        repeat(4) {
            try {
                val decoded = BitmapFactory.decodeStream(openSource(), null, BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }) ?: error("无法读取这张图片，可能是不支持的图片格式")
                val transformed = Bitmap.createBitmap(
                    decoded, 0, 0, decoded.width, decoded.height, transform(orientation, decoded), true
                )
                if (transformed !== decoded) decoded.recycle()
                return encode(transformed, keepPng)
            } catch (oom: OutOfMemoryError) {
                sample *= 2
            }
        }
        error("这张图片太大，本机无法处理，请换一张")
    }

    /** 写动态页的缩略预览：降采样到短边不小于 [minEdge]，小图保持原样。 */
    fun preview(bytes: ByteArray, minEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= minEdge) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        })
    }

    /** RFC 1867 的 multipart 表单；[fields] 保持传入顺序，文件固定用 `photo` 字段。 */
    fun multipartBody(boundary: String, fields: Map<String, String>, photo: UploadPhoto): ByteArray {
        val out = ByteArrayOutputStream()
        fun text(value: String) {
            out.write(value.toByteArray(Charsets.UTF_8))
        }
        for ((name, value) in fields) {
            text("--$boundary\r\n")
            text("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
            text("$value\r\n")
        }
        text("--$boundary\r\n")
        text("Content-Disposition: form-data; name=\"photo\"; filename=\"${photo.filename}\"\r\n")
        text("Content-Type: ${photo.mimeType}\r\n\r\n")
        out.write(photo.bytes)
        text("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }

    /** EXIF 方向按 Glide 的映射写进矩阵，再按需等比缩小；不放大。 */
    private fun transform(orientation: Int, source: Bitmap): Matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(-90f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                preRotate(90f)
                preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                preRotate(-90f)
                preScale(-1f, 1f)
            }
        }
        val scale = minOf(1f, MAX_EDGE / maxOf(source.width, source.height).toFloat())
        if (scale < 1f) postScale(scale, scale)
    }

    private fun encode(bitmap: Bitmap, keepPng: Boolean): UploadPhoto {
        try {
            if (keepPng) {
                encodeBytes(bitmap, Bitmap.CompressFormat.PNG, 100)?.let { return UploadPhoto(it, "image/png", "photo.png") }
            }
            // JPEG 没有透明通道，带透明的图先垫白底，避免透明处变成黑色。
            val opaque = if (bitmap.hasAlpha()) flatten(bitmap) else bitmap
            try {
                val bytes = jpegQualities.firstNotNullOfOrNull { encodeBytes(opaque, Bitmap.CompressFormat.JPEG, it) }
                    ?: error("这张图片处理后仍超过 5MB，请换一张")
                return UploadPhoto(bytes, "image/jpeg", "photo.jpg")
            } finally {
                if (opaque !== bitmap) opaque.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun flatten(source: Bitmap): Bitmap =
        Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888).apply {
            val canvas = Canvas(this)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(source, 0f, 0f, null)
        }

    private fun encodeBytes(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(format, quality, out) || out.size() > MAX_BYTES) return null
        return out.toByteArray()
    }

    private fun readUpTo(stream: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = stream.read(buffer, filled, count - filled)
            if (read <= 0) break
            filled += read
        }
        return buffer.copyOf(filled)
    }

    /** 读取整个流；超过 [cap] 时返回 null，避免为了判断大小把超大文件读进内存。 */
    private fun readCapped(stream: InputStream, cap: Int = MAX_BYTES): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            if (out.size() + read > cap) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
