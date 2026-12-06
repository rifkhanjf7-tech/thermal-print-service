package com.anysoft.thermalprint

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * System Android Print Service for Bluetooth thermal printers.
 *
 * Flow for each queued job:
 *   1. Read the paper size the user picked in the print dialog
 *      (58mm -> 384 dots, 80mm -> 576 dots at 203 DPI).
 *   2. Render every PDF page with PdfRenderer into a bitmap scaled cleanly
 *      to the roll width, flattened onto a white background.
 *   3. Convert the bitmaps to monochrome ESC/POS raster data (GS v 0).
 *   4. Send the bytes over Bluetooth Classic (SPP) to the printer the user
 *      saved in MainActivity, then feed (no cut — the PT-210 has no cutter).
 *
 * All I/O runs on Dispatchers.IO — the print framework calls
 * onPrintJobQueued on the main thread, so nothing here may block it.
 * A job that fails (no printer saved, Bluetooth off, connection refused,
 * bad PDF) is failed with a human-readable reason instead of hanging.
 */
class ThermalPrintService : PrintService() {

    companion object {
        private const val TAG = "ThermalPrintService"

        /** Tallest single page bitmap we will render, in dots. */
        private const val MAX_PAGE_HEIGHT_DOTS = 12000
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cancelRequested = false

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        return ThermalPrinterDiscoverySession(this)
    }

    override fun onPrintJobQueued(job: PrintJob) {
        if (job.isCancelled) return
        cancelRequested = false
        serviceScope.launch { handlePrintJob(job) }
    }

    override fun onRequestCancelPrintJob(job: PrintJob) {
        cancelRequested = true
        try {
            job.cancel()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Could not cancel job ${job.info.label}", e)
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun handlePrintJob(job: PrintJob) {
        withContext(Dispatchers.IO) {
            try {
                val printerManager = BluetoothPrinterManager(this@ThermalPrintService)
                printerManager.clearJobLog()
                printerManager.logJobEvent("Job queued: ${job.info?.label} (v${BuildConfig.VERSION_NAME})")
                if (job.isQueued) {
                    job.start()
                }

                val widthDots = paperWidthDots(job)
                printerManager.logJobEvent("Job started, width=$widthDots dots.")
                val mac = printerManager.savedMac()
                if (mac.isNullOrBlank()) {
                    printerManager.logJobEvent("No printer saved — failing job.")
                    failJob(job, "No thermal printer selected. Open Anysoft Thermal Print and choose a paired Bluetooth printer.")
                    return@withContext
                }
                printerManager.logJobEvent("Saved printer: $mac")

                val pfd = job.document?.data
                if (pfd == null) {
                    printerManager.logJobEvent("Print document is empty — failing job.")
                    failJob(job, "The print document is empty.")
                    return@withContext
                }
                printerManager.logJobEvent("PDF document received, rendering...")

                val escPos = renderPdfToEscPos(pfd, widthDots)
                printerManager.logJobEvent("Rendered ${escPos.size} bytes ESC/POS.")
                if (job.isCancelled || cancelRequested) {
                    printerManager.logJobEvent("Job cancelled before sending.")
                    return@withContext
                }

                printerManager.printBytes(mac, escPos)
                if (job.isCancelled || cancelRequested) {
                    printerManager.logJobEvent("Job cancelled after sending.")
                    return@withContext
                }

                job.complete()
                printerManager.logJobEvent("Job complete.")
                printerManager.saveLastJobResult(
                    "Printed OK ${timeNow()} — ${job.info.label}"
                )
                Log.i(TAG, "Print job completed: ${job.info.label}")
            } catch (e: CancellationException) {
                // The service is being torn down (e.g. the app was just
                // updated) while this job was in flight. Fail the job so it
                // does not stay stuck on "Printing" in the notification shade.
                try {
                    BluetoothPrinterManager(this@ThermalPrintService)
                        .logJobEvent("Job cancelled: service torn down mid-job.")
                    job.fail("Printing stopped because the app was updated. Please try again.")
                } catch (_: Exception) {
                    // The spooler is already gone; nothing more we can do.
                }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Print job failed: ${job.info.label}", e)
                try {
                    BluetoothPrinterManager(this@ThermalPrintService)
                        .logJobEvent("Job failed: ${e.message}")
                } catch (_: Exception) {
                    // Logging must never hide the real failure.
                }
                failJob(job, e.message ?: "Printing failed. Check the printer is on, paired and in range.")
            }
        }
    }

    /** Paper width from the print dialog's media size, else the saved default. */
    private fun paperWidthDots(job: PrintJob): Int {
        val mediaSizeId = try {
            job.info?.attributes?.mediaSize?.id
        } catch (e: Exception) {
            Log.w(TAG, "Could not read job media size", e)
            null
        }
        return when (mediaSizeId) {
            "80mm" -> EscPosHelper.WIDTH_80MM
            "58mm" -> EscPosHelper.WIDTH_58MM
            else -> {
                val savedMm = BluetoothPrinterManager(this).paperSizeMm()
                if (savedMm == 80) EscPosHelper.WIDTH_80MM else EscPosHelper.WIDTH_58MM
            }
        }
    }

    /**
     * Renders every page of the job's PDF to the roll width and returns the
     * complete ESC/POS byte stream: init, one raster image per page, feed.
     */
    private fun renderPdfToEscPos(
        pfd: ParcelFileDescriptor,
        widthDots: Int
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(EscPosHelper.init())
        val renderer = PdfRenderer(pfd)
        try {
            for (pageIndex in 0 until renderer.pageCount) {
                if (cancelRequested) break
                renderer.openPage(pageIndex).use { page ->
                    // Render at 2x the roll width: the printing app may lay the
                    // receipt out narrow (e.g. an A4 invoice shrunk onto 58mm
                    // paper), and a high-resolution render stays crisp when we
                    // scale it up to fill the roll.
                    val renderWidth = widthDots * 2
                    val renderHeightDots = ((page.height.toFloat() / page.width) * renderWidth)
                        .roundToInt()
                        .coerceAtLeast(1)
                        .coerceAtMost(MAX_PAGE_HEIGHT_DOTS)
                    val hiBitmap = Bitmap.createBitmap(
                        renderWidth, renderHeightDots, Bitmap.Config.ARGB_8888
                    )
                    page.render(hiBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    val flat = EscPosHelper.flattenOnWhite(hiBitmap)
                    hiBitmap.recycle()
                    // Find the receipt itself, then stretch it to the full roll
                    // width so it prints big and readable instead of tiny in
                    // the middle of the paper.
                    val content = EscPosHelper.cropToContent(flat)
                    if (content !== flat) flat.recycle()
                    val fitted = EscPosHelper.scaleToWidth(content, widthDots)
                    if (fitted !== content) content.recycle()
                    out.write(EscPosHelper.rasterImage(fitted))
                    fitted.recycle()
                }
            }
        } finally {
            // PdfRenderer closes the ParcelFileDescriptor it was given.
            renderer.close()
        }
        out.write(EscPosHelper.feed())
        return out.toByteArray()
    }

    private fun failJob(job: PrintJob, reason: String) {
        if (job.isCancelled || cancelRequested) return
        // Save the reason so the app can show it — a failed browser print
        // must not fail silently with no visible explanation.
        BluetoothPrinterManager(this).saveLastJobResult(
            "FAILED ${timeNow()} — $reason"
        )
        try {
            job.fail(reason)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Could not fail job ${job.info.label}", e)
        }
    }

    private fun timeNow(): String =
        android.text.format.DateFormat.format("HH:mm", System.currentTimeMillis()).toString()
}
