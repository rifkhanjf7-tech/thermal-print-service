package com.anysoft.thermalprint

import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrinterDiscoverySession
import android.print.PrintAttributes

/**
 * Exposes one virtual Bluetooth thermal printer to the Android print
 * framework, with two selectable paper sizes:
 *
 *   58mm Thermal — 2283 mils wide (~58mm roll, 384 dots at 203 DPI)
 *   80mm Thermal — 3150 mils wide (~80mm roll, 576 dots at 203 DPI)
 *
 * The page height (12000 mils, ~305mm) is a generous receipt length; longer
 * content simply flows onto extra pages, each rendered and printed in turn.
 * The printer is monochrome-only with no margins, which matches a thermal roll.
 */
class ThermalPrinterDiscoverySession(
    private val service: ThermalPrintService
) : PrinterDiscoverySession() {

    private val printerId: PrinterId =
        service.generatePrinterId("anysoft_thermal_printer")

    override fun onStartPrinterDiscovery(priorityList: List<PrinterId>) {
        addPrinter()
    }

    override fun onStopPrinterDiscovery() {
        // Nothing to tear down — the printer list is static.
    }

    override fun onValidatePrinters(printerIds: List<PrinterId>) {
        // Our single virtual printer is always valid; nothing to re-check.
    }

    override fun onStartPrinterStateTracking(printerId: PrinterId) {
        // State is reported as IDLE when the printer is added. No live
        // polling of the Bluetooth printer is done here.
    }

    override fun onStopPrinterStateTracking(printerId: PrinterId) {
        // No tracking to stop.
    }

    override fun onDestroy() {
        // Nothing to release.
    }

    private fun addPrinter() {
        val media58 = android.print.MediaSize("58mm", "58mm Thermal", 2283, 12000)
        val media80 = android.print.MediaSize("80mm", "80mm Thermal", 3150, 12000)
        val resolution = PrinterCapabilitiesInfo.Resolution("203dpi", "203 DPI", 203, 203)

        val capabilities = PrinterCapabilitiesInfo.Builder(printerId)
            .addMediaSize(media58, true) // 58mm is the default paper size.
            .addMediaSize(media80, false)
            .addResolution(resolution, true)
            .setColorModes(
                PrinterCapabilitiesInfo.COLOR_MODE_MONOCHROME,
                PrinterCapabilitiesInfo.COLOR_MODE_MONOCHROME
            )
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()

        val info = PrinterInfo.Builder(printerId, printerDisplayName(), PrinterInfo.STATUS_IDLE)
            .setCapabilities(capabilities)
            .build()

        addPrinters(listOf(info))
    }

    private fun printerDisplayName(): String {
        val saved = BluetoothPrinterManager(service).savedName()
        return if (saved.isNullOrBlank()) {
            "Anysoft Thermal Printer"
        } else {
            "Anysoft Thermal Printer ($saved)"
        }
    }
}
