package com.anysoft.thermalprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Clean ESC/POS byte helpers for Bluetooth thermal printers.
 *
 * No third-party library is required: everything the print service needs is
 * plain ESC/POS — initialise, raster image (GS v 0), feed. This keeps
 * the project self-contained (no JitPack dependency to resolve at build time).
 *
 * Raster format (GS v 0):
 *   1D 76 30 m xL xH yL yH d1...dk   (m = 0, normal)
 *   xL/xH = image width in bytes (dots / 8), yL/yH = height in dots.
 * Rows are sent in chunks of [MAX_ROWS_PER_COMMAND] so small printer
 * buffers are never overrun by one very tall image.
 */
object EscPosHelper {

    /** Printable dots across a 58mm roll at 203 DPI (~48mm printable). */
    const val WIDTH_58MM = 384

    /** Printable dots across an 80mm roll at 203 DPI (~72mm printable). */
    const val WIDTH_80MM = 576

    /** Luminance below this value counts as a black dot. */
    private const val THRESHOLD = 140

    /** Rows per GS v 0 command. Keeps each command small for cheap printers. */
    private const val MAX_ROWS_PER_COMMAND = 256

    /** ESC @ — initialise printer. */
    fun init(): ByteArray = byteArrayOf(0x1B, 0x40)

    /** ESC a 0 — left align. */
    fun alignLeft(): ByteArray = byteArrayOf(0x1B, 0x61, 0x00)

    /** ESC a 1 — centre align. */
    fun alignCenter(): ByteArray = byteArrayOf(0x1B, 0x61, 0x01)

    /** ESC E 1 — bold on. */
    fun boldOn(): ByteArray = byteArrayOf(0x1B, 0x45, 0x01)

    /** ESC E 0 — bold off. */
    fun boldOff(): ByteArray = byteArrayOf(0x1B, 0x45, 0x00)

    /**
     * One text line plus a line feed. The printer renders text in its default
     * code page (usually CP437), so keep test text to plain ASCII.
     */
    fun textLine(text: String): ByteArray =
        (text + "\n").toByteArray(Charsets.UTF_8)

    /** Three line feeds to push the receipt clear of the print head. No cut
     * command: the PT-210 has no automatic cutter (paper is torn by hand),
     * so GS V is omitted. */
    fun feed(): ByteArray =
        byteArrayOf(0x0A, 0x0A, 0x0A)

    /**
     * Flattens a bitmap with transparency onto a solid white background.
     * PDF pages rendered by PdfRenderer can carry a transparent background;
     * without this step the transparent areas would print as black.
     */
    fun flattenOnWhite(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, null)
        return out
    }

    /**
     * Crops a rendered page to the bounding box of its non-white content.
     * The printing app may lay a narrow receipt out in the middle of a wider
     * page (e.g. an A4 invoice shrunk onto 58mm paper); cropping finds the
     * receipt itself. Returns the original bitmap when the page is fully
     * blank, or when the content already fills the whole page.
     */
    fun cropToContent(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        var top = -1
        var bottom = -1
        var left = width
        var right = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                val px = pixels[y * width + x]
                // Integer Rec.601 luminance: (77R + 150G + 29B) >> 8.
                // Float math here made the scan several seconds slow on a
                // full page, which left the job sitting on "Printing".
                val luminance = (Color.red(px) * 77 + Color.green(px) * 150 +
                    Color.blue(px) * 29) shr 8
                if (luminance < 250) {
                    if (top < 0) top = y
                    bottom = y
                    if (x < left) left = x
                    if (x > right) right = x
                }
            }
        }
        if (top < 0) return bitmap // Fully blank page; leave it alone.
        if (left == 0 && right == width - 1 && top == 0 && bottom == height - 1) {
            return bitmap // Content already fills the page.
        }
        return Bitmap.createBitmap(bitmap, left, top, right - left + 1, bottom - top + 1)
    }

    /**
     * Scales a bitmap to the given width, preserving its aspect ratio.
     * Used after cropping so a narrow receipt fills the full roll width.
     */
    fun scaleToWidth(bitmap: Bitmap, targetWidth: Int): Bitmap {
        if (bitmap.width == targetWidth) return bitmap
        val targetHeight = (bitmap.height.toLong() * targetWidth / bitmap.width)
            .toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
    }

    /**
     * Converts a bitmap to ESC/POS raster commands (GS v 0).
     * The bitmap width must be a multiple of 8 (384 and 576 both are).
     */
    fun rasterImage(bitmap: Bitmap): ByteArray {
        require(bitmap.width % 8 == 0) { "Bitmap width must be a multiple of 8" }
        val mono = toMonochrome(bitmap)
        val bytesPerRow = bitmap.width / 8
        val out = ByteArrayOutputStream()
        var y = 0
        while (y < bitmap.height) {
            val rows = min(MAX_ROWS_PER_COMMAND, bitmap.height - y)
            val xL = (bytesPerRow and 0xFF).toByte()
            val xH = ((bytesPerRow shr 8) and 0xFF).toByte()
            val yL = (rows and 0xFF).toByte()
            val yH = ((rows shr 8) and 0xFF).toByte()
            out.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, xL, xH, yL, yH))
            out.write(mono, y * bytesPerRow, rows * bytesPerRow)
            y += rows
        }
        return out.toByteArray()
    }

    /**
     * Packs the bitmap into 1-bit rows, MSB first: a black dot is a 1 bit.
     * Luminance uses the standard Rec. 601 weights.
     */
    private fun toMonochrome(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val bytesPerRow = width / 8
        val data = ByteArray(bytesPerRow * height)
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (row in 0 until height) {
            for (byteIndex in 0 until bytesPerRow) {
                var packed = 0
                for (bit in 0..7) {
                    val pixel = pixels[row * width + byteIndex * 8 + bit]
                    val luminance = 0.299 * Color.red(pixel) +
                        0.587 * Color.green(pixel) +
                        0.114 * Color.blue(pixel)
                    if (luminance < THRESHOLD) {
                        packed = packed or (0x80 shr bit)
                    }
                }
                data[row * bytesPerRow + byteIndex] = packed.toByte()
            }
        }
        return data
    }
}
