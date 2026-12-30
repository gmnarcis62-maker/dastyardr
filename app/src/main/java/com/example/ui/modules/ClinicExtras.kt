package com.example.ui.modules

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.text.TextPaint
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.example.core.security.EncryptedAudioStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

private const val MAX_BYTES = 15L * 1024 * 1024

/** Copies a picked image/PDF into app storage, encrypted at rest. Returns the stored path. */
suspend fun importAttachment(context: Context, store: EncryptedAudioStore, uri: Uri): String =
    withContext(Dispatchers.IO) {
        val plain = File(context.cacheDir, "import-${UUID.randomUUID()}")
        try {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                plain.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BYTES) { "حجم فایل بیشتر از ۱۵ مگابایت است." }
                        output.write(buffer, 0, n)
                    }
                }
            }
            val target = File(context.filesDir, "diagnostic_files/${UUID.randomUUID()}.enc")
            store.encryptFile(plain, target).getOrThrow()
            target.absolutePath
        } finally {
            plain.delete()
        }
    }

/** Shows an encrypted image or PDF inside the app, so no other app receives the plain file. */
@Composable
fun AttachmentViewer(path: String, store: EncryptedAudioStore, cacheDir: File, onClose: () -> Unit) {
    var page by remember { mutableIntStateOf(0) }
    var pages by remember { mutableIntStateOf(1) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(path, page) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = store.decryptToByteArray(File(path), MAX_BYTES).getOrThrow()
                if (String(bytes, 0, minOf(4, bytes.size)) == "%PDF") renderPdf(bytes, cacheDir, page)
                else decodeImage(bytes) to 1
            }
        }
        result.onSuccess { bitmap = it.first; pages = it.second }.onFailure { failed = true }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("پیوست" + if (pages > 1) " — صفحه ${page + 1} از $pages" else "") },
        text = {
            val current = bitmap
            when {
                failed -> Text("نمایش فایل ممکن نیست.")
                current == null -> CircularProgressIndicator()
                else -> Image(current.asImageBitmap(), "پیوست", Modifier.fillMaxWidth().heightIn(max = 480.dp))
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("بستن") } },
        dismissButton = {
            if (pages > 1) Row {
                TextButton(enabled = page > 0, onClick = { page-- }) { Text("قبلی") }
                TextButton(enabled = page < pages - 1, onClick = { page++ }) { Text("بعدی") }
            }
        }
    )
}

private fun renderPdf(bytes: ByteArray, cacheDir: File, index: Int): Pair<Bitmap, Int> {
    val temp = File.createTempFile("view", ".pdf", cacheDir)
    try {
        temp.writeBytes(bytes)
        return ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { renderer ->
                renderer.openPage(index).use { p ->
                    val height = (1200L * p.height / p.width).toInt().coerceIn(1, 4000)
                    val out = Bitmap.createBitmap(1200, height, Bitmap.Config.ARGB_8888)
                    out.eraseColor(Color.WHITE)
                    p.render(out, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    out to renderer.pageCount
                }
            }
        }
    } finally {
        temp.delete()
    }
}

private fun decodeImage(bytes: ByteArray): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2000) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    val degrees = when (
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
    ) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    if (degrees == 0f) return image
    val matrix = Matrix().apply { postRotate(degrees) }
    return Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, true)
}

/**
 * Prints (or saves as PDF) a right-to-left document directly via [PrintDocumentAdapter].
 * No WebView is used, so it is stable on all Android versions and works offline.
 * Signature is intentionally unchanged so existing callers keep working.
 */
fun printText(context: Context, jobName: String, sections: List<Pair<String, String>>) {
    val printManager = context.getSystemService(Context.PRINT_SERVICE) as PrintManager
    val adapter = HtmlLikePrintAdapter(sections)
    printManager.print(jobName, adapter, PrintAttributes.Builder().build())
}

/**
 * Builds a multi-page A4 PDF from a list of (heading, body) sections using [PdfDocument].
 * Rendering is performed lazily inside [onLayout] so the print framework can ask for page count
 * and then render the requested pages. Text is encoded as UTF-8 and drawn right-to-left.
 */
private class HtmlLikePrintAdapter(
    private val sections: List<Pair<String, String>>
) : PrintDocumentAdapter() {

    private var pdf: PdfDocument? = null
    private var pageCount: Int = 1

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?
    ) {
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled()
            return
        }
        try {
            pdf?.close()
            val built = renderPdf(sections)
            pdf = built.first
            pageCount = built.second

            val info = PrintDocumentInfo.Builder("report.pdf")
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(pageCount)
                .build()
            callback.onLayoutFinished(info, true)
        } catch (t: Throwable) {
            callback.onLayoutFailed(t.message ?: "خطا در آماده‌سازی سند چاپ")
        }
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback
    ) {
        try {
            val doc = pdf ?: run {
                callback.onWriteFailed("سند آماده نیست")
                return
            }
            FileOutputStream(destination.fileDescriptor).use { out ->
                doc.writeTo(out)
            }
            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (t: Throwable) {
            callback.onWriteFailed(t.message ?: "خطا در نوشتن سند چاپ")
        }
    }

    override fun onFinish() {
        runCatching { pdf?.close() }
        pdf = null
    }

    /**
     * Renders sections into an A4 PDF. Returns (document, pageCount).
     * Uses simple word-wrapping and right-to-left drawing via [TextPaint] with RTL flags.
     */
    private fun renderPdf(sections: List<Pair<String, String>>): Pair<PdfDocument, Int> {
        val doc = PdfDocument()
        val pageWidth = 595 // A4 at 72 dpi (points)
        val pageHeight = 842
        val margin = 40f
        val contentWidth = pageWidth - margin * 2

        val headingPaint = TextPaint().apply {
            isAntiAlias = true
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            color = Color.BLACK
            textAlign = Paint.Align.RIGHT
        }
        val bodyPaint = TextPaint().apply {
            isAntiAlias = true
            textSize = 12f
            typeface = Typeface.DEFAULT
            color = Color.BLACK
            textAlign = Paint.Align.RIGHT
        }

        var pageNumber = 1
        var page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas = page.canvas
        var y = margin + 16f

        fun newPageIfNeeded(neededHeight: Float) {
            if (y + neededHeight > pageHeight - margin) {
                doc.finishPage(page)
                pageNumber++
                page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                canvas = page.canvas
                y = margin + 16f
            }
        }

        sections.forEach { (heading, body) ->
            if (heading.isNotBlank()) {
                val headLines = wrapText(heading, headingPaint, contentWidth)
                headLines.forEach { line ->
                    newPageIfNeeded(headingPaint.textSize + 6f)
                    canvas.drawText(line, pageWidth - margin, y, headingPaint)
                    y += headingPaint.textSize + 6f
                }
                y += 4f
            }
            if (body.isNotBlank()) {
                val bodyLines = wrapText(body, bodyPaint, contentWidth)
                bodyLines.forEach { line ->
                    newPageIfNeeded(bodyPaint.textSize + 6f)
                    canvas.drawText(line, pageWidth - margin, y, bodyPaint)
                    y += bodyPaint.textSize + 6f
                }
                y += 10f
            }
        }
        doc.finishPage(page)
        return doc to pageNumber
    }

    /**
     * Very small word-wrap helper: splits on whitespace and newlines, measures width with [paint].
     * The text is drawn as-is; RTL shaping is handled by the platform text renderer at draw time.
     */
    private fun wrapText(text: String, paint: TextPaint, maxWidth: Float): List<String> {
        val out = ArrayList<String>()
        text.split('\n').forEach { paragraph ->
            if (paragraph.isEmpty()) {
                out.add("")
                return@forEach
            }
            val words = paragraph.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val current = StringBuilder()
            words.forEach { w ->
                val candidate = if (current.isEmpty()) w else "$current $w"
                if (paint.measureText(candidate) <= maxWidth) {
                    current.setLength(0)
                    current.append(candidate)
                } else {
                    if (current.isNotEmpty()) {
                        out.add(current.toString())
                        current.setLength(0)
                    }
                    current.append(w)
                }
            }
            if (current.isNotEmpty()) out.add(current.toString())
        }
        if (out.isEmpty()) out.add("")
        return out
    }
}