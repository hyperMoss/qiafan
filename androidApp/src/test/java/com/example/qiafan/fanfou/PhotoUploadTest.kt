package com.example.qiafan.fanfou

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoUploadTest {
    @get:Rule val folder = TemporaryFolder()
    private val author = FanfouUser("author", "作者", "", false)
    private val original = FanfouStatus("original", "这是被转发的原文", "", author, false, null, null, null)

    @Test fun uploadRequestsAreSignedOverOauthParametersOnlyUsingTheHttpAddress() {
        val oauth = mapOf(
            "oauth_consumer_key" to "key", "oauth_nonce" to "nonce", "oauth_signature_method" to "HMAC-SHA1",
            "oauth_timestamp" to "1", "oauth_token" to "token", "oauth_version" to "1.0"
        )
        val upload = FanfouApi.signatureBase(
            "POST", "https://api.fanfou.com/photos/upload.json", oauth, mapOf("status" to "hello world"),
            includeForm = false
        )
        assertEquals(
            "POST&http%3A%2F%2Fapi.fanfou.com%2Fphotos%2Fupload.json&" +
                "oauth_consumer_key%3Dkey%26oauth_nonce%3Dnonce%26oauth_signature_method%3DHMAC-SHA1%26" +
                "oauth_timestamp%3D1%26oauth_token%3Dtoken%26oauth_version%3D1.0",
            upload
        )
        // 普通接口照旧把表单字段签进去，上传这条特例不能波及它们。
        val form = FanfouApi.signatureBase(
            "POST", "https://api.fanfou.com/statuses/update.json", oauth, mapOf("status" to "hello world"),
            includeForm = true
        )
        assertEquals(
            "POST&http%3A%2F%2Fapi.fanfou.com%2Fstatuses%2Fupdate.json&" +
                "oauth_consumer_key%3Dkey%26oauth_nonce%3Dnonce%26oauth_signature_method%3DHMAC-SHA1%26" +
                "oauth_timestamp%3D1%26oauth_token%3Dtoken%26oauth_version%3D1.0%26status%3Dhello%2520world",
            form
        )
    }

    @Test fun multipartBodySendsTheCaptionBeforeThePhotoField() {
        val photo = UploadPhoto(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0x11), "image/jpeg", "photo.jpg")
        val body = PhotoUpload.multipartBody("QiafanBoundary", linkedMapOf("status" to "午后的猫"), photo)
        val head = ("--QiafanBoundary\r\nContent-Disposition: form-data; name=\"status\"\r\n\r\n午后的猫\r\n" +
            "--QiafanBoundary\r\n" +
            "Content-Disposition: form-data; name=\"photo\"; filename=\"photo.jpg\"\r\n" +
            "Content-Type: image/jpeg\r\n\r\n").toByteArray(Charsets.UTF_8)
        val tail = "\r\n--QiafanBoundary--\r\n".toByteArray(Charsets.UTF_8)
        assertArrayEquals(head + photo.bytes + tail, body)
    }

    @Test fun gifIsUploadedUnchangedToKeepItsAnimation() {
        val gif = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61) + ByteArray(64) { (it % 251).toByte() }
        val result = PhotoUpload.prepare { ByteArrayInputStream(gif) }
        assertArrayEquals(gif, result.bytes)
        assertEquals("image/gif", result.mimeType)
        assertEquals("photo.gif", result.filename)
    }

    @Test fun gifLargerThanTheLimitIsRejected() {
        val gif = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61) + ByteArray(PhotoUpload.MAX_BYTES)
        val result = runCatching { PhotoUpload.prepare { ByteArrayInputStream(gif) } }
        assertEquals("这张 GIF 超过 5MB，请换一张更小的", result.exceptionOrNull()?.message)
    }

    @Test fun unreadableFilesAreRejectedWithAReason() {
        val result = runCatching { PhotoUpload.prepare { ByteArrayInputStream("not an image".toByteArray()) } }
        assertEquals("无法识别这张图片，请换一张试试", result.exceptionOrNull()?.message)
    }

    @Test fun largeJpegIsScaledToTheLongEdgeLimitAndReEncoded() {
        val result = PhotoUpload.prepare { ByteArrayInputStream(jpeg(halves(3000, 1500), 95)) }

        assertEquals("image/jpeg", result.mimeType)
        assertEquals("photo.jpg", result.filename)
        assertTrue(result.size <= PhotoUpload.MAX_BYTES)
        val uploaded = decode(result)
        assertEquals(PhotoUpload.MAX_EDGE, uploaded.width)
        assertEquals(1024, uploaded.height)
        assertColorNear(Color.RED, uploaded.getPixel(512, 512))
        assertColorNear(Color.BLUE, uploaded.getPixel(1536, 512))
    }

    @Test fun exifRotationIsBakedIntoThePixels() {
        val file = folder.newFile("rotated.jpg")
        file.outputStream().use { halves(3000, 1500).compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }

        val uploaded = decode(PhotoUpload.prepare { FileInputStream(file) })

        // 竖拍照片的左侧在画面顶部；方向进了像素，服务器不必再读 EXIF。
        assertEquals(1024, uploaded.width)
        assertEquals(PhotoUpload.MAX_EDGE, uploaded.height)
        assertColorNear(Color.RED, uploaded.getPixel(512, 512))
        assertColorNear(Color.BLUE, uploaded.getPixel(512, 1536))
    }

    @Test fun transparentPngKeepsItsFormatAndAlpha() {
        val source = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
        Canvas(source).drawRect(0f, 0f, 100f, 200f, Paint().apply { color = Color.RED })
        val png = ByteArrayOutputStream()
        assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, png))

        val result = PhotoUpload.prepare { ByteArrayInputStream(png.toByteArray()) }

        assertEquals("image/png", result.mimeType)
        assertEquals("photo.png", result.filename)
        val uploaded = decode(result)
        assertEquals(300, uploaded.width)
        assertEquals(200, uploaded.height)
        assertColorNear(Color.RED, uploaded.getPixel(50, 100))
        assertEquals(0, Color.alpha(uploaded.getPixel(200, 100)))
    }

    @Test fun emptyComposeAsksForTextOrAPhoto() = compose { _, body ->
        textView(body, "发布").performClick()
        assertEquals("请先写点内容或添加一张图片", ShadowToast.getTextOfLatestToast())
    }

    @Test fun repostingOffersNoPhotoPickerBecauseTheUploadApiHasNoRepostParameter() = compose(original) { _, body ->
        assertTrue(descendants(body).none { it.contentDescription == "添加图片" })
    }

    @Test fun pickedPhotoIsPreviewedAndCanBeRemovedBeforePublishing() = compose { activity, body ->
        described(body, "添加图片").performClick()
        val picked = field(activity, "composePhotoPicked") as (Uri) -> Unit
        val uri = Uri.parse("content://qiafan.test/picked.jpg")
        val bytes = jpeg(halves(400, 300), 90)
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }

        picked(uri)
        finishRequest(activity)

        assertTrue(texts(body).contains("已添加图片"))
        assertEquals(View.GONE, described(body, "添加图片").visibility)
        described(body, "移除已添加的图片").performClick()
        assertFalse(texts(body).contains("已添加图片"))
        assertEquals(View.VISIBLE, described(body, "添加图片").visibility)
    }

    @Test fun leavingTheComposePageDropsThePendingPickHandler() = compose { activity, body ->
        assertNull(field(activity, "composePhotoPicked"))
        described(body, "添加图片").performClick()
        assertNotNull(field(activity, "composePhotoPicked"))
        FanfouActivity::class.java.getDeclaredMethod("shell", String::class.java, Boolean::class.javaPrimitiveType,
            View::class.java, View::class.java).apply { isAccessible = true }.invoke(activity, "浏览历史", false, null, null)
        assertNull(field(activity, "composePhotoPicked"))
    }

    /** 左半红、右半蓝的测试图，便于判断方向有没有转对。 */
    private fun halves(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawRect(0f, 0f, width / 2f, height.toFloat(), Paint().apply { color = Color.RED })
        canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = Color.BLUE })
        return bitmap
    }

    private fun jpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out))
        return out.toByteArray()
    }

    private fun decode(photo: UploadPhoto): Bitmap =
        BitmapFactory.decodeByteArray(photo.bytes, 0, photo.size) ?: error("处理后的图片无法解码")

    private fun assertColorNear(expected: Int, actual: Int) {
        val message = "expected #%x but was #%x".format(expected, actual)
        assertTrue(message, Math.abs(Color.red(expected) - Color.red(actual)) <= 30 &&
            Math.abs(Color.green(expected) - Color.green(actual)) <= 30 &&
            Math.abs(Color.blue(expected) - Color.blue(actual)) <= 30)
    }

    private fun compose(repost: FanfouStatus? = null, check: (FanfouActivity, LinearLayout) -> Unit) {
        val controller = Robolectric.buildActivity(FanfouActivity::class.java).setup()
        try {
            val activity = controller.get()
            (field(activity, "io") as ExecutorService).shutdownNow()
            set(activity, "io", Executors.newSingleThreadExecutor())
            FanfouActivity::class.java.getDeclaredMethod("showCompose", FanfouStatus::class.java)
                .apply { isAccessible = true }.invoke(activity, repost)
            check(activity, field(activity, "body") as LinearLayout)
        } finally { controller.pause().stop().destroy() }
    }

    private fun finishRequest(activity: FanfouActivity) {
        (field(activity, "io") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun field(activity: FanfouActivity, name: String): Any? =
        FanfouActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun set(activity: FanfouActivity, name: String, value: Any) =
        FanfouActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun texts(view: View): List<String> =
        descendants(view).filterIsInstance<TextView>().map { it.text.toString() }

    private fun described(view: View, description: String): View =
        descendants(view).first { it.contentDescription?.toString() == description }

    private fun textView(view: View, text: String): TextView =
        descendants(view).filterIsInstance<TextView>().first { it.text.toString() == text }
}
