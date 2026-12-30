package com.allient.folio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class CanvasExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "canvas-export-${UUID.randomUUID()}").apply { mkdirs() }

    @After fun cleanUp() { directory.deleteRecursively() }

    @Test fun pngRowsDecodeLosslesslyAcrossCompressedChunks() {
        val width = 257; val height = 129
        val random = Random(21)
        val expected = IntArray(width * height) { random.nextInt() or Color.BLACK }
        val bytes = ByteArrayOutputStream().apply {
            PngRows.write(this, width, height) { y, row -> expected.copyInto(row, 0, y * width, (y + 1) * width) }
        }.toByteArray()
        assertTrue(bytes.size > 32 * 1024)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(width, bitmap.width); assertEquals(height, bitmap.height)
            assertArrayEquals(expected, pixels(bitmap))
        } finally { bitmap.recycle() }
    }

    @Test fun stripsMatchAnUnbrokenRenderingIncludingPaperAndInk() {
        val page = NotebookPage(template = "inf-dots:white:1", blocks = listOf(extent(-.25f, -.25f, 1f, 1f)),
            strokes = listOf(InkStroke(brush = "Pen", color = Color.BLACK, width = 1f,
                points = listOf(InkPoint(-.2f, -.2f, 1f), InkPoint(.7f, .7f, 1f)))),
            texts = listOf(InkText(text = "Small readable text", x = -.1f, y = .2f, size = 12f)))
        val file = File(directory, "strips.png")
        file.outputStream().use { CanvasExport(page, context.filesDir).writePng(it) }
        val actual = checkNotNull(BitmapFactory.decodeFile(file.path))
        val expected = Bitmap.createBitmap(1280, 2000, Bitmap.Config.ARGB_8888)
        try {
            assertEquals(expected.width, actual.width); assertEquals(expected.height, actual.height)
            val canvas = Canvas(expected)
            canvas.translate(340f, 520f); canvas.scale(2f, 2f)
            NotebookRenderer.drawInfinitePattern(canvas, page.template, 600f, -172f, -262f, 472f, 742f, 2f)
            NotebookRenderer.drawPage(canvas, page, 600, 960, context.filesDir, drawBackground = false, viewportZoom = 2f)
            val wanted = pixels(expected); val drawn = pixels(actual)
            var largestDifference = 0
            var largestDifferenceAt = 0
            for (i in wanted.indices) {
                val difference = maxOf(
                    kotlin.math.abs(Color.red(wanted[i]) - Color.red(drawn[i])),
                    kotlin.math.abs(Color.green(wanted[i]) - Color.green(drawn[i])),
                    kotlin.math.abs(Color.blue(wanted[i]) - Color.blue(drawn[i])))
                if (difference > largestDifference) { largestDifference = difference; largestDifferenceAt = i }
            }
            // Skia edge coverage varies slightly when vectors are replayed at a strip's bitmap origin.
            // Allow small antialiasing differences while rejecting missing marks or visible seams.
            assertTrue("Pixel channels differ by up to $largestDifference at ${largestDifferenceAt % actual.width}, ${largestDifferenceAt / actual.width}", largestDifference <= 16)
        } finally { actual.recycle(); expected.recycle() }
    }

    @Suppress("DEPRECATION") // The path overload also supports the app's oldest Android version.
    @Test fun largeCanvasKeepsDistantSmallTextAtNotebookResolution() {
        val words = listOf(InkText(text = "Readable", x = -1.5f, y = -.75f, size = 12f),
            InkText(text = "Readable", x = 3.5f, y = 1.75f, size = 12f))
        val page = NotebookPage(template = "inf-blank:white:1", texts = words,
            blocks = listOf(extent(-2f, -1f, 6f, 3f)))
        val note = Notebook(title = "Large canvas", infiniteCanvas = true, pages = listOf(page))
        val files = NotebookFiles(context)
        val output = files.exportPng(note, page)
        try {
            val decoder = checkNotNull(BitmapRegionDecoder.newInstance(output.path, false))
            try {
                assertEquals(7280, decoder.width); assertEquals(5840, decoder.height)
                for (word in words) {
                    val x = (40 + (word.x + 2) * 1200).toInt() - 8
                    val y = (40 + (word.y + 1) * 1920).toInt() - 40
                    val region = decoder.decodeRegion(Rect(x, y, x + 224, y + 64), BitmapFactory.Options())
                    val expected = Bitmap.createBitmap(224, 64, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(expected)
                        canvas.drawColor(Color.WHITE)
                        canvas.translate(2440f - x, 1960f - y); canvas.scale(2f, 2f)
                        NotebookRenderer.drawPage(canvas, page, 600, 960, context.filesDir, drawBackground = false, viewportZoom = 2f)
                        assertTrue(pixels(expected).count { Color.red(it) < 128 } > 100)
                        assertArrayEquals(pixels(expected), pixels(region))
                    } finally { region.recycle(); expected.recycle() }
                }
            } finally { decoder.recycle() }
            // Browser previews remain small overview images, independent of export dimensions.
            val preview = files.pagePicture(note, page, .1f)
            try { assertEquals(120, preview.width); assertEquals(192, preview.height) }
            finally { preview.recycle() }
        } finally { output.delete() }
    }

    @Test fun emptyDarkCanvasHasOpaquePaperAndIgnoresHiddenContent() {
        val file = File(directory, "empty.png")
        val page = NotebookPage(template = "inf-blank:dark:1",
            layers = listOf(InkLayer(id = "ink", name = "Ink"), InkLayer(id = "hidden", name = "Hidden", visible = false)),
            texts = listOf(InkText(text = "Hidden", x = 100f, y = -100f, layerId = "hidden")))
        file.outputStream().use { CanvasExport(page, context.filesDir).writePng(it) }
        val bitmap = checkNotNull(BitmapFactory.decodeFile(file.path))
        try {
            assertEquals(1280, bitmap.width); assertEquals(2000, bitmap.height)
            val paper = checkNotNull(InfinitePaper.parse(page.template)).background
            assertEquals(paper, bitmap.getPixel(0, 0))
            assertEquals(paper, bitmap.getPixel(bitmap.width - 1, bitmap.height - 1))
        } finally { bitmap.recycle() }
    }

    @Test fun invalidCanvasDimensionsLeaveNoPartialExport() {
        val exports = File(context.cacheDir, "exports").apply { mkdirs() }
        val before = exports.list().orEmpty().toSet()
        val page = NotebookPage(blocks = listOf(extent(0f, 0f, Float.POSITIVE_INFINITY, 1f)))
        val note = Notebook(title = "Invalid size", infiniteCanvas = true, pages = listOf(page))
        val files = NotebookFiles(context)
        assertTrue(runCatching { files.exportPng(note, page) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { files.exportPdf(note) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, exports.list().orEmpty().toSet())
    }

    @Test fun largeCanvasPdfKeepsTextAndTexturedInkAtNotebookScale() {
        val detail = NotebookPage(texts = listOf(InkText(text = "Readable", x = .25f, y = .25f, size = 12f)),
            strokes = listOf(InkStroke(brush = "Pencil", engine = JetpackInkEngine.FORMAT, color = Color.BLACK, width = 2f,
                points = listOf(InkPoint(.25f, .35f, 1f), InkPoint(.4f, .4f, 1f), InkPoint(.25f, .45f, 1f)))))
        val large = detail.copy(template = "inf-blank:white:1", blocks = listOf(extent(-2f, -1f, 6f, 3f)))
        val files = NotebookFiles(context)
        val reference = files.exportPdf(Notebook(title = "Detail", pages = listOf(detail)))
        val output = files.exportPdf(Notebook(title = "Large canvas", infiniteCanvas = true, pages = listOf(large)))
        try {
            ParcelFileDescriptor.open(reference, ParcelFileDescriptor.MODE_READ_ONLY).use { referenceFd ->
                PdfRenderer(referenceFd).use { referencePdf ->
                    referencePdf.openPage(0).use { referencePage ->
                        val expected = pdfRegion(referencePage, 200, 440, 512, 640)
                        try {
                            ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                                PdfRenderer(fd).use { pdf ->
                                    assertEquals(1, pdf.pageCount)
                                    pdf.openPage(0).use { page ->
                                        assertEquals(7280, page.width); assertEquals(5840, page.height)
                                        val actual = pdfRegion(page, 2640, 2400, 512, 640)
                                        try {
                                            val wanted = pixels(expected); val drawn = pixels(actual)
                                            val dark = wanted.count { Color.red(it) < 128 }
                                            assertTrue(dark > 100)
                                            assertTrue(drawn.count { Color.red(it) < 128 } >= dark * .95)
                                            val difference = wanted.indices.sumOf { kotlin.math.abs(Color.red(wanted[it]) - Color.red(drawn[it])).toLong() }
                                            assertTrue("PDF detail differs from notebook export", difference <= wanted.size * 3L)
                                        } finally { actual.recycle() }
                                    }
                                }
                            }
                        } finally { expected.recycle() }
                    }
                }
            }
        } finally { reference.delete(); output.delete() }
    }

    @Test fun oversizedPdfTilesKeepEveryCornerAndFollowingPages() {
        val words = listOf(-1.75f to -.75f, 10f to -.75f, -1.75f to 6.75f, 10f to 6.75f)
        val canvas = NotebookPage(template = "inf-blank:white:1", blocks = listOf(extent(-2f, -1f, 13f, 8f)),
            texts = words.map { (x, y) -> InkText(text = "Readable", x = x, y = y, size = 12f) })
        val dark = NotebookPage(template = "inf-blank:dark:1")
        val note = Notebook(title = "Tiled canvas", infiniteCanvas = true, pages = listOf(canvas, dark))
        val output = NotebookFiles(context).exportPdf(note)
        try {
            ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { pdf ->
                    assertEquals(5, pdf.pageCount)
                    for (index in 0..3) pdf.openPage(index).use { page ->
                        assertEquals(7840, page.width); assertEquals(7720, page.height)
                        val (x, y) = words[index]
                        val region = pdfRegion(page, (40 + (x + 2) * 1200).toInt() - (index % 2) * 7840 - 8,
                            (40 + (y + 1) * 1920).toInt() - (index / 2) * 7720 - 40, 224, 64)
                        try { assertTrue("Missing or shrunken text on tile $index", pixels(region).count { Color.red(it) < 128 } > 100) }
                        finally { region.recycle() }
                    }
                    pdf.openPage(4).use { page ->
                        assertEquals(1280, page.width); assertEquals(2000, page.height)
                        val region = pdfRegion(page, 0, 0, 16, 16)
                        try { assertEquals(checkNotNull(InfinitePaper.parse(dark.template)).background, region.getPixel(0, 0)) }
                        finally { region.recycle() }
                    }
                }
            }
        } finally { output.delete() }
    }

    private fun pdfRegion(page: PdfRenderer.Page, x: Int, y: Int, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            page.render(bitmap, null, Matrix().apply { setTranslate(-x.toFloat(), -y.toFloat()) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } catch (error: Throwable) { bitmap.recycle(); throw error }
        return bitmap
    }

    private fun extent(x: Float, y: Float, width: Float, height: Float) = InkBlock(kind = InkBlock.Table,
        x = x, y = y, width = width, height = height, borderWidth = 0f, headerRow = false, headerColumn = false)

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
}
