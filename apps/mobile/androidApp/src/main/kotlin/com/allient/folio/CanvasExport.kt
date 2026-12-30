package com.allient.folio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Picture
import android.graphics.pdf.PdfDocument
import java.io.File
import java.io.OutputStream
import kotlin.math.ceil

/** PNG and PDF keep the notebook export's two output units per ink unit, however far the writing spreads. */
internal class CanvasExport(private val page: NotebookPage, filesDir: File) {
    companion object {
        private const val SCALE = 2f
        private const val MARGIN = 40f
        private const val STRIP_PIXELS = 1_048_576 // At most 4 MiB of bitmap, even for a very large image.
        // PDF's default user space supports 200 inches per side. Larger canvases become adjacent tiles.
        private const val PDF_MAX_SIDE = 14_400
    }

    private val width: Int
    private val height: Int
    private val left: Float
    private val top: Float
    private val background = InfinitePaper.parse(page.template)?.background ?: Color.WHITE
    private val picture = Picture()

    init {
        val bounds = worldContentBounds(page)
        val w = ceil(bounds.width().toDouble() * 1200 + MARGIN * 2)
        val h = ceil(bounds.height().toDouble() * 1920 + MARGIN * 2)
        require(w.isFinite() && h.isFinite() && w in 1.0..Int.MAX_VALUE.toDouble() && h in 1.0..Int.MAX_VALUE.toDouble())
        width = w.toInt(); height = h.toInt()
        left = bounds.left * 600f; top = bounds.top * 960f
        // Record vectors once, then replay into bounded strips. Never allocate a whole-canvas bitmap
        // or rebuild every stroke's native geometry for each strip.
        val recording = picture.beginRecording(width, height)
        try {
            recording.translate(MARGIN - left * SCALE, MARGIN - top * SCALE)
            recording.scale(SCALE, SCALE)
            NotebookRenderer.drawPage(recording, page, 600, 960, filesDir, drawBackground = false, viewportZoom = SCALE)
        } finally { picture.endRecording() }
    }

    fun writePng(output: OutputStream) {
        require(width <= PngRows.MAX_WIDTH)
        val stripHeight = (STRIP_PIXELS / width).coerceIn(1, 256).coerceAtMost(height)
        val bitmap = Bitmap.createBitmap(width, stripHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            PngRows.write(output, width, height) { y, pixels ->
                if (y % stripHeight == 0) draw(canvas, 0, y, width, stripHeight)
                bitmap.getPixels(pixels, 0, width, 0, y % stripHeight, width, 1)
            }
        } finally { bitmap.recycle() }
    }

    /** Returns the next page number. Tiles run left to right, then top to bottom, without reducing the drawing. */
    fun writePdf(document: PdfDocument, firstPage: Int): Int {
        // Equal tiles avoid a thin sliver as the final page when only a little exceeds the limit.
        val columns = (width - 1) / PDF_MAX_SIDE + 1
        val rows = (height - 1) / PDF_MAX_SIDE + 1
        val tileWidth = (width - 1) / columns + 1
        val tileHeight = (height - 1) / rows + 1
        var pageNumber = firstPage
        var y = 0
        while (y < height) {
            val h = minOf(tileHeight, height - y)
            var x = 0
            while (x < width) {
                val w = minOf(tileWidth, width - x)
                val pdfPage = document.startPage(PdfDocument.PageInfo.Builder(w, h, pageNumber++).create())
                try { draw(pdfPage.canvas, x, y, w, h) }
                finally { document.finishPage(pdfPage) }
                x += w
            }
            y += h
        }
        return pageNumber
    }

    private fun draw(canvas: Canvas, x: Int, y: Int, width: Int, height: Int) {
        canvas.drawColor(background)
        canvas.save()
        try {
            canvas.translate(MARGIN - left * SCALE - x, MARGIN - top * SCALE - y)
            canvas.scale(SCALE, SCALE)
            // Only the output region's paper pattern; a full-canvas dot grid can contain millions of dots.
            NotebookRenderer.drawInfinitePattern(canvas, page.template, 600f,
                left + (x - MARGIN) / SCALE - 2f, top + (y - MARGIN) / SCALE - 2f,
                left + (x + width - MARGIN) / SCALE + 2f, top + (y + height - MARGIN) / SCALE + 2f, SCALE)
        } finally { canvas.restore() }
        canvas.save()
        try { canvas.translate(-x.toFloat(), -y.toFloat()); canvas.drawPicture(picture) }
        finally { canvas.restore() }
    }
}
